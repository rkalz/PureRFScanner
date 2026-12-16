package com.example.purerfscanner.shizuku

import android.annotation.SuppressLint
import android.content.Context
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Parcelable
import android.os.Process
import android.telephony.AccessNetworkConstants
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.NetworkScan
import android.telephony.NetworkScanRequest
import android.telephony.RadioAccessSpecifier
import android.telephony.SubscriptionInfo
import androidx.annotation.Keep
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Runs inside Shizuku's privileged process (UID 2000 = com.android.shell, or UID 0 = root).
 *
 * v2.6.0 Android AOSP NTN-Aligned Multi-Constellation Hardware Sweep:
 * - Sweeps all terrestrial MNO bands (AT&T, Verizon, T-Mobile) AND probes 3GPP Non-Terrestrial
 *   Network (NTN) bands across SpaceX Starlink (`B25` PCS G-Block + `n70` AWS-4), Elveo Mobile /
 *   Omnispace & Skylo S-Band (`B23` / `n256`), Skylo L-Band (`B255` / `n255`), and Globalstar
 *   S-Band (`B53` / `n53`), while isolating each NTN band probe with instant error fallbacks.
 * - Reads live Android `SatelliteController` AOSP constants (`SATELLITE_MODEM_STATE_*`,
 *   `NT_RADIO_TECHNOLOGY_*`, `NTN_SIGNAL_STRENGTH_*`, `getSatellitePlmnsForCarrier`) non-blockingly.
 */
@Keep
class PrivilegedRfUserService : IPrivilegedRfService.Stub {

    companion object {
        private const val CALLBACK_SCAN_RESULTS = 1
        private const val CALLBACK_SCAN_ERROR = 2
        private const val CALLBACK_SCAN_COMPLETE = 3
        private const val CALLBACK_RESTRICTED_SCAN_RESULTS = 4
        private const val SCAN_RESULT_KEY = "scanResult"
        private const val INVALID_SCAN_ID = -1
        private const val TOTAL_UNIFIED_PHASES = 5
    }

    @Suppress("unused")
    private var injectedContext: Context? = null
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val diagExecutor = Executors.newSingleThreadExecutor()

