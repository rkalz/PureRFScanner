package com.example.purerfscanner.ui

import android.app.Application
import android.telephony.SubscriptionManager
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.FrequencyCacheEntry
import com.example.purerfscanner.model.InferenceTier
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.ResolvedAntennaCell
import com.example.purerfscanner.model.SecurityAuditStatus
import com.example.purerfscanner.model.ScanModeAssessment
import com.example.purerfscanner.model.SimSubscriptionSnapshot
import com.example.purerfscanner.rf.DemoRfSnapshots
import com.example.purerfscanner.rf.DualSimCellScanner
import com.example.purerfscanner.rf.PlmnRegistry
import com.example.purerfscanner.rf.PureRfInferenceEngine
import com.example.purerfscanner.rf.ScanModeEvaluator
import com.example.purerfscanner.rf.SpectrumMath
import com.example.purerfscanner.shizuku.PrivilegedTelemetryBundle
import com.example.purerfscanner.shizuku.ShizukuConnectionState
import com.example.purerfscanner.shizuku.ShizukuController
import com.example.purerfscanner.shizuku.ShizukuUiSnapshot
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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class SimFilter { ALL, SIM_1, SIM_2 }
enum class RoleFilter { ALL, SERVING, NEIGHBORS }

data class MnoAntennaGroup(
    val carrierGroup: CarrierGroup,
    val displayName: String,
    val isConnected: Boolean,
    val strongestDbm: Int?,
    val headerDbm: Int?,
    val cells: List<ResolvedAntennaCell>
)

fun groupAndSortAntennae(
    cells: List<ResolvedAntennaCell>,
    subscriptions: List<SimSubscriptionSnapshot> = emptyList()
): List<MnoAntennaGroup> {
    if (cells.isEmpty()) return emptyList()

    val subscriptionConnectedGroups = subscriptions
        .mapNotNull { it.networkPlmn }
        .mapNotNull { PlmnRegistry.resolve(it)?.group }
        .toSet()

    return cells
        .groupBy { it.inference.primaryGroup }
        .map { (group, groupCells) ->
            val sortedCells = groupCells.sortedWith(
                compareBy<ResolvedAntennaCell>(
                    { cell ->
                        when (cell.raw.connectionRole) {
                            ConnectionRole.PRIMARY_SERVING -> 0
                            ConnectionRole.SECONDARY_SERVING -> 1
                            ConnectionRole.NEIGHBOR -> if (cell.raw.isRegistered) 1 else 2
                        }
                    },
                    { cell -> -(cell.raw.primaryDbm ?: Int.MIN_VALUE) },
                    { cell -> cell.raw.rat.ordinal },
                    { cell -> cell.inference.spectrum?.bandNumber ?: Int.MAX_VALUE },
                    { cell -> cell.raw.pciOrCode ?: Int.MAX_VALUE }
                )
            )
            val isConnected = sortedCells.any {
                it.raw.connectionRole != ConnectionRole.NEIGHBOR || it.raw.isRegistered
            } || (group in subscriptionConnectedGroups)
            val strongestDbm = sortedCells.mapNotNull { it.raw.primaryDbm }.maxOrNull()
            val primaryServingDbm = sortedCells.firstOrNull {
                it.raw.connectionRole == ConnectionRole.PRIMARY_SERVING && it.raw.primaryDbm != null
            }?.raw?.primaryDbm
            val connectedDbm = primaryServingDbm ?: sortedCells.firstOrNull {
                (it.raw.connectionRole != ConnectionRole.NEIGHBOR || it.raw.isRegistered) &&
                    it.raw.primaryDbm != null
            }?.raw?.primaryDbm
            val headerDbm = if (isConnected) (connectedDbm ?: strongestDbm) else strongestDbm

            MnoAntennaGroup(
                carrierGroup = group,
                displayName = group.displayName,
                isConnected = isConnected,
                strongestDbm = strongestDbm,
                headerDbm = headerDbm,
                cells = sortedCells
            )
        }
        .sortedWith(
            compareBy<MnoAntennaGroup>(
                { !it.isConnected },
                { -(it.strongestDbm ?: Int.MIN_VALUE) },
                { it.displayName }
            )
        )
}

