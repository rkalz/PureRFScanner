package com.example.purerfscanner.rf

import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.CarrierInferenceResult
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.FrequencyCacheEntry
import com.example.purerfscanner.model.InferenceTier
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.ResolvedAntennaCell
import com.example.purerfscanner.model.SectorKey
import com.example.purerfscanner.model.SimSectorKey
import java.util.concurrent.ConcurrentHashMap

/**
 * Stateful 5-Tier Physical Infrastructure Carrier Inference Engine.
 */
class PureRfInferenceEngine {

    private data class ChannelKey(val rat: RatType, val arfcn: Int)
    private data class TwinCollapseKey(val simSector: SimSectorKey, val infraGroupName: String)

    private val exactCellCache = ConcurrentHashMap<SectorKey, FrequencyCacheEntry>()
    private val channelCache = ConcurrentHashMap<ChannelKey, MutableMap<String, FrequencyCacheEntry>>()

    fun clearSessionCache() {
        exactCellCache.clear()
        channelCache.clear()
    }

    fun cachedChannelCount(): Int = channelCache.size

    fun snapshotCacheEntries(): List<FrequencyCacheEntry> =
        channelCache.values.flatMap { it.values }.sortedWith(
            compareBy<FrequencyCacheEntry> { it.rat.ordinal }.thenBy { it.arfcn }
        )

    fun processScanBatch(
        observations: List<RawCellObservation>,
        nowEpochMs: Long = System.currentTimeMillis()
    ): List<ResolvedAntennaCell> {
        val deduplicatedObs = enforceSinglePrimaryPerSlot(collapseSameInfrastructureTwins(observations))
        updateSessionFrequencyCache(deduplicatedObs, nowEpochMs)

        val initialResults = deduplicatedObs.map { obs -> obs to inferSingleCell(obs) }
        val anchors = collectConfirmedBigThreeAnchors(initialResults)
        val slotsBySector = indexSlotsBySector(deduplicatedObs)

        val sorted = initialResults.mapIndexed { idx, (obs, baseResult) ->
            val seenSlots = slotsBySector[obs.sectorKey]?.sorted() ?: listOf(obs.simSlotIndex)
            var finalObs = obs
            val afterTier4 = if (baseResult.tier == InferenceTier.SHARED_CANDIDATES) {
                RfHeuristics.tryLockSharedSpectrum(obs, baseResult, anchors, seenSlots) ?: baseResult
            } else {
                baseResult
            }
            val finalInference = if (
                !obs.isFromShizukuRilScan &&
                (afterTier4.tier == InferenceTier.SHARED_CANDIDATES || afterTier4.tier == InferenceTier.UNRESOLVED_RF)
            ) {
                RfHeuristics.assumePrimaryNetwork(obs, afterTier4, anchors)?.also {
                    if (finalObs.connectionRole == ConnectionRole.NEIGHBOR) {
                        finalObs = finalObs.copy(connectionRole = ConnectionRole.SECONDARY_SERVING)
                    }
                } ?: afterTier4
            } else {
                afterTier4
            }

            ResolvedAntennaCell(
                idKey = buildCellIdKey(finalObs, idx),
                raw = finalObs,
                inference = finalInference,
                alsoSeenOnSlots = seenSlots
            )
        }.sortedWith(
            compareBy<ResolvedAntennaCell> { it.raw.connectionRole.ordinal }
                .thenByDescending { it.raw.primaryDbm ?: -999 }
                .thenBy { it.raw.simSlotIndex }
        )

        return ensureUniqueKeys(sorted)
    }