    private val callbackThread = HandlerThread("PureRfRilMessenger").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)

    @Volatile
    private var activeScanId: Int = INVALID_SCAN_ID

    @Volatile
    private var activeScanSubId: Int = -1

    @Volatile
    private var stageMap: Map<String, RilStage> = emptyMap()

    @Volatile
    private var activeStageId: String = ""

    @Volatile
    private var activeStageStartedAtMs: Long = 0L

    @Volatile
    private var activeStageCallbacksReceived: Int = 0

    @Volatile
    private var scanActive: Boolean = false

    @Volatile
    private var continuousMode: Boolean = false

    @Volatile
    private var sweepGeneration: Int = 0

    @Volatile
    private var sweepStartedAtMs: Long = 0L

    @Volatile
    private var lastCompletedElapsedSec: Int = 0

    @Volatile
    private var activePhaseNum: Int = 0

    @Volatile
    private var activeStageShortLabel: String = "Idle"

    @Volatile
    private var modemBusyRetryUsedForStage: String = ""

    @Volatile
    private var syncPlmnFallbackRunning: Boolean = false

    @Volatile
    private var shellPermsEnsured: Boolean = false

    @Volatile
    private var shellPermDiag: String = "pending"

    @Volatile
    private var statusHeadline: String = "Ready — Unified MNO + NTN Satellite Sweep"

    private val discoveredCells = ConcurrentHashMap<String, CellInfo>()
    private val discoveredOperators = ConcurrentHashMap<String, String>()
    private val rilTraceLog = CopyOnWriteArrayList<String>()

    @Volatile
    private var lastPhysDumpMs: Long = 0L

    @Volatile
    private var cachedPhysSummary: String = ""

    private val physRefreshInFlight = AtomicBoolean(false)

    @Volatile
    private var lastFiDiagMs: Long = 0L

    @Volatile
    private var cachedFiDiag: String = ""

    private val fiDiagRefreshInFlight = AtomicBoolean(false)

    private val scanMessenger: Messenger = Messenger(
        object : Handler(callbackThread.looper) {
            override fun handleMessage(msg: Message) {
                handleTelephonyScanMessage(msg)
            }
        }
    )

    @Keep
    constructor() : super()

    @Keep
    constructor(context: Context) : super() {
        this.injectedContext = context
    }

    override fun destroy() {
        stopAllCarrierScan()
        runCatching { callbackThread.quitSafely() }
        exitProcess(0)
    }

    override fun getPrivilegedUid(): Int = Process.myUid()

    private fun callerPackageForUid(): String =
        if (Process.myUid() == 0) "com.android.phone" else "com.android.shell"

    @SuppressLint("MissingPermission")
    override fun startAllCarrierScan(subId: Int, ratMode: Int): String {
        stopActiveHardwareScanOnly()
        val gen = ++sweepGeneration
        continuousMode = (ratMode == 1)
        rilTraceLog.clear()
        modemBusyRetryUsedForStage = ""
        syncPlmnFallbackRunning = false
        sweepStartedAtMs = System.currentTimeMillis()
        lastCompletedElapsedSec = 0

        triggerAsyncPhysRefresh()
        triggerAsyncFiDiagRefresh()

        val iTelephony = obtainITelephony()
            ?: return "ERROR: ServiceManager.getService('phone') returned null"

        val resolvedSubId = resolveValidSubId(subId)
        activeScanSubId = resolvedSubId

        val unifiedStages = buildUnifiedAllSpectrumDag()
        stageMap = unifiedStages

        scanActive = true
        activePhaseNum = 1
        activeStageShortLabel = "EMTC_NTN • SpaceX Starlink B25 G-Block"
        statusHeadline = "Phase 1/$TOTAL_UNIFIED_PHASES: Starting NTN First -> Deep 5G NR / LTE Sweep..."
        callbackHandler.post {
            if (sweepGeneration != gen) return@post
            ensureShellLocationGrantsForUnrestrictedScan()
            appendTrace("UnifiedStart(sub=$resolvedSubId,in=$subId,$shellPermDiag)")
            launchDirectBinderStage(iTelephony, resolvedSubId, "p2_starlink_b25_ch", gen)
        }
        return "STARTED: Unified MNO + NTN Hardware Sweep"
    }

    private fun stopActiveHardwareScanOnly() {
        callbackHandler.removeCallbacksAndMessages(null)
        val sid = activeScanId
        val sub = activeScanSubId
        activeScanId = INVALID_SCAN_ID
        scanActive = false
        syncPlmnFallbackRunning = false
        if (sid != INVALID_SCAN_ID) {
            runCatching {
                val iTel = obtainITelephony()
                val stopMethod = iTel?.javaClass?.methods?.firstOrNull {
                    it.name == "stopNetworkScan" && it.parameterCount == 2
                }
                stopMethod?.invoke(iTel, sub, sid)
            }
        }
    }

    override fun stopAllCarrierScan() {
        sweepGeneration++
        continuousMode = false
        if (scanActive && sweepStartedAtMs > 0L) {
            lastCompletedElapsedSec = ((System.currentTimeMillis() - sweepStartedAtMs) / 1000L).toInt().coerceAtLeast(0)
        }
        stopActiveHardwareScanOnly()
        activeStageShortLabel = "Sweep Paused"
        statusHeadline = "Sweep stopped (${totalDiscoveredCount()} cells cached${plmnSummarySuffix()})"
    }

    override fun setContinuousMode(enabled: Boolean) {
        continuousMode = enabled
        appendTrace("ContMode=$enabled")
    }

    override fun pollScanStatus(): String {
        val isNowActive = scanActive || syncPlmnFallbackRunning
        val statePrefix = if (isNowActive) "ACTIVE" else "IDLE"
        val elapsedSec = if (isNowActive && sweepStartedAtMs > 0L) {
            ((System.currentTimeMillis() - sweepStartedAtMs) / 1000L).toInt().coerceAtLeast(0)
        } else {
            lastCompletedElapsedSec
        }
        val phase = if (activePhaseNum in 1..TOTAL_UNIFIED_PHASES) activePhaseNum else if (isNowActive) 1 else TOTAL_UNIFIED_PHASES
        val plmnsCsv = discoveredPlmnCsv()
        val cleanStage = activeStageShortLabel.replace("|", "/")
        val traceTail = if (rilTraceLog.isEmpty()) "" else " | Trace: ${rilTraceLog.takeLast(6).joinToString(" -> ")}"
        return "$statePrefix|${totalDiscoveredCount()}|$phase|$TOTAL_UNIFIED_PHASES|$elapsedSec|$plmnsCsv|$cleanStage|$statusHeadline$traceTail"
    }

    override fun getDiscoveredScanCells(): MutableList<CellInfo> =
        ArrayList(discoveredCells.values)

    override fun getDiscoveredOperatorsPayload(): String =
        discoveredOperators.values.joinToString(";")

    override fun clearDiscoveredScanCells() {
        discoveredCells.clear()
        discoveredOperators.clear()
        rilTraceLog.clear()
        if (!scanActive && !syncPlmnFallbackRunning) {
            lastCompletedElapsedSec = 0
            activePhaseNum = 0
            activeStageShortLabel = "Idle"
            statusHeadline = "Cleared — Ready for Unified MNO + NTN Sweep"
        }
    }

    @SuppressLint("MissingPermission")
    override fun getPrivilegedCellInfo(subId: Int): MutableList<CellInfo> {
        return runCatching {
            val iTel = obtainITelephony() ?: return ArrayList()
            val pkg = callerPackageForUid()
            val m = iTel.javaClass.methods.firstOrNull { it.name == "getAllCellInfo" }
            @Suppress("UNCHECKED_CAST")
            val list = when (m?.parameterCount) {
                2 -> m.invoke(iTel, pkg, null) as? List<CellInfo>
                1 -> m.invoke(iTel, pkg) as? List<CellInfo>
                else -> null
            }
            ArrayList(list.orEmpty())
        }.getOrDefault(ArrayList())
    }

    override fun getPhysicalChannelSummary(): String {
        val now = System.currentTimeMillis()
        if (now - lastPhysDumpMs >= 4500L) {
            triggerAsyncPhysRefresh()
        }
        return cachedPhysSummary
    }

    private fun triggerAsyncPhysRefresh() {
        if (!physRefreshInFlight.compareAndSet(false, true)) return
        diagExecutor.execute {
            try {
                cachedPhysSummary = parsePhysicalChannelsFromDumpsys()
                lastPhysDumpMs = System.currentTimeMillis()
            } finally {
                physRefreshInFlight.set(false)
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun getModemAndFiDiagnostics(): String {
        val now = System.currentTimeMillis()
        if (now - lastFiDiagMs >= 5500L) {
            triggerAsyncFiDiagRefresh()
        }
        val base = cachedFiDiag.ifEmpty {
            "UID=${Process.myUid()} binderPkg=${callerPackageForUid()} scanId=$activeScanId locGrant=$shellPermDiag"
        }
        val sb = StringBuilder(base)
        if (totalDiscoveredCount() > 0) {
            sb.append("\nUnmasked PLMNs: ").append(plmnBreakdownText())
        }
        if (rilTraceLog.isNotEmpty()) {
            sb.append("\nRIL Trace: ").append(rilTraceLog.takeLast(60).joinToString(" -> "))
        }
        return sb.toString().trim()
    }

    private fun formatAndroidSatelliteModemState(rawCode: Int?): String = when (rawCode) {
        0 -> "SATELLITE_MODEM_STATE_IDLE(0)"
        1 -> "SATELLITE_MODEM_STATE_LISTENING(1)"
        2 -> "SATELLITE_MODEM_STATE_DATAGRAM_TRANSFERRING(2)"
        3 -> "SATELLITE_MODEM_STATE_DATAGRAM_RETRYING(3)"
        4 -> "SATELLITE_MODEM_STATE_OFF(4)"
        5 -> "SATELLITE_MODEM_STATE_UNAVAILABLE(5)"
        6 -> "SATELLITE_MODEM_STATE_NOT_CONNECTED(6)"
        7 -> "SATELLITE_MODEM_STATE_CONNECTED(7)"
        8 -> "SATELLITE_MODEM_STATE_ENABLING_SATELLITE(8)"
        9 -> "SATELLITE_MODEM_STATE_DISABLING_SATELLITE(9)"
        -1 -> "SATELLITE_MODEM_STATE_UNKNOWN(-1)"
        else -> "SATELLITE_MODEM_STATE_${rawCode ?: "UNKNOWN"}"
    }

    private fun triggerAsyncFiDiagRefresh() {
        if (!fiDiagRefreshInFlight.compareAndSet(false, true)) return
        diagExecutor.execute {
            try {
                val pkg = callerPackageForUid()
                val sb = StringBuilder()
                sb.append("UID=${Process.myUid()} binderPkg=$pkg scanId=$activeScanId locGrant=$shellPermDiag")

                val activeSubs = queryActiveSubscriptionsDirect(pkg)
                val oppSubs = queryOpportunisticSubscriptionsDirect(pkg)
                sb.append(" | ActiveSubs=${activeSubs.size} (Opp=${oppSubs.size})")
                for (s in activeSubs) {
                    val port = if (Build.VERSION.SDK_INT >= 33) "port=${s.portIndex}" else ""
                    val opp = if (s.isOpportunistic) "OPPORTUNISTIC" else "PRIMARY"
                    sb.append("\n• subId=${s.subscriptionId} slot=${s.simSlotIndex} $port [$opp] SIM=${s.mccString}-${s.mncString}")
                }

                // Query carrier-provisioned satellite PLMNs via ITelephony.getSatellitePlmnsForCarrier if accessible
                runCatching {
                    val iTel = obtainITelephony()
                    val mSatPlmns = iTel?.javaClass?.methods?.firstOrNull {
                        it.name == "getSatellitePlmnsForCarrier" && it.parameterCount == 1
                    }
                    val subToCheck = activeSubs.firstOrNull()?.subscriptionId ?: activeScanSubId
                    if (mSatPlmns != null && subToCheck > 0) {
                        @Suppress("UNCHECKED_CAST")
                        val satPlmns = (mSatPlmns.invoke(iTel, subToCheck) as? List<String>).orEmpty()
                        if (satPlmns.isNotEmpty()) {
                            sb.append("\nCarrierSatellitePlmns: ").append(satPlmns.joinToString(", "))
                        }
                    }
                }

                // Extract Android SatelliteController AOSP NTN state & PhoneSwitcher lines from dumpsys phone
                runCatching {
                    val proc = Runtime.getRuntime().exec(arrayOf("/system/bin/dumpsys", "phone"))
                    val hits = mutableListOf<String>()
                    var modemStateNum: Int? = null
                    val modemStateRegex = Regex("mSatelliteModemState\\s*=\\s*(-?\\d+)")
                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            val t = line!!.trim()
                            if (modemStateNum == null && t.contains("mSatelliteModemState")) {
                                modemStateNum = modemStateRegex.find(t)?.groupValues?.get(1)?.toIntOrNull()
                            }
                            if (
                                t.contains("mIsSatelliteSupported", ignoreCase = true) ||
                                t.contains("isSatelliteSupported", ignoreCase = true) ||
                                t.contains("mIsSatelliteEnabled", ignoreCase = true) ||
                                t.contains("mNtnSignalStrength", ignoreCase = true) ||
                                t.contains("NT_RADIO_TECHNOLOGY", ignoreCase = true) ||
                                t.contains("mSupportedRadioTechnologies", ignoreCase = true) ||
                                t.contains("isUsingNonTerrestrialNetwork", ignoreCase = true)
                            ) {
                                if (hits.size < 6 && t.length < 135) hits += t
                            }
                        }
                    }
                    proc.waitFor(2, TimeUnit.SECONDS)
                    if (modemStateNum != null) {
                        sb.append("\nAndroid NTN State: ").append(formatAndroidSatelliteModemState(modemStateNum))
                    }
                    if (hits.isNotEmpty()) {
                        sb.append("\nSatelliteController: ").append(hits.distinct().joinToString(" | "))
                    }
                }
                cachedFiDiag = sb.toString().trim()
                lastFiDiagMs = System.currentTimeMillis()
            } finally {
                fiDiagRefreshInFlight.set(false)
            }
        }
    }

    private fun handleTelephonyScanMessage(msg: Message) {
        val gen = sweepGeneration
        val scanId = msg.arg2
        if (activeScanId == INVALID_SCAN_ID || scanId != activeScanId) {
            appendTrace("IgnMsg(what=${msg.what},id=$scanId!=act=$activeScanId)")
            return
        }
        val stage = stageMap[activeStageId]
        val stageLabel = stage?.label ?: "Unified RIL Sweep"

        when (msg.what) {
            CALLBACK_SCAN_RESULTS, CALLBACK_RESTRICTED_SCAN_RESULTS -> {
                val isRestricted = (msg.what == CALLBACK_RESTRICTED_SCAN_RESULTS)
                val cells = extractCellsFromMessage(msg)
                var added = 0
                for (c in cells) {
                    discoveredCells[cellKey(c)] = c
                    added++
                }
                if (added > 0) activeStageCallbacksReceived += added
                val modeTag = if (isRestricted) " [RESTRICTED_CB=4]" else ""
                appendTrace("Cb${msg.what}[${stage?.shortTag ?: "?"}](+$added,tot=${totalDiscoveredCount()})")
                statusHeadline = "$stageLabel: ${totalDiscoveredCount()} cells${plmnSummarySuffix()}$modeTag"
            }

            CALLBACK_SCAN_COMPLETE -> {
                val stageDurMs = System.currentTimeMillis() - activeStageStartedAtMs
                appendTrace("Done[${stage?.shortTag ?: "?"}](${stageDurMs}ms,tot=${totalDiscoveredCount()})")
                activeScanId = INVALID_SCAN_ID

                val instantEmpty = stageDurMs < 2200L && activeStageCallbacksReceived == 0 && !stage?.onErrorId.isNullOrEmpty()
                val nextId = if (instantEmpty) stage?.onErrorId else stage?.onCompleteId
                if (!nextId.isNullOrEmpty()) {
                    val iTel = obtainITelephony()
                    if (iTel != null) {
                        launchDirectBinderStage(iTel, activeScanSubId, nextId, gen)
                        return
                    }
                }
                finishOrRunDeepPlmnFallback(gen, completedCleanly = true, lastErr = null)
            }

            CALLBACK_SCAN_ERROR -> {
                val errCode = msg.arg1
                val errName = rilErrorName(errCode)
                appendTrace("Err[${stage?.shortTag ?: "?"}]:$errName")
                activeScanId = INVALID_SCAN_ID

                if (errCode == NetworkScan.ERROR_MODEM_UNAVAILABLE &&
                    stage != null &&
                    modemBusyRetryUsedForStage != stage.id
                ) {
                    modemBusyRetryUsedForStage = stage.id
                    scanActive = true
                    activeStageShortLabel = "Modem Busy — Auto-Retrying ${stage.shortLabel}"
                    statusHeadline = "Modem scan slot busy — retrying ${stage.label} in 3s..."
                    appendTrace("WaitRetry[${stage.shortTag}]")
                    val stageToRetry = stage.id
                    val subToRetry = activeScanSubId
                    callbackHandler.postDelayed({
                        if (sweepGeneration == gen) {
                            val iTel = obtainITelephony()
                            if (iTel != null) {
                                launchDirectBinderStage(iTel, subToRetry, stageToRetry, gen)
                            }
                        }
                    }, 3500L)
                    return
                }

                val fallbackId = stage?.onErrorId
                if (!fallbackId.isNullOrEmpty()) {
                    val iTel = obtainITelephony()
                    if (iTel != null) {
                        launchDirectBinderStage(iTel, activeScanSubId, fallbackId, gen)
                        return
                    }
                }
                finishOrRunDeepPlmnFallback(gen, completedCleanly = false, lastErr = errName)
            }

            else -> {
                appendTrace("Msg(${msg.what})")
            }
        }
    }

    private fun finishOrRunDeepPlmnFallback(gen: Int, completedCleanly: Boolean, lastErr: String?) {
        if (sweepGeneration != gen) return
        val iTel = obtainITelephony()
        if (continuousMode && iTel != null) {
            appendTrace("Loop->P1")
            scanActive = true
            activePhaseNum = 1
            activeStageShortLabel = "Continuous Loop — Restarting Phase 1"
            statusHeadline = "Continuous Mode: Looping back to Phase 1 (${totalDiscoveredCount()} cells)..."
            callbackHandler.postDelayed({
                if (sweepGeneration == gen && continuousMode) {
                    launchDirectBinderStage(iTel, activeScanSubId, "p2_starlink_b25_ch", gen)
                }
            }, 600L)
            return
        }
        if (iTel != null && distinctPlmnSet().size < 2 && !syncPlmnFallbackRunning) {
            appendTrace("AutoChain->SyncPLMN(plmns=${distinctPlmnSet().size})")
            launchSyncOperatorPlmnScan(iTel, activeScanSubId, gen)
            return
        }
        lastCompletedElapsedSec = ((System.currentTimeMillis() - sweepStartedAtMs) / 1000L).toInt().coerceAtLeast(0)
        scanActive = false
        syncPlmnFallbackRunning = false
        activePhaseNum = TOTAL_UNIFIED_PHASES
        activeStageShortLabel = "Unified MNO + NTN Sweep Complete"
        statusHeadline = if (completedCleanly || totalDiscoveredCount() > 0) {
            "Unified Sweep Complete — ${totalDiscoveredCount()} cells${plmnSummarySuffix()}"
        } else {
            "Modem ended sweep (${lastErr ?: "no cells"}) — ${totalDiscoveredCount()} cells${plmnSummarySuffix()}"
        }
    }

    @Suppress("DEPRECATION")
    private fun extractCellsFromMessage(msg: Message): List<CellInfo> {
        return runCatching {
            val b = msg.data ?: return emptyList()
            b.classLoader = CellInfo::class.java.classLoader
            val arr: Array<Parcelable>? = if (Build.VERSION.SDK_INT >= 33) {
                b.getParcelableArray(SCAN_RESULT_KEY, Parcelable::class.java)
            } else {
                b.getParcelableArray(SCAN_RESULT_KEY)
            }
            arr?.filterIsInstance<CellInfo>().orEmpty()
        }.getOrElse { e ->
            appendTrace("BundleErr:${e.javaClass.simpleName}")
            emptyList()
        }
    }

    private fun launchDirectBinderStage(
        iTelephony: Any,
        subId: Int,
        stageId: String,
        gen: Int
    ): String {
        if (sweepGeneration != gen) return "CANCELLED"
        val stage = stageMap[stageId]
        if (stage == null) {
            finishOrRunDeepPlmnFallback(gen, completedCleanly = true, lastErr = null)
            return statusHeadline
        }

        activeStageId = stage.id
        activeStageStartedAtMs = System.currentTimeMillis()
        activeStageCallbacksReceived = 0
        activePhaseNum = stage.phaseNum
        activeStageShortLabel = stage.shortLabel

        val request = NetworkScanRequest(
            NetworkScanRequest.SCAN_TYPE_ONE_SHOT,
            stage.specifiers,
            5,
            stage.maxSearchSec.coerceIn(60, 240),
            true,
            3,
            null
        )

        return try {
            scanActive = true
            statusHeadline = "Phase ${stage.phaseNum}/$TOTAL_UNIFIED_PHASES: ${stage.label} (${totalDiscoveredCount()} found${plmnSummarySuffix()})"
            val pkg = callerPackageForUid()
            val binderToken = Binder()

            val scanId = invokeITelephonyRequestNetworkScan(
                iTelephony = iTelephony,
                subId = subId,
                request = request,
                messenger = scanMessenger,
                binder = binderToken,
                callingPackage = pkg
            )

            if (scanId <= INVALID_SCAN_ID) {
                appendTrace("BadId($scanId)[${stage.shortTag}]")
                val nextErr = stage.onErrorId
                if (!nextErr.isNullOrEmpty()) {
                    return launchDirectBinderStage(iTelephony, subId, nextErr, gen)
                }
                finishOrRunDeepPlmnFallback(gen, completedCleanly = false, lastErr = "scanId=$scanId")
                return statusHeadline
            }

            activeScanId = scanId
            appendTrace("Run[${stage.shortTag}](id=$scanId)")

            if (stage.earlyAdvanceAfterSec in 8..90) {
                val expectedScanId = scanId
                callbackHandler.postDelayed({
                    if (sweepGeneration == gen && activeScanId == expectedScanId && activeStageId == stage.id) {
                        appendTrace("StepAdv[${stage.shortTag}](${stage.earlyAdvanceAfterSec}s)")
                        runCatching {
                            val stopMethod = iTelephony.javaClass.methods.firstOrNull {
                                it.name == "stopNetworkScan" && it.parameterCount == 2
                            }
                            stopMethod?.invoke(iTelephony, subId, expectedScanId)
                        }
                        activeScanId = INVALID_SCAN_ID
                        val nextId = stage.onCompleteId
                        if (!nextId.isNullOrEmpty()) {
                            callbackHandler.postDelayed({
                                if (sweepGeneration == gen) {
                                    launchDirectBinderStage(iTelephony, subId, nextId, gen)
                                }
                            }, 350L)
                        } else {
                            finishOrRunDeepPlmnFallback(gen, completedCleanly = true, lastErr = null)
                        }
                    }
                }, stage.earlyAdvanceAfterSec * 1000L)
            }

            "STARTED (scanId=$scanId): ${stage.label}"
        } catch (t: Throwable) {
            val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
            appendTrace("Exc[${stage.shortTag}]:${cause.javaClass.simpleName}(${cause.message?.take(45)})")
            val nextErr = stage.onErrorId
            if (!nextErr.isNullOrEmpty()) {
                launchDirectBinderStage(iTelephony, subId, nextErr, gen)
            } else {
                finishOrRunDeepPlmnFallback(gen, completedCleanly = false, lastErr = cause.javaClass.simpleName)
                statusHeadline
            }
        }
    }

    private fun invokeITelephonyRequestNetworkScan(
        iTelephony: Any,
        subId: Int,
        request: NetworkScanRequest,
        messenger: Messenger,
        binder: IBinder,
        callingPackage: String
    ): Int {
        val candidates = iTelephony.javaClass.methods.filter { it.name == "requestNetworkScan" }
        if (candidates.isEmpty()) {
            throw NoSuchMethodException("ITelephony.requestNetworkScan not found")
        }

        candidates.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 7 &&
                p[0] == Int::class.javaPrimitiveType &&
                p[1] == Boolean::class.javaPrimitiveType &&
                p[2] == NetworkScanRequest::class.java
        }?.let { m ->
            return (m.invoke(iTelephony, subId, false, request, messenger, binder, callingPackage, null) as? Int)
                ?: INVALID_SCAN_ID
        }

        candidates.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 8 && p[0] == Int::class.javaPrimitiveType
        }?.let { m ->
            val p = m.parameterTypes
            val args = arrayOfNulls<Any?>(8)
            var strIdx = 0
            for (i in p.indices) {
                args[i] = when (p[i]) {
                    Int::class.javaPrimitiveType -> if (i == 0) subId else 0
                    Boolean::class.javaPrimitiveType -> false
                    NetworkScanRequest::class.java -> request
                    Messenger::class.java -> messenger
                    IBinder::class.java -> binder
                    String::class.java -> if (strIdx++ == 0) callingPackage else null
                    else -> null
                }
            }
            return (m.invoke(iTelephony, *args) as? Int) ?: INVALID_SCAN_ID
        }

        candidates.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 6 && p[0] == Int::class.javaPrimitiveType && p[1] == NetworkScanRequest::class.java
        }?.let { m ->
            return (m.invoke(iTelephony, subId, request, messenger, binder, callingPackage, null) as? Int)
                ?: INVALID_SCAN_ID
        }

        val sigs = candidates.joinToString("; ") { m ->
            "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})"
        }
        throw NoSuchMethodException("Unmatched requestNetworkScan signature: $sigs")
    }

    private fun launchSyncOperatorPlmnScan(iTelephony: Any, subId: Int, gen: Int): String {
        scanActive = true
        syncPlmnFallbackRunning = true
        activePhaseNum = TOTAL_UNIFIED_PHASES
        activeStageShortLabel = "Deep MNO + NTN PLMN Sweep"
        statusHeadline = "Phase 3/$TOTAL_UNIFIED_PHASES: Deep MNO + NTN PLMN Query..."
        val pkg = callerPackageForUid()
        appendTrace("SyncPLMN(sub=$subId)")
        bgExecutor.execute {
            try {
                val m = iTelephony.javaClass.methods.firstOrNull {
                    it.name == "getCellNetworkScanResults"
                }
                if (m == null) {
                    appendTrace("NoSyncMethod")
                    finishSyncScanState(gen, "Unified Sweep Complete (${totalDiscoveredCount()} cells${plmnSummarySuffix()})")
                    return@execute
                }
                val resObj = when (m.parameterCount) {
                    3 -> m.invoke(iTelephony, subId, pkg, null)
                    2 -> m.invoke(iTelephony, subId, pkg)
                    else -> null
                }
                if (sweepGeneration != gen) return@execute
                if (resObj == null) {
                    appendTrace("SyncNull")
                    finishSyncScanState(gen, "Unified Sweep Complete (${totalDiscoveredCount()} cells${plmnSummarySuffix()})")
                    return@execute
                }
                val status = (resObj.javaClass.getMethod("getStatus").invoke(resObj) as? Int) ?: -1
                val ops = resObj.javaClass.getMethod("getOperators").invoke(resObj) as? List<*>
                var count = 0
                for (op in ops.orEmpty()) {
                    if (op == null) continue
                    val numeric = runCatching { op.javaClass.getMethod("getOperatorNumeric").invoke(op) as? String }.getOrNull().orEmpty()
                    val alphaLong = runCatching { op.javaClass.getMethod("getOperatorAlphaLong").invoke(op) as? String }.getOrNull().orEmpty()
                    val alphaShort = runCatching { op.javaClass.getMethod("getOperatorAlphaShort").invoke(op) as? String }.getOrNull().orEmpty()
                    val normPlmn = normalizePlmn(numeric)
                    if (normPlmn != null) {
                        val safeLong = alphaLong.replace("|", " ").replace(";", " ").trim()
                        val safeShort = alphaShort.replace("|", " ").replace(";", " ").trim()
                        discoveredOperators[normPlmn] = "$normPlmn|$safeLong|$safeShort"
                        count++
                    }
                }
                appendTrace("SyncOK(st=$status,ops=$count)")
                finishSyncScanState(
                    gen,
                    "Unified Sweep Complete — ${totalDiscoveredCount()} cells${plmnSummarySuffix()}"
                )
            } catch (t: Throwable) {
                val c = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                appendTrace("SyncExc:${c.javaClass.simpleName}")
                finishSyncScanState(
                    gen,
                    "Unified Sweep Complete — ${totalDiscoveredCount()} cells${plmnSummarySuffix()}"
                )
            }
        }
        return "STARTED: Unified Deep PLMN Sweep"
    }

    private fun finishSyncScanState(gen: Int, finalHeadline: String) {
        if (sweepGeneration != gen) return
        lastCompletedElapsedSec = ((System.currentTimeMillis() - sweepStartedAtMs) / 1000L).toInt().coerceAtLeast(0)
        syncPlmnFallbackRunning = false
        scanActive = false
        activePhaseNum = TOTAL_UNIFIED_PHASES
        activeStageShortLabel = "Unified MNO + NTN Sweep Complete"
        statusHeadline = finalHeadline
    }

    private data class RilStage(
        val id: String,
        val shortTag: String,
        val phaseNum: Int,
        val shortLabel: String,
        val label: String,
        val specifiers: Array<RadioAccessSpecifier>,
        val maxSearchSec: Int = 60,
        val earlyAdvanceAfterSec: Int = 0,
        val onCompleteId: String? = null,
        val onErrorId: String? = null
    )

    private fun buildUnifiedAllSpectrumDag(): Map<String, RilStage> {
        val emptyChannels = intArrayOf()

        val lteForeignExcl = RadioAccessSpecifier(
            AccessNetworkConstants.AccessNetworkType.EUTRAN,
            intArrayOf(
                AccessNetworkConstants.EutranBand.BAND_13,
                AccessNetworkConstants.EutranBand.BAND_14,
                AccessNetworkConstants.EutranBand.BAND_17,
                AccessNetworkConstants.EutranBand.BAND_30,
                AccessNetworkConstants.EutranBand.BAND_5,
                AccessNetworkConstants.EutranBand.BAND_48
            ),
            emptyChannels
        )
        val lteForeignSafe = RadioAccessSpecifier(
            AccessNetworkConstants.AccessNetworkType.EUTRAN,
            intArrayOf(
                AccessNetworkConstants.EutranBand.BAND_13,
                AccessNetworkConstants.EutranBand.BAND_14,
                AccessNetworkConstants.EutranBand.BAND_5,
                AccessNetworkConstants.EutranBand.BAND_66,
                AccessNetworkConstants.EutranBand.BAND_2
            ),
            emptyChannels
        )
        val lteSharedUs = RadioAccessSpecifier(
            AccessNetworkConstants.AccessNetworkType.EUTRAN,
            intArrayOf(
                AccessNetworkConstants.EutranBand.BAND_2,
                AccessNetworkConstants.EutranBand.BAND_66,
                AccessNetworkConstants.EutranBand.BAND_4,
                AccessNetworkConstants.EutranBand.BAND_12
            ),
            emptyChannels
        )
        val nrForeignExcl = RadioAccessSpecifier(
            AccessNetworkConstants.AccessNetworkType.NGRAN,
            intArrayOf(
                AccessNetworkConstants.NgranBands.BAND_77,
                AccessNetworkConstants.NgranBands.BAND_5,
                AccessNetworkConstants.NgranBands.BAND_2,
                AccessNetworkConstants.NgranBands.BAND_66
            ),
            emptyChannels
        )
        val nrForeignSafe = RadioAccessSpecifier(
            AccessNetworkConstants.AccessNetworkType.NGRAN,
            intArrayOf(
                AccessNetworkConstants.NgranBands.BAND_77,
                AccessNetworkConstants.NgranBands.BAND_5,
                AccessNetworkConstants.NgranBands.BAND_66
            ),
            emptyChannels
        )
        val lteHomeUs = RadioAccessSpecifier(
            AccessNetworkConstants.AccessNetworkType.EUTRAN,
            intArrayOf(
                AccessNetworkConstants.EutranBand.BAND_25,
                AccessNetworkConstants.EutranBand.BAND_41,
                AccessNetworkConstants.EutranBand.BAND_71
            ),
            emptyChannels
        )
        val nrHomeUs = RadioAccessSpecifier(
            AccessNetworkConstants.AccessNetworkType.NGRAN,
            intArrayOf(
                AccessNetworkConstants.NgranBands.BAND_41,
                AccessNetworkConstants.NgranBands.BAND_71,
                AccessNetworkConstants.NgranBands.BAND_25
            ),
            emptyChannels
        )

        // Phase 2: EMTC_NTN / EUTRAN Direct-to-Cell (Starlink B25 G-Block + Elveo/Skylo B23 S-Band)
        val starlinkB25Channels = RadioAccessSpecifier(
            AccessNetworkConstants.AccessNetworkType.EUTRAN,
            intArrayOf(AccessNetworkConstants.EutranBand.BAND_25),
            intArrayOf(8665, 8660, 8670, 8655, 8675)
        )
        val starlinkB25Full = RadioAccessSpecifier(
            AccessNetworkConstants.AccessNetworkType.EUTRAN,
            intArrayOf(AccessNetworkConstants.EutranBand.BAND_25),
            emptyChannels
        )

        // Phase 3: NR_NTN & MSS S/L-Band Probes (each isolated with onErrorId so unsupported bands skip cleanly)
        val starlinkN70 = RadioAccessSpecifier(
            AccessNetworkConstants.AccessNetworkType.NGRAN,
            intArrayOf(AccessNetworkConstants.NgranBands.BAND_70),
            emptyChannels
        )
        val sBandB23GlobalstarB53 = RadioAccessSpecifier(
            AccessNetworkConstants.AccessNetworkType.EUTRAN,
            intArrayOf(
                AccessNetworkConstants.EutranBand.BAND_23,
                AccessNetworkConstants.EutranBand.BAND_53
            ),
            emptyChannels
        )
        val ntnNr255And256 = RadioAccessSpecifier(
            AccessNetworkConstants.AccessNetworkType.NGRAN,
            intArrayOf(255, 256),
            emptyChannels
        )

        val stages = listOf(
            // PHASE 1: NTN Satellite Constellations + Core 5G NR (T-Mobile, AT&T, Verizon)
            RilStage(
                id = "p2_starlink_b25_ch",
                shortTag = "StarB25Ch",
                phaseNum = 1,
                shortLabel = "EMTC_NTN • SpaceX Starlink B25 G-Block",
                label = "EMTC_NTN: SpaceX Starlink B25 G-Block (EARFCN 8655–8675)",
                specifiers = arrayOf(starlinkB25Channels),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 12,
                onCompleteId = "p3_starlink_n70",
                onErrorId = "p2_starlink_b25_full"
            ),
            RilStage(
                id = "p2_starlink_b25_full",
                shortTag = "StarB25Full",
                phaseNum = 1,
                shortLabel = "EMTC_NTN • SpaceX Starlink B25 Sweep",
                label = "EMTC_NTN: SpaceX Starlink PCS Band 25 Sweep",
                specifiers = arrayOf(starlinkB25Full),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 12,
                onCompleteId = "p3_starlink_n70",
                onErrorId = "p3_starlink_n70"
            ),
            RilStage(
                id = "p3_starlink_n70",
                shortTag = "StarN70",
                phaseNum = 1,
                shortLabel = "NR_NTN • SpaceX AWS-4 Band n70",
                label = "NR_NTN: SpaceX Starlink Band n70 (1995–2020 MHz)",
                specifiers = arrayOf(starlinkN70),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 11,
                onCompleteId = "p3_sband_b23_b53",
                onErrorId = "p3_sband_b23_b53"
            ),
            RilStage(
                id = "p3_sband_b23_b53",
                shortTag = "SBand23_53",
                phaseNum = 1,
                shortLabel = "NTN S-Band • Elveo / Skylo B23 + Globalstar B53",
                label = "NTN S-Band: B23 (2180–2200 MHz) + Globalstar B53 (2483.5 MHz)",
                specifiers = arrayOf(sBandB23GlobalstarB53),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 10,
                onCompleteId = "p3_ntn_n255_n256",
                onErrorId = "p3_ntn_n255_n256"
            ),
            RilStage(
                id = "p3_ntn_n255_n256",
                shortTag = "NR255_256",
                phaseNum = 1,
                shortLabel = "NR_NTN / NB_IOT_NTN • Band n255 + n256",
                label = "3GPP NTN: Skylo L-Band n255 (1.5 GHz) + Elveo S-Band n256 (2 GHz)",
                specifiers = arrayOf(ntnNr255And256),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 10,
                onCompleteId = "p1_nr_tmobile_n41",
                onErrorId = "p1_nr_tmobile_n41"
            ),
            RilStage(
                id = "p1_nr_tmobile_n41",
                shortTag = "NR_n41",
                phaseNum = 2,
                shortLabel = "T-Mobile 5G NR Ultra Capacity (n41)",
                label = "T-Mobile 5G NR Ultra Capacity (n41: 2.5 GHz)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.NGRAN,
                        intArrayOf(AccessNetworkConstants.NgranBands.BAND_41),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 12,
                onCompleteId = "p1_nr_tmobile_lp",
                onErrorId = "p1_nr_tmobile_lp"
            ),
            RilStage(
                id = "p1_nr_tmobile_lp",
                shortTag = "NR_n71_25",
                phaseNum = 2,
                shortLabel = "T-Mobile 5G NR Low/PCS (n71/n25)",
                label = "T-Mobile 5G NR Low & PCS Bands (n71 / n25)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.NGRAN,
                        intArrayOf(
                            AccessNetworkConstants.NgranBands.BAND_71,
                            AccessNetworkConstants.NgranBands.BAND_25
                        ),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 14,
                onCompleteId = "p1_nr_low_mid",
                onErrorId = "p1_nr_low_mid"
            ),
            RilStage(
                id = "p1_nr_low_mid",
                shortTag = "NR_AVLM",
                phaseNum = 2,
                shortLabel = "AT&T / Verizon 5G NR Low & Mid (n5/n2/n66)",
                label = "AT&T / Verizon 5G NR Low & Mid Bands (n5 / n2 / n66)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.NGRAN,
                        intArrayOf(
                            AccessNetworkConstants.NgranBands.BAND_5,
                            AccessNetworkConstants.NgranBands.BAND_2,
                            AccessNetworkConstants.NgranBands.BAND_66
                        ),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 16,
                onCompleteId = "p1_nr_foreign_excl",
                onErrorId = "p1_nr_foreign_safe"
            ),
            RilStage(
                id = "p1_nr_foreign_safe",
                shortTag = "NR_AVS",
                phaseNum = 2,
                shortLabel = "Core AT&T / Verizon 5G NR (n5/n66)",
                label = "Core AT&T / Verizon 5G NR Fallback Bands",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.NGRAN,
                        intArrayOf(
                            AccessNetworkConstants.NgranBands.BAND_5,
                            AccessNetworkConstants.NgranBands.BAND_66
                        ),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 14,
                onCompleteId = "p1_nr_foreign_excl",
                onErrorId = "p1_nr_foreign_excl"
            ),

            // PHASE 3: 5G NR C-Band / DoD / CBRS & Extra NR (n77, n12/13/14/30/26/29/53, n48/n78)
            RilStage(
                id = "p1_nr_foreign_excl",
                shortTag = "NR_CBND",
                phaseNum = 3,
                shortLabel = "5G NR C-Band / DoD (n77 — 900 MHz span)",
                label = "5G NR C-Band / DoD Sweep (n77: 3.3–4.2 GHz)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.NGRAN,
                        intArrayOf(AccessNetworkConstants.NgranBands.BAND_77),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 18,
                onCompleteId = "p1_nr_us_extra",
                onErrorId = "p1_nr_us_extra"
            ),
            RilStage(
                id = "p1_nr_us_extra",
                shortTag = "NR_USX",
                phaseNum = 3,
                shortLabel = "Additional US 5G NR Low/S-Band (n12/13/14/30/26/29/53)",
                label = "Additional US Low & S-Band 5G NR (n12/13/14/30/26/29/53/254)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.NGRAN,
                        intArrayOf(12, 13, 14, 30, 26, 29, 53, 254),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 12,
                onCompleteId = "p1_nr_cbrs_ext",
                onErrorId = "p1_nr_us_extra_safe"
            ),
            RilStage(
                id = "p1_nr_us_extra_safe",
                shortTag = "NR_USXS",
                phaseNum = 3,
                shortLabel = "Core Extra US 5G NR (n12/n14/n30)",
                label = "Core Extra US 5G NR Fallback Bands",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.NGRAN,
                        intArrayOf(12, 14, 30),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 10,
                onCompleteId = "p1_nr_cbrs_ext",
                onErrorId = "p1_nr_cbrs_ext"
            ),
            RilStage(
                id = "p1_nr_cbrs_ext",
                shortTag = "NR_CBRS",
                phaseNum = 3,
                shortLabel = "5G NR CBRS / Upper C-Band (n48/n78)",
                label = "5G NR CBRS & Extended C-Band (n48 / n78 — 650 MHz span)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.NGRAN,
                        intArrayOf(48, 78),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 12,
                onCompleteId = "p1_lte_foreign_excl",
                onErrorId = "p1_nr_cbrs_safe"
            ),
            RilStage(
                id = "p1_nr_cbrs_safe",
                shortTag = "NR_CBRSS",
                phaseNum = 3,
                shortLabel = "5G NR CBRS Core (n48)",
                label = "5G NR CBRS Fallback (n48)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.NGRAN,
                        intArrayOf(48),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 10,
                onCompleteId = "p1_lte_foreign_excl",
                onErrorId = "p1_lte_foreign_excl"
            ),

            // PHASE 4: Core US LTE (AT&T / Verizon, Shared B2/B66/B12, T-Mobile B71/B25 FDD & B41 TDD)
            RilStage(
                id = "p1_lte_foreign_excl",
                shortTag = "LTE_AV",
                phaseNum = 4,
                shortLabel = "Targeted AT&T / Verizon LTE (B13/14/17/30/5/48)",
                label = "Targeted AT&T / Verizon Exclusive LTE Bands",
                specifiers = arrayOf(lteForeignExcl),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 18,
                onCompleteId = "p1_lte_b2",
                onErrorId = "p1_lte_foreign_safe"
            ),
            RilStage(
                id = "p1_lte_foreign_safe",
                shortTag = "LTE_AVS",
                phaseNum = 4,
                shortLabel = "Core AT&T / Verizon LTE (B13/14/5/66/2)",
                label = "Core AT&T / Verizon LTE Fallback Bands",
                specifiers = arrayOf(lteForeignSafe),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 16,
                onCompleteId = "p1_lte_tmo_fdd",
                onErrorId = "p1_lte_tmo_fdd"
            ),
            RilStage(
                id = "p1_lte_b2",
                shortTag = "LTE_B2",
                phaseNum = 4,
                shortLabel = "Shared PCS LTE (B2)",
                label = "Shared US PCS LTE Sweep (B2: 1930–1990 MHz)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.EUTRAN,
                        intArrayOf(AccessNetworkConstants.EutranBand.BAND_2),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 12,
                onCompleteId = "p1_lte_aws12",
                onErrorId = "p1_lte_aws12"
            ),
            RilStage(
                id = "p1_lte_aws12",
                shortTag = "LTE_AWS12",
                phaseNum = 4,
                shortLabel = "Shared AWS / 700 MHz LTE (B66/B4/B12)",
                label = "Shared US AWS & Lower 700 LTE Bands (B66 / B4 / B12)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.EUTRAN,
                        intArrayOf(
                            AccessNetworkConstants.EutranBand.BAND_66,
                            AccessNetworkConstants.EutranBand.BAND_4,
                            AccessNetworkConstants.EutranBand.BAND_12
                        ),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 14,
                onCompleteId = "p1_lte_tmo_fdd",
                onErrorId = "p1_lte_tmo_fdd"
            ),
            RilStage(
                id = "p1_lte_tmo_fdd",
                shortTag = "LTE_71_25",
                phaseNum = 4,
                shortLabel = "T-Mobile FDD LTE (B71/B25)",
                label = "T-Mobile FDD LTE Bands (B71 / B25)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.EUTRAN,
                        intArrayOf(
                            AccessNetworkConstants.EutranBand.BAND_71,
                            AccessNetworkConstants.EutranBand.BAND_25
                        ),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 12,
                onCompleteId = "p1_lte_tmo_b41",
                onErrorId = "p1_lte_tmo_b41"
            ),
            RilStage(
                id = "p1_lte_tmo_b41",
                shortTag = "LTE_B41",
                phaseNum = 4,
                shortLabel = "T-Mobile TDD LTE (B41)",
                label = "T-Mobile 2.5 GHz TDD LTE (B41)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.EUTRAN,
                        intArrayOf(AccessNetworkConstants.EutranBand.BAND_41),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 12,
                onCompleteId = "p1_lte_us_extra",
                onErrorId = "p1_lte_us_extra"
            ),

            // PHASE 5: Extended LTE, Unlicensed 5 GHz LTE-LAA & FR2 mmWave
            RilStage(
                id = "p1_lte_us_extra",
                shortTag = "LTE_USX",
                phaseNum = 5,
                shortLabel = "Additional US LTE (B26/B29/B7/B38)",
                label = "Additional US & Border LTE Bands (B26 / B29 / B7 / B38)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.EUTRAN,
                        intArrayOf(
                            AccessNetworkConstants.EutranBand.BAND_26,
                            29,
                            AccessNetworkConstants.EutranBand.BAND_7,
                            AccessNetworkConstants.EutranBand.BAND_38
                        ),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 11,
                onCompleteId = "p1_lte_laa",
                onErrorId = "p1_lte_us_extra_safe"
            ),
            RilStage(
                id = "p1_lte_us_extra_safe",
                shortTag = "LTE_USXS",
                phaseNum = 5,
                shortLabel = "Core Extra US LTE (B26)",
                label = "Core Extra US LTE Fallback (B26)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.EUTRAN,
                        intArrayOf(AccessNetworkConstants.EutranBand.BAND_26),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 9,
                onCompleteId = "p1_lte_laa",
                onErrorId = "p1_lte_laa"
            ),
            RilStage(
                id = "p1_lte_laa",
                shortTag = "LTE_LAA",
                phaseNum = 5,
                shortLabel = "5 GHz LTE-LAA (B46 — 775 MHz span)",
                label = "Unlicensed 5 GHz LTE-LAA Sweep (B46)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.EUTRAN,
                        intArrayOf(AccessNetworkConstants.EutranBand.BAND_46),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 10,
                onCompleteId = "p1_nr_mmwave",
                onErrorId = "p1_nr_mmwave"
            ),
            RilStage(
                id = "p1_nr_mmwave",
                shortTag = "NR_MMW",
                phaseNum = 5,
                shortLabel = "5G NR mmWave (n261/n260/n258)",
                label = "5G FR2 mmWave Sweep (28 / 39 / 24 GHz)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.NGRAN,
                        intArrayOf(261, 260, 258),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 15,
                onCompleteId = null,
                onErrorId = "p1_nr_mmwave_safe"
            ),
            RilStage(
                id = "p1_nr_mmwave_safe",
                shortTag = "NR_MMWS",
                phaseNum = 5,
                shortLabel = "5G NR mmWave Core (n261/n260)",
                label = "5G FR2 mmWave Fallback (28 / 39 GHz)",
                specifiers = arrayOf(
                    RadioAccessSpecifier(
                        AccessNetworkConstants.AccessNetworkType.NGRAN,
                        intArrayOf(261, 260),
                        emptyChannels
                    )
                ),
                maxSearchSec = 60,
                earlyAdvanceAfterSec = 12,
                onCompleteId = null,
                onErrorId = null
            )
        )

        return stages.associateBy { it.id }
    }

    private fun ensureShellLocationGrantsForUnrestrictedScan() {
        if (shellPermsEnsured) return
        val pkg = callerPackageForUid()
        val cmds = listOf(
            arrayOf("/system/bin/cmd", "package", "grant", pkg, "android.permission.ACCESS_FINE_LOCATION"),
            arrayOf("/system/bin/cmd", "package", "grant", pkg, "android.permission.ACCESS_COARSE_LOCATION"),
            arrayOf("/system/bin/cmd", "package", "grant", pkg, "android.permission.ACCESS_BACKGROUND_LOCATION"),
            arrayOf("/system/bin/cmd", "appops", "set", pkg, "FINE_LOCATION", "allow"),
            arrayOf("/system/bin/cmd", "appops", "set", pkg, "COARSE_LOCATION", "allow"),
            arrayOf("/system/bin/cmd", "appops", "set", "--uid", pkg, "FINE_LOCATION", "allow"),
            arrayOf("/system/bin/cmd", "appops", "set", "--uid", pkg, "COARSE_LOCATION", "allow")
        )
        var okCount = 0
        for (c in cmds) {
            runCatching {
                val p = Runtime.getRuntime().exec(c)
                if (p.waitFor(1500, TimeUnit.MILLISECONDS) && p.exitValue() == 0) {
                    okCount++
                }
            }
        }
        val locMode = runCatching {
            val p = Runtime.getRuntime().exec(arrayOf("/system/bin/settings", "get", "secure", "location_mode"))
            val out = BufferedReader(InputStreamReader(p.inputStream)).use { it.readLine()?.trim().orEmpty() }
            p.waitFor(1000, TimeUnit.MILLISECONDS)
            out
        }.getOrDefault("?")

        shellPermDiag = "ops=$okCount locMode=$locMode"
        shellPermsEnsured = okCount >= 3
    }

    @SuppressLint("PrivateApi")
    private fun obtainITelephony(): Any? {
        return runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "phone") as? IBinder
                ?: return null
            val stub = Class.forName("com.android.internal.telephony.ITelephony\$Stub")
            stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        }.getOrNull()
    }

    @SuppressLint("PrivateApi")
    private fun obtainISub(): Any? {
        return runCatching {
            val sm = Class.forName("android.os.ServiceManager")
            val binder = sm.getMethod("getService", String::class.java).invoke(null, "isub") as? IBinder
                ?: return null
            val stub = Class.forName("com.android.internal.telephony.ISub\$Stub")
            stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        }.getOrNull()
    }

    private fun resolveValidSubId(requestedSubId: Int): Int {
        if (requestedSubId > 0) return requestedSubId
        val subs = queryActiveSubscriptionsDirect(callerPackageForUid())
        subs.firstOrNull()?.subscriptionId?.let { if (it > 0) return it }
        return runCatching {
            val iSub = obtainISub()
            (iSub?.javaClass?.getMethod("getDefaultSubId")?.invoke(iSub) as? Int)?.takeIf { it > 0 }
        }.getOrNull() ?: 1
    }

    private fun queryActiveSubscriptionsDirect(callingPkg: String): List<SubscriptionInfo> {
        return runCatching {
            val iSub = obtainISub() ?: return emptyList()
            val methods = iSub.javaClass.methods.filter {
                it.name == "getActiveSubscriptionInfoList"
            }
            for (m in methods) {
                val res = runCatching {
                    when (m.parameterCount) {
                        3 -> m.invoke(iSub, callingPkg, null, true)
                        2 -> m.invoke(iSub, callingPkg, null)
                        1 -> m.invoke(iSub, callingPkg)
                        else -> null
                    }
                }.getOrNull()
                @Suppress("UNCHECKED_CAST")
                if (res is List<*>) return res.filterIsInstance<SubscriptionInfo>()
            }
            emptyList<SubscriptionInfo>()
        }.getOrDefault(emptyList())
    }

    private fun queryOpportunisticSubscriptionsDirect(callingPkg: String): List<SubscriptionInfo> {
        return runCatching {
            val iSub = obtainISub() ?: return emptyList()
            val m = iSub.javaClass.methods.firstOrNull { it.name == "getOpportunisticSubscriptions" }
                ?: return emptyList()
            val res = when (m.parameterCount) {
                2 -> m.invoke(iSub, callingPkg, null)
                1 -> m.invoke(iSub, callingPkg)
                else -> null
            }
            @Suppress("UNCHECKED_CAST")
            (res as? List<*>)?.filterIsInstance<SubscriptionInfo>().orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun normalizePlmn(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val digits = raw.trim().replace("-", "").filter { it.isDigit() }
        if (digits.length !in 5..6) return null
        val mcc = digits.substring(0, 3)
        val mnc = digits.substring(3)
        if (mcc == "000") return null
        return "$mcc-$mnc"
    }

    private fun extractCellPlmn(c: CellInfo): String? {
        val raw = when (c) {
            is CellInfoNr -> {
                val id = c.cellIdentity as? CellIdentityNr
                if (!id?.mccString.isNullOrBlank() && !id?.mncString.isNullOrBlank()) "${id?.mccString}-${id?.mncString}" else null
            }
            is CellInfoLte -> if (!c.cellIdentity.mccString.isNullOrBlank() && !c.cellIdentity.mncString.isNullOrBlank()) "${c.cellIdentity.mccString}-${c.cellIdentity.mncString}" else null
            is CellInfoWcdma -> if (!c.cellIdentity.mccString.isNullOrBlank() && !c.cellIdentity.mncString.isNullOrBlank()) "${c.cellIdentity.mccString}-${c.cellIdentity.mncString}" else null
            is CellInfoGsm -> if (!c.cellIdentity.mccString.isNullOrBlank() && !c.cellIdentity.mncString.isNullOrBlank()) "${c.cellIdentity.mccString}-${c.cellIdentity.mncString}" else null
            else -> null
        }
        return normalizePlmn(raw)
    }

    private fun distinctPlmnSet(): Set<String> {
        val set = linkedSetOf<String>()
        for (c in discoveredCells.values) {
            extractCellPlmn(c)?.let { set += it }
        }
        set.addAll(discoveredOperators.keys)
        return set
    }

    private fun discoveredPlmnCsv(): String =
        distinctPlmnSet().joinToString(",")

    private fun totalDiscoveredCount(): Int =
        discoveredCells.size + discoveredOperators.keys.count { plmn ->
            discoveredCells.values.none { extractCellPlmn(it) == plmn }
        }

    private fun plmnBreakdownText(): String {
        val counts = linkedMapOf<String, Int>()
        for (c in discoveredCells.values) {
            val plmn = extractCellPlmn(c) ?: "unlabelled-RF"
            counts[plmn] = (counts[plmn] ?: 0) + 1
        }
        for (opPlmn in discoveredOperators.keys) {
            if (!counts.containsKey(opPlmn)) {
                counts[opPlmn] = 1
            }
        }
        if (counts.isEmpty()) return "none"
        return counts.entries.joinToString(", ") { "${it.key} (${it.value})" }
    }

    private fun plmnSummarySuffix(): String {
        if (discoveredCells.isEmpty() && discoveredOperators.isEmpty()) return ""
        return " [PLMNs: ${plmnBreakdownText()}]"
    }

    private fun appendTrace(msg: String) {
        rilTraceLog.add(msg)
        while (rilTraceLog.size > 80) {
            rilTraceLog.removeAt(0)
        }
    }

    private fun cellKey(info: CellInfo): String = when (info) {
        is CellInfoNr -> {
            val id = info.cellIdentity as? CellIdentityNr
            "NR:${id?.nrarfcn}:${id?.pci}:${id?.nci}:${id?.tac}:${id?.mccString}-${id?.mncString}"
        }
        is CellInfoLte -> {
            val id: CellIdentityLte = info.cellIdentity
            "LTE:${id.earfcn}:${id.pci}:${id.ci}:${id.tac}:${id.mccString}-${id.mncString}"
        }
        is CellInfoWcdma -> {
            val id: CellIdentityWcdma = info.cellIdentity
            "WCDMA:${id.uarfcn}:${id.psc}:${id.cid}:${id.mccString}-${id.mncString}"
        }
        is CellInfoGsm -> {
            val id: CellIdentityGsm = info.cellIdentity
            "GSM:${id.arfcn}:${id.bsic}:${id.cid}:${id.mccString}-${id.mncString}"
        }
        else -> "${info.javaClass.simpleName}:${info.hashCode()}"
    }

    private fun rilErrorName(code: Int): String = when (code) {
        NetworkScan.ERROR_MODEM_ERROR -> "ERROR_MODEM_ERROR(1)"
        NetworkScan.ERROR_INVALID_SCAN -> "ERROR_INVALID_SCAN(2)"
        NetworkScan.ERROR_MODEM_UNAVAILABLE -> "ERROR_MODEM_UNAVAILABLE(3)"
        NetworkScan.ERROR_UNSUPPORTED -> "ERROR_UNSUPPORTED(4)"
        NetworkScan.ERROR_RADIO_INTERFACE_ERROR -> "ERROR_RADIO_INTERFACE_ERROR(10000)"
        NetworkScan.ERROR_INVALID_SCANID -> "ERROR_INVALID_SCANID(10001)"
        NetworkScan.ERROR_INTERRUPTED -> "ERROR_INTERRUPTED(10002)"
        else -> "ERROR($code)"
    }

    private fun parsePhysicalChannelsFromDumpsys(): String {
        return runCatching {
            val proc = Runtime.getRuntime().exec(arrayOf("/system/bin/dumpsys", "telephony.registry"))
            val lines = mutableListOf<String>()
            BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line!!.trim()
                    if (l.contains("PhysicalChannelConfig") &&
                        (l.contains("BandwidthDownlinkKhz", ignoreCase = true))
                    ) {
                        lines += l
                    }
                }
            }
            proc.waitFor(2, TimeUnit.SECONDS)
            val tokens = linkedSetOf<String>()
            val bwRegex = Regex("(?:mCellBandwidthDownlinkKhz|cellBandwidthDownlinkKhz)=(\\d+)")
            val ratRegex = Regex("(?:mNetworkType|networkType)=([A-Za-z0-9_]+)")
            val bandRegex = Regex("(?:mBand|band)=(\\d+)")
            val chRegex = Regex("(?:mDownlinkChannelNumber|downlinkChannelNumber)=(\\d+)")
            val pciRegex = Regex("(?:mPhysicalCellId|physicalCellId)=(\\d+)")
            val statusRegex = Regex("(?:mConnectionStatus|connectionStatus)=([A-Za-z0-9_]+)")

            for (raw in lines) {
                val chunks = raw.split("PhysicalChannelConfig")
                for (chunk in chunks) {
                    val bw = bwRegex.find(chunk)?.groupValues?.get(1)?.toIntOrNull() ?: continue
                    if (bw <= 0 || bw > 400000) continue
                    val rat = ratRegex.find(chunk)?.groupValues?.get(1).orEmpty()
                    val band = bandRegex.find(chunk)?.groupValues?.get(1).orEmpty()
                    val ch = chRegex.find(chunk)?.groupValues?.get(1).orEmpty()
                    val pci = pciRegex.find(chunk)?.groupValues?.get(1).orEmpty()
                    val st = statusRegex.find(chunk)?.groupValues?.get(1).orEmpty()
                    tokens += "$rat|$band|$ch|$pci|$bw|$st"
                }
            }
            tokens.joinToString(";")
        }.getOrDefault("")
    }
}
