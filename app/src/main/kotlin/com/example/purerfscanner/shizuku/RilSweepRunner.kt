package com.example.purerfscanner.shizuku

import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.os.Messenger
import android.telephony.CellInfo
import android.telephony.NetworkScan
import android.telephony.NetworkScanRequest
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RilPhase
import com.example.purerfscanner.rf.PreferredNetworkFilter
import com.example.purerfscanner.shizuku.TelephonyBinderBridge.INVALID_SCAN_ID
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * Stateful 5-phase `ITelephony.requestNetworkScan` DAG execution engine running on a dedicated `HandlerThread`.
 * Automatically skips stages whose RAT is disabled by the OS Preferred Network Type, tracks per-stage countdown
 * deadlines, and harvests late-flushed `CALLBACK_SCAN_RESULTS` payloads triggered when `StepAdv` calls `stopNetworkScan`.
 */
internal class RilSweepRunner {

    companion object {
        private const val CALLBACK_SCAN_RESULTS = 1
        private const val CALLBACK_SCAN_ERROR = 2
        private const val CALLBACK_SCAN_COMPLETE = 3
        private const val CALLBACK_RESTRICTED_SCAN_RESULTS = 4
        private const val MAX_TRACE_ENTRIES = 80
        private const val BUSY_MODEM_RETRY_DELAY_MS = 3500L
    }

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val callbackThread = HandlerThread("PureRfRilMessenger").apply { start() }
    private val callbackHandler = Handler(callbackThread.looper)

    @Volatile var activeScanId: Int = INVALID_SCAN_ID
        private set
    @Volatile var activeScanSubId: Int = -1
        private set
    @Volatile var shellPermDiag: String = "pending"
        private set

    @Volatile private var activeStageId: String = ""
    @Volatile private var activeStageStartedAtMs: Long = 0L
    @Volatile private var activeStageDeadlineMs: Long = 0L
    @Volatile private var activeStageCallbacksReceived: Int = 0
    @Volatile private var activeAllowedRats: Set<RatType> = PreferredNetworkFilter.ALL_RATS
    @Volatile private var cachedAllowedRatsBySub: Map<Int, Set<RatType>> = emptyMap()
    @Volatile private var lastAllowedRatsRefreshMs: Long = 0L
    @Volatile private var scanActive: Boolean = false
    @Volatile private var continuousMode: Boolean = false
    @Volatile private var sweepGeneration: Int = 0
    @Volatile private var sweepStartedAtMs: Long = 0L
    @Volatile private var lastCompletedElapsedSec: Int = 0
    @Volatile private var activePhaseNum: Int = 0
    @Volatile private var activeStageLabel: String = "Idle"
    @Volatile private var modemBusyRetryStageId: String = ""
    @Volatile private var syncPlmnFallbackRunning: Boolean = false
    @Volatile private var shellPermsEnsured: Boolean = false
    @Volatile private var statusHeadline: String = "Ready for 5-phase RIL sweep"

    private val discoveredCells = ConcurrentHashMap<String, CellInfo>()
    private val discoveredOperators = ConcurrentHashMap<String, String>()
    private val generationScanStages = ConcurrentHashMap<Int, RilStage>()
    private val rilTraceLog = CopyOnWriteArrayList<String>()

    private val scanMessenger: Messenger = Messenger(
        object : Handler(callbackThread.looper) {
            override fun handleMessage(msg: Message) = handleTelephonyScanMessage(msg)
        }
    )

    fun start(subId: Int, continuous: Boolean): String {
        stopActiveHardwareScanOnly()
        val gen = ++sweepGeneration
        continuousMode = continuous
        generationScanStages.clear()
        rilTraceLog.clear()
        modemBusyRetryStageId = ""
        syncPlmnFallbackRunning = false
        sweepStartedAtMs = System.currentTimeMillis()
        lastCompletedElapsedSec = 0

        val iTelephony = TelephonyBinderBridge.obtainITelephony()
            ?: return "ERROR: Telephony binder unavailable"
        val resolvedSubId = TelephonyBinderBridge.resolveValidSubId(subId)
        activeScanSubId = resolvedSubId

        val bySub = TelephonyBinderBridge.queryAllowedRatsByActiveSub(iTelephony, resolvedSubId)
        cachedAllowedRatsBySub = bySub
        lastAllowedRatsRefreshMs = System.currentTimeMillis()
        val allowedRats = bySub[resolvedSubId] ?: PreferredNetworkFilter.ALL_RATS
        activeAllowedRats = allowedRats

        pruneDisabledRatCells(allowedRats)

        val entry = RilSweepCatalog.firstEnabledStage(allowedRats)
        if (entry == null) {
            activeStageDeadlineMs = 0L
            activeStageLabel = "LTE & 5G Disabled by OS"
            statusHeadline = "Skipped RIL sweep · LTE & 5G disabled in SIM settings"
            appendTrace("SkipAll(rats=$allowedRats)")
            return statusHeadline
        }

        scanActive = true
        activePhaseNum = entry.phase.number
        activeStageLabel = entry.label
        activeStageDeadlineMs = System.currentTimeMillis() + entry.dwellSec * 1000L
        statusHeadline = "Starting RIL sweep..."

        callbackHandler.post {
            if (sweepGeneration != gen) return@post
            ensureShellLocationGrants()
            appendTrace("Start(sub=$resolvedSubId,rats=${allowedRats.joinToString("+") { it.name }},$shellPermDiag)")
            launchStage(iTelephony, resolvedSubId, entry.id, gen)
        }
        return "Sweep started"
    }