    fun inferSingleCell(obs: RawCellObservation): CarrierInferenceResult {
        val spectrum = SpectrumMath.resolve(obs.rat, obs.arfcn, obs.reportedBands)

        // Tier 1: Direct SIB1 PLMN Broadcast
        val primaryPlmn = PlmnRegistry.normalize(obs.primaryPlmn)
        val mocnPlmns = obs.additionalPlmns
            .mapNotNull { PlmnRegistry.normalize(it) }
            .distinct()
            .filter { it != primaryPlmn }

        if (primaryPlmn != null || mocnPlmns.isNotEmpty()) {
            val primaryInfo = PlmnRegistry.resolve(primaryPlmn ?: mocnPlmns.first(), obs.operatorAlpha)!!
            val extraInfos = (if (primaryPlmn != null) mocnPlmns else mocnPlmns.drop(1))
                .mapNotNull { PlmnRegistry.resolve(it) }

            val distinctOtherOps = extraInfos
                .filter { it.group != primaryInfo.group }
                .map { it.operatorName }
                .distinct()

            val headline = if (distinctOtherOps.isEmpty()) {
                primaryInfo.operatorName
            } else {
                "${primaryInfo.operatorName} + ${distinctOtherOps.joinToString(" / ")}"
            }

            val allPlmns = (listOfNotNull(primaryPlmn) + mocnPlmns).distinct()
            val primaryFormatted = PlmnRegistry.formatWithOwner(primaryInfo.plmn, obs.operatorAlpha)
            val extraFormatted = allPlmns.drop(1).map { PlmnRegistry.formatWithOwner(it) }
            val overlays = if (extraFormatted.isNotEmpty()) " (Extra: ${extraFormatted.joinToString(", ")})" else ""
            val ntnTag = obs.ntRadioTechnology?.let { " · ${it.constantName}" }.orEmpty()

            return CarrierInferenceResult(
                tier = InferenceTier.BROADCAST_PLMN,
                headlineCarrier = headline,
                primaryGroup = primaryInfo.group,
                candidateCarriers = (listOf(primaryInfo.operatorName) + distinctOtherOps).distinct(),
                resolvedPlmns = allPlmns,
                mocnPlmns = mocnPlmns,
                spectrum = spectrum,
                reasoning = "SIB1 PLMN $primaryFormatted -> ${primaryInfo.operatorName}$overlays$ntnTag."
            )
        }

        // Tier 2: Cross-SIM & Session Frequency Cache
        obs.arfcn?.let { arfcn ->
            inferFromCache(obs, arfcn, spectrum)?.let { return it }
        }

        // Tier 3: Post-2026 Exclusive Spectrum Math
        if (spectrum?.exclusiveCarrier != null) {
            val carrier = spectrum.exclusiveCarrier
            return CarrierInferenceResult(
                tier = InferenceTier.SPECTRUM_EXCLUSIVE,
                headlineCarrier = carrier.displayName,
                primaryGroup = carrier,
                candidateCarriers = listOf(carrier.displayName),
                resolvedPlmns = emptyList(),
                mocnPlmns = emptyList(),
                spectrum = spectrum,
                reasoning = spectrum.note
            )
        }

        // Tier 5: Shared Multi-Operator Spectrum
        if (spectrum != null && spectrum.sharedCandidates.isNotEmpty()) {
            val names = spectrum.sharedCandidates.map { it.displayName }.distinct()
            return CarrierInferenceResult(
                tier = InferenceTier.SHARED_CANDIDATES,
                headlineCarrier = names.joinToString(" / "),
                primaryGroup = CarrierGroup.MULTIPLE,
                candidateCarriers = names,
                resolvedPlmns = emptyList(),
                mocnPlmns = emptyList(),
                spectrum = spectrum,
                reasoning = spectrum.note
            )
        }

        return CarrierInferenceResult(
            tier = InferenceTier.UNRESOLVED_RF,
            headlineCarrier = "Unresolved Neighbor",
            primaryGroup = CarrierGroup.UNKNOWN,
            candidateCarriers = emptyList(),
            resolvedPlmns = emptyList(),
            mocnPlmns = emptyList(),
            spectrum = spectrum,
            reasoning = "Missing SIB1 PLMN and valid channel metadata."
        )
    }

