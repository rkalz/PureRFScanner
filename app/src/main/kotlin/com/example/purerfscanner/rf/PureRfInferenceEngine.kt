package com.example.purerfscanner.rf

import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.CarrierInferenceResult
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.FrequencyCacheEntry
import com.example.purerfscanner.model.InferenceTier
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.ResolvedAntennaCell
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

/**
 * Stateful 5-Tier Post-2026 Physical Infrastructure Carrier Inference Engine.
 *
 * - Collapses virtual/MVNO twin PLMNs radiated by the same physical radio (such as AT&T 310-410 +
 *   FirstNet 313-100, or T-Mobile 310-260 + ex-Sprint 311-490 on the exact same ARFCN and PCI)
 *   into a single physical infrastructure antenna card.
 */
class PureRfInferenceEngine {

    private data class ChannelKey(val rat: RatType, val arfcn: Int)
    private data class CellChannelKey(val rat: RatType, val arfcn: Int, val pciOrCode: Int)

    private data class ConfirmedAnchor(
        val obs: RawCellObservation,
        val group: CarrierGroup,
        val canonical: CarrierGroup,
        val tier: InferenceTier,
        val spectrum: com.example.purerfscanner.model.SpectrumResolution?
    )

    private val exactCellCache = ConcurrentHashMap<CellChannelKey, FrequencyCacheEntry>()
    private val channelCache = ConcurrentHashMap<ChannelKey, MutableMap<String, FrequencyCacheEntry>>()

    private val preferredCanonicalPlmns = setOf(
        "310-410", "311-480", "310-260", "310-830", "901-08", "901-98", "901-57", "314-590", "901-10"
    )

    fun clearSessionCache() {
        exactCellCache.clear()
        channelCache.clear()
    }

    fun cachedChannelCount(): Int = channelCache.size

    fun snapshotCacheEntries(): List<FrequencyCacheEntry> =
        channelCache.values.flatMap { it.values }.sortedWith(
            compareBy<FrequencyCacheEntry> { it.rat.ordinal }.thenBy { it.arfcn }
        )

    /**
     * Collapses multi-PLMN / virtual-overlay twin records emitted by the modem on the exact same
     * physical radio `(simSlotIndex, rat, arfcn, pciOrCode)` when they belong to the same physical
     * infrastructure operator (e.g., AT&T `310-410` + `313-100` FirstNet, or T-Mobile `310-260` + `311-490`).
     */
    private fun collapseSameInfrastructureTwins(rawList: List<RawCellObservation>): List<RawCellObservation> {
        if (rawList.size <= 1) return rawList
        val result = ArrayList<RawCellObservation>(rawList.size)
        val groupedPhysical = LinkedHashMap<String, MutableList<RawCellObservation>>()

        for (obs in rawList) {
            val arfcn = obs.arfcn
            val pci = obs.pciOrCode
            if (arfcn == null || pci == null) {
                result += obs
            } else {
                val infraTag = obs.primaryPlmn?.let { PlmnRegistry.resolve(it)?.group?.name } ?: "UNLABELLED"
                val key = "${obs.simSlotIndex}:${obs.rat.name}:$arfcn:$pci:$infraTag"
                groupedPhysical.getOrPut(key) { ArrayList() }.add(obs)
            }
        }

        for (twins in groupedPhysical.values) {
            if (twins.size == 1) {
                result += twins[0]
            } else {
                val best = twins.sortedWith(
                    compareBy<RawCellObservation> { it.connectionRole.ordinal }
                        .thenByDescending { it.primaryPlmn in preferredCanonicalPlmns }
                        .thenByDescending { !it.isFromShizukuRilScan }
                        .thenByDescending { it.primaryDbm ?: -999 }
                ).first()
                val allPlmns = twins.flatMap { t ->
                    listOfNotNull(PlmnRegistry.normalize(t.primaryPlmn)) +
                        t.additionalPlmns.mapNotNull { PlmnRegistry.normalize(it) }
                }.distinct()
                val bestPrimary = PlmnRegistry.normalize(best.primaryPlmn)
                val extras = allPlmns.filter { it != bestPrimary }
                result += best.copy(additionalPlmns = extras)
            }
        }
        return result
    }

