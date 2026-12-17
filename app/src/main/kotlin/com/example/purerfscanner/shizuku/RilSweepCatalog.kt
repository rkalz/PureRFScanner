package com.example.purerfscanner.shizuku

import android.telephony.AccessNetworkConstants
import android.telephony.RadioAccessSpecifier
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RilPhase
import com.example.purerfscanner.rf.PreferredNetworkFilter
import com.example.purerfscanner.rf.RfResourceTables
import com.example.purerfscanner.rf.RfResourceTables.nullIfDash
import com.example.purerfscanner.rf.SpectrumCatalog
import com.example.purerfscanner.rf.SpectrumMath

enum class RilAccessRat(
    val androidAccessNetworkType: Int,
    val ratType: RatType
) {
    EUTRAN(AccessNetworkConstants.AccessNetworkType.EUTRAN, RatType.LTE),
    NGRAN(AccessNetworkConstants.AccessNetworkType.NGRAN, RatType.NR)
}

data class RilStage(
    val id: String,
    val shortTag: String,
    val phase: RilPhase,
    val accessRat: RilAccessRat,
    val bands: List<Int>,
    val channels: List<Int>,
    val dwellSec: Int,
    val onCompleteId: String?,
    val onErrorId: String?,
    val label: String,
    val maxSearchSec: Int = 60
) {
    /**
     * Builds AOSP-compliant [RadioAccessSpecifier] entries (`<= 8` specifiers, `<= 32` total channels).
     * When a pinpoint channel stage spans multiple 3GPP bands, channels are partitioned per band so
     * every specifier contains a single band and strictly valid EARFCNs/NR-ARFCNs for that band.
     */
    fun toRadioAccessSpecifiers(): Array<RadioAccessSpecifier> {
        if (channels.isEmpty() || bands.size <= 1) {
            return arrayOf(
                RadioAccessSpecifier(
                    accessRat.androidAccessNetworkType,
                    bands.toIntArray(),
                    channels.toIntArray()
                )
            )
        }
        val channelsByBand = LinkedHashMap<Int, MutableList<Int>>()
        for (b in bands) channelsByBand[b] = ArrayList()
        for (ch in channels) {
            val matchedBand = matchDeclaredBandForChannel(ch, channelsByBand.keys)
            if (matchedBand != null) {
                channelsByBand.getValue(matchedBand).add(ch)
            }
        }
        val grouped = channelsByBand.entries
            .filter { it.value.isNotEmpty() }
            .map { (band, chList) ->
                RadioAccessSpecifier(
                    accessRat.androidAccessNetworkType,
                    intArrayOf(band),
                    chList.distinct().toIntArray()
                )
            }
        return if (grouped.isNotEmpty()) {
            grouped.toTypedArray()
        } else {
            arrayOf(
                RadioAccessSpecifier(
                    accessRat.androidAccessNetworkType,
                    bands.toIntArray(),
                    channels.toIntArray()
                )
            )
        }
    }

    internal fun matchDeclaredBandForChannel(channel: Int, allowedBands: Set<Int> = bands.toSet()): Int? =
        when (accessRat) {
            RilAccessRat.EUTRAN -> SpectrumCatalog.lteBands
                .firstOrNull { it.band in allowedBands && channel in it.nStart..it.nEnd }
                ?.band
            RilAccessRat.NGRAN -> {
                val mhz = SpectrumMath.nrArfcnToMhz(channel)
                if (mhz == null) {
                    null
                } else {
                    SpectrumCatalog.nrBands
                        .firstOrNull { it.band in allowedBands && mhz in it.minMhz..it.maxMhz }
                        ?.band
                }
            }
        }

    fun downlinkMhzRanges(): List<ClosedFloatingPointRange<Double>> {
        if (channels.isNotEmpty()) {
            val channelMhz = channels.mapNotNull { ch ->
                when (accessRat) {
                    RilAccessRat.EUTRAN -> SpectrumMath.earfcnToBandAndMhz(ch)?.second
                    RilAccessRat.NGRAN -> SpectrumMath.nrArfcnToMhz(ch)
                }
            }
            if (channelMhz.isNotEmpty()) {
                return channelMhz.map { mhz ->
                    (mhz - 2.5).coerceAtLeast(1.0)..(mhz + 2.5)
                }
            }
        }
        return bands.mapNotNull { band ->
            SpectrumMath.bandDownlinkMhzRange(accessRat.ratType, band)
        }
    }
}

/**
 * Loads the 5-phase hardware RIL sweep DAG from `rf/ril_stages.tsv` and resolves stage transitions
 * filtered against the OS-allowed `RatType` set.
 */
object RilSweepCatalog {

    val stages: Map<String, RilStage> by lazy {
        RfResourceTables.readTsv("rf/ril_stages.tsv", expectedMinCols = 10)
            .map { c ->
                RilStage(
                    id = c[0],
                    shortTag = c[1],
                    phase = RilPhase.valueOf(c[2]),
                    accessRat = RilAccessRat.valueOf(c[3]),
                    bands = c[4].split(',').map { it.trim().toInt() },
                    channels = c[5].nullIfDash()?.split(',')?.map { it.trim().toInt() }.orEmpty(),
                    dwellSec = c[6].toInt(),
                    onCompleteId = c[7].nullIfDash(),
                    onErrorId = c[8].nullIfDash(),
                    label = c[9]
                )
            }
            .associateBy { it.id }
    }

    val entryStage: RilStage
        get() = stages.values.first()

    fun resolveStageByLabelOrId(token: String?): RilStage? {
        val cleaned = token?.trim()
            ?.removePrefix("Modem busy · Retrying ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        return stages[cleaned] ?: stages.values.firstOrNull { it.label.equals(cleaned, ignoreCase = true) }
    }

    fun firstEnabledStage(allowedRats: Set<RatType> = PreferredNetworkFilter.ALL_RATS): RilStage? =
        nextEnabledStage(entryStage.id, allowedRats)

    fun nextEnabledStage(
        startId: String?,
        allowedRats: Set<RatType> = PreferredNetworkFilter.ALL_RATS
    ): RilStage? {
        if (startId.isNullOrEmpty()) return null
        val visited = HashSet<String>()
        var curr = stages[startId]
        while (curr != null && visited.add(curr.id)) {
            if (curr.accessRat.ratType in allowedRats) return curr
            curr = curr.onCompleteId?.let(stages::get)
        }
        return null
    }
}