    private fun inferFromCache(
        obs: RawCellObservation,
        arfcn: Int,
        spectrum: com.example.purerfscanner.model.SpectrumResolution?
    ): CarrierInferenceResult? {
        obs.sectorKey?.let { sector ->
            exactCellCache[sector]?.let { hit ->
                return CarrierInferenceResult(
                    tier = InferenceTier.CROSS_SIM_CACHE,
                    headlineCarrier = hit.carrierName,
                    primaryGroup = hit.carrierGroup,
                    candidateCarriers = listOf(hit.carrierName),
                    resolvedPlmns = listOf(hit.plmn),
                    mocnPlmns = emptyList(),
                    spectrum = spectrum,
                    reasoning = "Matched ${hit.carrierName} (${hit.plmn}) on ARFCN $arfcn / PCI ${obs.pciOrCode} from SIM ${hit.sourceSlotIndex + 1} (${hit.sourceKind})."
                )
            }
        }

        val hits = channelCache[ChannelKey(obs.rat, arfcn)]?.values?.toList().orEmpty()
        if (hits.isEmpty()) return null

        val names = hits.map { it.carrierName }.distinct()
        val groups = hits.map { it.carrierGroup }.distinct()
        val sources = hits.joinToString { "${it.plmn} (SIM ${it.sourceSlotIndex + 1})" }
        return CarrierInferenceResult(
            tier = InferenceTier.CROSS_SIM_CACHE,
            headlineCarrier = names.joinToString(" / "),
            primaryGroup = groups.singleOrNull() ?: CarrierGroup.MULTIPLE,
            candidateCarriers = names,
            resolvedPlmns = hits.map { it.plmn }.distinct(),
            mocnPlmns = emptyList(),
            spectrum = spectrum,
            reasoning = "ARFCN $arfcn matched session cache: $sources."
        )
    }

    private fun collapseSameInfrastructureTwins(rawList: List<RawCellObservation>): List<RawCellObservation> {
        if (rawList.size <= 1) return rawList
        val canonicalPlmns = PlmnRegistry.canonicalPlmns
        val result = ArrayList<RawCellObservation>(rawList.size)
        val grouped = LinkedHashMap<TwinCollapseKey, MutableList<RawCellObservation>>()

        for (obs in rawList) {
            val simSector = obs.simSectorKey
            if (simSector == null) {
                result += obs
            } else {
                val infraTag = obs.primaryPlmn?.let { PlmnRegistry.resolve(it)?.group?.name } ?: "UNLABELLED"
                grouped.getOrPut(TwinCollapseKey(simSector, infraTag)) { ArrayList() }.add(obs)
            }
        }

        for (twins in grouped.values) {
            if (twins.size == 1) {
                result += twins[0]
                continue
            }
            val best = twins.minWith(
                compareBy<RawCellObservation> { it.connectionRole.ordinal }
                    .thenByDescending { it.primaryPlmn in canonicalPlmns }
                    .thenByDescending { !it.isFromShizukuRilScan }
                    .thenByDescending { it.primaryDbm ?: -999 }
            )
            val allPlmns = twins.flatMap { t ->
                listOfNotNull(PlmnRegistry.normalize(t.primaryPlmn)) +
                    t.additionalPlmns.mapNotNull { PlmnRegistry.normalize(it) }
            }.distinct()
            val bestPrimary = PlmnRegistry.normalize(best.primaryPlmn)
            result += best.copy(
                additionalPlmns = allPlmns.filter { it != bestPrimary },
                has5gUliWithoutNr = best.has5gUliWithoutNr || twins.any { it.has5gUliWithoutNr }
            )
        }
        return result
    }