data class PureRfUiState(
    val hasPermissions: Boolean = false,
    val isScanning: Boolean = false,
    val demoModeEnabled: Boolean = false,
    val isSystemLocationOn: Boolean = true,
    val securityAudit: SecurityAuditStatus = SecurityAuditStatus(false, emptyList()),
    val subscriptions: List<SimSubscriptionSnapshot> = emptyList(),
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
    val deduplicateCrossSimTwins: Boolean = false,
    val continuousScanEnabled: Boolean = false,
    val shizuku: ShizukuUiSnapshot = ShizukuUiSnapshot()
)

class PureRfViewModel(application: Application) : AndroidViewModel(application) {

    private val scanner = DualSimCellScanner(application.applicationContext)
    val shizukuController = ShizukuController(application.applicationContext)
    private val liveEngine = PureRfInferenceEngine()
    private val demoEngine = PureRfInferenceEngine()

    private val _uiState = MutableStateFlow(
        PureRfUiState(
            hasPermissions = scanner.hasRequiredPermissions(),
            isSystemLocationOn = scanner.isSystemLocationEnabled(),
            securityAudit = scanner.getSecurityAudit()
        )
    )
    val uiState: StateFlow<PureRfUiState> = _uiState.asStateFlow()

    private var sweepMonitorJob: Job? = null
    private var hasTriggeredInitialOpenSweep: Boolean = false
    private var wasSweepPausedByBackground: Boolean = false