    fun stop() {
        sweepGeneration++
        generationScanStages.clear()
        continuousMode = false
        if (scanActive && sweepStartedAtMs > 0L) lastCompletedElapsedSec = currentElapsedSeconds()
        stopActiveHardwareScanOnly()
        activeStageLabel = "Paused"
        statusHeadline = "Sweep paused · ${conciseCountSummary()}"
    }

    fun setContinuous(enabled: Boolean) {
        continuousMode = enabled
        appendTrace("ContMode=$enabled")
    }

    fun clearDiscovered() {
        discoveredCells.clear()
        discoveredOperators.clear()
        if (!scanActive) generationScanStages.clear()
        rilTraceLog.clear()
        if (!scanActive && !syncPlmnFallbackRunning) {
            lastCompletedElapsedSec = 0
            activePhaseNum = 0
            activeStageDeadlineMs = 0L
            activeStageLabel = "Idle"
            statusHeadline = "Cleared · Ready for RIL sweep"
        }
    }

    fun encodeStatus(): String {
        val now = System.currentTimeMillis()
        if (now - lastAllowedRatsRefreshMs >= 3000L) {
            refreshAllowedRatsCache(now)
        }
        val isNowActive = scanActive || syncPlmnFallbackRunning
        val elapsedSec = if (isNowActive && sweepStartedAtMs > 0L) currentElapsedSeconds() else lastCompletedElapsedSec
        val remainingSec = if (isNowActive && !syncPlmnFallbackRunning && activeStageDeadlineMs > 0L) {
            val remMs = (activeStageDeadlineMs - now).coerceAtLeast(0L)
            ((remMs + 999L) / 1000L).toInt()
        } else {
            0
        }
        val phase = when {
            activePhaseNum in 1..RilPhase.TOTAL_COUNT -> activePhaseNum
            isNowActive -> 1
            else -> RilPhase.TOTAL_COUNT
        }
        return RilIpcCodec.encodeScanStatus(
            isActive = isNowActive,
            discoveredCount = totalDiscoveredCount(),
            phaseIndex = phase,
            elapsedSeconds = elapsedSec,
            stageRemainingSeconds = remainingSec,
            allowedRatsBySub = cachedAllowedRatsBySub,
            discoveredPlmns = distinctPlmnSet(),
            stageLabel = activeStageLabel,
            statusMessage = statusHeadline
        )
    }

    fun snapshotCells(): MutableList<CellInfo> = ArrayList(discoveredCells.values)
    fun snapshotOperatorsPayload(): String = discoveredOperators.values.joinToString(";")

    fun appendDiagnosticsSummary(sb: StringBuilder) {
        sb.append("\nAllowedRATs: ").append(activeAllowedRats.joinToString(", ") { it.name })
        if (totalDiscoveredCount() > 0) sb.append("\nPLMNs: ").append(plmnBreakdownText())
        if (rilTraceLog.isNotEmpty()) sb.append("\nTrace: ").append(rilTraceLog.takeLast(60).joinToString(" -> "))
    }

    fun shutdown() {
        stop()
        runCatching { bgExecutor.shutdownNow() }
        runCatching { callbackThread.quitSafely() }
    }

    private fun refreshAllowedRatsCache(nowMs: Long) {
        lastAllowedRatsRefreshMs = nowMs
        runCatching {
            val iTel = TelephonyBinderBridge.obtainITelephony()
            val bySub = TelephonyBinderBridge.queryAllowedRatsByActiveSub(iTel, activeScanSubId)
            if (bySub.isNotEmpty()) {
                cachedAllowedRatsBySub = bySub
                bySub[activeScanSubId]?.let { activeAllowedRats = it }
            }
        }
    }

