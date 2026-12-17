package com.example.purerfscanner.model

enum class RatType(
    val label: String,
    val channelLabel: String,
    val codeLabel: String,
    val areaLabel: String
) {
    NR("5G NR", "NR-ARFCN", "PCI", "TAC"),
    LTE("LTE", "EARFCN", "PCI", "TAC"),
    WCDMA("WCDMA", "UARFCN", "PSC", "LAC"),
    GSM("GSM", "ARFCN", "BSIC", "LAC")
}

enum class ConnectionRole(val label: String) {
    PRIMARY_SERVING("Primary (PCell)"),
    SECONDARY_SERVING("Secondary (SCell)"),
    NEIGHBOR("Neighbor");

    val isServing: Boolean
        get() = this != NEIGHBOR
}

enum class ServingRadioMode(val shortCode: String) {
    NR_SA("5G SA"),
    NR_NSA("5G NSA"),
    LTE_STAR("LTE*"),
    LTE_5GE("LTE"),
    LTE_CA("LTE-CA"),
    LTE("LTE"),
    LEGACY("2G/3G"),
    IDLE("Idle")
}

enum class AndroidNtRadioTechnology(
    val code: Int,
    val constantName: String,
    val displayLabel: String
) {
    UNKNOWN(0, "NT_RADIO_TECHNOLOGY_UNKNOWN", "Unknown NTN"),
    NB_IOT_NTN(1, "NT_RADIO_TECHNOLOGY_NB_IOT_NTN", "NB-IoT NTN"),
    NR_NTN(2, "NT_RADIO_TECHNOLOGY_NR_NTN", "5G NR-NTN"),
    EMTC_NTN(3, "NT_RADIO_TECHNOLOGY_EMTC_NTN", "eMTC-NTN"),
    PROPRIETARY(4, "NT_RADIO_TECHNOLOGY_PROPRIETARY", "Proprietary NTN")
}

enum class AndroidNtnSignalStrengthLevel(
    val level: Int,
    val constantName: String,
    val displayLabel: String
) {
    NONE(0, "NTN_SIGNAL_STRENGTH_NONE", "None"),
    POOR(1, "NTN_SIGNAL_STRENGTH_POOR", "Poor (1/4)"),
    MODERATE(2, "NTN_SIGNAL_STRENGTH_MODERATE", "Moderate (2/4)"),
    GOOD(3, "NTN_SIGNAL_STRENGTH_GOOD", "Good (3/4)"),
    GREAT(4, "NTN_SIGNAL_STRENGTH_GREAT", "Great (4/4)");

    companion object {
        fun fromSignalLevel(level: Int, hasSignal: Boolean): AndroidNtnSignalStrengthLevel =
            if (!hasSignal) NONE else entries[level.coerceIn(0, 4)]
    }
}

enum class NetworkSelectionState(val shortLabel: String, val isRightForWideScan: Boolean) {
    MANUAL("AUTO SELECT: OFF (MANUAL)", isRightForWideScan = true),
    AUTO("AUTO SELECT: ON", isRightForWideScan = false),
    UNKNOWN("SELECT MODE: UNKNOWN", isRightForWideScan = false)
}

enum class ScanModeReadiness(val badgeText: String, val isOptimal: Boolean) {
    OPTIMAL_HYBRID_DUAL_SIM("RIGHT SCAN MODE • DUAL-SIM HYBRID", isOptimal = true),
    OPTIMAL_MANUAL_SWEEP("RIGHT SCAN MODE • MANUAL SWEEP", isOptimal = true),
    RESTRICTED_AUTO_SELECT("RESTRICTED SCAN • AUTO SELECT ON", isOptimal = false),
    UNKNOWN_MODE("SCAN MODE UNKNOWN", isOptimal = false)
}

data class ScanModeAssessment(
    val readiness: ScanModeReadiness,
    val headline: String,
    val detail: String,
    val recommendedSubIdForSettings: Int?
)

enum class InferenceTier(
    val tierNumber: Int,
    val code: String,
    val shortBadge: String,
    val title: String,
    val showInQuickFilter: Boolean = false
) {
    BROADCAST_PLMN(1, "BROADCAST_PLMN", "T1 SIB1", "Tier 1 · SIB1 Broadcast", showInQuickFilter = true),
    CROSS_SIM_CACHE(2, "CROSS_SIM_CACHE", "T2 CROSS-SIM", "Tier 2 · Cross-SIM Cache"),
    SPECTRUM_EXCLUSIVE(3, "SPECTRUM_EXCLUSIVE", "T3 EXCLUSIVE", "Tier 3 · Exclusive Spectrum", showInQuickFilter = true),
    RF_HEURISTIC_LOCK(4, "RF_HEURISTIC_LOCK", "T4 RF-LOCK", "Tier 4 · RF Heuristic Lock", showInQuickFilter = true),
    SHARED_CANDIDATES(5, "SHARED_CANDIDATES", "T5 UNCERTAIN", "Tier 5 · Shared Spectrum", showInQuickFilter = true),
    UNRESOLVED_RF(6, "UNRESOLVED_RF", "UNRESOLVED", "Unresolved RF")
}