    fun processScanBatch(
        observations: List<RawCellObservation>,
        nowEpochMs: Long = System.currentTimeMillis()
    ): List<ResolvedAntennaCell> {
        val deduplicatedObs = collapseSameInfrastructureTwins(observations)

        // PASS 1: Update Cross-SIM & Session Frequency Cache
        for (obs in deduplicatedObs) {
            val arfcn = obs.arfcn ?: continue
            val directPlmn = PlmnRegistry.normalize(obs.primaryPlmn)
                ?: obs.additionalPlmns.firstNotNullOfOrNull { PlmnRegistry.normalize(it) }

            val servingRegPlmn = if (directPlmn == null &&
                (obs.isRegistered || obs.connectionRole != ConnectionRole.NEIGHBOR)
            ) {
                PlmnRegistry.normalize(obs.registeredNetworkPlmn)
            } else {
                null
            }

            val resolvedPlmn = directPlmn ?: servingRegPlmn ?: continue
            val plmnInfo = PlmnRegistry.resolve(resolvedPlmn, obs.operatorAlpha) ?: continue
            val sourceKind = if (directPlmn != null) "SIB1" else "Serving SIM ${obs.simSlotIndex + 1} Registration"

            val entry = FrequencyCacheEntry(
                rat = obs.rat,
                arfcn = arfcn,
                pciOrCode = obs.pciOrCode,
                plmn = plmnInfo.plmn,
                carrierName = plmnInfo.operatorName,
                carrierGroup = plmnInfo.group,
                sourceSlotIndex = obs.simSlotIndex,
                sourceKind = sourceKind,
                observedAtEpochMs = nowEpochMs
            )

            obs.pciOrCode?.let { pci ->
                exactCellCache[CellChannelKey(obs.rat, arfcn, pci)] = entry
            }
            val mapForChannel = channelCache.getOrPut(ChannelKey(obs.rat, arfcn)) { ConcurrentHashMap() }
            mapForChannel[plmnInfo.plmn] = entry
        }

        // PASS 2: Evaluate deterministic Tiers 1, 2, 3 (and baseline Tier 5)
        val initialResults = deduplicatedObs.map { obs -> obs to inferSingleCell(obs) }

        // Collect confirmed single-carrier anchors (Tiers 1–3) for Pass 3 Co-Signal Resolution
        val anchors: List<ConfirmedAnchor> = initialResults.mapNotNull { (obs, res) ->
            if (res.tier in setOf(
                    InferenceTier.BROADCAST_PLMN,
                    InferenceTier.CROSS_SIM_CACHE,
                    InferenceTier.SPECTRUM_EXCLUSIVE
                ) && res.primaryGroup.canonicalBigThree() in setOf(
                    CarrierGroup.VERIZON,
                    CarrierGroup.ATT,
                    CarrierGroup.TMOBILE
                )
            ) {
                ConfirmedAnchor(
                    obs = obs,
                    group = res.primaryGroup,
                    canonical = res.primaryGroup.canonicalBigThree(),
                    tier = res.tier,
                    spectrum = res.spectrum
                )
            } else {
                null
            }
        }

        // Map which SIM slots saw the same physical cell
        val slotsByPhysicalCell = HashMap<String, MutableSet<Int>>()
        for (obs in deduplicatedObs) {
            slotsByPhysicalCell.getOrPut(physicalFingerprint(obs)) { LinkedHashSet() }.add(obs.simSlotIndex)
        }

        // PASS 3: Upgrade remaining shared-band cells via Tier 4 Multi-Signal Co-Sector & Baseband Heuristics
        val sorted = initialResults.mapIndexed { idx, (obs, baseResult) ->
            val physKey = physicalFingerprint(obs)
            val seenSlots = slotsByPhysicalCell[physKey]?.sorted() ?: listOf(obs.simSlotIndex)
            var finalObs = obs
            val resolvedOrHeuristic = if (baseResult.tier == InferenceTier.SHARED_CANDIDATES) {
                tryResolveSharedWithAdditionalSignals(obs, baseResult, anchors, seenSlots) ?: baseResult
            } else {
                baseResult
            }
            val finalInference = if (
                !obs.isFromShizukuRilScan &&
                (resolvedOrHeuristic.tier == InferenceTier.SHARED_CANDIDATES ||
                    resolvedOrHeuristic.tier == InferenceTier.UNRESOLVED_RF)
            ) {
                assumePrimaryNetworkForUncertain(obs, resolvedOrHeuristic, anchors)?.also {
                    if (finalObs.connectionRole == ConnectionRole.NEIGHBOR) {
                        finalObs = finalObs.copy(connectionRole = ConnectionRole.SECONDARY_SERVING)
                    }
                } ?: resolvedOrHeuristic
            } else {
                resolvedOrHeuristic
            }
            val plmnPart = finalObs.primaryPlmn ?: "noplmn"
            val srcPart = if (finalObs.isFromShizukuRilScan) "ril" else "live"
            val baseKey = "${finalObs.simSlotIndex}-${finalObs.rat.name}-${finalObs.arfcn ?: -1}-${finalObs.pciOrCode ?: -1}-${finalObs.cellIdentityLong ?: idx}-$plmnPart-$srcPart"
            ResolvedAntennaCell(
                idKey = baseKey,
                raw = finalObs,
                inference = finalInference,
                alsoSeenOnSlots = seenSlots
            )
        }.sortedWith(
            compareBy<ResolvedAntennaCell> { it.raw.connectionRole.ordinal }
                .thenByDescending { it.raw.primaryDbm ?: -999 }
                .thenBy { it.raw.simSlotIndex }
        )

        val keyCounts = HashMap<String, Int>(sorted.size)
        return sorted.map { cell ->
            val c = (keyCounts[cell.idKey] ?: 0) + 1
            keyCounts[cell.idKey] = c
            if (c == 1) cell else cell.copy(idKey = "${cell.idKey}#$c")
        }
    }

