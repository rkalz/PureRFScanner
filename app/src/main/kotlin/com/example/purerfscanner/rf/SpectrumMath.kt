package com.example.purerfscanner.rf

import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.SpectrumResolution
import kotlin.math.roundToInt

/**
 * Pure-RF 3GPP Frequency & Post-2026 Physical Infrastructure Spectrum Math Engine.
 *
 * Maps terrestrial and 3GPP Rel-17/18/19 Non-Terrestrial Network (NTN) channels strictly
 * to physical RAN / Satellite constellation infrastructure owners (zero MVNOs).
 */
object SpectrumMath {

    private data class EutranBandRow(
        val band: Int,
        val fDlLowMhz: Double,
        val nOffsDl: Int,
        val nStart: Int,
        val nEnd: Int
    )

    private val lteBands = listOf(
        EutranBandRow(1, 2110.0, 0, 0, 599),
        EutranBandRow(2, 1930.0, 600, 600, 1199),
        EutranBandRow(3, 1805.0, 1200, 1200, 1949),
        EutranBandRow(4, 2110.0, 1950, 1950, 2399),
        EutranBandRow(5, 869.0, 2400, 2400, 2649),
        EutranBandRow(7, 2620.0, 2750, 2750, 3449),
        EutranBandRow(8, 925.0, 3450, 3450, 3799),
        EutranBandRow(12, 729.0, 5010, 5010, 5179),
        EutranBandRow(13, 746.0, 5180, 5180, 5279),
        EutranBandRow(14, 758.0, 5280, 5280, 5379),
        EutranBandRow(17, 734.0, 5730, 5730, 5849),
        EutranBandRow(20, 791.0, 6150, 6150, 6449),
        EutranBandRow(23, 2180.0, 7500, 7500, 7699),
        EutranBandRow(25, 1930.0, 8040, 8040, 8689),
        EutranBandRow(26, 859.0, 8690, 8690, 9039),
        EutranBandRow(28, 758.0, 9210, 9210, 9659),
        EutranBandRow(29, 717.0, 9660, 9660, 9769),
        EutranBandRow(30, 2350.0, 9770, 9770, 9869),
        EutranBandRow(38, 2570.0, 37750, 37750, 38249),
        EutranBandRow(39, 1880.0, 38250, 38250, 38649),
        EutranBandRow(40, 2300.0, 38650, 38650, 39649),
        EutranBandRow(41, 2496.0, 39650, 39650, 41589),
        EutranBandRow(42, 3400.0, 41590, 41590, 43589),
        EutranBandRow(43, 3600.0, 43590, 43590, 45589),
        EutranBandRow(46, 5150.0, 46790, 46790, 54539),
        EutranBandRow(48, 3550.0, 55240, 55240, 56739),
        EutranBandRow(53, 2483.5, 60140, 60140, 60254),
        EutranBandRow(66, 2110.0, 66436, 66436, 67335),
        EutranBandRow(71, 617.0, 68586, 68586, 68935),
        // 3GPP TS 36.102 IoT-NTN Satellite EARFCN allocations (Band 256 S-band & Band 255 L-band)
        EutranBandRow(256, 2170.0, 228436, 228436, 228735),
        EutranBandRow(255, 1525.0, 228736, 228736, 229075),
        // Skylo North American NB-IoT NTN Band 23 extended EARFCNs (e.g. 229013)
        EutranBandRow(23, 2180.0, 228950, 229076, 229250)
    )

    fun nrArfcnToMhz(nrarfcn: Int): Double? = when (nrarfcn) {
        in 0..599999 -> round3(0.005 * nrarfcn)
        in 600000..2016666 -> round3(3000.0 + 0.015 * (nrarfcn - 600000))
        in 2016667..3279165 -> round3(24250.08 + 0.060 * (nrarfcn - 2016667))
        else -> null
    }

    fun earfcnToBandAndMhz(earfcn: Int): Pair<Int, Double>? {
        val row = lteBands.firstOrNull { earfcn in it.nStart..it.nEnd } ?: return null
        val mhz = round3(row.fDlLowMhz + 0.1 * (earfcn - row.nOffsDl))
        return row.band to mhz
    }

    fun resolve(rat: RatType, arfcn: Int?, reportedBands: List<Int> = emptyList()): SpectrumResolution? {
        if (arfcn == null || arfcn < 0) return null
        return when (rat) {
            RatType.LTE -> resolveLte(arfcn, reportedBands)
            RatType.NR -> resolveNr(arfcn, reportedBands)
            RatType.WCDMA -> resolveWcdma(arfcn)
            RatType.GSM -> resolveGsm(arfcn)
        }
    }

    private fun resolveLte(earfcn: Int, reportedBands: List<Int>): SpectrumResolution {
        val pair = earfcnToBandAndMhz(earfcn)
        val band = pair?.first ?: reportedBands.firstOrNull()
        val mhz = pair?.second
        val bandLabel = if (band != null) "B$band" else "EARFCN $earfcn"

        if (band == null || mhz == null) {
            return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = band, bandLabel = bandLabel,
                downlinkMhz = mhz, subBlockLabel = "Unmapped E-UTRA Channel",
                standardRef = "3GPP TS 36.101", exclusiveCarrier = null,
                sharedCandidates = emptyList(), note = "EARFCN $earfcn outside standard DL table."
            )
        }

