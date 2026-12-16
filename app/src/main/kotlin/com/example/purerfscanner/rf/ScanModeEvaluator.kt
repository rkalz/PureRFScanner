package com.example.purerfscanner.rf

import android.telephony.TelephonyManager
import com.example.purerfscanner.model.NetworkSelectionState
import com.example.purerfscanner.model.ScanModeAssessment
import com.example.purerfscanner.model.ScanModeReadiness
import com.example.purerfscanner.model.SimSubscriptionSnapshot

/**
 * Evaluates whether the device's SIM subscriptions are in the right scan mode based on
 * Android's "Automatically select network" (TelephonyManager.getNetworkSelectionMode / ServiceState.isManualSelection).
 *
 * RF Baseband Principle:
 * - When Auto Network Select is ON (NETWORK_SELECTION_MODE_AUTO), the baseband restricts neighbor
 *   measurements to frequencies advertised in the serving carrier's SIB4/SIB5 neighbor list,
 *   which hides foreign carriers' towers.
 * - When Auto Network Select is OFF (NETWORK_SELECTION_MODE_MANUAL), the baseband unlocks wide
 *   multi-carrier band sweeping and decodes foreign SIB1 PLMNs. On a Dual-SIM phone, keeping one
 *   SIM on AUTO (for uninterrupted data) and toggling the second SIM to MANUAL is the optimal
 *   all-carrier RF scan configuration.
 */
object ScanModeEvaluator {

    fun mapAndroidSelectionMode(
        telephonySelectionMode: Int,
        serviceStateIsManual: Boolean?
    ): NetworkSelectionState {
        return when (telephonySelectionMode) {
            TelephonyManager.NETWORK_SELECTION_MODE_MANUAL -> NetworkSelectionState.MANUAL
            TelephonyManager.NETWORK_SELECTION_MODE_AUTO -> {
                if (serviceStateIsManual == true) NetworkSelectionState.MANUAL else NetworkSelectionState.AUTO
            }
            else -> when (serviceStateIsManual) {
                true -> NetworkSelectionState.MANUAL
                false -> NetworkSelectionState.AUTO
                null -> NetworkSelectionState.UNKNOWN
            }
        }
    }

    fun evaluate(subscriptions: List<SimSubscriptionSnapshot>): ScanModeAssessment {
        if (subscriptions.isEmpty()) {
            return ScanModeAssessment(
                readiness = ScanModeReadiness.UNKNOWN_MODE,
                headline = "Awaiting Baseband Subscription State",
                detail = "Grant radio permissions so Pure-RF Scanner can check 'Automatically select network' mode across SIM slots.",
                recommendedSubIdForSettings = null
            )
        }

        val manualSubs = subscriptions.filter { it.selectionState == NetworkSelectionState.MANUAL }
        val autoSubs = subscriptions.filter { it.selectionState == NetworkSelectionState.AUTO }

        return when {
            manualSubs.isNotEmpty() && autoSubs.isNotEmpty() -> {
                val manualLabels = manualSubs.joinToString { "SIM ${it.simSlotIndex + 1} (${it.simCarrierName})" }
                val autoLabels = autoSubs.joinToString { "SIM ${it.simSlotIndex + 1} (${it.simCarrierName})" }
                ScanModeAssessment(
                    readiness = ScanModeReadiness.OPTIMAL_HYBRID_DUAL_SIM,
                    headline = "Right Scan Mode Active (Dual-SIM Hybrid Sweep)",
                    detail = "$manualLabels has Auto Network Select OFF (Manual) for wide all-carrier band & SIB1 sweeping, while $autoLabels stays on Auto Select to keep live voice/data active.",
                    recommendedSubIdForSettings = manualSubs.first().subscriptionId
                )
            }
            manualSubs.isNotEmpty() -> {
                val manualLabels = manualSubs.joinToString { "SIM ${it.simSlotIndex + 1} (${it.simCarrierName})" }
                ScanModeAssessment(
                    readiness = ScanModeReadiness.OPTIMAL_MANUAL_SWEEP,
                    headline = "Right Scan Mode Active (Manual Multi-Carrier Sweep)",
                    detail = "$manualLabels has Auto Network Select OFF (Manual). Full multi-carrier channel & SIB1 discovery is unlocked. Re-enable Auto Network Select when finished scanning to restore automatic roaming/reselection.",
                    recommendedSubIdForSettings = manualSubs.first().subscriptionId
                )
            }
            autoSubs.isNotEmpty() -> {
                // Recommend toggling the secondary SIM if Dual-SIM, otherwise SIM 1
                val targetSub = subscriptions.last()
                val simList = autoSubs.joinToString { "SIM ${it.simSlotIndex + 1}" }
                val tipTarget = if (subscriptions.size > 1) {
                    "SIM ${targetSub.simSlotIndex + 1} (${targetSub.simCarrierName})"
                } else {
                    "SIM ${targetSub.simSlotIndex + 1}"
                }
                ScanModeAssessment(
                    readiness = ScanModeReadiness.RESTRICTED_AUTO_SELECT,
                    headline = "Restricted Scan Mode — Auto Network Select is ON ($simList)",
                    detail = "When 'Automatically select network' is ON, the modem only scans channels in your home carrier's SIB neighbor list—hiding foreign carriers. Turn Auto Network Select OFF on $tipTarget to unlock full all-carrier scanning.",
                    recommendedSubIdForSettings = targetSub.subscriptionId
                )
            }
            else -> ScanModeAssessment(
                readiness = ScanModeReadiness.UNKNOWN_MODE,
                headline = "Network Selection Mode Unavailable",
                detail = "Modem did not report Auto vs. Manual network selection state (check that a SIM is active and Airplane Mode is OFF).",
                recommendedSubIdForSettings = subscriptions.firstOrNull()?.subscriptionId
            )
        }
    }
}
