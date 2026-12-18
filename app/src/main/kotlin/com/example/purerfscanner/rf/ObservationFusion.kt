package com.example.purerfscanner.rf

import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.ResolvedAntennaCell
import com.example.purerfscanner.model.SectorKey
import com.example.purerfscanner.model.SimSubscriptionSnapshot
import com.example.purerfscanner.shizuku.PhysicalChannelRecord

/**
 * Pure fusion pipeline merging live `TelephonyManager` observations with Shizuku RIL discoveries.
 *
 * - When `shizukuRilReady` is `true`, restricts `getAllCellInfo()` strictly to active **serving**
 *   cells across all carriers so stale baseband-cached neighbors never survive **Clear** or appear
 *   at `t = 0s` during Phase 1 NTN (falling back to unconnected `getAllCellInfo()` neighbors only
 *   when Shizuku is unavailable/unauthorized).
 * - Deduplicates RIL discoveries against live cells by physical `(SectorKey, PLMN)` across all SIM
 *   slots so running RIL on SIM 1 never duplicates SIM 2's live serving cell, while merging all
 *   RIL-decoded SIB1 `additionalPlmns` onto the surviving cell.
 * - Suppresses bandless `PLMN`-only stubs (`arfcn == null`) whenever that carrier already has at
 *   least one frequency-resolved cell.
 */
object ObservationFusion {

    private data class PlmnSectorKey(val sector: SectorKey, val plmn: String?)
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
        allowedRatsBySub: Map<Int, Set<RatType>> = emptyMap(),
        shizukuRilReady: Boolean = false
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

        val filteredLive = if (shizukuRilReady) {
            ratFilteredLive.filter { it.isServingOrRegistered }
        } else {
            ratFilteredLive.filter { obs ->
                obs.isServingOrRegistered || inferRawGroup(obs) !in connectedGroups
            }
        }

        val mergedExtraPlmnsBySector = HashMap<PlmnSectorKey, LinkedHashSet<String>>()
        for (obs in filteredLive + ratFilteredRil) {
            val sector = obs.sectorKey ?: continue
            val normPrimary = PlmnRegistry.normalize(obs.primaryPlmn) ?: continue
            val bucket = mergedExtraPlmnsBySector.getOrPut(PlmnSectorKey(sector, normPrimary)) { LinkedHashSet() }
            for (extra in obs.additionalPlmns) {
                PlmnRegistry.normalize(extra)?.takeIf { it != normPrimary }?.let(bucket::add)
            }
        }

        fun enrichExtraPlmns(obs: RawCellObservation): RawCellObservation {
            val sector = obs.sectorKey ?: return obs
            val normPrimary = PlmnRegistry.normalize(obs.primaryPlmn) ?: return obs
            val merged = mergedExtraPlmnsBySector[PlmnSectorKey(sector, normPrimary)] ?: return obs
            return if (merged.isEmpty() || obs.additionalPlmns.containsAll(merged)) {
                obs
            } else {
                obs.copy(additionalPlmns = (obs.additionalPlmns + merged).distinct())
            }
        }

        val liveExactPlmns = HashSet<PlmnSectorKey>()
        val liveSectorsWithPlmn = HashSet<SectorKey>()
        for (obs in filteredLive) {
            val sector = obs.sectorKey ?: continue
            val plmn = PlmnRegistry.normalize(obs.primaryPlmn) ?: continue
            liveExactPlmns += PlmnSectorKey(sector, plmn)
            liveSectorsWithPlmn += sector
        }

        val seenRilExact = HashSet<PlmnSectorKey>()
        val seenRilPartial = HashSet<PartialRilKey>()
        val uniqueRil = ratFilteredRil.filter { ril ->
            val sector = ril.sectorKey
            if (sector == null) {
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
                val exact = PlmnSectorKey(sector, plmn)
                if (plmn != null) {
                    exact !in liveExactPlmns && seenRilExact.add(exact)
                } else {
                    sector !in liveSectorsWithPlmn && seenRilExact.add(exact)
                }
            }
        }.map(::enrichExtraPlmns)

        val rilSectorsWithPlmn = uniqueRil
            .filter { it.primaryPlmn != null }
            .mapNotNull { it.sectorKey }
            .toHashSet()

        val dedupedLive = filteredLive
            .filter { obs ->
                obs.isServingOrRegistered || obs.primaryPlmn != null || obs.sectorKey !in rilSectorsWithPlmn
            }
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

        val resolved = engine.processScanBatch(combined, scannedAtEpochMs).filter { cell ->
            cell.raw.isFromShizukuRilScan ||
                cell.raw.isServingOrRegistered ||
                (!shizukuRilReady && cell.inference.primaryGroup !in connectedGroups)
        }

        val groupsWithResolvedChannels = resolved
            .filter { it.raw.arfcn != null && it.inference.primaryGroup.isConcreteOperator }
            .map { it.inference.primaryGroup }
            .toHashSet()

        return resolved.filter { cell ->
            cell.raw.isServingOrRegistered ||
                cell.raw.arfcn != null ||
                cell.inference.primaryGroup !in groupsWithResolvedChannels
        }
    }

    internal fun detectConnectedGroups(
        subscriptions: List<SimSubscriptionSnapshot>,
        liveObservations: List<RawCellObservation>
    ): Set<CarrierGroup> = buildSet {
        for (sub in subscriptions) {
            if (sub.servingCount > 0 || !sub.networkPlmn.isNullOrBlank()) {
                PlmnRegistry.resolve(sub.networkPlmn)?.group
                    ?.takeIf { it.isConcreteOperator }
                    ?.let(::add)
            }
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
