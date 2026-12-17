package com.example.purerfscanner.rf

import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.ResolvedAntennaCell
import com.example.purerfscanner.model.SimSectorKey
import com.example.purerfscanner.model.SimSubscriptionSnapshot
import com.example.purerfscanner.shizuku.PhysicalChannelRecord

/**
 * Pure fusion pipeline merging live `TelephonyManager` observations with Shizuku RIL discoveries.
 *
 * - Filters stale non-RIL neighbor clutter on connected carriers while keeping live serving cells
 *   and all Shizuku RIL discoveries.
 * - Preserves all SIB1 `additionalPlmns` (including MVNO / MOCN broadcasts) decoded by RIL even
 *   when live `getAllCellInfo()` already reported the primary PLMN on that sector.
 * - Allows SIB1-decoded Shizuku RIL cells to supersede unlabelled modem entries on the same
 *   `(simSlotIndex, rat, arfcn, pci)` (preventing `n2` vs `n25` duplicates).
 */
object ObservationFusion {

    private data class PlmnSimSectorKey(val simSector: SimSectorKey, val plmn: String?)
    private data class PartialRilKey(
        val rat: RatType,
        val arfcn: Int?,
        val pci: Int?,
        val plmn: String?,
        val cellId: Long?
    )

    fun fuseAndResolve(
        subscriptions: List<SimSubscriptionSnapshot>,
        liveObservations: List<RawCellObservation>,
        rilObservations: List<RawCellObservation>,
        operatorObservations: List<RawCellObservation>,
        physicalChannels: List<PhysicalChannelRecord>,
        engine: PureRfInferenceEngine,
        scannedAtEpochMs: Long,
        allowedRatsBySub: Map<Int, Set<RatType>> = emptyMap()
    ): List<ResolvedAntennaCell> {
        val subAllowedBySubId = subscriptions.associate { it.subscriptionId to it.allowedRats }
        val subAllowedBySlot = subscriptions.associate { it.simSlotIndex to it.allowedRats }
        val unionAllowed = (allowedRatsBySub.values + subscriptions.map { it.allowedRats })
            .flatten()
            .toSet()
            .ifEmpty { PreferredNetworkFilter.ALL_RATS }

        fun allowedFor(obs: RawCellObservation): Set<RatType> =
            allowedRatsBySub[obs.subscriptionId]
                ?: subAllowedBySubId[obs.subscriptionId]
                ?: subAllowedBySlot[obs.simSlotIndex]
                ?: unionAllowed

        val ratFilteredLive = liveObservations.filter { it.rat in allowedFor(it) }
        val ratFilteredRil = rilObservations.filter { it.rat in allowedFor(it) }
        val ratFilteredOps = operatorObservations.filter { op ->
            val allowed = allowedFor(op)
            op.rat in allowed || (RatType.NR in allowed && op.rat == RatType.LTE)
        }

        val connectedGroups = detectConnectedGroups(subscriptions, ratFilteredLive)

        val filteredLive = ratFilteredLive.filter { obs ->
            obs.isServingOrRegistered || inferRawGroup(obs) !in connectedGroups
        }

        // Collect all additional SIB1 PLMNs (including MVNO / MOCN broadcasts) across Live + RIL per sector
        val mergedExtraPlmnsByExact = HashMap<PlmnSimSectorKey, LinkedHashSet<String>>()
        for (obs in filteredLive + ratFilteredRil) {
            val key = obs.simSectorKey ?: continue
            val normPrimary = PlmnRegistry.normalize(obs.primaryPlmn) ?: continue
            val bucket = mergedExtraPlmnsByExact.getOrPut(PlmnSimSectorKey(key, normPrimary)) { LinkedHashSet() }
            for (extra in obs.additionalPlmns) {
                PlmnRegistry.normalize(extra)?.takeIf { it != normPrimary }?.let(bucket::add)
            }
        }

        fun enrichExtraPlmns(obs: RawCellObservation): RawCellObservation {
            val key = obs.simSectorKey ?: return obs
            val normPrimary = PlmnRegistry.normalize(obs.primaryPlmn) ?: return obs
            val merged = mergedExtraPlmnsByExact[PlmnSimSectorKey(key, normPrimary)] ?: return obs
            return if (merged.isEmpty() || obs.additionalPlmns.containsAll(merged)) {
                obs
            } else {
                obs.copy(additionalPlmns = (obs.additionalPlmns + merged).distinct())
            }
        }

        val liveExactPlmns = HashSet<PlmnSimSectorKey>()
        val liveSectorsWithPlmn = HashSet<SimSectorKey>()
        for (obs in filteredLive) {
            val key = obs.simSectorKey ?: continue
            val plmn = PlmnRegistry.normalize(obs.primaryPlmn) ?: continue
            liveExactPlmns += PlmnSimSectorKey(key, plmn)
            liveSectorsWithPlmn += key
        }

        val seenRilExact = HashSet<PlmnSimSectorKey>()
        val seenRilPartial = HashSet<PartialRilKey>()
        val uniqueRil = ratFilteredRil.filter { ril ->
            val key = ril.simSectorKey
            if (key == null) {
                seenRilPartial.add(
                    PartialRilKey(
                        ril.rat,
                        ril.arfcn,
                        ril.pciOrCode,
                        PlmnRegistry.normalize(ril.primaryPlmn),
                        ril.cellIdentityLong
                    )
                )
            } else {
                val plmn = PlmnRegistry.normalize(ril.primaryPlmn)
                val exact = PlmnSimSectorKey(key, plmn)
                if (plmn != null) {
                    exact !in liveExactPlmns && seenRilExact.add(exact)
                } else {
                    key !in liveSectorsWithPlmn && seenRilExact.add(exact)
                }
            }
        }.map(::enrichExtraPlmns)

        val rilSectorsWithPlmn = uniqueRil
            .filter { it.primaryPlmn != null }
            .mapNotNull { it.simSectorKey }
            .toHashSet()

        val dedupedLive = filteredLive
            .filter { obs -> obs.primaryPlmn != null || obs.simSectorKey !in rilSectorsWithPlmn }
            .map(::enrichExtraPlmns)

        val representedPlmns = (dedupedLive + uniqueRil)
            .flatMap { listOfNotNull(PlmnRegistry.normalize(it.primaryPlmn)) + it.additionalPlmns.mapNotNull(PlmnRegistry::normalize) }
            .toHashSet()
        val uniqueOperators = ratFilteredOps.filter { op ->
            val plmn = PlmnRegistry.normalize(op.primaryPlmn)
            plmn != null && plmn !in representedPlmns
        }

        val combined = CellInfoMapper.enrichWithPhysicalBandwidths(
            dedupedLive + uniqueRil + uniqueOperators,
            physicalChannels
        )

        return engine.processScanBatch(combined, scannedAtEpochMs).filter { cell ->
            cell.raw.isFromShizukuRilScan ||
                cell.raw.isServingOrRegistered ||
                cell.inference.primaryGroup !in connectedGroups
        }
    }

    internal fun detectConnectedGroups(
        subscriptions: List<SimSubscriptionSnapshot>,
        liveObservations: List<RawCellObservation>
    ): Set<CarrierGroup> = buildSet {
        for (sub in subscriptions) {
            PlmnRegistry.resolve(sub.networkPlmn)?.group
                ?.takeIf { it.isConcreteOperator }
                ?.let(::add)
        }
        for (obs in liveObservations) {
            if (obs.isServingOrRegistered) {
                val grp = PlmnRegistry.resolve(obs.primaryPlmn)?.group
                    ?: PlmnRegistry.resolve(obs.registeredNetworkPlmn)?.group
                    ?: SpectrumMath.resolve(obs.rat, obs.arfcn, obs.reportedBands)?.exclusiveCarrier
                if (grp != null && grp.isConcreteOperator) add(grp)
            }
        }
    }

    private fun inferRawGroup(obs: RawCellObservation): CarrierGroup? =
        PlmnRegistry.resolve(obs.primaryPlmn)?.group
            ?: obs.additionalPlmns.firstNotNullOfOrNull { PlmnRegistry.resolve(it)?.group }
            ?: SpectrumMath.resolve(obs.rat, obs.arfcn, obs.reportedBands)?.exclusiveCarrier
}