    private fun tryResolveSharedWithAdditionalSignals(
        obs: RawCellObservation,
        base: CarrierInferenceResult,
        anchors: List<ConfirmedAnchor>,
        seenOnSlots: List<Int>
    ): CarrierInferenceResult? {
        val spec = base.spectrum ?: return null
        val eligibleBig3 = spec.sharedCandidates.map { it.canonicalBigThree() }.toSet()

        val pci = obs.pciOrCode
        if (pci != null && (obs.rat == RatType.LTE || obs.rat == RatType.NR)) {
            val matchingAnchors = anchors.filter { anchor ->
                anchor.obs.pciOrCode == pci &&
                    anchor.canonical in eligibleBig3 &&
                    isPowerCompatible(obs.primaryDbm, anchor.obs.primaryDbm, maxDeltaDb = 22)
            }
            val distinctCarriers = matchingAnchors.map { it.canonical }.distinct()
            if (distinctCarriers.size == 1) {
                val winner = distinctCarriers.single()
                val ref = matchingAnchors.first()
                val refBand = ref.spectrum?.bandLabel ?: ref.obs.rat.label
                return buildHeuristicLock(
                    winner = winner,
                    spec = spec,
                    reason = "Tier 4 (RF_HEURISTIC_LOCK — Co-Sector PCI Match): Shared ${spec.subBlockLabel} shares exact PCI $pci with confirmed ${winner.displayName} $refBand (ARFCN ${ref.obs.arfcn ?: "—"}, ${ref.tier.shortBadge}) on the same multi-band sector."
                )
            }
        }

        if (pci != null && (obs.rat == RatType.LTE || obs.rat == RatType.NR)) {
            val sssGroup = pci / 3
            val groupAnchors = anchors.filter { anchor ->
                anchor.obs.rat == obs.rat &&
                    anchor.obs.pciOrCode != null &&
                    (anchor.obs.pciOrCode / 3) == sssGroup &&
                    anchor.canonical in eligibleBig3 &&
                    isPowerCompatible(obs.primaryDbm, anchor.obs.primaryDbm, maxDeltaDb = 15)
            }
            val distinctCarriers = groupAnchors.map { it.canonical }.distinct()
            if (distinctCarriers.size == 1) {
                val winner = distinctCarriers.single()
                val ref = groupAnchors.first()
                val refBand = ref.spectrum?.bandLabel ?: ref.obs.rat.label
                return buildHeuristicLock(
                    winner = winner,
                    spec = spec,
                    reason = "Tier 4 (RF_HEURISTIC_LOCK — 3-Sector SSS Group Match): PCI $pci (SSS site group $sssGroup, sector ${pci % 3}) matches adjacent sector PCI ${ref.obs.pciOrCode} on confirmed ${winner.displayName} $refBand."
                )
            }
        }

        if (spec.subBlockCode == "CLR_850_A" || spec.subBlockCode == "CLR_850_B") {
            val oppositeCode = if (spec.subBlockCode == "CLR_850_A") "CLR_850_B" else "CLR_850_A"
            val oppositeHolders = anchors
                .filter { it.spectrum?.subBlockCode == oppositeCode && it.canonical in setOf(CarrierGroup.ATT, CarrierGroup.VERIZON) }
                .map { it.canonical }
                .distinct()
            if (oppositeHolders.size == 1) {
                val knownOpposite = oppositeHolders.single()
                val winner = if (knownOpposite == CarrierGroup.VERIZON) CarrierGroup.ATT else CarrierGroup.VERIZON
                return buildHeuristicLock(
                    winner = winner,
                    spec = spec,
                    reason = "Tier 4 (RF_HEURISTIC_LOCK — 850 CLR A/B Complement): ${knownOpposite.displayName} is already confirmed on the opposite 850 MHz Cellular side; post-UScellular consolidation (2026) leaves ${winner.displayName} as the paired CMA license holder on ${spec.subBlockLabel}."
                )
            }
        }

        if (spec.subBlockCode == "CBAND_A1_A3") {
            return buildHeuristicLock(
                winner = CarrierGroup.VERIZON,
                spec = spec,
                reason = "Tier 4 (RF_HEURISTIC_LOCK — C-Band Phase I A1–A3 Footprint): ${SpectrumMath.formatMhz(spec.downlinkMhz)} MHz sits in 3700–3760 MHz (A1–A3), won by Verizon in 401 of 406 US PEAs (incl. NYC; AT&T operates A4–A5 3760–3800 MHz)."
            )
        }
        if (spec.subBlockCode == "CBAND_A4_A5") {
            return buildHeuristicLock(
                winner = CarrierGroup.ATT,
                spec = spec,
                reason = "Tier 4 (RF_HEURISTIC_LOCK — C-Band Phase I A4–A5 Footprint): ${SpectrumMath.formatMhz(spec.downlinkMhz)} MHz sits in 3760–3800 MHz (A4–A5), AT&T's standard 40 MHz Phase I C-Band allocation across major US PEAs."
            )
        }

        if (obs.rat == RatType.NR && spec.subBlockCode.startsWith("PCS_") && CarrierGroup.TMOBILE in eligibleBig3) {
            return buildHeuristicLock(
                winner = CarrierGroup.TMOBILE,
                spec = spec,
                reason = "Tier 4 (RF_HEURISTIC_LOCK — 5G NR PCS n25 Signature): T-Mobile is the sole Big-3 operator running commercial nationwide 5G NR on 1900 MHz PCS (${spec.subBlockLabel}); Verizon and AT&T operate 1900 PCS as LTE B2."
            )
        }

        if (spec.subBlockCode in setOf("700_LOWER_B", "700_LOWER_C")) {
            val bwKhz = obs.bandwidthKhz ?: 0
            val mhz = spec.downlinkMhz ?: 0.0
            if (bwKhz >= 10000 || mhz in 738.5..740.5) {
                return buildHeuristicLock(
                    winner = CarrierGroup.ATT,
                    spec = spec,
                    reason = "Tier 4 (RF_HEURISTIC_LOCK — Paired 10 MHz Lower 700 B+C): Contiguous Lower 700 B+C carrier (${SpectrumMath.formatMhz(mhz)} MHz${if (bwKhz > 0) ", ${bwKhz / 1000} MHz BW" else ""}) matches AT&T's Band 17/12 footprint (including UScellular's 700 MHz acquired by AT&T in Jan 2026)."
                )
            }
        }

        if (obs.rat == RatType.LTE && spec.subBlockCode == "CBRS_3550") {
            return buildHeuristicLock(
                winner = CarrierGroup.VERIZON,
                spec = spec,
                reason = "Tier 4 (RF_HEURISTIC_LOCK — LTE B48 Carrier Aggregation Signature): Among Big-3 MNOs (post-Dish RAN exit), Verizon is the primary deployer of unlabelled 3.55 GHz LTE Band 48 urban small cells (private OnGo CBRS broadcasts PLMN 315-010)."
            )
        }

        if (eligibleBig3.size == 2) {
            val strongServingSlots = anchors.filter {
                it.obs.connectionRole == ConnectionRole.PRIMARY_SERVING &&
                    (it.obs.primaryDbm ?: -120) >= -95 &&
                    it.canonical in eligibleBig3
            }
            for (srv in strongServingSlots) {
                if (srv.obs.simSlotIndex !in seenOnSlots && seenOnSlots.isNotEmpty()) {
                    val remaining = (eligibleBig3 - srv.canonical).singleOrNull()
                    if (remaining != null) {
                        return buildHeuristicLock(
                            winner = remaining,
                            spec = spec,
                            reason = "Tier 4 (RF_HEURISTIC_LOCK — Dual-SIM SIB Absence Elimination): ${spec.subBlockLabel} has only 2 post-2026 holders (${eligibleBig3.joinToString("/") { it.displayName }}). SIM ${srv.obs.simSlotIndex + 1} is strongly camped on ${srv.canonical.displayName} (${srv.obs.primaryDbm} dBm) without listing this channel in its SIB neighbors, isolating ${remaining.displayName}."
                        )
                    }
                }
            }
        }

        return null
    }

