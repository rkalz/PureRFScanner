package com.example.purerfscanner.rf

import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.rf.RfResourceTables.nullIfDash

internal data class EutranBandRow(
    val band: Int,
    val fDlLowMhz: Double,
    val nOffsDl: Int,
    val nStart: Int,
    val nEnd: Int,
    val isNtn: Boolean,
    val isAtt5Ge: Boolean
)

internal data class NrBandRow(
    val band: Int,
    val minMhz: Double,
    val maxMhz: Double,
    val normalizeFrom: Set<Int>,
    val preferIfPresent: List<Int>,
    val isNtn: Boolean,
    val isUpperMidOrHigh: Boolean
)

internal data class SpectrumRuleRow(
    val ratScope: String,
    val allowedBands: Set<Int>?,
    val excludedBand: Int?,
    val minMhz: Double,
    val maxMhz: Double,
    val minArfcn: Int,
    val fallbackBand: Int?,
    val labelOverride: String?,
    val subBlockTemplate: String,
    val subBlockCodeTemplate: String,
    val stdRefOverride: String?,
    val exclusiveCarrier: CarrierGroup?,
    val sharedCandidates: List<CarrierGroup>,
    val noteTemplate: String
)

/**
 * Lazy loaders and derived band indexes for 3GPP E-UTRA, 3GPP NR, and US spectrum allocation TSV tables.
 */
internal object SpectrumCatalog {

    val lteBands: List<EutranBandRow> by lazy {
        RfResourceTables.readTsv("rf/eutra_bands.tsv", expectedMinCols = 7).map { c ->
            EutranBandRow(
                band = c[0].toInt(),
                fDlLowMhz = c[1].toDouble(),
                nOffsDl = c[2].toInt(),
                nStart = c[3].toInt(),
                nEnd = c[4].toInt(),
                isNtn = c[5].toBooleanStrict(),
                isAtt5Ge = c[6].toBooleanStrict()
            )
        }
    }

    val nrBands: List<NrBandRow> by lazy {
        RfResourceTables.readTsv("rf/nr_bands.tsv", expectedMinCols = 7).map { c ->
            NrBandRow(
                band = c[0].toInt(),
                minMhz = c[1].toDouble(),
                maxMhz = c[2].toDouble(),
                normalizeFrom = c[3].nullIfDash()?.split(',')?.map { it.trim().toInt() }?.toSet().orEmpty(),
                preferIfPresent = c[4].nullIfDash()?.split(',')?.map { it.trim().toInt() }.orEmpty(),
                isNtn = c[5].toBooleanStrict(),
                isUpperMidOrHigh = c[6].toBooleanStrict()
            )
        }
    }

    val spectrumRules: List<SpectrumRuleRow> by lazy {
        RfResourceTables.readTsv("rf/us_spectrum_rules.tsv", expectedMinCols = 13).map { c ->
            val bandSpec = c[1]
            val allowed = if (bandSpec == "*" || bandSpec.startsWith("!")) {
                null
            } else {
                bandSpec.split(',').map { it.trim().toInt() }.toSet()
            }
            val excluded = if (bandSpec.startsWith("!")) bandSpec.drop(1).toInt() else null
            SpectrumRuleRow(
                ratScope = c[0],
                allowedBands = allowed,
                excludedBand = excluded,
                minMhz = c[2].toDouble(),
                maxMhz = c[3].toDouble(),
                minArfcn = c[4].toInt(),
                fallbackBand = c[5].nullIfDash()?.toInt(),
                labelOverride = c[6].nullIfDash(),
                subBlockTemplate = c[7],
                subBlockCodeTemplate = c[8].nullIfDash().orEmpty(),
                stdRefOverride = c[9].nullIfDash(),
                exclusiveCarrier = c[10].nullIfDash()?.let(CarrierGroup::valueOf),
                sharedCandidates = c[11].nullIfDash()
                    ?.split(',')
                    ?.map { CarrierGroup.valueOf(it.trim()) }
                    .orEmpty(),
                noteTemplate = c[12]
            )
        }
    }

    val lteNtnBandNumbers: Set<Int> by lazy {
        lteBands.filter { it.isNtn && it.band >= 250 }.map { it.band }.toSet()
    }

    val att5GeBands: Set<Int> by lazy {
        lteBands.filter { it.isAtt5Ge }.map { it.band }.toSet()
    }

    val nrNtnBandNumbers: Set<Int> by lazy {
        nrBands.filter { it.isNtn }.map { it.band }.toSet()
    }

    val nrUpperMidOrHighBands: Set<Int> by lazy {
        nrBands.filter { it.isUpperMidOrHigh }.map { it.band }.toSet()
    }
}
