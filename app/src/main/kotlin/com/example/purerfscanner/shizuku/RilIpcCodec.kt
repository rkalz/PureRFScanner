package com.example.purerfscanner.shizuku

import com.example.purerfscanner.model.RilPhase
import com.example.purerfscanner.rf.PlmnRegistry

data class PhysicalChannelRecord(
    val ratLabel: String,
    val band: Int?,
    val arfcn: Int?,
    val pci: Int?,
    val bandwidthKhz: Int,
    val statusLabel: String
)

data class OperatorPlmnRecord(
    val plmn: String,
    val mcc: String,
    val mnc: String,
    val operatorAlpha: String?
)

data class DecodedScanStatus(
    val isActive: Boolean,
    val discoveredCount: Int,
    val phaseIndex: Int,
    val phaseTotal: Int,
    val elapsedSeconds: Int,
    val discoveredPlmns: List<String>,
    val activeStageLabel: String,
    val statusMessage: String
)

/**
 * Shared IPC wire codec between the privileged Shizuku `UserService` (`UID 2000`) and app process.
 */
object RilIpcCodec {

    fun encodeScanStatus(
        isActive: Boolean,
        discoveredCount: Int,
        phaseIndex: Int,
        phaseTotal: Int = RilPhase.TOTAL_COUNT,
        elapsedSeconds: Int,
        discoveredPlmns: Collection<String>,
        stageLabel: String,
        statusMessage: String
    ): String {
        val state = if (isActive) "ACTIVE" else "IDLE"
        val plmnCsv = discoveredPlmns.joinToString(",")
        val safeStage = stageLabel.replace('|', '/').trim()
        val safeMsg = statusMessage.trim()
        return "$state|$discoveredCount|$phaseIndex|$phaseTotal|$elapsedSeconds|$plmnCsv|$safeStage|$safeMsg"
    }

    fun decodeScanStatus(raw: String, fallbackMessage: String = ""): DecodedScanStatus {
        val parts = raw.split('|', limit = 8)
        val plmns = parts.getOrNull(5).orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return DecodedScanStatus(
            isActive = parts.getOrNull(0) == "ACTIVE",
            discoveredCount = parts.getOrNull(1)?.toIntOrNull() ?: 0,
            phaseIndex = parts.getOrNull(2)?.toIntOrNull() ?: 1,
            phaseTotal = parts.getOrNull(3)?.toIntOrNull() ?: RilPhase.TOTAL_COUNT,
            elapsedSeconds = parts.getOrNull(4)?.toIntOrNull() ?: 0,
            discoveredPlmns = plmns,
            activeStageLabel = parts.getOrNull(6).orEmpty(),
            statusMessage = parts.getOrNull(7).orEmpty().ifBlank { fallbackMessage }
        )
    }

    fun encodeOperatorRecord(plmn: String, alphaLong: String, alphaShort: String): String {
        val safeLong = sanitizeField(alphaLong)
        val safeShort = sanitizeField(alphaShort)
        return "$plmn|$safeLong|$safeShort"
    }

    fun decodeOperatorsPayload(payload: String): List<OperatorPlmnRecord> {
        if (payload.isBlank()) return emptyList()
        return payload.split(';').mapNotNull { entry ->
            val cols = entry.split('|')
            val normPlmn = PlmnRegistry.normalize(cols.getOrNull(0)) ?: return@mapNotNull null
            val parts = normPlmn.split('-')
            if (parts.size != 2) return@mapNotNull null
            val alpha = cols.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                ?: cols.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
            OperatorPlmnRecord(
                plmn = normPlmn,
                mcc = parts[0],
                mnc = parts[1],
                operatorAlpha = alpha
            )
        }
    }

    fun encodePhysicalChannelToken(
        rat: String,
        band: String,
        channel: String,
        pci: String,
        bandwidthKhz: Int,
        status: String
    ): String = "${sanitizeField(rat)}|${sanitizeField(band)}|${sanitizeField(channel)}|${sanitizeField(pci)}|$bandwidthKhz|${sanitizeField(status)}"

    fun decodePhysicalChannels(summary: String): List<PhysicalChannelRecord> {
        if (summary.isBlank()) return emptyList()
        return summary.split(';').mapNotNull { item ->
            val cols = item.split('|')
            if (cols.size < 6) return@mapNotNull null
            val bw = cols[4].toIntOrNull() ?: return@mapNotNull null
            PhysicalChannelRecord(
                ratLabel = cols[0],
                band = cols[1].toIntOrNull()?.takeIf { it > 0 },
                arfcn = cols[2].toIntOrNull()?.takeIf { it > 0 },
                pci = cols[3].toIntOrNull()?.takeIf { it in 0..1007 },
                bandwidthKhz = bw,
                statusLabel = cols[5]
            )
        }
    }

    private fun sanitizeField(value: String): String =
        value.replace('|', ' ').replace(';', ' ').trim()
}