enum class CarrierGroup(
    val displayName: String,
    val canonicalPlmn: String? = null,
    val isBigThree: Boolean = false,
    val isSatelliteNtnOperator: Boolean = false
) {
    VERIZON("Verizon", canonicalPlmn = "311-480", isBigThree = true),
    ATT("AT&T", canonicalPlmn = "310-410", isBigThree = true),
    TMOBILE("T-Mobile", canonicalPlmn = "310-260", isBigThree = true),
    STARLINK("Starlink", canonicalPlmn = "310-830", isSatelliteNtnOperator = true),
    SKYLO("Skylo NTN", canonicalPlmn = "901-98", isSatelliteNtnOperator = true),
    AST_SPACEMOBILE("AST SpaceMobile", canonicalPlmn = "901-57", isSatelliteNtnOperator = true),
    ELVEO("Elveo Mobile", canonicalPlmn = "314-590", isSatelliteNtnOperator = true),
    GLOBALSTAR("Globalstar", canonicalPlmn = "901-01", isSatelliteNtnOperator = true),
    GRAIN_DIVESTED("Idle / Grain Mgmt (ex-Sprint 800)"),
    CBRS_SHARED("CBRS OnGo", canonicalPlmn = "315-010"),
    OTHER("Regional MNO"),
    MULTIPLE("Uncertain"),
    UNKNOWN("Unknown");

    val isConcreteOperator: Boolean
        get() = this != MULTIPLE && this != UNKNOWN
}

data class SectorKey(val rat: RatType, val arfcn: Int, val pciOrCode: Int)
data class SimSectorKey(val simSlotIndex: Int, val sector: SectorKey)

data class SimSubscriptionSnapshot(
    val subscriptionId: Int,
    val simSlotIndex: Int,
    val simCarrierName: String,
    val simPlmn: String?,
    val networkPlmn: String?,
    val networkOperatorName: String,
    val dataRatLabel: String,
    val selectionState: NetworkSelectionState = NetworkSelectionState.UNKNOWN,
    val servingCount: Int = 0,
    val neighborCount: Int = 0,
    val isUsingNonTerrestrialNetwork: Boolean = false,
    val has5gUliWithoutNr: Boolean = false,
    val actualRadioMode: ServingRadioMode = ServingRadioMode.LTE,
    val allowedRats: Set<RatType> = RatType.entries.toSet()
)

data class RawCellObservation(
    val subscriptionId: Int,
    val simSlotIndex: Int,
    val simCarrierName: String,
    val registeredNetworkPlmn: String? = null,
    val rat: RatType,
    val isRegistered: Boolean = false,
    val connectionRole: ConnectionRole = ConnectionRole.NEIGHBOR,
    val mcc: String? = null,
    val mnc: String? = null,
    val additionalPlmns: List<String> = emptyList(),
    val operatorAlpha: String? = null,
    val arfcn: Int? = null,
    val reportedBands: List<Int> = emptyList(),
    val pciOrCode: Int? = null,
    val tacOrLac: Int? = null,
    val cellIdentityLong: Long? = null,
    val bandwidthKhz: Int? = null,
    val primaryDbm: Int? = null,
    val rsrqDb: Int? = null,
    val sinrDb: Int? = null,
    val csiRsrpDbm: Int? = null,
    val csiSinrDb: Int? = null,
    val rssiDbm: Int? = null,
    val cqi: Int? = null,
    val timingAdvance: Int? = null,
    val signalLevel: Int = 0,
    val isFromShizukuRilScan: Boolean = false,
    val isNtnSatellite: Boolean = false,
    val serviceStateNtnActive: Boolean = false,
    val ntRadioTechnology: AndroidNtRadioTechnology? = null,
    val has5gUliWithoutNr: Boolean = false,
    val servingBrandingLabel: String? = null,
    val servingRadioMode: ServingRadioMode? = null
) {
    val isServingOrRegistered: Boolean
        get() = connectionRole.isServing || isRegistered

    val sectorKey: SectorKey?
        get() = if (arfcn != null && pciOrCode != null) SectorKey(rat, arfcn, pciOrCode) else null

    val simSectorKey: SimSectorKey?
        get() = sectorKey?.let { SimSectorKey(simSlotIndex, it) }

    val primaryPlmn: String?
        get() {
            val c = mcc?.trim().orEmpty()
            val n = mnc?.trim().orEmpty()
            return if (c.length == 3 && n.length in 2..3 && c.all(Char::isDigit) && n.all(Char::isDigit)) {
                "$c-$n"
            } else {
                null
            }
        }

    val ntnSignalStrengthLevel: AndroidNtnSignalStrengthLevel
        get() = AndroidNtnSignalStrengthLevel.fromSignalLevel(
            level = signalLevel,
            hasSignal = primaryDbm != null || signalLevel > 0
        )
}

data class SpectrumResolution(
    val rat: RatType,
    val arfcn: Int,
    val bandNumber: Int?,
    val bandLabel: String,
    val downlinkMhz: Double?,
    val subBlockLabel: String,
    val subBlockCode: String = "",
    val standardRef: String,
    val exclusiveCarrier: CarrierGroup?,
    val sharedCandidates: List<CarrierGroup>,
    val note: String
)

data class CarrierInferenceResult(
    val tier: InferenceTier,
    val headlineCarrier: String,
    val primaryGroup: CarrierGroup,
    val candidateCarriers: List<String>,
    val resolvedPlmns: List<String>,
    val mocnPlmns: List<String>,
    val spectrum: SpectrumResolution?,
    val reasoning: String
)

data class ResolvedAntennaCell(
    val idKey: String,
    val raw: RawCellObservation,
    val inference: CarrierInferenceResult,
    val alsoSeenOnSlots: List<Int> = listOf(raw.simSlotIndex)
)

data class FrequencyCacheEntry(
    val rat: RatType,
    val arfcn: Int,
    val pciOrCode: Int?,
    val plmn: String,
    val carrierName: String,
    val carrierGroup: CarrierGroup,
    val sourceSlotIndex: Int,
    val sourceKind: String,
    val observedAtEpochMs: Long
)

data class SecurityAuditStatus(
    val hasInternetPermission: Boolean,
    val requestedPermissions: List<String>,
    val gpsLocationCallsMade: Int = 0,
    val externalDbQueriesMade: Int = 0
)
