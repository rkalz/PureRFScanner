package com.example.purerfscanner.ui

import com.example.purerfscanner.rf.PlmnRegistry
import com.example.purerfscanner.rf.SpectrumMath

/**
 * Formats concise plain-text RF & NTN reports for clipboard export.
 */
internal object RfReportFormatter {

    fun format(state: PureRfUiState, versionName: String): String = buildString {
        appendLine("=== Pure-RF Scanner v$versionName ===")
        appendLine("Time: ${state.lastScanTimeFormatted} | Sweep #${state.scanCount} | Cached Channels: ${state.cacheEntries.size}")
        appendLine("Permissions Audit: INTERNET=${state.securityAudit.hasInternetPermission}, GPS=0")
        appendLine("Scan Mode: ${state.scanModeAssessment.readiness.badgeText}")

        val shiz = state.shizuku
        appendLine(
            "Shizuku RIL: ${shiz.state} (UID=${shiz.privilegedUid ?: "—"}, active=${shiz.rilScanActive}, " +
                "phase=${shiz.rilPhaseIndex}/${shiz.rilPhaseTotal}, ${shiz.rilElapsedSeconds}s, rilCells=${shiz.rilDiscoveredCount})"
        )
        appendLine("Status: ${shiz.rilStatusMessage}")
        if (shiz.modemFiDiagnostics.isNotBlank()) {
            appendLine("Diagnostics: ${shiz.modemFiDiagnostics}")
        }

        if (state.subscriptions.isNotEmpty()) {
            appendLine()
            for (sub in state.subscriptions) {
                val ntnTag = if (sub.isUsingNonTerrestrialNetwork) " [NTN]" else ""
                val netLabel = sub.networkPlmn?.let(PlmnRegistry::formatWithOwner) ?: "—"
                val simLabel = sub.simPlmn?.let(PlmnRegistry::formatWithOwner) ?: "—"
                val modeSuffix = if (sub.actualRadioMode.shortCode != sub.dataRatLabel) {
                    " (${sub.actualRadioMode.shortCode})"
                } else {
                    ""
                }
                appendLine(
                    "SIM ${sub.simSlotIndex + 1} (sub=${sub.subscriptionId}): ${sub.networkOperatorName} " +
                        "[net=$netLabel / sim=$simLabel] ${sub.dataRatLabel}$modeSuffix$ntnTag " +
                        "[${sub.selectionState.shortLabel}] ${sub.servingCount}S/${sub.neighborCount}N"
                )
            }
        }

        if (state.allCells.isNotEmpty()) {
            appendLine()
            for (cell in state.allCells) {
                val r = cell.raw
                val inf = cell.inference
                val mhz = SpectrumMath.formatMhz(inf.spectrum?.downlinkMhz)
                val band = inf.spectrum?.bandLabel?.let { " $it" }.orEmpty()
                val sig = r.primaryDbm?.let { "$it dBm" } ?: "—"
                val sinr = r.sinrDb?.let { " | SINR $it dB" }.orEmpty()
                val ntn = if (r.isNtnSatellite) {
                    " | ${r.ntRadioTechnology?.constantName ?: "NT_RADIO_TECHNOLOGY_UNKNOWN"} (${r.ntnSignalStrengthLevel.constantName})"
                } else ""
                val uli = if (r.has5gUliWithoutNr) " | 5G ULI (SIB2, no NR)" else ""
                val ratTag = if (r.has5gUliWithoutNr && r.rat.label == "LTE") "LTE*" else r.rat.label
                appendLine(
                    "[SIM ${r.simSlotIndex + 1}] ${r.connectionRole.label} | $ratTag$band " +
                        "($mhz MHz, ch=${r.arfcn ?: "—"}, pci=${r.pciOrCode ?: "—"}) -> " +
                        "${inf.headlineCarrier} [${inf.tier.shortBadge}] | $sig$sinr$uli$ntn"
                )
                appendLine("  ${inf.reasoning}")
            }
        }
    }.trimEnd()
}
