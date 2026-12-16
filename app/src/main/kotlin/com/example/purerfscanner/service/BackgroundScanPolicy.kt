package com.example.purerfscanner.service

import com.example.purerfscanner.model.ResolvedAntennaCell
import com.example.purerfscanner.model.RilPhase
import com.example.purerfscanner.ui.groupAndSortAntennae

/**
 * Pure background scan eligibility policy and notification text formatter.
 *
 * Enforces that ONLY manual single-shot scans initiated while the app is open may finish
 * in the background; Continuous Mode (`continuousScanEnabled == true`) is never permitted
 * to run in the background.
 */
object BackgroundScanPolicy {

    fun canContinueInBackground(
        continuousScanEnabled: Boolean,
        manualSweepInitiatedInForeground: Boolean,
        isScanRunningOrBinding: Boolean
    ): Boolean = !continuousScanEnabled && manualSweepInitiatedInForeground && isScanRunningOrBinding

    fun formatProgressNotification(
        phaseIndex: Int,
        phaseTotal: Int,
        stageLabel: String,
        stageRemainingSeconds: Int,
        discoveredCount: Int
    ): Pair<String, String> {
        val total = phaseTotal.coerceAtLeast(RilPhase.TOTAL_COUNT)
        val phase = phaseIndex.coerceIn(1, total)
        val title = "Scanning RF Spectrum · Phase $phase/$total"
        val cleanStage = stageLabel.trim().ifEmpty { "Sweeping enabled bands..." }
        val parts = buildList {
            add(cleanStage)
            if (stageRemainingSeconds > 0) add("${stageRemainingSeconds}s left")
            if (discoveredCount > 0) {
                add("$discoveredCount ${if (discoveredCount == 1) "band" else "bands"}")
            }
        }
        return title to parts.joinToString(" · ")
    }

    fun formatCompletionNotification(
        cells: List<ResolvedAntennaCell>,
        elapsedSeconds: Int
    ): Pair<String, String> {
        if (cells.isEmpty()) {
            return "RF Scan Complete · No towers detected" to
                "Tap to review SIM and Location settings."
        }
        val countLabel = "${cells.size} ${if (cells.size == 1) "band / tower" else "bands / towers"}"
        val title = "RF Scan Complete · $countLabel"

        val groups = groupAndSortAntennae(cells)
        val concreteNames = groups
            .filter { it.carrierGroup.isConcreteOperator }
            .map { it.displayName }
        val operatorSummary = when {
            concreteNames.isNotEmpty() -> concreteNames.joinToString(", ")
            else -> groups.joinToString(", ") { it.displayName }
        }
        val durationSuffix = if (elapsedSeconds > 0) " · ${elapsedSeconds}s" else ""
        return title to "$operatorSummary$durationSuffix"
    }
}
