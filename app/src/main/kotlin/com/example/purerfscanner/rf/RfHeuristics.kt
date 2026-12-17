package com.example.purerfscanner.rf

import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.CarrierInferenceResult
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.InferenceTier
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.SpectrumResolution
import kotlin.math.abs

internal data class ConfirmedAnchor(
    val obs: RawCellObservation,
    val group: CarrierGroup,
    val tier: InferenceTier,
    val spectrum: SpectrumResolution?
)

/**
 * Tier 4 Multi-Signal RF Heuristic Rules & Primary-Network Secondary Assumption.
 */
internal object RfHeuristics {

    fun tryLockSharedSpectrum(
        obs: RawCellObservation,
        base: CarrierInferenceResult,
        anchors: List<ConfirmedAnchor>,
        seenOnSlots: List<Int>
    ): CarrierInferenceResult? {
        val spec = base.spectrum ?: return null
        val eligibleBig3 = spec.sharedCandidates.filter { it.isBigThree }.toSet()

        return matchCoSectorPci(obs, spec, anchors, eligibleBig3)
            ?: matchSssSiteGroup(obs, spec, anchors, eligibleBig3)
            ?: matchClr850Complement(spec, anchors)
            ?: matchCBandPhaseIFootprint(spec)
            ?: matchNrPcsSignature(obs, spec, eligibleBig3)
            ?: matchContiguousLower700Bc(obs, spec)
            ?: matchLteCbrsSignature(obs, spec)
            ?: matchDualSimSibAbsence(spec, anchors, eligibleBig3, seenOnSlots)
    }

    fun assumePrimaryNetwork(
        obs: RawCellObservation,
        base: CarrierInferenceResult,
        anchors: List<ConfirmedAnchor>
    ): CarrierInferenceResult? {
        val primaryFromReg = obs.registeredNetworkPlmn
            ?.let { PlmnRegistry.resolve(it)?.group }
            ?.takeIf { it.isConcreteOperator }
        val primaryFromAnchor = anchors.firstOrNull {
            it.obs.simSlotIndex == obs.simSlotIndex &&
                it.obs.connectionRole == ConnectionRole.PRIMARY_SERVING
        }?.group
        val primaryCarrier = primaryFromReg ?: primaryFromAnchor ?: return null

        val spec = base.spectrum
        if (base.tier == InferenceTier.SHARED_CANDIDATES && spec != null) {
            val eligible = spec.sharedCandidates.filter { it.isBigThree }.toSet()
            if (primaryCarrier !in eligible) return null
        }

        val bandDesc = spec?.bandLabel ?: obs.rat.label
        return base.copy(
            headlineCarrier = "${primaryCarrier.displayName} (Assumed Secondary)",
            primaryGroup = primaryCarrier,
            candidateCarriers = (listOf(primaryCarrier.displayName) + base.candidateCarriers).distinct(),
            reasoning = "Unlabelled $bandDesc carrier grouped with primary ${primaryCarrier.displayName} connection until SIB1 is decoded."
        )
    }

    private fun matchCoSectorPci(
        obs: RawCellObservation,
        spec: SpectrumResolution,
        anchors: List<ConfirmedAnchor>,
        eligibleBig3: Set<CarrierGroup>
    ): CarrierInferenceResult? {
        val pci = obs.pciOrCode ?: return null
        if (obs.rat != RatType.LTE && obs.rat != RatType.NR) return null

        val matches = anchors.filter { anchor ->
            anchor.obs.pciOrCode == pci &&
                anchor.group in eligibleBig3 &&
                isPowerCompatible(obs.primaryDbm, anchor.obs.primaryDbm, maxDeltaDb = 22)
        }
        val winner = matches.map { it.group }.distinct().singleOrNull() ?: return null
        val ref = matches.first()
        val refBand = ref.spectrum?.bandLabel ?: ref.obs.rat.label
        return lock(
            winner,
            spec,
            "Co-sector PCI $pci matches confirmed ${winner.displayName} $refBand (${ref.obs.rat.channelLabel} ${ref.obs.arfcn ?: "—"})."
        )
    }

    private fun matchSssSiteGroup(
        obs: RawCellObservation,
        spec: SpectrumResolution,
        anchors: List<ConfirmedAnchor>,
        eligibleBig3: Set<CarrierGroup>
    ): CarrierInferenceResult? {
        val pci = obs.pciOrCode ?: return null
        if (obs.rat != RatType.LTE && obs.rat != RatType.NR) return null

        val sssGroup = pci / 3
        val matches = anchors.filter { anchor ->
            anchor.obs.rat == obs.rat &&
                anchor.obs.pciOrCode != null &&
                (anchor.obs.pciOrCode / 3) == sssGroup &&
                anchor.group in eligibleBig3 &&
                isPowerCompatible(obs.primaryDbm, anchor.obs.primaryDbm, maxDeltaDb = 15)
        }
        val winner = matches.map { it.group }.distinct().singleOrNull() ?: return null
        val ref = matches.first()
        val refBand = ref.spectrum?.bandLabel ?: ref.obs.rat.label
        return lock(
            winner,
            spec,
            "3-sector SSS group $sssGroup (PCI $pci) matches ${winner.displayName} $refBand (PCI ${ref.obs.pciOrCode})."
        )
    }

