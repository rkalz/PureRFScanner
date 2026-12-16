package com.example.purerfscanner.rf

import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.SpectrumResolution
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 3GPP Frequency & Post-2026 Physical Infrastructure Spectrum Math Engine.
 */
object SpectrumMath {

    fun nrArfcnToMhz(nrarfcn: Int): Double? = when (nrarfcn) {
        in 0..599999 -> round3(0.005 * nrarfcn)
        in 600000..2016666 -> round3(3000.0 + 0.015 * (nrarfcn - 600000))
        in 2016667..3279165 -> round3(24250.08 + 0.060 * (nrarfcn - 2016667))
        else -> null
    }

    fun earfcnToBandAndMhz(earfcn: Int): Pair<Int, Double>? {
        val row = SpectrumCatalog.lteBands.firstOrNull { earfcn in it.nStart..it.nEnd } ?: return null
        return row.band to round3(row.fDlLowMhz + 0.1 * (earfcn - row.nOffsDl))
    }

    fun bandDownlinkMhzRange(rat: RatType, band: Int): ClosedFloatingPointRange<Double>? = when (rat) {
        RatType.LTE -> {
            val rows = SpectrumCatalog.lteBands.filter { it.band == band }
            if (rows.isEmpty()) {
                null
            } else {
                val low = rows.minOf { it.fDlLowMhz + 0.1 * (it.nStart - it.nOffsDl) }
                val high = rows.maxOf { it.fDlLowMhz + 0.1 * (it.nEnd - it.nOffsDl) }
                round3(low)..round3(high.coerceAtLeast(low))
            }
        }
        RatType.NR -> SpectrumCatalog.nrBands.firstOrNull { it.band == band }?.let { row ->
            row.minMhz..row.maxMhz.coerceAtLeast(row.minMhz)
        }
        else -> null
    }

    fun isNbIotNtnChannel(earfcn: Int?, reportedBands: List<Int>): Boolean =
        reportedBands.any { it in SpectrumCatalog.lteNtnBandNumbers } ||
            (earfcn != null && SpectrumCatalog.lteBands.any { it.isNtn && earfcn in it.nStart..it.nEnd })

    fun isNrNtnChannel(nrarfcn: Int?, reportedBands: List<Int>): Boolean {
        if (reportedBands.any { it in SpectrumCatalog.nrNtnBandNumbers }) return true
        val mhz = nrarfcn?.let(::nrArfcnToMhz) ?: return false
        return inferNrBand(mhz, emptyList()) in SpectrumCatalog.nrNtnBandNumbers
    }

    fun resolve(rat: RatType, arfcn: Int?, reportedBands: List<Int> = emptyList()): SpectrumResolution? {
        if (arfcn == null || arfcn < 0) return null
        return when (rat) {
            RatType.LTE -> resolveChannel(
                rat = RatType.LTE,
                arfcn = arfcn,
                bandAndMhz = earfcnToBandAndMhz(arfcn),
                fallbackBand = reportedBands.firstOrNull(),
                bandPrefix = "B",
                unmappedChannelPrefix = "EARFCN",
                defaultStdRef = "3GPP TS 36.101",
                unmappedLabel = "Unmapped E-UTRA Channel",
                unmappedNote = "EARFCN $arfcn outside standard DL table."
            )
            RatType.NR -> {
                val mhz = nrArfcnToMhz(arfcn)
                val band = inferNrBand(mhz, reportedBands)
                resolveChannel(
                    rat = RatType.NR,
                    arfcn = arfcn,
                    bandAndMhz = if (mhz != null) (band ?: -1) to mhz else null,
                    fallbackBand = band,
                    bandPrefix = "n",
                    unmappedChannelPrefix = "NR-ARFCN",
                    defaultStdRef = "3GPP TS 38.104",
                    unmappedLabel = "Unmapped NR-ARFCN",
                    unmappedNote = "NR-ARFCN $arfcn outside 3GPP TS 38.104 range."
                )
            }
            RatType.WCDMA -> resolveWcdma(arfcn)
            RatType.GSM -> resolveGsm(arfcn)
        }
    }