    private fun assumePrimaryNetworkForUncertain(
        obs: RawCellObservation,
        base: CarrierInferenceResult,
        anchors: List<ConfirmedAnchor>
    ): CarrierInferenceResult? {
        val primaryFromReg = obs.registeredNetworkPlmn
            ?.let { PlmnRegistry.resolve(it)?.group }
            ?.takeIf { it != CarrierGroup.UNKNOWN && it != CarrierGroup.MULTIPLE }
        val primaryFromAnchor = anchors.firstOrNull {
            it.obs.simSlotIndex == obs.simSlotIndex &&
                it.obs.connectionRole == ConnectionRole.PRIMARY_SERVING
        }?.group
        val primaryCarrier = primaryFromReg ?: primaryFromAnchor ?: return null

        val spec = base.spectrum
        if (base.tier == InferenceTier.SHARED_CANDIDATES && spec != null) {
            val eligible = spec.sharedCandidates.map { it.canonicalBigThree() }.toSet()
            if (primaryCarrier.canonicalBigThree() !in eligible) {
                return null
            }
        }

        val mhzText = SpectrumMath.formatMhz(spec?.downlinkMhz)
        val bandDesc = if (spec != null) {
            "${spec.bandLabel} ($mhzText MHz, ${spec.subBlockLabel})"
        } else {
            obs.rat.label
        }
        return base.copy(
            headlineCarrier = "${primaryCarrier.displayName} (Assumed Secondary)",
            primaryGroup = primaryCarrier,
            candidateCarriers = (listOf(primaryCarrier.displayName) + base.candidateCarriers).distinct(),
            reasoning = "${base.tier.title}: $bandDesc has no SIB1 PLMN yet. Flagged as secondary and assumed on primary network ${primaryCarrier.displayName} until RIL sweep decodes SIB1."
        )
    }