        // --- TIER 3: Post-2026 Single-Operator Infrastructure Holdings (Terrestrial + NTN) ---
        when {
            band == 13 -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = 13, bandLabel = "B13",
                downlinkMhz = mhz, subBlockLabel = "700 MHz Upper C Block", subBlockCode = "700_UPPER_C",
                standardRef = "3GPP TS 36.101", exclusiveCarrier = CarrierGroup.VERIZON,
                sharedCandidates = emptyList(),
                note = "Nationwide Upper 700 MHz C-Block (746–756 MHz DL) operated exclusively by Verizon."
            )
            band == 14 -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = 14, bandLabel = "B14",
                downlinkMhz = mhz, subBlockLabel = "700 MHz Public-Safety Block D", subBlockCode = "700_B14_D",
                standardRef = "3GPP TS 36.101", exclusiveCarrier = CarrierGroup.ATT,
                sharedCandidates = emptyList(),
                note = "Nationwide 700 MHz Band 14 (758–768 MHz DL) physical RAN built and operated exclusively by AT&T."
            )
            band == 17 -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = 17, bandLabel = "B17",
                downlinkMhz = mhz, subBlockLabel = "700 MHz Lower B+C (B17)", subBlockCode = "700_LOWER_BC",
                standardRef = "3GPP TS 36.101", exclusiveCarrier = CarrierGroup.ATT,
                sharedCandidates = emptyList(),
                note = "Explicit Band 17 EARFCN (734–746 MHz Lower B+C); post-UScellular exit (Jan 2026 sale to AT&T), B17 is operated by AT&T."
            )
            band == 12 && mhz < 734.0 -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = 12, bandLabel = "B12",
                downlinkMhz = mhz, subBlockLabel = "700 MHz Lower Block A (729–734 MHz)", subBlockCode = "700_LOWER_A",
                standardRef = "3GPP TS 36.101", exclusiveCarrier = CarrierGroup.TMOBILE,
                sharedCandidates = emptyList(),
                note = "Lower 700 Block A (<734 MHz DL): Verizon divested Lower A, AT&T runs Blocks B+C (734–746 MHz), and UScellular exited (2025–2026), locking active Block A LTE to T-Mobile."
            )
            band == 29 -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = 29, bandLabel = "B29",
                downlinkMhz = mhz, subBlockLabel = "700 MHz Lower D/E SDL", subBlockCode = "700_LOWER_DE",
                standardRef = "3GPP TS 36.101", exclusiveCarrier = CarrierGroup.ATT,
                sharedCandidates = emptyList(),
                note = "700 MHz Band 29 Supplemental Downlink: following Dish terrestrial RAN decommissioning (2025–2026), AT&T is the sole terrestrial B29 SDL deployer."
            )
            band == 30 -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = 30, bandLabel = "B30",
                downlinkMhz = mhz, subBlockLabel = "2.3 GHz WCS Blocks A & B", subBlockCode = "WCS_AB",
                standardRef = "3GPP TS 36.101", exclusiveCarrier = CarrierGroup.ATT,
                sharedCandidates = emptyList(),
                note = "Nationwide 2.3 GHz WCS A/B (2350–2360 MHz DL) operated exclusively by AT&T."
            )
            band == 41 -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = 41, bandLabel = "B41",
                downlinkMhz = mhz, subBlockLabel = "2.5 GHz BRS / EBS TDD", subBlockCode = "BRS_2500",
                standardRef = "3GPP TS 36.101", exclusiveCarrier = CarrierGroup.TMOBILE,
                sharedCandidates = emptyList(),
                note = "2.5 GHz BRS/EBS (absorbed from Sprint + Auction 108 + UScellular Aug 2025) operated nationwide by T-Mobile."
            )
            band == 53 -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = 53, bandLabel = "B53",
                downlinkMhz = mhz, subBlockLabel = "2.48 GHz S-Band TDD (2483.5–2495 MHz)", subBlockCode = "GLOBALSTAR_S",
                standardRef = "3GPP TS 36.101", exclusiveCarrier = CarrierGroup.GLOBALSTAR,
                sharedCandidates = emptyList(),
                note = "2483.5–2495 MHz Band 53 licensed exclusively to Globalstar."
            )
            band == 71 -> {
                val sub = fcc600Block(mhz)
                return SpectrumResolution(
                    rat = RatType.LTE, arfcn = earfcn, bandNumber = 71, bandLabel = "B71",
                    downlinkMhz = mhz, subBlockLabel = "600 MHz $sub", subBlockCode = "600_B71",
                    standardRef = "3GPP TS 36.101", exclusiveCarrier = CarrierGroup.TMOBILE,
                    sharedCandidates = emptyList(),
                    note = "600 MHz LTE B71 ($sub): UScellular acquired by T-Mobile (Aug 2025) and Dish RAN decommissioned (600 MHz sold to AT&T July 2026); active B71 airwaves are T-Mobile."
                )
            }
            band == 255 -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = 255, bandLabel = "B255 NTN",
                downlinkMhz = mhz, subBlockLabel = "1.5 GHz L-Band MSS IoT-NTN", subBlockCode = "NTN_L_BAND",
                standardRef = "3GPP TS 36.102", exclusiveCarrier = CarrierGroup.SKYLO,
                sharedCandidates = emptyList(),
                note = "3GPP Rel-17 NB_IOT_NTN L-Band (1525–1559 MHz DL, operated by Skylo over Viasat/Inmarsat & Ligado GEO satellites)."
            )
            band == 256 || (band == 23 && earfcn >= 228000) -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = band, bandLabel = "B$band NTN",
                downlinkMhz = mhz, subBlockLabel = "2 GHz S-Band MSS NTN", subBlockCode = "NTN_S_BAND",
                standardRef = "3GPP TS 36.102", exclusiveCarrier = null,
                sharedCandidates = listOf(CarrierGroup.SKYLO, CarrierGroup.ELVEO),
                note = "3GPP Rel-17 2 GHz S-Band NTN (2170–2200 MHz DL, used by Skylo NB_IOT_NTN and Elveo Mobile / Omnispace)."
            )
            band == 25 && mhz in 1990.0..1995.0 -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = 25, bandLabel = "B25",
                downlinkMhz = mhz, subBlockLabel = "1900 MHz PCS Block G", subBlockCode = "PCS_G",
                standardRef = "3GPP TS 36.101", exclusiveCarrier = CarrierGroup.TMOBILE,
                sharedCandidates = emptyList(),
                note = "1900 MHz PCS G-Block (1990–1995 MHz DL): licensed nationwide to T-Mobile and shared with SpaceX Starlink Direct-to-Cell (PLMN 310-830, EARFCN 8665 @ 1992.5 MHz)."
            )
            band == 26 && mhz in 859.0..868.999 -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = 26, bandLabel = "B26",
                downlinkMhz = mhz, subBlockLabel = "800 MHz ESMR (Divested Aug 2026)", subBlockCode = "ESMR_800",
                standardRef = "3GPP TS 36.101", exclusiveCarrier = CarrierGroup.GRAIN_DIVESTED,
                sharedCandidates = emptyList(),
                note = "800 MHz ESMR (<869 MHz, former Sprint B26): T-Mobile completed divestiture of its 800 MHz portfolio to Grain Management on Aug 11, 2026."
            )
            (band == 66 || band == 23) && mhz in 2180.0..2200.0 -> return SpectrumResolution(
                rat = RatType.LTE, arfcn = earfcn, bandNumber = band, bandLabel = "B$band",
                downlinkMhz = mhz, subBlockLabel = "2.1 GHz AWS-4 / MSS S-Band DL", subBlockCode = "AWS4_DL",
                standardRef = "3GPP TS 36.101", exclusiveCarrier = CarrierGroup.SPACEX_STARLINK,
                sharedCandidates = emptyList(),
                note = "2180–2200 MHz AWS-4 downlink sold by EchoStar to SpaceX (Sept 2025) for Starlink Direct-to-Cell NTN (also overlaps North American Band 23 S-band NTN)."
            )
        }

        return classifyPost2026Shared(
            rat = RatType.LTE, arfcn = earfcn, band = band,
            bandLabel = bandLabel, mhz = mhz, stdRef = "3GPP TS 36.101"
        )
    }

    private fun resolveNr(nrarfcn: Int, reportedBands: List<Int>): SpectrumResolution {
        val mhz = nrArfcnToMhz(nrarfcn)
        val band = inferNrBand(mhz, reportedBands)
        val bandLabel = if (band != null) "n$band" else "NR-ARFCN $nrarfcn"

        if (mhz == null) {
            return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = band, bandLabel = bandLabel,
                downlinkMhz = null, subBlockLabel = "Unmapped NR-ARFCN",
                standardRef = "3GPP TS 38.104", exclusiveCarrier = null,
                sharedCandidates = emptyList(), note = "NR-ARFCN $nrarfcn outside 3GPP TS 38.104 range."
            )
        }

        // --- TIER 3: Post-2026 Single-Operator Infrastructure Holdings (Terrestrial + NTN) ---
        when {
            band == 13 || mhz in 746.0..756.0 -> return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = 13, bandLabel = "n13",
                downlinkMhz = mhz, subBlockLabel = "700 MHz Upper C Block", subBlockCode = "700_UPPER_C",
                standardRef = "3GPP TS 38.104", exclusiveCarrier = CarrierGroup.VERIZON,
                sharedCandidates = emptyList(),
                note = "Nationwide Upper 700 MHz C-Block (746–756 MHz DL) operated exclusively by Verizon."
            )
            band == 14 || (band != 28 && mhz in 758.0..768.0) -> return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = 14, bandLabel = "n14",
                downlinkMhz = mhz, subBlockLabel = "700 MHz Public-Safety Block D", subBlockCode = "700_B14_D",
                standardRef = "3GPP TS 38.104", exclusiveCarrier = CarrierGroup.ATT,
                sharedCandidates = emptyList(),
                note = "Nationwide 700 MHz n14 (758–768 MHz DL) physical RAN built and operated exclusively by AT&T."
            )
            mhz in 717.0..728.0 -> return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = 29, bandLabel = "n29",
                downlinkMhz = mhz, subBlockLabel = "700 MHz Lower D/E SDL", subBlockCode = "700_LOWER_DE",
                standardRef = "3GPP TS 38.104", exclusiveCarrier = CarrierGroup.ATT,
                sharedCandidates = emptyList(),
                note = "Lower 700 D/E SDL: following Dish RAN decommissioning, AT&T is the sole terrestrial operator."
            )
            mhz in 729.0..733.999 -> return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = 12, bandLabel = "n12",
                downlinkMhz = mhz, subBlockLabel = "700 MHz Lower Block A", subBlockCode = "700_LOWER_A",
                standardRef = "3GPP TS 38.104", exclusiveCarrier = CarrierGroup.TMOBILE,
                sharedCandidates = emptyList(),
                note = "Lower 700 Block A (<734 MHz): post-UScellular exit, operated by T-Mobile."
            )
            band == 30 || mhz in 2350.0..2360.0 -> return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = 30, bandLabel = "n30",
                downlinkMhz = mhz, subBlockLabel = "2.3 GHz WCS Blocks A & B", subBlockCode = "WCS_AB",
                standardRef = "3GPP TS 38.104", exclusiveCarrier = CarrierGroup.ATT,
                sharedCandidates = emptyList(),
                note = "Nationwide 2.3 GHz WCS A/B (2350–2360 MHz DL) operated exclusively by AT&T."
            )
            band == 53 || band == 254 || mhz in 2483.5..2495.999 -> return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = band ?: 53, bandLabel = if (band == 254) "n254 NTN" else "n53",
                downlinkMhz = mhz, subBlockLabel = "2.48 GHz S-Band (Globalstar n53 / n254)", subBlockCode = "GLOBALSTAR_S",
                standardRef = "3GPP TS 38.101-5", exclusiveCarrier = CarrierGroup.GLOBALSTAR,
                sharedCandidates = emptyList(),
                note = "2483.5–2495 MHz S-Band licensed exclusively to Globalstar (Band n53 terrestrial / Band n254 MSS NTN)."
            )
            band == 41 || mhz in 2496.0..2690.0 -> return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = 41, bandLabel = "n41",
                downlinkMhz = mhz, subBlockLabel = "2.5 GHz BRS / EBS Ultra Capacity", subBlockCode = "BRS_2500",
                standardRef = "3GPP TS 38.104", exclusiveCarrier = CarrierGroup.TMOBILE,
                sharedCandidates = emptyList(),
                note = "2.5 GHz n41 (absorbed from Sprint + Auction 108 + UScellular Aug 2025) is T-Mobile's nationwide mid-band 5G layer."
            )
            mhz >= 3450.0 && mhz < 3550.0 -> {
                val idx = ((mhz - 3450.0) / 10.0).toInt().coerceIn(0, 9)
                val blockChar = ('A' + idx)
                return SpectrumResolution(
                    rat = RatType.NR, arfcn = nrarfcn, bandNumber = 77, bandLabel = "n77",
                    downlinkMhz = mhz,
                    subBlockLabel = "3.45 GHz DoD Block $blockChar (${3450 + idx * 10}–${3460 + idx * 10} MHz)",
                    subBlockCode = "DOD_3450_$blockChar",
                    standardRef = "3GPP TS 38.104",
                    exclusiveCarrier = CarrierGroup.ATT,
                    sharedCandidates = emptyList(),
                    note = "Post-2026 Terrestrial Exclusive: AT&T acquired UScellular's (Jan 2026) and EchoStar/Dish's (July 2026) 3.45 GHz spectrum, T-Mobile divested its 3.45 GHz to Columbia Capital, and Verizon holds 0 licenses—making AT&T the sole nationwide 3.45 GHz n77 DoD deployer."
                )
            }
            band == 71 || mhz in 617.0..652.0 -> {
                val block = fcc600Block(mhz)
                return SpectrumResolution(
                    rat = RatType.NR, arfcn = nrarfcn, bandNumber = 71, bandLabel = "n71",
                    downlinkMhz = mhz, subBlockLabel = "600 MHz $block", subBlockCode = "600_N71",
                    standardRef = "3GPP TS 38.104",
                    exclusiveCarrier = CarrierGroup.TMOBILE,
                    sharedCandidates = emptyList(),
                    note = "Post-2026 Active Terrestrial 5G Exclusive: UScellular wireless merged into T-Mobile (Aug 2025) and Dish decommissioned its 600 MHz RAN & sold licenses to AT&T (July 2026, undeployed on AT&T towers); active n71 5G airwaves are T-Mobile."
                )
            }
            band == 255 || mhz in 1525.0..1559.0 -> return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = 255, bandLabel = "n255 NTN",
                downlinkMhz = mhz, subBlockLabel = "1.5 GHz L-Band MSS Satellite (3GPP n255)",
                subBlockCode = "NTN_L_BAND", standardRef = "3GPP TS 38.101-5",
                exclusiveCarrier = CarrierGroup.SKYLO,
                sharedCandidates = emptyList(),
                note = "3GPP Rel-17 Non-Terrestrial Network L-Band (1525–1559 MHz DL, operated by Skylo over Viasat/Inmarsat & Ligado GEO satellites)."
            )
            band == 256 -> return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = 256, bandLabel = "n256 NTN",
                downlinkMhz = mhz, subBlockLabel = "2 GHz S-Band MSS Satellite (3GPP n256)",
                subBlockCode = "NTN_S_BAND", standardRef = "3GPP TS 38.101-5",
                exclusiveCarrier = CarrierGroup.ELVEO,
                sharedCandidates = listOf(CarrierGroup.ELVEO, CarrierGroup.SKYLO, CarrierGroup.SPACEX_STARLINK),
                note = "3GPP Rel-17 Non-Terrestrial Network S-Band (2170–2200 MHz DL, held globally by Elveo Mobile / Omnispace and SpaceX AWS-4 in the US)."
            )
            band == 70 || mhz in 1995.0..2020.0 -> {
                val blockName = if (mhz < 2000.0) "PCS H-Block (1995–2000 MHz)" else "AWS-4 DL (2000–2020 MHz)"
                return SpectrumResolution(
                    rat = RatType.NR, arfcn = nrarfcn, bandNumber = 70, bandLabel = "n70",
                    downlinkMhz = mhz, subBlockLabel = "n70 $blockName", subBlockCode = "N70_AWS4",
                    standardRef = "3GPP TS 38.104",
                    exclusiveCarrier = CarrierGroup.SPACEX_STARLINK,
                    sharedCandidates = emptyList(),
                    note = "EchoStar/Dish sold its entire Band n70 (AWS-4 + H-Block + unpaired AWS-3) portfolio to SpaceX (Sept–Nov 2025) for Starlink Direct-to-Cell NR_NTN."
                )
            }
            mhz in 1990.0..1995.0 -> return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = 25, bandLabel = "n25",
                downlinkMhz = mhz, subBlockLabel = "1900 MHz PCS Block G", subBlockCode = "PCS_G",
                standardRef = "3GPP TS 38.104", exclusiveCarrier = CarrierGroup.TMOBILE,
                sharedCandidates = emptyList(),
                note = "1900 MHz PCS G-Block (1990–1995 MHz DL): licensed nationwide to T-Mobile and shared with SpaceX Starlink Direct-to-Cell (PLMN 310-830)."
            )
            mhz in 2180.0..2200.0 -> return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = 66, bandLabel = "n66",
                downlinkMhz = mhz, subBlockLabel = "2.1 GHz AWS-4 / S-Band Lower DL", subBlockCode = "AWS4_DL",
                standardRef = "3GPP TS 38.104", exclusiveCarrier = CarrierGroup.SPACEX_STARLINK,
                sharedCandidates = emptyList(),
                note = "2180–2200 MHz AWS-4 downlink sold by EchoStar to SpaceX Starlink Direct-to-Cell (overlaps 3GPP n256 MSS S-Band used globally by Elveo Mobile & Skylo)."
            )
            mhz in 859.0..868.999 -> return SpectrumResolution(
                rat = RatType.NR, arfcn = nrarfcn, bandNumber = 26, bandLabel = "n26",
                downlinkMhz = mhz, subBlockLabel = "800 MHz ESMR (Divested Aug 2026)", subBlockCode = "ESMR_800",
                standardRef = "3GPP TS 38.104", exclusiveCarrier = CarrierGroup.GRAIN_DIVESTED,
                sharedCandidates = emptyList(),
                note = "800 MHz ESMR portfolio divested by T-Mobile to Grain Management (closed Aug 11, 2026)."
            )
        }

        return classifyPost2026Shared(
            rat = RatType.NR, arfcn = nrarfcn, band = band,
            bandLabel = bandLabel, mhz = mhz, stdRef = "3GPP TS 38.104"
        )
    }

    private fun resolveWcdma(uarfcn: Int): SpectrumResolution {
        val (band, mhz) = when (uarfcn) {
            in 9662..9938 -> 2 to round3(uarfcn / 5.0)
            in 4357..4458 -> 5 to round3(uarfcn / 5.0)
            in 1537..1738 -> 4 to round3(1805.0 + uarfcn / 5.0)
            else -> null to null
        }
        val bandLabel = if (band != null) "WCDMA B$band" else "UARFCN $uarfcn"
        if (mhz == null) {
            return SpectrumResolution(
                rat = RatType.WCDMA, arfcn = uarfcn, bandNumber = band, bandLabel = bandLabel,
                downlinkMhz = null, subBlockLabel = "Legacy WCDMA", standardRef = "3GPP TS 25.101",
                exclusiveCarrier = null, sharedCandidates = emptyList(),
                note = "All major US carriers shut down commercial 3G WCDMA (2022–2023)."
            )
        }
        return classifyPost2026Shared(RatType.WCDMA, uarfcn, band, bandLabel, mhz, "3GPP TS 25.101")
    }

    private fun resolveGsm(arfcn: Int): SpectrumResolution {
        val (band, mhz) = when (arfcn) {
            in 128..251 -> 850 to round3(869.2 + 0.2 * (arfcn - 128))
            in 512..810 -> 1900 to round3(1930.2 + 0.2 * (arfcn - 512))
            else -> null to null
        }
        val bandLabel = if (band == 850) "GSM 850" else if (band == 1900) "PCS 1900" else "ARFCN $arfcn"
        if (mhz == null) {
            return SpectrumResolution(
                rat = RatType.GSM, arfcn = arfcn, bandNumber = band, bandLabel = bandLabel,
                downlinkMhz = null, subBlockLabel = "Legacy GSM", standardRef = "3GPP TS 45.005",
                exclusiveCarrier = null, sharedCandidates = emptyList(),
                note = "GSM ARFCN $arfcn outside North American 850/1900 bands."
            )
        }
        return classifyPost2026Shared(RatType.GSM, arfcn, band, bandLabel, mhz, "3GPP TS 45.005")
    }

    private fun classifyPost2026Shared(
        rat: RatType,
        arfcn: Int,
        band: Int?,
        bandLabel: String,
        mhz: Double,
        stdRef: String
    ): SpectrumResolution {
        if (mhz >= 3450.0 && mhz < 3550.0) {
            val idx = ((mhz - 3450.0) / 10.0).toInt().coerceIn(0, 9)
            val blockChar = ('A' + idx)
            return SpectrumResolution(
                rat = rat, arfcn = arfcn, bandNumber = band ?: 77, bandLabel = bandLabel,
                downlinkMhz = mhz, subBlockLabel = "3.45 GHz DoD Block $blockChar",
                subBlockCode = "DOD_3450_$blockChar", standardRef = stdRef,
                exclusiveCarrier = CarrierGroup.ATT, sharedCandidates = emptyList(),
                note = "AT&T holds consolidated nationwide 3.45 GHz DoD deployment rights (ex-Dish & ex-UScellular acquired 2026)."
            )
        }

        if (mhz >= 3550.0 && mhz < 3700.0) {
            val tier = if (mhz < 3650.0) "CBRS PAL / GAA (3550–3650 MHz)" else "CBRS GAA (3650–3700 MHz)"
            return SpectrumResolution(
                rat = rat, arfcn = arfcn, bandNumber = band ?: 48, bandLabel = bandLabel,
                downlinkMhz = mhz, subBlockLabel = "3.55 GHz $tier", subBlockCode = "CBRS_3550",
                standardRef = stdRef, exclusiveCarrier = null,
                sharedCandidates = listOf(CarrierGroup.VERIZON, CarrierGroup.CBRS_SHARED),
                note = "FCC Part 96 CBRS ($tier). Among Big-3 MNOs, Verizon is the primary urban B48 small-cell deployer (private OnGo networks broadcast PLMN 315-010)."
            )
        }

        if (mhz in 3700.0..3980.0) {
            val (blockName, code, holders, detail) = when {
                mhz < 3760.0 -> {
                    val sub = ((mhz - 3700.0) / 20.0).toInt().coerceIn(0, 2) + 1
                    Quad(
                        "3.7 GHz C-Band Block A$sub (Phase I)",
                        "CBAND_A1_A3",
                        listOf(CarrierGroup.VERIZON, CarrierGroup.ATT),
                        "Auction 107 Phase I A1–A3 (3700–3760 MHz): held by Verizon in 401 of 406 PEAs nationwide (incl. NYC)."
                    )
                }
                mhz < 3800.0 -> {
                    val sub = ((mhz - 3760.0) / 20.0).toInt().coerceIn(0, 1) + 4
                    Quad(
                        "3.7 GHz C-Band Block A$sub (Phase I)",
                        "CBAND_A4_A5",
                        listOf(CarrierGroup.ATT, CarrierGroup.VERIZON),
                        "Auction 107 Phase I A4–A5 (3760–3800 MHz): AT&T's standard 40 MHz Phase I C-Band allocation across major US PEAs."
                    )
                }
                mhz < 3860.0 -> {
                    val sub = ((mhz - 3800.0) / 20.0).toInt().coerceIn(0, 2) + 1
                    Quad(
                        "3.7 GHz C-Band Block B$sub (Phase II)",
                        "CBAND_B1_B3",
                        listOf(CarrierGroup.VERIZON, CarrierGroup.ATT),
                        "Auction 107 Phase II B1–B3 (3800–3860 MHz): held by Verizon (140–200 MHz contiguous C-Band) and AT&T (B1–B2 in select PEAs)."
                    )
                }
                else -> {
                    val sub = ((mhz - 3800.0) / 20.0).toInt()
                    val label = if (mhz < 3900.0) "B${sub + 1}" else "C${((mhz - 3900.0) / 20.0).toInt().coerceIn(0, 3) + 1}"
                    Quad(
                        "3.7 GHz C-Band Block $label (Phase II)",
                        "CBAND_UPPER_BC",
                        listOf(CarrierGroup.VERIZON, CarrierGroup.TMOBILE, CarrierGroup.ATT),
                        "Upper C-Band (3860–3980 MHz): held by Verizon across most markets and T-Mobile in select top urban PEAs."
                    )
                }
            }
            return SpectrumResolution(
                rat = rat, arfcn = arfcn, bandNumber = band ?: 77, bandLabel = bandLabel,
                downlinkMhz = mhz, subBlockLabel = blockName, subBlockCode = code,
                standardRef = stdRef, exclusiveCarrier = null, sharedCandidates = holders, note = detail
            )
        }

        if (mhz in 734.0..746.0) {
            val isBlockB = mhz < 740.0
            val sub = if (isBlockB) "700 MHz Lower Block B (734–740 MHz)" else "700 MHz Lower Block C (740–746 MHz)"
            return SpectrumResolution(
                rat = rat, arfcn = arfcn, bandNumber = band ?: 12, bandLabel = bandLabel,
                downlinkMhz = mhz, subBlockLabel = sub, subBlockCode = if (isBlockB) "700_LOWER_B" else "700_LOWER_C",
                standardRef = stdRef, exclusiveCarrier = null,
                sharedCandidates = listOf(CarrierGroup.ATT, CarrierGroup.TMOBILE),
                note = "$sub: AT&T holds paired Lower B+C (10 MHz B17/B12) across almost all metros and acquired UScellular's 700 MHz in Jan 2026 (T-Mobile holds single-block B or C in a few markets)."
            )
        }

        if (mhz in 869.0..894.0) {
            val isBlockA = (mhz >= 869.0 && mhz < 880.0) || (mhz >= 890.0 && mhz < 891.5)
            val sub = if (isBlockA) "850 MHz CLR Block A (A-Side)" else "850 MHz CLR Block B (B-Side)"
            val code = if (isBlockA) "CLR_850_A" else "CLR_850_B"
            val holders = if (isBlockA) {
                listOf(CarrierGroup.ATT, CarrierGroup.VERIZON)
            } else {
                listOf(CarrierGroup.VERIZON, CarrierGroup.ATT)
            }
            return SpectrumResolution(
                rat = rat, arfcn = arfcn, bandNumber = band ?: 5, bandLabel = bandLabel,
                downlinkMhz = mhz, subBlockLabel = sub, subBlockCode = code,
                standardRef = stdRef, exclusiveCarrier = null, sharedCandidates = holders,
                note = "FCC 850 MHz Cellular ($sub): strictly a 2-carrier split between AT&T and Verizon (and shared with AST SpaceMobile BlueBird SCS in rural dead zones under FCC DA 26-391)."
            )
        }

        if (mhz >= 1930.0 && mhz < 1990.0) {
            val (sub, code) = when {
                mhz < 1945.0 -> "1900 MHz PCS Block A (1930–1945 MHz)" to "PCS_A"
                mhz < 1950.0 -> "1900 MHz PCS Block D (1945–1950 MHz)" to "PCS_D"
                mhz < 1965.0 -> "1900 MHz PCS Block B (1950–1965 MHz)" to "PCS_B"
                mhz < 1970.0 -> "1900 MHz PCS Block E (1965–1970 MHz)" to "PCS_E"
                mhz < 1975.0 -> "1900 MHz PCS Block F (1970–1975 MHz)" to "PCS_F"
                else -> "1900 MHz PCS Block C (1975–1990 MHz)" to "PCS_C"
            }
            return SpectrumResolution(
                rat = rat, arfcn = arfcn, bandNumber = band ?: 2, bandLabel = bandLabel,
                downlinkMhz = mhz, subBlockLabel = sub, subBlockCode = code,
                standardRef = stdRef, exclusiveCarrier = null,
                sharedCandidates = listOf(CarrierGroup.TMOBILE, CarrierGroup.ATT, CarrierGroup.VERIZON),
                note = "Broadband PCS ($sub): physical RAN operated by T-Mobile, Verizon, and AT&T."
            )
        }

        if (mhz >= 2110.0 && mhz < 2180.0) {
            val (sub, code, holders, note) = when {
                mhz < 2120.0 -> Quad("2.1 GHz AWS-1 Block A", "AWS1_A", listOf(CarrierGroup.TMOBILE, CarrierGroup.VERIZON, CarrierGroup.ATT), "AWS-1 Block A (2110–2120 MHz): Big-3 regional holdings.")
                mhz < 2130.0 -> Quad("2.1 GHz AWS-1 Block B", "AWS1_B", listOf(CarrierGroup.VERIZON, CarrierGroup.TMOBILE, CarrierGroup.ATT), "AWS-1 Block B (2120–2130 MHz): Big-3 regional holdings.")
                mhz < 2135.0 -> Quad("2.1 GHz AWS-1 Block C", "AWS1_C", listOf(CarrierGroup.ATT, CarrierGroup.VERIZON, CarrierGroup.TMOBILE), "AWS-1 Block C (2130–2135 MHz): Big-3 regional holdings.")
                mhz < 2140.0 -> Quad("2.1 GHz AWS-1 Block D", "AWS1_D", listOf(CarrierGroup.TMOBILE, CarrierGroup.VERIZON, CarrierGroup.ATT), "AWS-1 Block D (2135–2140 MHz): Big-3 regional holdings.")
                mhz < 2145.0 -> Quad("2.1 GHz AWS-1 Block E", "AWS1_E", listOf(CarrierGroup.TMOBILE, CarrierGroup.VERIZON, CarrierGroup.ATT), "AWS-1 Block E (2140–2145 MHz): Big-3 regional holdings.")
                mhz < 2155.0 -> Quad("2.1 GHz AWS-1 Block F", "AWS1_F", listOf(CarrierGroup.VERIZON, CarrierGroup.TMOBILE, CarrierGroup.ATT), "AWS-1 Block F (2145–2155 MHz): nationwide/regional REA holdings led by Verizon & T-Mobile.")
                mhz < 2160.0 -> Quad("2.1 GHz AWS-3 Block G", "AWS3_G", listOf(CarrierGroup.VERIZON, CarrierGroup.TMOBILE, CarrierGroup.ATT), "AWS-3 Block G (2155–2160 MHz): July 2026 AWS-3 re-auction won heavily by Verizon ($3.16B, incl. NYC) and T-Mobile.")
                mhz < 2165.0 -> Quad("2.1 GHz AWS-3 Block H", "AWS3_H", listOf(CarrierGroup.VERIZON, CarrierGroup.ATT, CarrierGroup.TMOBILE), "AWS-3 Block H (2160–2165 MHz): post-July 2026 AWS-3 re-auction held by Verizon, AT&T, and T-Mobile.")
                mhz < 2170.0 -> Quad("2.1 GHz AWS-3 Block I", "AWS3_I", listOf(CarrierGroup.VERIZON, CarrierGroup.ATT, CarrierGroup.TMOBILE), "AWS-3 Block I (2165–2170 MHz): post-July 2026 AWS-3 re-auction held by Verizon, AT&T, and T-Mobile.")
                else -> Quad("2.1 GHz AWS-3 Block J", "AWS3_J", listOf(CarrierGroup.ATT, CarrierGroup.VERIZON, CarrierGroup.TMOBILE), "AWS-3 Block J (2170–2180 MHz): primarily AT&T and Verizon (overlaps lower 3GPP n256 MSS S-Band globally).")
            }
            return SpectrumResolution(
                rat = rat, arfcn = arfcn, bandNumber = band ?: 66, bandLabel = bandLabel,
                downlinkMhz = mhz, subBlockLabel = sub, subBlockCode = code,
                standardRef = stdRef, exclusiveCarrier = null, sharedCandidates = holders, note = note
            )
        }

        if (mhz in 5150.0..5925.0) {
            return SpectrumResolution(
                rat = rat, arfcn = arfcn, bandNumber = band ?: 46, bandLabel = bandLabel,
                downlinkMhz = mhz, subBlockLabel = "5 GHz U-NII LTE-LAA", subBlockCode = "LAA_5GHZ",
                standardRef = stdRef, exclusiveCarrier = null,
                sharedCandidates = listOf(CarrierGroup.VERIZON, CarrierGroup.ATT, CarrierGroup.TMOBILE),
                note = "Unlicensed 5 GHz Band 46 LAA small cell (Big-3 urban small cells)."
            )
        }

        if (mhz >= 24250.0) {
            val (sub, holders) = when {
                mhz in 27500.0..28350.0 -> "28 GHz mmWave (n261)" to listOf(CarrierGroup.VERIZON, CarrierGroup.TMOBILE, CarrierGroup.ATT)
                mhz in 37000.0..40000.0 -> "39 GHz mmWave (n260)" to listOf(CarrierGroup.VERIZON, CarrierGroup.ATT, CarrierGroup.TMOBILE)
                else -> "24 GHz mmWave (n258)" to listOf(CarrierGroup.TMOBILE, CarrierGroup.ATT)
            }
            return SpectrumResolution(
                rat = rat, arfcn = arfcn, bandNumber = band, bandLabel = bandLabel,
                downlinkMhz = mhz, subBlockLabel = sub, subBlockCode = "MMWAVE",
                standardRef = stdRef, exclusiveCarrier = null, sharedCandidates = holders,
                note = "5G FR2 mmWave ($sub) active among Big-3 physical MNOs."
            )
        }

        return SpectrumResolution(
            rat = rat, arfcn = arfcn, bandNumber = band, bandLabel = bandLabel,
            downlinkMhz = mhz, subBlockLabel = "$bandLabel (${formatMhz(mhz)} MHz DL)",
            standardRef = stdRef, exclusiveCarrier = null,
            sharedCandidates = listOf(CarrierGroup.VERIZON, CarrierGroup.ATT, CarrierGroup.TMOBILE),
            note = "Shared Big-3 spectrum at ${formatMhz(mhz)} MHz DL."
        )
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    private fun fcc600Block(mhz: Double): String {
        val idx = ((mhz - 617.0) / 5.0).toInt().coerceIn(0, 6)
        val letter = ('A' + idx)
        val low = 617 + idx * 5
        return "Block $letter ($low–${low + 5} MHz)"
    }

    private fun inferNrBand(mhz: Double?, reportedBands: List<Int>): Int? {
        if (reportedBands.isNotEmpty()) return reportedBands.first()
        if (mhz == null) return null
        return when {
            mhz in 617.0..652.0 -> 71
            mhz in 717.0..728.0 -> 29
            mhz in 729.0..746.0 -> 12
            mhz in 746.0..756.0 -> 13
            mhz in 758.0..768.0 -> 14
            mhz in 859.0..868.999 -> 26
            mhz in 869.0..894.0 -> 5
            mhz in 1525.0..1559.0 -> 255
            mhz in 1930.0..1995.0 -> 25
            mhz in 1995.0..2020.0 -> 70
            mhz in 2110.0..2200.0 -> 66
            mhz in 2350.0..2360.0 -> 30
            mhz in 2483.5..2495.999 -> 53
            mhz in 2496.0..2690.0 -> 41
            mhz in 3550.0..3700.0 -> 48
            mhz in 3300.0..4200.0 -> 77
            mhz in 24250.0..27500.0 -> 258
            mhz in 27500.0..28350.0 -> 261
            mhz in 37000.0..40000.0 -> 260
            else -> null
        }
    }

    private fun round3(value: Double): Double = (value * 1000.0).roundToInt() / 1000.0

    fun formatMhz(mhz: Double?): String =
        if (mhz == null) "—" else String.format(java.util.Locale.US, "%.3f", mhz).trimEnd('0').trimEnd('.')

    fun carrierRatLabel(
        rat: RatType,
        carrierGroup: CarrierGroup,
        bandNumber: Int?,
        downlinkMhz: Double?
    ): String {
        if (rat == RatType.LTE) {
            return if (carrierGroup == CarrierGroup.ATT) {
                val isAtt5GeBand = (downlinkMhz != null && downlinkMhz >= 1900.0) ||
                    bandNumber in setOf(2, 4, 25, 30, 46, 66)
                if (isAtt5GeBand) "5GE" else "LTE"
            } else {
                "LTE"
            }
        }
        if (rat != RatType.NR) return rat.label
        val isUpperMidOrHigh = (downlinkMhz != null && downlinkMhz >= 2496.0) ||
            bandNumber in setOf(41, 48, 77, 78, 257, 258, 260, 261)
        if (!isUpperMidOrHigh) return "5G"
        return when (carrierGroup) {
            CarrierGroup.ATT -> "5G+"
            CarrierGroup.VERIZON -> "5GUW"
            CarrierGroup.TMOBILE -> "5GUC"
            else -> "5G"
        }
    }

    fun bandTierLabel(bandNumber: Int?, downlinkMhz: Double?): String? {
        if (downlinkMhz != null) {
            return when {
                downlinkMhz < 1000.0 -> "Low"
                downlinkMhz < 24000.0 -> "Mid"
                else -> "High"
            }
        }
        return when (bandNumber) {
            null -> null
            5, 12, 13, 14, 17, 26, 28, 29, 71, 850 -> "Low"
            257, 258, 260, 261 -> "High"
            else -> "Mid"
        }
    }

    private val restrictedPlmns = setOf(
        "313-100", "313-110", "313-120", "313-130", "313-140", "312-670", // FirstNet public-safety
        "315-010", // Private CBRS OnGo
        "311-810"  // Southern Linc critical-infrastructure / utility
    )

    fun isRestrictedBand(
        bandNumber: Int?,
        primaryPlmn: String?,
        additionalPlmns: List<String> = emptyList()
    ): Boolean {
        if (bandNumber == 14 || bandNumber == 53 || bandNumber == 254) return true
        if (PlmnRegistry.normalize(primaryPlmn) in restrictedPlmns) return true
        return additionalPlmns.any { PlmnRegistry.normalize(it) in restrictedPlmns }
    }
}