    init {
        shizukuController.onServiceBoundReady = {
            if (!_uiState.value.demoModeEnabled && scanner.hasRequiredPermissions()) {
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
        if (granted && !_uiState.value.demoModeEnabled && !hasTriggeredInitialOpenSweep) {
            hasTriggeredInitialOpenSweep = true
            triggerManualScan()
        } else if (
            granted &&
            !_uiState.value.demoModeEnabled &&
            wasSweepPausedByBackground &&
            _uiState.value.continuousScanEnabled &&
            shizukuController.state.value.state == ShizukuConnectionState.READY &&
            !shizukuController.state.value.rilScanActive
        ) {
            wasSweepPausedByBackground = false
            startShizukuRilSweepAndMonitor()
        } else {
            wasSweepPausedByBackground = false
        }
    }

    fun onAppBackground() {
        sweepMonitorJob?.cancel()
        sweepMonitorJob = null
        if (shizukuController.state.value.rilScanActive) {
            wasSweepPausedByBackground = true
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
        if (granted && !_uiState.value.demoModeEnabled) {
            hasTriggeredInitialOpenSweep = true
            triggerManualScan()
        }
    }

    /**
     * Runs a single on-demand baseband + Shizuku RIL sweep (no continuous real-time polling).
     * Never toggles `isScanning` in a loop, so the "Scan All Now" button never flickers.
     */
    fun triggerManualScan() {
        if (_uiState.value.demoModeEnabled) {
            _uiState.update { it.copy(allCells = emptyList()) }
            emitDemoSnapshot()
            return
        }
        if (!scanner.hasRequiredPermissions()) {
            _uiState.update { it.copy(hasPermissions = false) }
            return
        }
        // Clear displayed antennae list on scan start while preserving liveEngine's learned channel cache.
        _uiState.update { it.copy(allCells = emptyList()) }
        viewModelScope.launch(Dispatchers.IO) {
            if (shizukuController.state.value.state == ShizukuConnectionState.READY) {
                shizukuController.clearDiscoveredRilCells()
            }
            executeLiveSnapshot(blockingModemWait = true)
            if (shizukuController.state.value.state == ShizukuConnectionState.READY) {
                startShizukuRilSweepAndMonitor()
            }
        }
    }

    private fun startShizukuRilSweepAndMonitor() {
        sweepMonitorJob?.cancel()
        sweepMonitorJob = viewModelScope.launch(Dispatchers.IO) {
            val subs = _uiState.value.subscriptions
            val subId = subs.firstOrNull()?.subscriptionId ?: SubscriptionManager.getDefaultSubscriptionId()
            val continuous = _uiState.value.continuousScanEnabled
            shizukuController.startRilAllCarrierSweep(subId, continuous = continuous)

            // Poll RIL progress while the hardware sweep is running (indefinitely in continuous mode).
            var ticks = 0
            while (isActive && (_uiState.value.continuousScanEnabled || ticks < 160)) {
                delay(1500L)
                ticks++
                executeLiveSnapshot(blockingModemWait = false)
                if (!shizukuController.state.value.rilScanActive) {
                    // Do one final snapshot once the sweep finishes, then exit completely.
                    executeLiveSnapshot(blockingModemWait = false)
                    break
                }
            }
        }
    }

    private suspend fun executeLiveSnapshot(blockingModemWait: Boolean) = withContext(Dispatchers.IO) {
        try {
            val result = scanner.scanAllSubscriptions(blockingModemWait = blockingModemWait)
            val bundle = if (shizukuController.state.value.state == ShizukuConnectionState.READY) {
                shizukuController.pollPrivilegedTelemetry()
            } else {
                PrivilegedTelemetryBundle(emptyList(), "", emptyList())
            }
            val primarySub = result.subscriptions.firstOrNull()
            val sweepSubId = primarySub?.subscriptionId ?: SubscriptionManager.getDefaultSubscriptionId()
            val sweepSlot = primarySub?.simSlotIndex ?: 0

            val mappedRilCells = scanner.mapShizukuRilCells(bundle.rilCells, sweepSubId, sweepSlot)
            val mappedOpCells = scanner.mapDiscoveredOperatorsPayload(bundle.operatorsPayload, sweepSubId, sweepSlot)

            val connectedGroups = buildSet<CarrierGroup> {
                for (sub in result.subscriptions) {
                    PlmnRegistry.resolve(sub.networkPlmn)?.group?.let { add(it) }
                }
                for (obs in result.observations) {
                    if (obs.connectionRole != ConnectionRole.NEIGHBOR || obs.isRegistered) {
                        val grp = PlmnRegistry.resolve(obs.primaryPlmn)?.group
                            ?: PlmnRegistry.resolve(obs.registeredNetworkPlmn)?.group
                            ?: SpectrumMath.resolve(obs.rat, obs.arfcn, obs.reportedBands)?.exclusiveCarrier
                        if (grp != null && grp != CarrierGroup.UNKNOWN && grp != CarrierGroup.MULTIPLE) {
                            add(grp)
                        }
                    }
                }
            }

            // For networks we are connected to, drop cached modem neighbor entries (keep serving/registered
            // cells plus anything Shizuku RIL picks up).
            val filteredModemObs = result.observations.filter { obs ->
                if (obs.connectionRole != ConnectionRole.NEIGHBOR || obs.isRegistered) {
                    true
                } else {
                    val obsGroup = PlmnRegistry.resolve(obs.primaryPlmn)?.group
                        ?: obs.additionalPlmns.firstNotNullOfOrNull { PlmnRegistry.resolve(it)?.group }
                        ?: SpectrumMath.resolve(obs.rat, obs.arfcn, obs.reportedBands)?.exclusiveCarrier
                    obsGroup == null || obsGroup !in connectedGroups
                }
            }

            val liveExactPlmnKeys = HashSet<String>()
            val livePhysicalKeysWithPlmn = HashSet<String>()
            for (obs in filteredModemObs) {
                if (obs.arfcn != null && obs.pciOrCode != null) {
                    val phys = "${obs.simSlotIndex}:${obs.rat}:${obs.arfcn}:${obs.pciOrCode}"
                    if (obs.primaryPlmn != null) {
                        liveExactPlmnKeys += "$phys:${obs.primaryPlmn}"
                        livePhysicalKeysWithPlmn += phys
                    }
                }
            }

            val seenRilDedupe = HashSet<String>()
            val uniqueRil = mappedRilCells.filter { ril ->
                if (ril.arfcn == null || ril.pciOrCode == null) {
                    val k = "partial:${ril.rat}:${ril.arfcn}:${ril.pciOrCode}:${ril.primaryPlmn}:${ril.cellIdentityLong}"
                    seenRilDedupe.add(k)
                } else {
                    val phys = "${ril.simSlotIndex}:${ril.rat}:${ril.arfcn}:${ril.pciOrCode}"
                    val plmn = ril.primaryPlmn
                    if (plmn != null) {
                        val exact = "$phys:$plmn"
                        exact !in liveExactPlmnKeys && seenRilDedupe.add(exact)
                    } else {
                        phys !in livePhysicalKeysWithPlmn && seenRilDedupe.add("$phys:noplmn")
                    }
                }
            }

            val rilPhysWithPlmn = HashSet<String>()
            for (ril in uniqueRil) {
                if (ril.arfcn != null && ril.pciOrCode != null && ril.primaryPlmn != null) {
                    rilPhysWithPlmn += "${ril.simSlotIndex}:${ril.rat}:${ril.arfcn}:${ril.pciOrCode}"
                }
            }
            val dedupedModemObs = filteredModemObs.filter { obs ->
                if (obs.primaryPlmn == null && obs.arfcn != null && obs.pciOrCode != null) {
                    val phys = "${obs.simSlotIndex}:${obs.rat}:${obs.arfcn}:${obs.pciOrCode}"
                    phys !in rilPhysWithPlmn
                } else {
                    true
                }
            }

            val representedPlmns = (dedupedModemObs + uniqueRil)
                .mapNotNull { it.primaryPlmn }
                .toHashSet()
            val uniqueOperators = mappedOpCells.filter { op ->
                val plmn = op.primaryPlmn
                plmn != null && plmn !in representedPlmns
            }

            val combinedObs = scanner.enrichWithPhysicalBandwidths(
                dedupedModemObs + uniqueRil + uniqueOperators,
                bundle.physicalChannels
            )
            val resolved = liveEngine.processScanBatch(combinedObs, result.scannedAtEpochMs)
                .filter { cell ->
                    cell.raw.isFromShizukuRilScan ||
                        cell.raw.connectionRole != ConnectionRole.NEIGHBOR ||
                        cell.raw.isRegistered ||
                        cell.inference.primaryGroup !in connectedGroups
                }
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(result.scannedAtEpochMs))
            val eval = ScanModeEvaluator.evaluate(result.subscriptions)
            val cacheSnap = liveEngine.snapshotCacheEntries()

            _uiState.update { prev ->
                prev.copy(
                    isScanning = false,
                    isSystemLocationOn = result.isSystemLocationToggleOn,
                    subscriptions = result.subscriptions,
                    scanModeAssessment = eval,
                    allCells = resolved,
                    cacheEntries = cacheSnap,
                    lastScanTimeFormatted = fmt,
                    scanCount = prev.scanCount + 1,
                    warnings = result.warnings
                )
            }
        } catch (_: Throwable) {
            _uiState.update { it.copy(isScanning = false) }
        }
    }

    fun toggleDemoMode() {
        val next = !_uiState.value.demoModeEnabled
        if (next) {
            sweepMonitorJob?.cancel()
            demoEngine.clearSessionCache()
        }
        _uiState.update { it.copy(demoModeEnabled = next) }
        if (next) {
            emitDemoSnapshot()
        } else if (scanner.hasRequiredPermissions()) {
            triggerManualScan()
        } else {
            _uiState.update {
                it.copy(
                    subscriptions = emptyList(),
                    scanModeAssessment = ScanModeEvaluator.evaluate(emptyList()),
                    allCells = emptyList(),
                    cacheEntries = liveEngine.snapshotCacheEntries(),
                    warnings = emptyList()
                )
            }
        }
    }

    private fun emitDemoSnapshot() {
        val now = System.currentTimeMillis()
        val nextCount = _uiState.value.scanCount + 1
        val resolved = demoEngine.processScanBatch(DemoRfSnapshots.observations, now)
        val fmt = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(now))
        _uiState.update { prev ->
            prev.copy(
                isScanning = false,
                subscriptions = DemoRfSnapshots.subscriptions,
                scanModeAssessment = ScanModeEvaluator.evaluate(DemoRfSnapshots.subscriptions),
                allCells = resolved,
                cacheEntries = demoEngine.snapshotCacheEntries(),
                lastScanTimeFormatted = "$fmt (Demo)",
                scanCount = nextCount,
                warnings = listOf("Demo RF Mode: synthetic Dual-SIM Verizon + T-Mobile + SpaceX Starlink EMTC_NTN snapshot. Tap 'Demo RF' again for live hardware.")
            )
        }
    }

    fun clearRfCache() {
        liveEngine.clearSessionCache()
        _uiState.update { it.copy(cacheEntries = emptyList()) }
        if (!_uiState.value.demoModeEnabled && _uiState.value.hasPermissions) {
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

    fun startShizukuRilSweep() {
        startShizukuRilSweepAndMonitor()
    }

    fun stopShizukuRilSweep() {
        sweepMonitorJob?.cancel()
        viewModelScope.launch(Dispatchers.IO) {
            shizukuController.stopRilSweep()
            executeLiveSnapshot(blockingModemWait = false)
        }
    }

    fun clearShizukuRilSweep() {
        viewModelScope.launch(Dispatchers.IO) {
            shizukuController.clearDiscoveredRilCells()
            executeLiveSnapshot(blockingModemWait = false)
        }
    }

    override fun onCleared() {
        sweepMonitorJob?.cancel()
        if (shizukuController.state.value.rilScanActive) {
            Thread {
                runCatching { shizukuController.stopRilSweep() }
            }.start()
        }
        shizukuController.cleanup()
        super.onCleared()
    }

    fun toggleDeduplicate() = _uiState.update {
        it.copy(deduplicateCrossSimTwins = !it.deduplicateCrossSimTwins)
    }

    fun toggleContinuousScan() {
        val next = !_uiState.value.continuousScanEnabled
        _uiState.update { it.copy(continuousScanEnabled = next) }
        if (shizukuController.state.value.state == ShizukuConnectionState.READY &&
            shizukuController.state.value.rilScanActive
        ) {
            viewModelScope.launch(Dispatchers.IO) {
                shizukuController.setRilContinuousMode(next)
            }
        }
    }

    fun buildPlainTextReport(): String {
        val s = _uiState.value
        return buildString {
            appendLine("=== Pure-RF Infrastructure & Android NTN Scanner Report (v${com.example.purerfscanner.BuildConfig.VERSION_NAME}) ===")
            appendLine("Timestamp: ${s.lastScanTimeFormatted} | Sweep #${s.scanCount} | Mode: ${if (s.demoModeEnabled) "DEMO" else "ON-DEMAND SWEEP"}")
            appendLine("INTERNET Permission Present: ${s.securityAudit.hasInternetPermission} | GPS Fix Calls: 0")
            appendLine("Cross-SIM Cached Channels: ${s.cacheEntries.size}")
            appendLine("Scan Mode: ${s.scanModeAssessment.readiness.badgeText} — ${s.scanModeAssessment.headline}")
            appendLine(
                "Shizuku Unified RIL: ${s.shizuku.state} (UID=${s.shizuku.privilegedUid ?: "—"}, Active=${s.shizuku.rilScanActive}, " +
                    "Phase=${s.shizuku.rilPhaseIndex}/${s.shizuku.rilPhaseTotal}, Elapsed=${s.shizuku.rilElapsedSeconds}s, RIL Discovered=${s.shizuku.rilDiscoveredCount})"
            )
            appendLine("Shizuku RIL Status: ${s.shizuku.rilStatusMessage}")
            if (s.shizuku.modemFiDiagnostics.isNotBlank()) {
                appendLine("Shizuku Modem Diagnostics: " + s.shizuku.modemFiDiagnostics)
            }
            appendLine()
            for (sub in s.subscriptions) {
                appendLine(
                    "SIM ${sub.simSlotIndex + 1} (subId=${sub.subscriptionId}): Infra=${sub.networkOperatorName} " +
                        "[Net ${sub.networkPlmn ?: "—"} / SIM ${sub.simPlmn ?: "—"}] ${sub.dataRatLabel} " +
                        "[isUsingNonTerrestrialNetwork=${sub.isUsingNonTerrestrialNetwork}] [${sub.selectionState.shortLabel}] — " +
                        "${sub.servingCount} serving, ${sub.neighborCount} neighbors"
                )
            }
            appendLine()
            for (cell in s.allCells) {
                val r = cell.raw
                val inf = cell.inference
                val mhz = SpectrumMath.formatMhz(inf.spectrum?.downlinkMhz)
                appendLine("[SIM ${r.simSlotIndex + 1}] ${r.connectionRole.label} | ${r.rat.label} ${inf.spectrum?.bandLabel ?: ""} ($mhz MHz, ARFCN ${r.arfcn ?: "—"}, PCI ${r.pciOrCode ?: "—"})")
                val ntnLine = if (r.isNtnSatellite) {
                    " | ${r.ntRadioTechnology?.constantName ?: "NT_RADIO_TECHNOLOGY_UNKNOWN"} | ${r.ntnSignalStrengthLevel.constantName} | isUsingNonTerrestrialNetwork=${r.serviceStateNtnActive}"
                } else ""
                appendLine("  -> ${inf.headlineCarrier} [${inf.tier.code}] | Signal: ${r.primaryDbm?.let { "$it dBm" } ?: "—"} | SINR: ${r.sinrDb?.let { "$it dB" } ?: "—"}$ntnLine")
                appendLine("  -> ${inf.reasoning}")
            }
        }
    }
}
