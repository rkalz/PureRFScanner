package com.example.purerfscanner.ui

import android.app.Application
import android.telephony.SubscriptionManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.purerfscanner.BuildConfig
import com.example.purerfscanner.model.FrequencyCacheEntry
import com.example.purerfscanner.model.InferenceTier
import com.example.purerfscanner.model.NetworkSelectionState
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.ResolvedAntennaCell
import com.example.purerfscanner.model.ScanModeAssessment
import com.example.purerfscanner.model.SecurityAuditStatus
import com.example.purerfscanner.model.ServingRadioMode
import com.example.purerfscanner.model.SimSubscriptionSnapshot
import com.example.purerfscanner.rf.CellInfoMapper
import com.example.purerfscanner.rf.DualSimCellScanner
import com.example.purerfscanner.rf.ObservationFusion
import com.example.purerfscanner.rf.PreferredNetworkFilter
import com.example.purerfscanner.rf.PureRfInferenceEngine
import com.example.purerfscanner.rf.ScanModeEvaluator
import com.example.purerfscanner.service.BackgroundScanPolicy
import com.example.purerfscanner.service.RfSweepForegroundService
import com.example.purerfscanner.shizuku.PrivilegedTelemetryBundle
import com.example.purerfscanner.shizuku.ShizukuConnectionState
import com.example.purerfscanner.shizuku.ShizukuController
import com.example.purerfscanner.shizuku.ShizukuUiSnapshot
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PureRfUiState(
    val hasPermissions: Boolean = false,
    val isScanning: Boolean = false,
    val isSystemLocationOn: Boolean = true,
    val securityAudit: SecurityAuditStatus = SecurityAuditStatus(false, emptyList()),
    val subscriptions: List<SimSubscriptionSnapshot> = emptyList(),
    val allowedRats: Set<RatType> = PreferredNetworkFilter.ALL_RATS,
    val scanModeAssessment: ScanModeAssessment = ScanModeEvaluator.evaluate(emptyList()),
    val allCells: List<ResolvedAntennaCell> = emptyList(),
    val cacheEntries: List<FrequencyCacheEntry> = emptyList(),
    val lastScanTimeFormatted: String = "Ready",
    val scanCount: Int = 0,
    val warnings: List<String> = emptyList(),
    val simFilter: SimFilter = SimFilter.ALL,
    val roleFilter: RoleFilter = RoleFilter.ALL,
    val ratFilter: RatType? = null,
    val tierFilter: InferenceTier? = null,
    val deduplicateCrossSimTwins: Boolean = true,
    val continuousScanEnabled: Boolean = false,
    val shizuku: ShizukuUiSnapshot = ShizukuUiSnapshot()
)

class PureRfViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private val TIME_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
        private const val RIL_POLL_INTERVAL_MS = 1000L
        private const val MAX_SINGLE_SWEEP_POLL_TICKS = 260
    }

    private val appContext = application.applicationContext
    private val scanner = DualSimCellScanner(appContext)
    val shizukuController = ShizukuController(appContext)
    private val inferenceEngine = PureRfInferenceEngine()

    private val _uiState = MutableStateFlow(
        PureRfUiState(
            hasPermissions = scanner.hasRequiredPermissions(),
            isSystemLocationOn = scanner.isSystemLocationEnabled(),
            securityAudit = scanner.getSecurityAudit()
        )
    )
    val uiState: StateFlow<PureRfUiState> = _uiState.asStateFlow()

    private var manualScanJob: Job? = null
    private var sweepMonitorJob: Job? = null
    private var hasTriggeredInitialOpenSweep: Boolean = false
    private var wasSweepPausedByBackground: Boolean = false

    @Volatile private var isAppInForeground: Boolean = false
    @Volatile private var manualBackgroundEligible: Boolean = false

    init {
        RfSweepForegroundService.onStopRequestedFromNotification = {
            stopShizukuRilSweep()
        }
        shizukuController.onServiceBoundReady = {
            if (scanner.hasRequiredPermissions() && (isAppInForeground || canRunInBackgroundNow(true))) {
                startShizukuRilSweepAndMonitor()
            }
        }
        viewModelScope.launch {
            shizukuController.state.collect { shizSnap ->
                _uiState.update { it.copy(shizuku = shizSnap) }
            }
        }
    }

    fun onAppForeground() {
        isAppInForeground = true
        RfSweepForegroundService.stopProgress(appContext)
        RfSweepForegroundService.dismissCompletionNotification(appContext)

        viewModelScope.launch(Dispatchers.IO) {
            shizukuController.refreshShizukuStatus()
        }
        val granted = scanner.hasRequiredPermissions()
        _uiState.update {
            it.copy(
                hasPermissions = granted,
                isSystemLocationOn = scanner.isSystemLocationEnabled()
            )
        }
        if (granted && !hasTriggeredInitialOpenSweep) {
            hasTriggeredInitialOpenSweep = true
            triggerManualScan()
        } else if (
            granted &&
            wasSweepPausedByBackground &&
            _uiState.value.continuousScanEnabled &&
            shizukuController.state.value.state == ShizukuConnectionState.READY &&
            !shizukuController.state.value.rilScanActive
        ) {
            wasSweepPausedByBackground = false
            manualBackgroundEligible = false
            startShizukuRilSweepAndMonitor()
        } else {
            wasSweepPausedByBackground = false
            if (granted && sweepMonitorJob?.isActive != true && manualScanJob?.isActive != true) {
                viewModelScope.launch(Dispatchers.IO) {
                    executeLiveSnapshot(blockingModemWait = false)
                }
            }
        }
    }

    fun onAppPausing() {
        if (canRunInBackgroundNow()) {
            publishBackgroundProgressNotification()
        } else {
            RfSweepForegroundService.stopProgress(appContext)
        }
    }

    fun onAppBackground() {
        isAppInForeground = false
        if (canRunInBackgroundNow()) {
            publishBackgroundProgressNotification()
            return
        }

        manualBackgroundEligible = false
        RfSweepForegroundService.stopProgress(appContext)
        manualScanJob?.cancel()
        manualScanJob = null
        sweepMonitorJob?.cancel()
        sweepMonitorJob = null
        if (shizukuController.state.value.rilScanActive) {
            wasSweepPausedByBackground = _uiState.value.continuousScanEnabled
            viewModelScope.launch(Dispatchers.IO) {
                shizukuController.stopRilSweep()
                executeLiveSnapshot(blockingModemWait = false)
            }
        }
    }

    fun onPermissionsResult() {
        val granted = scanner.hasRequiredPermissions()
        _uiState.update {
            it.copy(
                hasPermissions = granted,
                isSystemLocationOn = scanner.isSystemLocationEnabled()
            )
        }
        if (granted) {
            hasTriggeredInitialOpenSweep = true
            triggerManualScan()
        }
    }

    fun triggerManualScan() {
        if (!scanner.hasRequiredPermissions()) {
            _uiState.update { it.copy(hasPermissions = false) }
            return
        }
        manualScanJob?.cancel()
        sweepMonitorJob?.cancel()
        manualBackgroundEligible = isAppInForeground && !_uiState.value.continuousScanEnabled
        inferenceEngine.clearSessionCache()
        _uiState.update { it.copy(isScanning = true, allCells = emptyList(), cacheEntries = emptyList()) }

        manualScanJob = viewModelScope.launch(Dispatchers.IO) {
            if (shizukuController.state.value.state == ShizukuConnectionState.READY) {
                shizukuController.clearDiscoveredRilCells()
            }
            executeLiveSnapshot(blockingModemWait = true)
            when (shizukuController.state.value.state) {
                ShizukuConnectionState.READY -> startShizukuRilSweepAndMonitor()
                ShizukuConnectionState.BINDING_USER_SERVICE -> Unit
                else -> onManualSweepFinishedNaturally()
            }
        }
    }

    private fun startShizukuRilSweepAndMonitor() {
        sweepMonitorJob?.cancel()
        sweepMonitorJob = viewModelScope.launch(Dispatchers.IO) {
            val stateSnap = _uiState.value
            val sweepSub = pickPreferredRilSweepSub(stateSnap.subscriptions)
            val subId = sweepSub?.subscriptionId
                ?: SubscriptionManager.getDefaultSubscriptionId()
            val allowedHint = shizukuController.state.value.allowedRatsBySub[subId]
                ?: sweepSub?.allowedRats
                ?: stateSnap.allowedRats
            shizukuController.startRilAllCarrierSweep(
                subId = subId,
                continuous = stateSnap.continuousScanEnabled,
                allowedRatsHint = allowedHint
            )
            if (!isAppInForeground && canRunInBackgroundNow()) {
                publishBackgroundProgressNotification()
            }

            var ticks = 0
            while (isActive && (_uiState.value.continuousScanEnabled || ticks < MAX_SINGLE_SWEEP_POLL_TICKS)) {
                delay(RIL_POLL_INTERVAL_MS)
                ticks++
                executeLiveSnapshot(blockingModemWait = false)
                if (!shizukuController.state.value.rilScanActive) {
                    executeLiveSnapshot(blockingModemWait = false)
                    onManualSweepFinishedNaturally()
                    return@launch
                }
                if (!isAppInForeground) {
                    if (canRunInBackgroundNow()) {
                        publishBackgroundProgressNotification()
                    } else {
                        shizukuController.stopRilSweep()
                        RfSweepForegroundService.stopProgress(appContext)
                        return@launch
                    }
                }
            }

            if (isActive && !_uiState.value.continuousScanEnabled) {
                shizukuController.stopRilSweep()
                executeLiveSnapshot(blockingModemWait = false)
                onManualSweepFinishedNaturally()
            }
        }
    }

    private fun canRunInBackgroundNow(forceRunningOverride: Boolean = false): Boolean {
        val shiz = shizukuController.state.value
        val runningOrBinding = forceRunningOverride ||
            manualScanJob?.isActive == true ||
            sweepMonitorJob?.isActive == true ||
            shiz.rilScanActive ||
            shiz.state == ShizukuConnectionState.BINDING_USER_SERVICE
        return BackgroundScanPolicy.canContinueInBackground(
            continuousScanEnabled = _uiState.value.continuousScanEnabled,
            manualSweepInitiatedInForeground = manualBackgroundEligible,
            isScanRunningOrBinding = runningOrBinding
        )
    }

    private fun publishBackgroundProgressNotification() {
        val snap = _uiState.value
        val shiz = snap.shizuku
        val (title, body) = BackgroundScanPolicy.formatProgressNotification(
            phaseIndex = shiz.rilPhaseIndex,
            phaseTotal = shiz.rilPhaseTotal,
            stageLabel = shiz.rilActiveStageLabel,
            stageRemainingSeconds = shiz.rilStageRemainingSeconds,
            discoveredCount = snap.allCells.size.coerceAtLeast(shiz.rilDiscoveredCount)
        )
        RfSweepForegroundService.startOrUpdateProgress(appContext, title, body)
    }

    private fun onManualSweepFinishedNaturally() {
        val shouldNotify = !isAppInForeground &&
            manualBackgroundEligible &&
            !_uiState.value.continuousScanEnabled
        manualBackgroundEligible = false
        RfSweepForegroundService.stopProgress(appContext)
        if (shouldNotify) {
            val snap = _uiState.value
            val (title, body) = BackgroundScanPolicy.formatCompletionNotification(
                cells = snap.allCells,
                elapsedSeconds = snap.shizuku.rilElapsedSeconds
            )
            RfSweepForegroundService.postCompletionNotification(appContext, title, body)
        }
    }

    private suspend fun executeLiveSnapshot(blockingModemWait: Boolean) = withContext(Dispatchers.IO) {
        try {
            val live = scanner.scanAllSubscriptions(blockingModemWait = blockingModemWait)
            val shizukuReady = shizukuController.state.value.state == ShizukuConnectionState.READY
            val bundle = if (shizukuReady) {
                shizukuController.pollPrivilegedTelemetry()
            } else {
                PrivilegedTelemetryBundle(emptyList(), "", emptyList())
            }

            val hasActiveNrPhys = bundle.physicalChannels.any {
                it.ratLabel.contains("NR", ignoreCase = true) &&
                    it.statusLabel.contains("Serving", ignoreCase = true)
            }
            val singleConnectedSub = live.subscriptions.count {
                it.servingCount > 0 || !it.networkPlmn.isNullOrBlank()
            } == 1
            val effectiveSubs = live.subscriptions.map { sub ->
                val privAllowed = bundle.allowedRatsBySub[sub.subscriptionId] ?: sub.allowedRats
                val subObs = live.observations.filter {
                    it.subscriptionId == sub.subscriptionId && it.rat in privAllowed
                }
                val serving = subObs.count { it.isServingOrRegistered }
                val nrStillAllowed = RatType.NR in privAllowed
                val physProvesNsa = singleConnectedSub && serving > 0 && hasActiveNrPhys && nrStillAllowed &&
                    sub.actualRadioMode == ServingRadioMode.LTE_STAR
                val nextMode = when {
                    physProvesNsa -> ServingRadioMode.NR_NSA
                    !nrStillAllowed && (sub.actualRadioMode == ServingRadioMode.LTE_STAR || sub.actualRadioMode == ServingRadioMode.NR_NSA) ->
                        ServingRadioMode.LTE
                    else -> sub.actualRadioMode
                }
                val nextBrand = if (!nrStillAllowed && nextMode == ServingRadioMode.LTE) "LTE" else sub.dataRatLabel
                sub.copy(
                    allowedRats = privAllowed,
                    servingCount = serving,
                    neighborCount = (subObs.size - serving).coerceAtLeast(0),
                    has5gUliWithoutNr = nextMode == ServingRadioMode.LTE_STAR,
                    actualRadioMode = nextMode,
                    dataRatLabel = nextBrand
                )
            }
            val effectiveSubById = effectiveSubs.associateBy { it.subscriptionId }
            val effectiveLiveObs = live.observations.map { obs ->
                val sub = effectiveSubById[obs.subscriptionId]
                if (sub == null || !obs.isServingOrRegistered) {
                    obs
                } else {
                    obs.copy(
                        has5gUliWithoutNr = obs.has5gUliWithoutNr && sub.actualRadioMode == ServingRadioMode.LTE_STAR,
                        servingRadioMode = sub.actualRadioMode,
                        servingBrandingLabel = sub.dataRatLabel
                    )
                }
            }
            val effectiveAllowedRats = when {
                effectiveSubs.isNotEmpty() -> effectiveSubs.flatMap { it.allowedRats }.toSet()
                bundle.allowedRatsBySub.isNotEmpty() -> bundle.allowedRatsBySub.values.flatten().toSet()
                else -> PreferredNetworkFilter.ALL_RATS
            }.ifEmpty { PreferredNetworkFilter.ALL_RATS }

            val sweepSub = pickPreferredRilSweepSub(effectiveSubs)
            val sweepSubId = sweepSub?.subscriptionId ?: SubscriptionManager.getDefaultSubscriptionId()
            val sweepSlot = sweepSub?.simSlotIndex ?: 0

            val resolved = ObservationFusion.fuseAndResolve(
                subscriptions = effectiveSubs,
                liveObservations = effectiveLiveObs,
                rilObservations = CellInfoMapper.mapShizukuRilCells(bundle.rilCells, sweepSubId, sweepSlot),
                operatorObservations = CellInfoMapper.mapDiscoveredOperatorsPayload(bundle.operatorsPayload, sweepSubId, sweepSlot),
                physicalChannels = bundle.physicalChannels,
                engine = inferenceEngine,
                scannedAtEpochMs = live.scannedAtEpochMs,
                allowedRatsBySub = bundle.allowedRatsBySub,
                shizukuRilReady = shizukuReady
            )

            val formattedTime = Instant.ofEpochMilli(live.scannedAtEpochMs)
                .atZone(ZoneId.systemDefault())
                .format(TIME_FORMATTER)

            _uiState.update { prev ->
                prev.copy(
                    isScanning = false,
                    isSystemLocationOn = live.isSystemLocationToggleOn,
                    subscriptions = effectiveSubs,
                    allowedRats = effectiveAllowedRats,
                    ratFilter = prev.ratFilter?.takeIf { it in effectiveAllowedRats },
                    scanModeAssessment = ScanModeEvaluator.evaluate(effectiveSubs),
                    allCells = resolved,
                    cacheEntries = inferenceEngine.snapshotCacheEntries(),
                    lastScanTimeFormatted = formattedTime,
                    scanCount = prev.scanCount + 1,
                    warnings = live.warnings
                )
            }
        } catch (_: Throwable) {
            _uiState.update { it.copy(isScanning = false) }
        }
    }

    fun clearRfCache() {
        inferenceEngine.clearSessionCache()
        _uiState.update { it.copy(cacheEntries = emptyList()) }
        if (_uiState.value.hasPermissions) {
            triggerManualScan()
        }
    }

    fun setSimFilter(filter: SimFilter) = _uiState.update { it.copy(simFilter = filter) }
    fun setRoleFilter(filter: RoleFilter) = _uiState.update { it.copy(roleFilter = filter) }
    fun setRatFilter(rat: RatType?) = _uiState.update {
        it.copy(ratFilter = if (it.ratFilter == rat) null else rat)
    }
    fun setTierFilter(tier: InferenceTier?) = _uiState.update {
        it.copy(tierFilter = if (it.tierFilter == tier) null else tier)
    }

    fun authorizeShizuku() = shizukuController.requestShizukuPermission()

    fun stopShizukuRilSweep() {
        manualBackgroundEligible = false
        RfSweepForegroundService.stopProgress(appContext)
        manualScanJob?.cancel()
        sweepMonitorJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            shizukuController.stopRilSweep()
            executeLiveSnapshot(blockingModemWait = false)
        }
    }

    fun clearShizukuRilSweep() {
        viewModelScope.launch(Dispatchers.IO) {
            inferenceEngine.clearSessionCache()
            shizukuController.clearDiscoveredRilCells()
            executeLiveSnapshot(blockingModemWait = false)
        }
    }

    fun toggleDeduplicate() = _uiState.update {
        it.copy(deduplicateCrossSimTwins = !it.deduplicateCrossSimTwins)
    }

    fun toggleContinuousScan() {
        val next = !_uiState.value.continuousScanEnabled
        if (next) {
            manualBackgroundEligible = false
            RfSweepForegroundService.stopProgress(appContext)
        } else if (isAppInForeground && shizukuController.state.value.rilScanActive) {
            manualBackgroundEligible = true
        }
        _uiState.update { it.copy(continuousScanEnabled = next) }
        if (shizukuController.state.value.state == ShizukuConnectionState.READY &&
            shizukuController.state.value.rilScanActive
        ) {
            viewModelScope.launch(Dispatchers.IO) {
                shizukuController.setRilContinuousMode(next)
            }
        }
    }

    private fun pickPreferredRilSweepSub(subs: List<SimSubscriptionSnapshot>): SimSubscriptionSnapshot? =
        subs.firstOrNull { it.selectionState == NetworkSelectionState.MANUAL }
            ?: subs.firstOrNull { it.servingCount > 0 || !it.networkPlmn.isNullOrBlank() }
            ?: subs.firstOrNull()

    fun buildPlainTextReport(): String =
        RfReportFormatter.format(_uiState.value, BuildConfig.VERSION_NAME)

    override fun onCleared() {
        RfSweepForegroundService.onStopRequestedFromNotification = null
        manualBackgroundEligible = false
        RfSweepForegroundService.stopProgress(appContext)
        manualScanJob?.cancel()
        sweepMonitorJob?.cancel()
        if (shizukuController.state.value.rilScanActive) {
            Thread { runCatching { shizukuController.stopRilSweep() } }.start()
        }
        shizukuController.cleanup()
        scanner.close()
        super.onCleared()
    }
}