    private fun buildHeuristicLock(
        winner: CarrierGroup,
        spec: com.example.purerfscanner.model.SpectrumResolution,
        reason: String
    ): CarrierInferenceResult {
        return CarrierInferenceResult(
            tier = InferenceTier.RF_HEURISTIC_LOCK,
            headlineCarrier = winner.displayName,
            primaryGroup = winner,
            candidateCarriers = listOf(winner.displayName),
            resolvedPlmns = emptyList(),
            mocnPlmns = emptyList(),
            spectrum = spec,
            reasoning = reason
        )
    }

    private fun isPowerCompatible(dbmA: Int?, dbmB: Int?, maxDeltaDb: Int): Boolean {
        if (dbmA == null || dbmB == null) return true
        return abs(dbmA - dbmB) <= maxDeltaDb
    }

    fun inferSingleCell(obs: RawCellObservation): CarrierInferenceResult {
        val spectrum = SpectrumMath.resolve(obs.rat, obs.arfcn, obs.reportedBands)

        // TIER 1 — Direct SIB1 Broadcast (Physical Infrastructure Operator Only)
        val primaryPlmn = PlmnRegistry.normalize(obs.primaryPlmn)
        val mocnNormalized = obs.additionalPlmns
            .mapNotNull { PlmnRegistry.normalize(it) }
            .distinct()
            .filter { it != primaryPlmn }

        if (primaryPlmn != null || mocnNormalized.isNotEmpty()) {
            val primaryInfo = PlmnRegistry.resolve(primaryPlmn ?: mocnNormalized.first(), obs.operatorAlpha)!!
            val mocnInfos = if (primaryPlmn != null) {
                mocnNormalized.mapNotNull { PlmnRegistry.resolve(it) }
            } else {
                mocnNormalized.drop(1).mapNotNull { PlmnRegistry.resolve(it) }
            }

            // Only surface distinct physical infrastructure operators in the headline (never repeat same-MNO virtual PLMNs like FirstNet 313-100 on AT&T)
            val distinctOtherInfra = mocnInfos
                .filter { it.group != primaryInfo.group }
                .map { it.operatorName }
                .distinct()

            val headline = if (distinctOtherInfra.isEmpty()) {
                primaryInfo.operatorName
            } else {
                "${primaryInfo.operatorName} + ${distinctOtherInfra.joinToString(" / ")}"
            }

            val allPlmnsOnSector = (listOfNotNull(primaryPlmn) + mocnNormalized).distinct()
            val extraPlmnsNote = if (allPlmnsOnSector.size > 1) {
                " [sector PLMNs: ${allPlmnsOnSector.joinToString(", ")}]"
            } else ""
            val freqNote = spectrum?.downlinkMhz?.let { " @ ${SpectrumMath.formatMhz(it)} MHz (${spectrum.subBlockLabel})" }.orEmpty()
            val ntnNote = obs.ntRadioTechnology?.let { " • Android NTN: ${it.constantName}" }.orEmpty()

            return CarrierInferenceResult(
                tier = InferenceTier.BROADCAST_PLMN,
                headlineCarrier = headline,
                primaryGroup = primaryInfo.group,
                candidateCarriers = (listOf(primaryInfo.operatorName) + distinctOtherInfra).distinct(),
                resolvedPlmns = allPlmnsOnSector,
                mocnPlmns = mocnNormalized,
                spectrum = spectrum,
                reasoning = "Tier 1 (BROADCAST_PLMN): SIB1 decoded physical infrastructure operator ${primaryInfo.operatorName} (PLMN ${primaryInfo.plmn})$extraPlmnsNote$freqNote$ntnNote."
            )
        }

        // TIER 2 — Live Cross-SIM & Session Frequency Correlation
        val arfcn = obs.arfcn
        if (arfcn != null) {
            val exactHit = obs.pciOrCode?.let { exactCellCache[CellChannelKey(obs.rat, arfcn, it)] }
            if (exactHit != null) {
                val slotOrigin = if (exactHit.sourceSlotIndex != obs.simSlotIndex) {
                    "opposite SIM ${exactHit.sourceSlotIndex + 1} (${exactHit.sourceKind})"
                } else {
                    "SIM ${exactHit.sourceSlotIndex + 1} (${exactHit.sourceKind})"
                }
                return CarrierInferenceResult(
                    tier = InferenceTier.CROSS_SIM_CACHE,
                    headlineCarrier = exactHit.carrierName,
                    primaryGroup = exactHit.carrierGroup,
                    candidateCarriers = listOf(exactHit.carrierName),
                    resolvedPlmns = listOf(exactHit.plmn),
                    mocnPlmns = emptyList(),
                    spectrum = spectrum,
                    reasoning = "Tier 2 (CROSS_SIM_CACHE): Exact (${obs.rat.label}, ARFCN $arfcn, PCI ${obs.pciOrCode}) matched infrastructure operator ${exactHit.carrierName} (${exactHit.plmn}) observed on $slotOrigin."
                )
            }

            val channelHits = channelCache[ChannelKey(obs.rat, arfcn)]?.values?.toList().orEmpty()
            if (channelHits.isNotEmpty()) {
                val distinctInfraNames = channelHits.map { it.carrierName }.distinct()
                val distinctInfraGroups = channelHits.map { it.carrierGroup }.distinct()
                val originDesc = channelHits.joinToString {
                    val relation = if (it.sourceSlotIndex != obs.simSlotIndex) "opposite SIM ${it.sourceSlotIndex + 1}" else "SIM ${it.sourceSlotIndex + 1}"
                    "${it.plmn} via $relation (${it.sourceKind})"
                }
                return CarrierInferenceResult(
                    tier = InferenceTier.CROSS_SIM_CACHE,
                    headlineCarrier = distinctInfraNames.joinToString(" / "),
                    primaryGroup = if (distinctInfraGroups.size == 1) distinctInfraGroups.single() else CarrierGroup.MULTIPLE,
                    candidateCarriers = distinctInfraNames,
                    resolvedPlmns = channelHits.map { it.plmn }.distinct(),
                    mocnPlmns = emptyList(),
                    spectrum = spectrum,
                    reasoning = "Tier 2 (CROSS_SIM_CACHE): Unlabelled cell on (${obs.rat.label}, ARFCN $arfcn) correlated with live frequency cache [$originDesc]."
                )
            }
        }

        // TIER 3 — Post-2026 Single-Operator Infrastructure Spectrum Math
        if (spectrum != null && spectrum.exclusiveCarrier != null) {
            val carrier = spectrum.exclusiveCarrier
            val mhzText = SpectrumMath.formatMhz(spectrum.downlinkMhz)
            return CarrierInferenceResult(
                tier = InferenceTier.SPECTRUM_EXCLUSIVE,
                headlineCarrier = carrier.displayName,
                primaryGroup = carrier,
                candidateCarriers = listOf(carrier.displayName),
                resolvedPlmns = emptyList(),
                mocnPlmns = emptyList(),
                spectrum = spectrum,
                reasoning = "Tier 3 (SPECTRUM_EXCLUSIVE): ARFCN ${spectrum.arfcn} -> $mhzText MHz DL (${spectrum.standardRef} ${spectrum.bandLabel}, ${spectrum.subBlockLabel}). ${spectrum.note}"
            )
        }

        // TIER 5 — Remaining Shared Big-3 Infrastructure Candidates
        if (spectrum != null && spectrum.sharedCandidates.isNotEmpty()) {
            val names = spectrum.sharedCandidates.map { it.displayName }.distinct()
            val mhzText = SpectrumMath.formatMhz(spectrum.downlinkMhz)
            return CarrierInferenceResult(
                tier = InferenceTier.SHARED_CANDIDATES,
                headlineCarrier = names.joinToString(" / "),
                primaryGroup = CarrierGroup.MULTIPLE,
                candidateCarriers = names,
                resolvedPlmns = emptyList(),
                mocnPlmns = emptyList(),
                spectrum = spectrum,
                reasoning = "Tier 5 (SHARED_CANDIDATES): ARFCN ${spectrum.arfcn} -> $mhzText MHz DL (${spectrum.subBlockLabel}). ${spectrum.note}"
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
            reasoning = "Modem omitted SIB1 PLMN and valid ARFCN/band on this neighbor measurement."
        )
    }

    private fun physicalFingerprint(obs: RawCellObservation): String =
        "${obs.rat.name}:${obs.arfcn ?: -1}:${obs.pciOrCode ?: -1}"
}
