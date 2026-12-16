package com.example.purerfscanner.rf

import com.example.purerfscanner.model.CarrierGroup

data class PlmnInfo(
    val plmn: String,
    val operatorName: String,
    val group: CarrierGroup
)

/**
 * Physical Infrastructure-Only PLMN Registry (Terrestrial MNOs + Satellite NTN Constellations).
 *
 * All MVNOs, government overlays, and absorbed legacy PLMNs (FirstNet 313-100, Boost 313-340,
 * Google Fi 310-240, Sprint 311-490, UScellular 311-580, Xfinity 314-680, Visible 312-770) are
 * mapped directly to the physical infrastructure owner radiating the RF signal.
 */
object PlmnRegistry {

    private val mvnoBrandingTokens = listOf(
        "Google Fi", "Project Fi", "FirstNet", "Boost", "Mint", "Visible",
        "Xfinity", "Spectrum", "Cricket", "Metro", "TracFone", "Straight Talk",
        "Consumer Cellular", "US Mobile", "Helium", "Ting", "Ultra"
    )

    private val exactMap: Map<String, Pair<String, CarrierGroup>> = buildMap {
        fun putAllPlmns(name: String, group: CarrierGroup, vararg codes: String) {
            for (code in codes) put(normalize(code) ?: continue, name to group)
        }

        // ---------------------------------------------------------------------
        // 1. US Big-3 Physical Terrestrial RAN Infrastructure Operators
        // ---------------------------------------------------------------------

        // Verizon Wireless (including Visible/Xfinity host core PLMNs riding Verizon RAN)
        putAllPlmns(
            "Verizon", CarrierGroup.VERIZON,
            "311-480", "310-004", "310-005", "310-006", "310-010", "310-012", "310-013",
            "310-590", "310-890", "310-910", "311-110", "311-270", "311-271", "311-272",
            "311-273", "311-274", "311-275", "311-276", "311-277", "311-278", "311-279",
            "311-280", "311-281", "311-282", "311-283", "311-284", "311-285", "311-286",
            "311-287", "311-288", "311-289", "311-390", "311-481", "311-482", "311-483",
            "311-484", "311-485", "311-486", "311-487", "311-488", "311-489",
            "312-770", "314-680"
        )

        // AT&T Mobility (absorbs FirstNet 313-100..140 / 312-670 & Boost Hybrid 313-340 riding AT&T physical RAN)
        putAllPlmns(
            "AT&T", CarrierGroup.ATT,
            "310-410", "310-070", "310-090", "310-150", "310-170", "310-280",
            "310-380", "310-560", "310-680", "310-950", "311-180", "314-390", "901-44",
            "313-100", "312-670", "313-110", "313-120", "313-130", "313-140",
            "313-340", "311-960", "312-680"
        )

        // T-Mobile US (absorbs ex-Sprint 311-490/310-120, ex-UScellular 311-580, & Google Fi SIM range 310-240)
        putAllPlmns(
            "T-Mobile", CarrierGroup.TMOBILE,
            "310-260", "310-160", "310-200", "310-210", "310-220", "310-230",
            "310-240", "310-250", "310-270", "310-310", "310-490", "310-580",
            "310-660", "310-800", "311-882", "312-250", "310-026",
            "310-120", "311-490", "311-870", "311-880", "312-530",
            "311-580", "311-581", "311-582", "311-583", "311-584", "311-585",
            "311-586", "311-587", "311-588", "311-589", "310-730",
            "311-220", "311-221", "311-222", "311-223", "311-224", "311-225"
        )

        // ---------------------------------------------------------------------
        // 2. Non-Terrestrial Network (NTN) Satellite Infrastructure Operators
        // ---------------------------------------------------------------------

        // SpaceX Starlink Direct-to-Cell (US SCS 310-830 + ITU Global E.212 901-08)
        putAllPlmns("SpaceX Starlink", CarrierGroup.SPACEX_STARLINK, "310-830", "901-08")

        // Skylo Technologies NB-IoT NTN (ITU 901-98 + Viasat/Inmarsat L-Band GEO partner 901-11)
        putAllPlmns("Skylo NTN", CarrierGroup.SKYLO, "901-98", "901-11")

        // AST SpaceMobile BlueBird LEO D2D (ITU Global E.212 901-57)
        putAllPlmns("AST SpaceMobile", CarrierGroup.AST_SPACEMOBILE, "901-57")

        // Elveo Mobile (Aug 2026 merger of Lynk Global 314-590 + Omnispace 901-10)
        putAllPlmns("Elveo Mobile", CarrierGroup.ELVEO, "314-590", "901-10")

        // Globalstar LEO MSS / Band n53
        putAllPlmns("Globalstar", CarrierGroup.GLOBALSTAR, "901-01")

        // Other Physical Satellite & CBRS Infrastructure
        putAllPlmns("Iridium NTN", CarrierGroup.OTHER, "901-03")
        putAllPlmns("Thuraya NTN", CarrierGroup.OTHER, "901-06")
        putAllPlmns("EchoStar Mobile MSS", CarrierGroup.OTHER, "901-50")
        putAllPlmns("OneWeb LEO", CarrierGroup.OTHER, "901-60")
        putAllPlmns("CBRS Shared (OnGo)", CarrierGroup.CBRS_SHARED, "315-010")

        // ---------------------------------------------------------------------
        // 3. Surviving Physical Regional & Border MNO Infrastructure Operators
        // ---------------------------------------------------------------------
        putAllPlmns("C Spire", CarrierGroup.OTHER, "311-230")
        putAllPlmns("GCI Alaska", CarrierGroup.OTHER, "311-370")
        putAllPlmns("Commnet", CarrierGroup.OTHER, "311-040", "310-040")
        putAllPlmns("Southern Linc", CarrierGroup.OTHER, "311-810")
        putAllPlmns("Cellcom", CarrierGroup.OTHER, "311-190", "310-600")
        putAllPlmns("Carolina West", CarrierGroup.OTHER, "311-010")
        putAllPlmns("Rogers", CarrierGroup.OTHER, "302-720", "302-370")
        putAllPlmns("Bell Mobility", CarrierGroup.OTHER, "302-610", "302-640")
        putAllPlmns("Telus", CarrierGroup.OTHER, "302-220", "302-221")
        putAllPlmns("Freedom Mobile", CarrierGroup.OTHER, "302-490")
        putAllPlmns("Telcel", CarrierGroup.OTHER, "334-020")
        putAllPlmns("AT&T Mexico", CarrierGroup.ATT, "334-050", "334-090")
    }