    private fun resolveChannel(
        rat: RatType,
        arfcn: Int,
        bandAndMhz: Pair<Int, Double>?,
        fallbackBand: Int?,
        bandPrefix: String,
        unmappedChannelPrefix: String,
        defaultStdRef: String,
        unmappedLabel: String,
        unmappedNote: String
    ): SpectrumResolution {
        val mhz = bandAndMhz?.second
        val band = bandAndMhz?.first?.takeIf { it > 0 } ?: fallbackBand
        val defaultLabel = if (band != null) "$bandPrefix$band" else "$unmappedChannelPrefix $arfcn"

        if (mhz == null || (rat == RatType.LTE && band == null)) {
            return SpectrumResolution(
                rat = rat,
                arfcn = arfcn,
                bandNumber = band,
                bandLabel = defaultLabel,
                downlinkMhz = mhz,
                subBlockLabel = unmappedLabel,
                standardRef = defaultStdRef,
                exclusiveCarrier = null,
                sharedCandidates = emptyList(),
                note = unmappedNote
            )
        }
        return applySpectrumRules(rat, arfcn, band, defaultLabel, mhz, defaultStdRef)
    }

    private fun resolveWcdma(uarfcn: Int): SpectrumResolution {
        val (band, mhz) = when (uarfcn) {
            in 9662..9938 -> 2 to round3(uarfcn / 5.0)
            in 4357..4458 -> 5 to round3(uarfcn / 5.0)
            in 1537..1738 -> 4 to round3(1805.0 + uarfcn / 5.0)
            else -> null to null
        }
        val label = if (band != null) "WCDMA B$band" else "UARFCN $uarfcn"
        return if (mhz == null) {
            SpectrumResolution(
                rat = RatType.WCDMA, arfcn = uarfcn, bandNumber = band, bandLabel = label,
                downlinkMhz = null, subBlockLabel = "Legacy WCDMA", standardRef = "3GPP TS 25.101",
                exclusiveCarrier = null, sharedCandidates = emptyList(), note = "Legacy 3G WCDMA channel."
            )
        } else {
            applySpectrumRules(RatType.WCDMA, uarfcn, band, label, mhz, "3GPP TS 25.101")
        }
    }

    private fun resolveGsm(arfcn: Int): SpectrumResolution {
        val (band, mhz) = when (arfcn) {
            in 128..251 -> 850 to round3(869.2 + 0.2 * (arfcn - 128))
            in 512..810 -> 1900 to round3(1930.2 + 0.2 * (arfcn - 512))
            else -> null to null
        }
        val label = when (band) {
            850 -> "GSM 850"
            1900 -> "PCS 1900"
            else -> "ARFCN $arfcn"
        }
        return if (mhz == null) {
            SpectrumResolution(
                rat = RatType.GSM, arfcn = arfcn, bandNumber = band, bandLabel = label,
                downlinkMhz = null, subBlockLabel = "Legacy GSM", standardRef = "3GPP TS 45.005",
                exclusiveCarrier = null, sharedCandidates = emptyList(),
                note = "GSM ARFCN $arfcn outside North American 850/1900 bands."
            )
        } else {
            applySpectrumRules(RatType.GSM, arfcn, band, label, mhz, "3GPP TS 45.005")
        }
    }

    private fun applySpectrumRules(
        rat: RatType,
        arfcn: Int,
        band: Int?,
        defaultBandLabel: String,
        mhz: Double,
        defaultStdRef: String
    ): SpectrumResolution {
        val matched = SpectrumCatalog.spectrumRules.firstOrNull { rule ->
            (rule.ratScope == "ANY" || rule.ratScope == rat.name) &&
                (rule.allowedBands == null || (band != null && band in rule.allowedBands)) &&
                (rule.excludedBand == null || band != rule.excludedBand) &&
                arfcn >= rule.minArfcn &&
                mhz in rule.minMhz..rule.maxMhz
        }

        if (matched == null) {
            return SpectrumResolution(
                rat = rat, arfcn = arfcn, bandNumber = band, bandLabel = defaultBandLabel,
                downlinkMhz = mhz, subBlockLabel = "$defaultBandLabel (${formatMhz(mhz)} MHz DL)",
                standardRef = defaultStdRef, exclusiveCarrier = null,
                sharedCandidates = CarrierGroup.entries.filter { it.isBigThree },
                note = "Shared spectrum at ${formatMhz(mhz)} MHz DL."
            )
        }

        return SpectrumResolution(
            rat = rat,
            arfcn = arfcn,
            bandNumber = band ?: matched.fallbackBand,
            bandLabel = matched.labelOverride ?: defaultBandLabel,
            downlinkMhz = mhz,
            subBlockLabel = expandTemplate(matched.subBlockTemplate, mhz),
            subBlockCode = expandTemplate(matched.subBlockCodeTemplate, mhz),
            standardRef = matched.stdRefOverride ?: defaultStdRef,
            exclusiveCarrier = matched.exclusiveCarrier,
            sharedCandidates = matched.sharedCandidates,
            note = expandTemplate(matched.noteTemplate, mhz)
        )
    }