    private fun matchClr850Complement(
        spec: SpectrumResolution,
        anchors: List<ConfirmedAnchor>
    ): CarrierInferenceResult? {
        if (spec.subBlockCode != "CLR_850_A" && spec.subBlockCode != "CLR_850_B") return null
        val oppositeCode = if (spec.subBlockCode == "CLR_850_A") "CLR_850_B" else "CLR_850_A"
        val clrHolders = setOf(CarrierGroup.ATT, CarrierGroup.VERIZON)
        val knownOpposite = anchors
            .filter { it.spectrum?.subBlockCode == oppositeCode && it.group in clrHolders }
            .map { it.group }
            .distinct()
            .singleOrNull() ?: return null

        val winner = if (knownOpposite == CarrierGroup.VERIZON) CarrierGroup.ATT else CarrierGroup.VERIZON
        return lock(
            winner,
            spec,
            "850 MHz CLR block split: ${knownOpposite.displayName} holds the opposite block, leaving ${winner.displayName}."
        )
    }

    private fun matchCBandPhaseIFootprint(spec: SpectrumResolution): CarrierInferenceResult? =
        when (spec.subBlockCode) {
            "CBAND_A1_A3" -> lock(
                CarrierGroup.VERIZON,
                spec,
                "C-Band Phase I Blocks A1–A3 (3700–3760 MHz) belong to Verizon in 401 of 406 PEAs."
            )
            "CBAND_A4_A5" -> lock(
                CarrierGroup.ATT,
                spec,
                "C-Band Phase I Blocks A4–A5 (3760–3800 MHz) match AT&T's standard Phase I footprint."
            )
            else -> null
        }

    private fun matchNrPcsSignature(
        obs: RawCellObservation,
        spec: SpectrumResolution,
        eligibleBig3: Set<CarrierGroup>
    ): CarrierInferenceResult? {
        if (obs.rat == RatType.NR && spec.subBlockCode.startsWith("PCS_") && CarrierGroup.TMOBILE in eligibleBig3) {
            return lock(
                CarrierGroup.TMOBILE,
                spec,
                "5G NR on 1900 MHz PCS (n25) is operated nationwide by T-Mobile."
            )
        }
        return null
    }

    private fun matchContiguousLower700Bc(
        obs: RawCellObservation,
        spec: SpectrumResolution
    ): CarrierInferenceResult? {
        if (spec.subBlockCode != "700_LOWER_B" && spec.subBlockCode != "700_LOWER_C") return null
        val bwKhz = obs.bandwidthKhz ?: 0
        val mhz = spec.downlinkMhz ?: 0.0
        if (bwKhz >= 10000 || mhz in 738.5..740.5) {
            val bwNote = if (bwKhz > 0) " (${bwKhz / 1000} MHz BW)" else ""
            return lock(
                CarrierGroup.ATT,
                spec,
                "Paired 10 MHz Lower 700 MHz B+C carrier$bwNote matches AT&T B17/B12."
            )
        }
        return null
    }

    private fun matchLteCbrsSignature(
        obs: RawCellObservation,
        spec: SpectrumResolution
    ): CarrierInferenceResult? {
        if (obs.rat == RatType.LTE && spec.subBlockCode == "CBRS_3550") {
            return lock(
                CarrierGroup.VERIZON,
                spec,
                "Unlabelled 3.55 GHz LTE B48 small cell matches Verizon CBRS carrier aggregation."
            )
        }
        return null
    }

    private fun matchDualSimSibAbsence(
        spec: SpectrumResolution,
        anchors: List<ConfirmedAnchor>,
        eligibleBig3: Set<CarrierGroup>,
        seenOnSlots: List<Int>
    ): CarrierInferenceResult? {
        if (eligibleBig3.size != 2 || seenOnSlots.isEmpty()) return null
        val strongServing = anchors.filter {
            it.obs.connectionRole == ConnectionRole.PRIMARY_SERVING &&
                (it.obs.primaryDbm ?: -120) >= -95 &&
                it.group in eligibleBig3
        }
        for (srv in strongServing) {
            if (srv.obs.simSlotIndex !in seenOnSlots) {
                val remaining = (eligibleBig3 - srv.group).singleOrNull() ?: continue
                return lock(
                    remaining,
                    spec,
                    "Two-carrier block (${eligibleBig3.joinToString(" / ") { it.displayName }}); absent from ${srv.group.displayName} neighbors on SIM ${srv.obs.simSlotIndex + 1}, attributing to ${remaining.displayName}."
                )
            }
        }
        return null
    }

    private fun lock(
        winner: CarrierGroup,
        spec: SpectrumResolution,
        reason: String
    ): CarrierInferenceResult = CarrierInferenceResult(
        tier = InferenceTier.RF_HEURISTIC_LOCK,
        headlineCarrier = winner.displayName,
        primaryGroup = winner,
        candidateCarriers = listOf(winner.displayName),
        resolvedPlmns = emptyList(),
        mocnPlmns = emptyList(),
        spectrum = spec,
        reasoning = reason
    )

    private fun isPowerCompatible(dbmA: Int?, dbmB: Int?, maxDeltaDb: Int): Boolean =
        dbmA == null || dbmB == null || abs(dbmA - dbmB) <= maxDeltaDb
}