    private fun pruneDisabledRatCells(allowedRats: Set<RatType>) {
        if (allowedRats.size == PreferredNetworkFilter.ALL_RATS.size) return
        val iter = discoveredCells.entries.iterator()
        while (iter.hasNext()) {
            val key = iter.next().key
            val cellRat = when {
                key.startsWith("NR:") -> RatType.NR
                key.startsWith("LTE:") -> RatType.LTE
                key.startsWith("WCDMA:") -> RatType.WCDMA
                key.startsWith("GSM:") -> RatType.GSM
                else -> null
            }
            if (cellRat != null && cellRat !in allowedRats) {
                iter.remove()
            }
        }
    }

    private fun stopActiveHardwareScanOnly() {
        callbackHandler.removeCallbacksAndMessages(null)
        val sid = activeScanId
        val sub = activeScanSubId
        activeScanId = INVALID_SCAN_ID
        activeStageDeadlineMs = 0L
        scanActive = false
        syncPlmnFallbackRunning = false
        if (sid != INVALID_SCAN_ID) {
            TelephonyBinderBridge.stopNetworkScan(TelephonyBinderBridge.obtainITelephony(), sub, sid)
        }
    }

    private fun handleTelephonyScanMessage(msg: Message) {
        val gen = sweepGeneration
        val scanId = msg.arg2
        val isCurrentActive = activeScanId != INVALID_SCAN_ID && scanId == activeScanId
        if (!isCurrentActive) {
            val lateStage = generationScanStages[scanId]
            if (lateStage != null &&
                (msg.what == CALLBACK_SCAN_RESULTS || msg.what == CALLBACK_RESTRICTED_SCAN_RESULTS)
            ) {
                val cells = TelephonyBinderBridge.extractCellsFromMessage(msg) {
                    appendTrace("BundleErr:${it.javaClass.simpleName}")
                }
                for (c in cells) discoveredCells[TelephonyBinderBridge.cellKey(c)] = c
                appendTrace("FlushCb${msg.what}[${lateStage.shortTag}](+${cells.size},tot=${totalDiscoveredCount()})")
                return
            }
            appendTrace("IgnMsg(what=${msg.what},id=$scanId!=act=$activeScanId)")
            return
        }
        val stage = RilSweepCatalog.stages[activeStageId]

        when (msg.what) {
            CALLBACK_SCAN_RESULTS, CALLBACK_RESTRICTED_SCAN_RESULTS -> {
                val cells = TelephonyBinderBridge.extractCellsFromMessage(msg) {
                    appendTrace("BundleErr:${it.javaClass.simpleName}")
                }
                for (c in cells) discoveredCells[TelephonyBinderBridge.cellKey(c)] = c
                activeStageCallbacksReceived += cells.size
                val tag = if (msg.what == CALLBACK_RESTRICTED_SCAN_RESULTS) " (restricted)" else ""
                appendTrace("Cb${msg.what}[${stage?.shortTag ?: "?"}](+${cells.size},tot=${totalDiscoveredCount()})")
                statusHeadline = "${stage?.label ?: "RIL Sweep"} · ${conciseCountSummary()}$tag"
            }
            CALLBACK_SCAN_COMPLETE -> {
                val durMs = System.currentTimeMillis() - activeStageStartedAtMs
                appendTrace("Done[${stage?.shortTag ?: "?"}](${durMs}ms,tot=${totalDiscoveredCount()})")
                activeScanId = INVALID_SCAN_ID
                val instantEmpty = durMs < 2200L && activeStageCallbacksReceived == 0 && !stage?.onErrorId.isNullOrEmpty()
                advanceOrFinish(gen, if (instantEmpty) stage?.onErrorId else stage?.onCompleteId, true, null)
            }
            CALLBACK_SCAN_ERROR -> {
                val errName = TelephonyBinderBridge.rilErrorName(msg.arg1)
                appendTrace("Err[${stage?.shortTag ?: "?"}]:$errName")
                activeScanId = INVALID_SCAN_ID
                if (msg.arg1 == NetworkScan.ERROR_MODEM_UNAVAILABLE && stage != null && modemBusyRetryStageId != stage.id) {
                    scheduleBusyModemRetry(stage, gen)
                    return
                }
                advanceOrFinish(gen, stage?.onErrorId, false, errName)
            }
            else -> appendTrace("Msg(${msg.what})")
        }
    }

