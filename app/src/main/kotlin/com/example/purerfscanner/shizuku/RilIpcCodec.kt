package com.example.purerfscanner.shizuku

import com.example.purerfscanner.model.RatType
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
    val stageRemainingSeconds: Int,
    val allowedRatsBySub: Map<Int, Set<RatType>>,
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
        stageRemainingSeconds: Int = 0,
        allowedRatsBySub: Map<Int, Set<RatType>> = emptyMap(),
        discoveredPlmns: Collection<String>,
        stageLabel: String,
        statusMessage: String
    ): String {
        val state = if (isActive) "ACTIVE" else "IDLE"
        val plmnCsv = discoveredPlmns.joinToString(",")
        val allowedWire = encodeAllowedRatsMap(allowedRatsBySub)
        val safeStage = stageLabel.replace('|', '/').trim()
        val safeMsg = statusMessage.trim()
        return "$state|$discoveredCount|$phaseIndex|$phaseTotal|$elapsedSeconds|$stageRemainingSeconds|$allowedWire|$plmnCsv|$safeStage|$safeMsg"
    }

    fun decodeScanStatus(raw: String, fallbackMessage: String = ""): DecodedScanStatus {
        val parts = raw.split('|', limit = 10)
        if (parts.size >= 10) {
            val plmns = parts[7].split(',').map { it.trim() }.filter { it.isNotEmpty() }
            return DecodedScanStatus(
                isActive = parts[0] == "ACTIVE",
                discoveredCount = parts[1].toIntOrNull() ?: 0,
                phaseIndex = parts[2].toIntOrNull() ?: 1,
                phaseTotal = parts[3].toIntOrNull() ?: RilPhase.TOTAL_COUNT,
                elapsedSeconds = parts[4].toIntOrNull() ?: 0,
                stageRemainingSeconds = parts[5].toIntOrNull()?.coerceAtLeast(0) ?: 0,
                allowedRatsBySub = decodeAllowedRatsMap(parts[6]),
                discoveredPlmns = plmns,
                activeStageLabel = parts[8],
                statusMessage = parts[9].ifBlank { fallbackMessage }
            )
        }
        val legacyPlmns = parts.getOrNull(5).orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
        return DecodedScanStatus(
            isActive = parts.getOrNull(0) == "ACTIVE",
            discoveredCount = parts.getOrNull(1)?.toIntOrNull() ?: 0,
            phaseIndex = parts.getOrNull(2)?.toIntOrNull() ?: 1,
            phaseTotal = parts.getOrNull(3)?.toIntOrNull() ?: RilPhase.TOTAL_COUNT,
            elapsedSeconds = parts.getOrNull(4)?.toIntOrNull() ?: 0,
            stageRemainingSeconds = 0,
            allowedRatsBySub = emptyMap(),
            discoveredPlmns = legacyPlmns,
            activeStageLabel = parts.getOrNull(6).orEmpty(),
            statusMessage = parts.getOrNull(7).orEmpty().ifBlank { fallbackMessage }
        )
    }

    fun encodeAllowedRatsMap(map: Map<Int, Set<RatType>>): String {
        if (map.isEmpty()) return ""
        return map.entries.joinToString(";") { (subId, rats) ->
            "$subId=${rats.joinToString(",") { it.name }}"
        }
    }

    fun decodeAllowedRatsMap(raw: String): Map<Int, Set<RatType>> {
        if (raw.isBlank()) return emptyMap()
        return buildMap {
            for (entry in raw.split(';')) {
                val eq = entry.indexOf('=')
                if (eq <= 0) continue
                val subId = entry.substring(0, eq).trim().toIntOrNull() ?: continue
                val rats = entry.substring(eq + 1)
                    .split(',')
                    .mapNotNull { token -> runCatching { RatType.valueOf(token.trim()) }.getOrNull() }
                    .toSet()
                if (rats.isNotEmpty()) put(subId, rats)
            }
        }
    }

    fun encodeOperatorRecord(plmn: String, alphaLong: String, alphaShort: String): String =
        "$plmn|${sanitizeField(alphaLong)}|${sanitizeField(alphaShort)}"

    fun decodeOperatorsPayload(payload: String): List<OperatorPlmnRecord> {
        if (payload.isBlank()) return emptyList()
        return payload.split(';').mapNotNull { entry ->
            val cols = entry.split('|')
            val normPlmn = PlmnRegistry.normalize(cols.getOrNull(0)) ?: return@mapNotNull null
            val parts = normPlmn.split('-')
            if (parts.size != 2) return@mapNotNull null
            val alpha = cols.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                ?: cols.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
            OperatorPlmnRecord(normPlmn, parts[0], parts[1], alpha)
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