    private fun expandTemplate(template: String, mhz: Double): String {
        if ('{' !in template) return template
        var out = template
        if ("{FCC_600_BLOCK}" in out) {
            val idx = ((mhz - 617.0) / 5.0).toInt().coerceIn(0, 6)
            val low = 617 + idx * 5
            out = out.replace("{FCC_600_BLOCK}", "Block ${'A' + idx} ($low–${low + 5} MHz)")
        }
        if ("{DOD_LETTER}" in out || "{DOD_3450_LABEL}" in out) {
            val idx = ((mhz - 3450.0) / 10.0).toInt().coerceIn(0, 9)
            val letter = ('A' + idx)
            val low = 3450 + idx * 10
            out = out
                .replace("{DOD_LETTER}", letter.toString())
                .replace("{DOD_3450_LABEL}", "3.45 GHz DoD Block $letter ($low–${low + 10} MHz)")
        }
        if ("{N70_BLOCK}" in out) {
            val block = if (mhz < 2000.0) "n70 PCS H-Block (1995–2000 MHz)" else "n70 AWS-4 DL (2000–2020 MHz)"
            out = out.replace("{N70_BLOCK}", block)
        }
        if ("{CBAND_BLOCK}" in out) {
            val cband = when {
                mhz < 3760.0 -> "3.7 GHz C-Band Block A${((mhz - 3700.0) / 20.0).toInt().coerceIn(0, 2) + 1} (Phase I)"
                mhz < 3800.0 -> "3.7 GHz C-Band Block A${((mhz - 3760.0) / 20.0).toInt().coerceIn(0, 1) + 4} (Phase I)"
                mhz < 3900.0 -> "3.7 GHz C-Band Block B${((mhz - 3800.0) / 20.0).toInt().coerceIn(0, 4) + 1} (Phase II)"
                else -> "3.7 GHz C-Band Block C${((mhz - 3900.0) / 20.0).toInt().coerceIn(0, 3) + 1} (Phase II)"
            }
            out = out.replace("{CBAND_BLOCK}", cband)
        }
        return out
    }

    private fun inferNrBand(mhz: Double?, reportedBands: List<Int>): Int? {
        if (reportedBands.isNotEmpty()) {
            val primary = reportedBands.first()
            if (mhz != null) {
                val overrideRow = SpectrumCatalog.nrBands.firstOrNull { row ->
                    primary in row.normalizeFrom && mhz in row.minMhz..row.maxMhz
                }
                if (overrideRow != null) {
                    return reportedBands.firstOrNull { it in overrideRow.preferIfPresent } ?: overrideRow.band
                }
            }
            return primary
        }
        if (mhz == null) return null
        return SpectrumCatalog.nrBands.firstOrNull { mhz in it.minMhz..it.maxMhz }?.band
    }

    private fun round3(value: Double): Double = (value * 1000.0).roundToInt() / 1000.0

    fun formatMhz(mhz: Double?): String =
        if (mhz == null) "—" else String.format(Locale.US, "%.3f", mhz).trimEnd('0').trimEnd('.')

    fun carrierRatLabel(
        rat: RatType,
        carrierGroup: CarrierGroup,
        bandNumber: Int?,
        downlinkMhz: Double?
    ): String {
        if (rat == RatType.LTE) {
            val isAtt5Ge = carrierGroup == CarrierGroup.ATT &&
                ((downlinkMhz != null && downlinkMhz >= 1900.0) || bandNumber in SpectrumCatalog.att5GeBands)
            return if (isAtt5Ge) "5GE" else "LTE"
        }
        if (rat != RatType.NR) return rat.label
        val isUpperMidOrHigh = (downlinkMhz != null && downlinkMhz >= 2496.0) ||
            bandNumber in SpectrumCatalog.nrUpperMidOrHighBands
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
                else -> "mmWave"
            }
        }
        val b = bandNumber ?: return null
        if (b in SpectrumCatalog.nrUpperMidOrHighBands && b >= 250) return "mmWave"
        val lowBandMaxMhz = SpectrumCatalog.lteBands.firstOrNull { it.band == b }?.fDlLowMhz
            ?: SpectrumCatalog.nrBands.firstOrNull { it.band == b }?.minMhz
        return if (b == 850 || (lowBandMaxMhz != null && lowBandMaxMhz < 1000.0)) "Low" else "Mid"
    }
}