    private val satellitePlmns: Set<String> = setOf(
        "310-830", "901-08",
        "901-98", "901-11",
        "901-57",
        "314-590", "901-10",
        "901-01", "901-03", "901-06", "901-50", "901-60"
    )

    fun isKnownSatellitePlmn(rawPlmn: String?): Boolean {
        val norm = normalize(rawPlmn) ?: return false
        return norm in satellitePlmns
    }

    fun normalize(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
        if ('-' in cleaned) {
            val parts = cleaned.split('-')
            if (parts.size == 2 && parts[0].length == 3 && parts[1].length in 2..3 &&
                parts[0].all { it.isDigit() } && parts[1].all { it.isDigit() }
            ) {
                if (parts[0] == "000") return null
                return "${parts[0]}-${parts[1]}"
            }
        }
        val digits = cleaned.filter { it.isDigit() }
        if (digits.length in 5..6) {
            val mcc = digits.substring(0, 3)
            val mnc = digits.substring(3)
            if (mcc == "000") return null
            return "$mcc-$mnc"
        }
        return null
    }

    fun resolve(rawPlmn: String?, fallbackAlpha: String? = null): PlmnInfo? {
        val norm = normalize(rawPlmn) ?: return null
        exactMap[norm]?.let { (name, group) ->
            return PlmnInfo(norm, name, group)
        }
        val parts = norm.split('-')
        if (parts.size == 2 && parts[1].length == 2) {
            val paddedEnd = "${parts[0]}-${parts[1]}0"
            exactMap[paddedEnd]?.let { (name, group) ->
                return PlmnInfo(norm, name, group)
            }
        }
        val cleanAlpha = fallbackAlpha?.trim()?.takeIf { candidate ->
            candidate.isNotEmpty() &&
                !candidate.equals("null", ignoreCase = true) &&
                candidate != norm &&
                candidate != norm.replace("-", "") &&
                mvnoBrandingTokens.none { candidate.contains(it, ignoreCase = true) }
        }
        val inferredGroup = when {
            cleanAlpha == null -> CarrierGroup.OTHER
            cleanAlpha.contains("Verizon", ignoreCase = true) -> CarrierGroup.VERIZON
            cleanAlpha.contains("AT&T", ignoreCase = true) || cleanAlpha.contains("ATT", ignoreCase = true) -> CarrierGroup.ATT
            cleanAlpha.contains("T-Mobile", ignoreCase = true) ||
                cleanAlpha.contains("Sprint", ignoreCase = true) ||
                cleanAlpha.contains("UScellular", ignoreCase = true) -> CarrierGroup.TMOBILE
            cleanAlpha.contains("Starlink", ignoreCase = true) || cleanAlpha.contains("SpaceX", ignoreCase = true) -> CarrierGroup.SPACEX_STARLINK
            cleanAlpha.contains("Skylo", ignoreCase = true) -> CarrierGroup.SKYLO
            cleanAlpha.contains("AST", ignoreCase = true) || cleanAlpha.contains("SpaceMobile", ignoreCase = true) -> CarrierGroup.AST_SPACEMOBILE
            cleanAlpha.contains("Elveo", ignoreCase = true) ||
                cleanAlpha.contains("Lynk", ignoreCase = true) ||
                cleanAlpha.contains("Omnispace", ignoreCase = true) -> CarrierGroup.ELVEO
            cleanAlpha.contains("Globalstar", ignoreCase = true) -> CarrierGroup.GLOBALSTAR
            else -> CarrierGroup.OTHER
        }
        val displayOp = when (inferredGroup) {
            CarrierGroup.VERIZON,
            CarrierGroup.ATT,
            CarrierGroup.TMOBILE,
            CarrierGroup.SPACEX_STARLINK,
            CarrierGroup.SKYLO,
            CarrierGroup.AST_SPACEMOBILE,
            CarrierGroup.ELVEO,
            CarrierGroup.GLOBALSTAR -> inferredGroup.displayName
            else -> cleanAlpha ?: "PLMN $norm"
        }
        return PlmnInfo(
            plmn = norm,
            operatorName = displayOp,
            group = inferredGroup
        )
    }
}