    private fun scheduleBusyModemRetry(stage: RilStage, gen: Int) {
        modemBusyRetryStageId = stage.id
        scanActive = true
        activeStageDeadlineMs = System.currentTimeMillis() + BUSY_MODEM_RETRY_DELAY_MS
        activeStageLabel = "Modem busy · Retrying ${stage.label}"
        statusHeadline = "Modem busy · Retrying ${stage.label}..."
        appendTrace("WaitRetry[${stage.shortTag}]")
        val subId = activeScanSubId
        callbackHandler.postDelayed({
            if (sweepGeneration == gen) {
                TelephonyBinderBridge.obtainITelephony()?.let { launchStage(it, subId, stage.id, gen) }
            }
        }, BUSY_MODEM_RETRY_DELAY_MS)
    }

    private fun advanceOrFinish(gen: Int, nextStageId: String?, completedCleanly: Boolean, lastErr: String?) {
        val nextEnabled = RilSweepCatalog.nextEnabledStage(nextStageId, activeAllowedRats)
        if (nextEnabled != null) {
            TelephonyBinderBridge.obtainITelephony()?.let {
                launchStage(it, activeScanSubId, nextEnabled.id, gen)
                return
            }
        }
        finishOrRunPlmnFallback(gen, completedCleanly, lastErr)
    }

    private fun launchStage(iTelephony: Any, subId: Int, stageId: String, gen: Int) {
        if (sweepGeneration != gen) return
        val stage = RilSweepCatalog.nextEnabledStage(stageId, activeAllowedRats) ?: run {
            finishOrRunPlmnFallback(gen, true, null)
            return
        }

        val now = System.currentTimeMillis()
        activeStageId = stage.id
        activeStageStartedAtMs = now
        activeStageDeadlineMs = if (stage.dwellSec > 0) now + stage.dwellSec * 1000L else 0L
        activeStageCallbacksReceived = 0
        activePhaseNum = stage.phase.number
        activeStageLabel = stage.label
        scanActive = true
        statusHeadline = "Phase ${stage.phase.number}/${RilPhase.TOTAL_COUNT} · ${stage.label}"

        val request = NetworkScanRequest(
            NetworkScanRequest.SCAN_TYPE_ONE_SHOT,
            stage.toRadioAccessSpecifiers(),
            5,
            stage.maxSearchSec.coerceIn(60, 240),
            true,
            3,
            null
        )

        try {
            val scanId = TelephonyBinderBridge.requestNetworkScan(iTelephony, subId, request, scanMessenger)
            if (scanId <= INVALID_SCAN_ID) {
                appendTrace("BadId($scanId)[${stage.shortTag}]")
                advanceOrFinish(gen, stage.onErrorId, false, "scanId=$scanId")
                return
            }
            activeScanId = scanId
            generationScanStages[scanId] = stage
            appendTrace("Run[${stage.shortTag}](id=$scanId)")

            if (stage.dwellSec in 4..90) {
                callbackHandler.postDelayed({
                    if (sweepGeneration == gen && activeScanId == scanId && activeStageId == stage.id) {
                        appendTrace("StepAdv[${stage.shortTag}](${stage.dwellSec}s)")
                        TelephonyBinderBridge.stopNetworkScan(iTelephony, subId, scanId)
                        activeScanId = INVALID_SCAN_ID
                        val nextEnabled = RilSweepCatalog.nextEnabledStage(stage.onCompleteId, activeAllowedRats)
                        if (nextEnabled != null) {
                            callbackHandler.postDelayed({
                                if (sweepGeneration == gen) launchStage(iTelephony, subId, nextEnabled.id, gen)
                            }, 350L)
                        } else {
                            finishOrRunPlmnFallback(gen, true, null)
                        }
                    }
                }, stage.dwellSec * 1000L)
            }
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            appendTrace("Exc[${stage.shortTag}]:${cause.javaClass.simpleName}")
            advanceOrFinish(gen, stage.onErrorId, false, cause.javaClass.simpleName)
        }
    }

