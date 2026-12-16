package com.example.purerfscanner.shizuku

import android.telephony.AccessNetworkConstants
import android.telephony.RadioAccessSpecifier
import com.example.purerfscanner.model.RilPhase
import com.example.purerfscanner.rf.RfResourceTables
import com.example.purerfscanner.rf.RfResourceTables.nullIfDash

enum class RilAccessRat(val androidAccessNetworkType: Int) {
    EUTRAN(AccessNetworkConstants.AccessNetworkType.EUTRAN),
    NGRAN(AccessNetworkConstants.AccessNetworkType.NGRAN)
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
    fun toRadioAccessSpecifiers(): Array<RadioAccessSpecifier> = arrayOf(
        RadioAccessSpecifier(
            accessRat.androidAccessNetworkType,
            bands.toIntArray(),
            channels.toIntArray()
        )
    )
}

/**
 * Loads the 5-phase hardware RIL sweep DAG from `rf/ril_stages.tsv`.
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
}
