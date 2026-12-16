package com.example.purerfscanner.model

enum class RatType(val label: String) {
    NR("5G NR"),
    LTE("LTE"),
    WCDMA("WCDMA"),
    GSM("GSM")
}

enum class ConnectionRole(val label: String) {
    PRIMARY_SERVING("PRIMARY SERVING"),
    SECONDARY_SERVING("SECONDARY (EN-DC / CA)"),
    NEIGHBOR("NEIGHBOR")
}

/**
 * Exact AOSP `android.telephony.satellite.SatelliteManager.@NTRadioTechnology` constants.
 */
enum class AndroidNtRadioTechnology(
    val code: Int,
    val constantName: String
) {
    UNKNOWN(0, "NT_RADIO_TECHNOLOGY_UNKNOWN"),
    NB_IOT_NTN(1, "NT_RADIO_TECHNOLOGY_NB_IOT_NTN"),
    NR_NTN(2, "NT_RADIO_TECHNOLOGY_NR_NTN"),
    EMTC_NTN(3, "NT_RADIO_TECHNOLOGY_EMTC_NTN"),
    PROPRIETARY(4, "NT_RADIO_TECHNOLOGY_PROPRIETARY")
}

/**
 * Exact AOSP `android.telephony.satellite.NtnSignalStrength.@NtnSignalStrengthLevel` constants.
 */
enum class AndroidNtnSignalStrengthLevel(
    val level: Int,
    val constantName: String
) {
    NONE(0, "NTN_SIGNAL_STRENGTH_NONE"),
    POOR(1, "NTN_SIGNAL_STRENGTH_POOR"),
    MODERATE(2, "NTN_SIGNAL_STRENGTH_MODERATE"),
    GOOD(3, "NTN_SIGNAL_STRENGTH_GOOD"),
    GREAT(4, "NTN_SIGNAL_STRENGTH_GREAT");

    companion object {
        fun fromSignalLevel(level: Int, hasSignal: Boolean): AndroidNtnSignalStrengthLevel {
            if (!hasSignal) return NONE
            return when (level.coerceIn(0, 4)) {
                0 -> NONE
                1 -> POOR
                2 -> MODERATE
                3 -> GOOD
                else -> GREAT
            }
        }
    }
}

enum class NetworkSelectionState(
    val shortLabel: String,
    val isRightForWideScan: Boolean
) {
    MANUAL(
        shortLabel = "AUTO SELECT: OFF (MANUAL)",
        isRightForWideScan = true
    ),
    AUTO(
        shortLabel = "AUTO SELECT: ON",
        isRightForWideScan = false
    ),
    UNKNOWN(
        shortLabel = "SELECT MODE: UNKNOWN",
        isRightForWideScan = false
    )
}

enum class ScanModeReadiness(
    val badgeText: String,
    val isOptimal: Boolean
) {
    OPTIMAL_HYBRID_DUAL_SIM(
        badgeText = "RIGHT SCAN MODE • DUAL-SIM HYBRID",
        isOptimal = true
    ),
    OPTIMAL_MANUAL_SWEEP(
        badgeText = "RIGHT SCAN MODE • MANUAL SWEEP",
        isOptimal = true
    ),
    RESTRICTED_AUTO_SELECT(
        badgeText = "RESTRICTED SCAN • AUTO SELECT ON",
        isOptimal = false
    ),
    UNKNOWN_MODE(
        badgeText = "SCAN MODE UNKNOWN",
        isOptimal = false
    )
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
    val title: String
) {
    BROADCAST_PLMN(
        tierNumber = 1,
        code = "BROADCAST_PLMN",
        shortBadge = "T1 SIB1",
        title = "Tier 1 — Direct SIB1 Broadcast"
    ),
    CROSS_SIM_CACHE(
        tierNumber = 2,
        code = "CROSS_SIM_CACHE",
        shortBadge = "T2 CROSS-SIM",
        title = "Tier 2 — Cross-SIM & Session Frequency Cache"
    ),
    SPECTRUM_EXCLUSIVE(
        tierNumber = 3,
        code = "SPECTRUM_EXCLUSIVE",
        shortBadge = "T3 EXCLUSIVE",
        title = "Tier 3 — Post-2026 Exclusive Spectrum Math"
    ),
    RF_HEURISTIC_LOCK(
        tierNumber = 4,
        code = "RF_HEURISTIC_LOCK",
        shortBadge = "T4 RF-LOCK",
        title = "Tier 4 — Co-Sector PCI, BW & Sub-Block Lock"
    ),
    SHARED_CANDIDATES(
        tierNumber = 5,
        code = "SHARED_CANDIDATES",
        shortBadge = "T5 SHARED",
        title = "Tier 5 — Active Big-3 Shared Candidates"
    ),
    UNRESOLVED_RF(
        tierNumber = 6,
        code = "UNRESOLVED_RF",
        shortBadge = "UNRESOLVED",
        title = "Insufficient RF Channel Metadata"
    )
}