    private fun enforceSinglePrimaryPerSlot(rawList: List<RawCellObservation>): List<RawCellObservation> {
        val winnerIdxBySlot = HashMap<Int, Int>()
        for (i in rawList.indices) {
            val obs = rawList[i]
            if (obs.connectionRole != ConnectionRole.PRIMARY_SERVING) continue
            val prevIdx = winnerIdxBySlot[obs.simSlotIndex]
            if (prevIdx == null || (obs.primaryDbm ?: -999) > (rawList[prevIdx].primaryDbm ?: -999)) {
                winnerIdxBySlot[obs.simSlotIndex] = i
            }
        }
        if (winnerIdxBySlot.isEmpty()) return rawList
        return rawList.mapIndexed { idx, obs ->
            if (obs.connectionRole == ConnectionRole.PRIMARY_SERVING && winnerIdxBySlot[obs.simSlotIndex] != idx) {
                obs.copy(connectionRole = ConnectionRole.SECONDARY_SERVING)
            } else {
                obs
            }
        }
    }

    private fun updateSessionFrequencyCache(
        observations: List<RawCellObservation>,
        nowEpochMs: Long
    ) {
        for (obs in observations) {
            val arfcn = obs.arfcn ?: continue
            val directPlmn = PlmnRegistry.normalize(obs.primaryPlmn)
                ?: obs.additionalPlmns.firstNotNullOfOrNull { PlmnRegistry.normalize(it) }
            val servingPlmn = if (directPlmn == null && obs.isServingOrRegistered) {
                PlmnRegistry.normalize(obs.registeredNetworkPlmn)
            } else {
                null
            }
            val resolvedPlmn = directPlmn ?: servingPlmn ?: continue
            val plmnInfo = PlmnRegistry.resolve(resolvedPlmn, obs.operatorAlpha) ?: continue

            val entry = FrequencyCacheEntry(
                rat = obs.rat,
                arfcn = arfcn,
                pciOrCode = obs.pciOrCode,
                plmn = plmnInfo.plmn,
                carrierName = plmnInfo.operatorName,
                carrierGroup = plmnInfo.group,
                sourceSlotIndex = obs.simSlotIndex,
                sourceKind = if (directPlmn != null) "SIB1" else "SIM ${obs.simSlotIndex + 1} reg",
                observedAtEpochMs = nowEpochMs
            )

            obs.sectorKey?.let { exactCellCache[it] = entry }
            channelCache.getOrPut(ChannelKey(obs.rat, arfcn)) { ConcurrentHashMap() }[plmnInfo.plmn] = entry
        }
    }

    private fun collectConfirmedBigThreeAnchors(
        results: List<Pair<RawCellObservation, CarrierInferenceResult>>
    ): List<ConfirmedAnchor> = results.mapNotNull { (obs, res) ->
        val isDeterministic = res.tier == InferenceTier.BROADCAST_PLMN ||
            res.tier == InferenceTier.CROSS_SIM_CACHE ||
            res.tier == InferenceTier.SPECTRUM_EXCLUSIVE
        if (isDeterministic && res.primaryGroup.isBigThree) {
            ConfirmedAnchor(obs, res.primaryGroup, res.tier, res.spectrum)
        } else {
            null
        }
    }

    private fun indexSlotsBySector(
        observations: List<RawCellObservation>
    ): Map<SectorKey?, Set<Int>> {
        val map = HashMap<SectorKey?, MutableSet<Int>>()
        for (obs in observations) {
            map.getOrPut(obs.sectorKey) { LinkedHashSet() }.add(obs.simSlotIndex)
        }
        return map
    }

    private fun buildCellIdKey(obs: RawCellObservation, index: Int): String {
        val plmn = obs.primaryPlmn ?: "noplmn"
        val src = if (obs.isFromShizukuRilScan) "ril" else "live"
        return "${obs.simSlotIndex}-${obs.rat.name}-${obs.arfcn ?: -1}-${obs.pciOrCode ?: -1}-${obs.cellIdentityLong ?: index}-$plmn-$src"
    }

    private fun ensureUniqueKeys(cells: List<ResolvedAntennaCell>): List<ResolvedAntennaCell> {
        val counts = HashMap<String, Int>(cells.size)
        return cells.map { cell ->
            val n = (counts[cell.idKey] ?: 0) + 1
            counts[cell.idKey] = n
            if (n == 1) cell else cell.copy(idKey = "${cell.idKey}#$n")
        }
    }
}