    private fun finishOrRunPlmnFallback(gen: Int, completedCleanly: Boolean, lastErr: String?) {
        if (sweepGeneration != gen) return
        activeStageDeadlineMs = 0L
        val iTel = TelephonyBinderBridge.obtainITelephony()
        if (continuousMode && iTel != null) {
            refreshAllowedRatsCache(System.currentTimeMillis())
            val firstStage = RilSweepCatalog.firstEnabledStage(activeAllowedRats)
            if (firstStage != null) {
                appendTrace("Loop->${firstStage.shortTag}")
                scanActive = true
                activePhaseNum = firstStage.phase.number
                activeStageLabel = "Continuous loop · Restarting"
                statusHeadline = "Looping · ${conciseCountSummary()}"
                callbackHandler.postDelayed({
                    if (sweepGeneration == gen && continuousMode) {
                        launchStage(iTel, activeScanSubId, firstStage.id, gen)
                    }
                }, 600L)
                return
            }
        }
        if (iTel != null && distinctPlmnSet().size < 2 && !syncPlmnFallbackRunning) {
            appendTrace("AutoChain->SyncPLMN(plmns=${distinctPlmnSet().size})")
            launchSyncOperatorPlmnScan(iTel, activeScanSubId, gen)
            return
        }
        val summary = conciseCountSummary()
        val headline = if (completedCleanly || totalDiscoveredCount() > 0) {
            "Sweep complete · $summary"
        } else {
            "Sweep ended (${lastErr ?: "no cells"}) · $summary"
        }
        completeSweepState(gen, headline)
    }

    private fun launchSyncOperatorPlmnScan(iTelephony: Any, subId: Int, gen: Int) {
        scanActive = true
        syncPlmnFallbackRunning = true
        activeStageDeadlineMs = 0L
        activePhaseNum = RilPhase.TOTAL_COUNT
        activeStageLabel = "Deep PLMN Operator Query"
        statusHeadline = "Phase ${RilPhase.TOTAL_COUNT}/${RilPhase.TOTAL_COUNT} · Deep PLMN query..."
        appendTrace("SyncPLMN(sub=$subId)")

        bgExecutor.execute {
            try {
                val res = TelephonyBinderBridge.querySyncNetworkOperators(iTelephony, subId)
                if (sweepGeneration != gen) return@execute
                if (res != null) {
                    for ((plmn, encoded) in res.second) discoveredOperators[plmn] = encoded
                    appendTrace("SyncOK(st=${res.first},ops=${res.second.size})")
                } else {
                    appendTrace("SyncUnavailable")
                }
            } catch (t: Throwable) {
                val cause = (t as? InvocationTargetException)?.targetException ?: t
                appendTrace("SyncExc:${cause.javaClass.simpleName}")
            }
            completeSweepState(gen, "Sweep complete · ${conciseCountSummary()}")
        }
    }

    private fun completeSweepState(gen: Int, headline: String) {
        if (sweepGeneration != gen) return
        lastCompletedElapsedSec = currentElapsedSeconds()
        activeStageDeadlineMs = 0L
        syncPlmnFallbackRunning = false
        scanActive = false
        activePhaseNum = RilPhase.TOTAL_COUNT
        activeStageLabel = "Sweep Complete"
        statusHeadline = headline
    }

    private fun ensureShellLocationGrants() {
        if (shellPermsEnsured) return
        val (ok, diag) = ModemDumpsysParser.grantShellLocationPermissions(TelephonyBinderBridge.callerPackageForUid())
        shellPermsEnsured = ok
        shellPermDiag = diag
    }

    private fun currentElapsedSeconds(): Int =
        ((System.currentTimeMillis() - sweepStartedAtMs) / 1000L).toInt().coerceAtLeast(0)

    private fun distinctPlmnSet(): Set<String> = buildSet {
        for (c in discoveredCells.values) TelephonyBinderBridge.extractCellPlmn(c)?.let(::add)
        addAll(discoveredOperators.keys)
    }

    private fun totalDiscoveredCount(): Int =
        discoveredCells.size + discoveredOperators.keys.count { plmn ->
            discoveredCells.values.none { TelephonyBinderBridge.extractCellPlmn(it) == plmn }
        }

    private fun conciseCountSummary(): String {
        val cells = totalDiscoveredCount()
        val plmns = distinctPlmnSet().size
        return if (plmns > 0) "$cells cells · $plmns PLMNs" else "$cells cells"
    }

    private fun plmnBreakdownText(): String {
        val counts = linkedMapOf<String, Int>()
        for (c in discoveredCells.values) {
            val plmn = TelephonyBinderBridge.extractCellPlmn(c)
                ?.let(com.example.purerfscanner.rf.PlmnRegistry::formatWithOwner)
                ?: "unlabelled"
            counts[plmn] = (counts[plmn] ?: 0) + 1
        }
        for (opPlmn in discoveredOperators.keys) {
            counts.putIfAbsent(com.example.purerfscanner.rf.PlmnRegistry.formatWithOwner(opPlmn), 1)
        }
        return if (counts.isEmpty()) "none" else counts.entries.joinToString(", ") { "${it.key} ×${it.value}" }
    }

    private fun appendTrace(msg: String) {
        rilTraceLog.add(msg)
        while (rilTraceLog.size > MAX_TRACE_ENTRIES) rilTraceLog.removeAt(0)
    }
}