/**
 * Physical RAN & Non-Terrestrial Satellite Infrastructure Operators ONLY.
 * Virtual networks / MVNOs (FirstNet, Google Fi, Boost, Xfinity, Visible, Mint, Cricket, etc.)
 * are collapsed directly onto the physical network operator that owns and radiates the RF carrier.
 */
enum class CarrierGroup(
    val displayName: String,
    val isSatelliteNtnOperator: Boolean = false
) {
    VERIZON("Verizon"),
    ATT("AT&T"),
    TMOBILE("T-Mobile"),
    SPACEX_STARLINK("SpaceX Starlink", isSatelliteNtnOperator = true),
    SKYLO("Skylo NTN", isSatelliteNtnOperator = true),
    AST_SPACEMOBILE("AST SpaceMobile", isSatelliteNtnOperator = true),
    ELVEO("Elveo Mobile", isSatelliteNtnOperator = true),
    GLOBALSTAR("Globalstar", isSatelliteNtnOperator = true),
    GRAIN_DIVESTED("Idle / Grain Mgmt (ex-Sprint 800)"),
    CBRS_SHARED("CBRS OnGo"),
    OTHER("Regional MNO"),
    MULTIPLE("Shared Big-3 Candidates"),
    UNKNOWN("Unresolved");

    fun canonicalBigThree(): CarrierGroup = this
}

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
    val isUsingNonTerrestrialNetwork: Boolean = false
)

data class RawCellObservation(
    val subscriptionId: Int,
    val simSlotIndex: Int,
    val simCarrierName: String,
    val registeredNetworkPlmn: String?,
    val rat: RatType,
    val isRegistered: Boolean,
    val connectionRole: ConnectionRole,
    val mcc: String?,
    val mnc: String?,
    val additionalPlmns: List<String>,
    val operatorAlpha: String?,
    val arfcn: Int?,
    val reportedBands: List<Int>,
    val pciOrCode: Int?,
    val tacOrLac: Int?,
    val cellIdentityLong: Long?,
    val bandwidthKhz: Int?,
    val primaryDbm: Int?,
    val rsrqDb: Int?,
    val sinrDb: Int?,
    val csiRsrpDbm: Int?,
    val csiSinrDb: Int?,
    val rssiDbm: Int?,
    val cqi: Int?,
    val timingAdvance: Int?,
    val signalLevel: Int,
    val isFromShizukuRilScan: Boolean = false,
    val isNtnSatellite: Boolean = false,
    val serviceStateNtnActive: Boolean = false,
    val ntRadioTechnology: AndroidNtRadioTechnology? = null
) {
    val primaryPlmn: String?
        get() {
            val c = mcc?.trim().orEmpty()
            val n = mnc?.trim().orEmpty()
            return if (c.length == 3 && n.length in 2..3 && c.all { it.isDigit() } && n.all { it.isDigit() }) {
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
