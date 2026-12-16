package com.example.purerfscanner.rf

import android.telephony.TelephonyManager
import com.example.purerfscanner.model.NetworkSelectionState
import com.example.purerfscanner.model.ScanModeAssessment
import com.example.purerfscanner.model.ScanModeReadiness
import com.example.purerfscanner.model.SimSubscriptionSnapshot

/**
 * Evaluates whether active SIM slots are in Auto vs. Manual network selection mode.
 */
object ScanModeEvaluator {

    fun mapAndroidSelectionMode(
        telephonySelectionMode: Int,
        serviceStateIsManual: Boolean?
    ): NetworkSelectionState = when (telephonySelectionMode) {
        TelephonyManager.NETWORK_SELECTION_MODE_MANUAL -> NetworkSelectionState.MANUAL
        TelephonyManager.NETWORK_SELECTION_MODE_AUTO ->
            if (serviceStateIsManual == true) NetworkSelectionState.MANUAL else NetworkSelectionState.AUTO
        else -> when (serviceStateIsManual) {
            true -> NetworkSelectionState.MANUAL
            false -> NetworkSelectionState.AUTO
            null -> NetworkSelectionState.UNKNOWN
        }
    }

    fun evaluate(subscriptions: List<SimSubscriptionSnapshot>): ScanModeAssessment {
        if (subscriptions.isEmpty()) {
            return ScanModeAssessment(
                readiness = ScanModeReadiness.UNKNOWN_MODE,
                headline = "Awaiting SIM State",
                detail = "Grant radio permissions to read SIM network selection mode.",
                recommendedSubIdForSettings = null
            )
        }

        val manualSubs = subscriptions.filter { it.selectionState == NetworkSelectionState.MANUAL }
        val autoSubs = subscriptions.filter { it.selectionState == NetworkSelectionState.AUTO }

        return when {
            manualSubs.isNotEmpty() && autoSubs.isNotEmpty() -> {
                val manual = manualSubs.joinToString { formatSim(it) }
                val auto = autoSubs.joinToString { formatSim(it) }
                ScanModeAssessment(
                    readiness = ScanModeReadiness.OPTIMAL_HYBRID_DUAL_SIM,
                    headline = "Dual-SIM Hybrid Sweep Ready",
                    detail = "$manual: Manual (wide sweep) · $auto: Auto (live data).",
                    recommendedSubIdForSettings = manualSubs.first().subscriptionId
                )
            }
            manualSubs.isNotEmpty() -> {
                val manual = manualSubs.joinToString { formatSim(it) }
                ScanModeAssessment(
                    readiness = ScanModeReadiness.OPTIMAL_MANUAL_SWEEP,
                    headline = "Manual Multi-Carrier Sweep Active",
                    detail = "$manual is on Manual select. Restore Auto Select after scanning.",
                    recommendedSubIdForSettings = manualSubs.first().subscriptionId
                )
            }
            autoSubs.isNotEmpty() -> {
                val target = subscriptions.last()
                val simList = autoSubs.joinToString { "SIM ${it.simSlotIndex + 1}" }
                val tipTarget = if (subscriptions.size > 1) formatSim(target) else "SIM ${target.simSlotIndex + 1}"
                ScanModeAssessment(
                    readiness = ScanModeReadiness.RESTRICTED_AUTO_SELECT,
                    headline = "Auto Network Select ON ($simList)",
                    detail = "Modem neighbors are limited to home carrier SIB lists. Switch $tipTarget to Manual for unprivileged wide scans.",
                    recommendedSubIdForSettings = target.subscriptionId
                )
            }
            else -> ScanModeAssessment(
                readiness = ScanModeReadiness.UNKNOWN_MODE,
                headline = "Selection Mode Unavailable",
                detail = "Check active SIM status and Airplane Mode.",
                recommendedSubIdForSettings = subscriptions.firstOrNull()?.subscriptionId
            )
        }
    }

    private fun formatSim(sub: SimSubscriptionSnapshot): String =
        "SIM ${sub.simSlotIndex + 1} (${sub.simCarrierName})"
}
