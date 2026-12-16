package com.example.purerfscanner.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.telephony.CellInfo
import com.example.purerfscanner.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import rikka.shizuku.Shizuku

enum class ShizukuConnectionState {
    NOT_RUNNING,
    PERMISSION_REQUIRED,
    BINDING_USER_SERVICE,
    READY
}

data class PhysicalChannelRecord(
    val ratLabel: String,
    val band: Int?,
    val arfcn: Int?,
    val pci: Int?,
    val bandwidthKhz: Int,
    val statusLabel: String
)

data class PrivilegedTelemetryBundle(
    val rilCells: List<CellInfo>,
    val operatorsPayload: String,
    val physicalChannels: List<PhysicalChannelRecord>
)

data class ShizukuUiSnapshot(
    val state: ShizukuConnectionState = ShizukuConnectionState.NOT_RUNNING,
    val privilegedUid: Int? = null,
    val rilScanActive: Boolean = false,
    val rilDiscoveredCount: Int = 0,
    val rilPhaseIndex: Int = 0,
    val rilPhaseTotal: Int = 3,
    val rilElapsedSeconds: Int = 0,
    val rilActiveStageLabel: String = "",
    val rilDiscoveredPlmns: List<String> = emptyList(),
    val rilStatusMessage: String = "Start Shizuku via ADB or Wireless Debugging to unlock unified all-carrier + satellite hardware sweeps.",
    val physicalChannels: List<PhysicalChannelRecord> = emptyList(),
    val modemFiDiagnostics: String = ""
)

class ShizukuController(context: Context) {

    private val appContext = context.applicationContext

    private val _state = MutableStateFlow(ShizukuUiSnapshot())
    val state: StateFlow<ShizukuUiSnapshot> = _state.asStateFlow()

    @Volatile
    private var privilegedService: IPrivilegedRfService? = null

    @Volatile
    private var autoSweepLaunchedForBinding: Boolean = false

    var onServiceBoundReady: (() -> Unit)? = null

    private val userServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(appContext.packageName, PrivilegedRfUserService::class.java.name)
    )
        .daemon(false)
        .processNameSuffix("purerf_ril")
        .debuggable(false)
        .version(BuildConfig.VERSION_CODE)

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = IPrivilegedRfService.Stub.asInterface(binder)
            privilegedService = svc
            val uid = runCatching { svc?.privilegedUid }.getOrNull()
            val who = when (uid) {
                0 -> "ROOT (UID 0)"
                2000 -> "ADB SHELL (UID 2000 • NETWORK_SCAN)"
                else -> "UID ${uid ?: "?"}"
            }
            _state.update {
                it.copy(
                    state = ShizukuConnectionState.READY,
                    privilegedUid = uid,
                    rilStatusMessage = "Shizuku bound as $who — launching unified all-carrier + satellite sweep..."
                )
            }
            if (!autoSweepLaunchedForBinding) {
                autoSweepLaunchedForBinding = true
                onServiceBoundReady?.invoke()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            privilegedService = null
            autoSweepLaunchedForBinding = false
            refreshShizukuStatus()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshShizukuStatus()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        privilegedService = null
        autoSweepLaunchedForBinding = false
        _state.update {
            it.copy(
                state = ShizukuConnectionState.NOT_RUNNING,
                privilegedUid = null,
                rilScanActive = false,
                rilStatusMessage = "Shizuku binder disconnected. Re-run Shizuku via ADB or Wireless Debugging."
            )
        }
    }

    private val permResultListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            bindPrivilegedService()
        } else {
            _state.update {
                it.copy(
                    state = ShizukuConnectionState.PERMISSION_REQUIRED,
                    rilStatusMessage = "Shizuku permission denied. Grant permission in the Shizuku app."
                )
            }
        }
    }

    init {
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permResultListener)
        }
        refreshShizukuStatus()
    }

    fun refreshShizukuStatus() {
        val alive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
        if (!alive) {
            privilegedService = null
            autoSweepLaunchedForBinding = false
            _state.update {
                it.copy(
                    state = ShizukuConnectionState.NOT_RUNNING,
                    privilegedUid = null,
                    rilScanActive = false
                )
            }
            return
        }
        val granted = runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)

        if (!granted) {
            _state.update {
                it.copy(
                    state = ShizukuConnectionState.PERMISSION_REQUIRED,
                    rilStatusMessage = "Shizuku is running! Tap 'Authorize Shizuku' to unlock unified All-Carrier + Satellite hardware scanning."
                )
            }
        } else if (privilegedService == null) {
            bindPrivilegedService()
        }
    }

    fun requestShizukuPermission() {
        runCatching {
            if (!Shizuku.pingBinder()) {
                refreshShizukuStatus()
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                bindPrivilegedService()
            } else {
                Shizuku.requestPermission(1001)
            }
        }
    }

    private fun bindPrivilegedService() {
        if (privilegedService != null) return
        _state.update {
            it.copy(
                state = ShizukuConnectionState.BINDING_USER_SERVICE,
                rilStatusMessage = "Spawning Shizuku UID 2000 Unified RIL Scanner daemon..."
            )
        }
        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure { e ->
            _state.update {
                it.copy(
                    state = ShizukuConnectionState.PERMISSION_REQUIRED,
                    rilStatusMessage = "Failed to bind Shizuku UserService: ${e.message}"
                )
            }
        }
    }

    /**
     * Launches the unified zero-configuration all-spectrum + satellite sweep (`ratMode = 0` unified DAG).
     */
    fun startRilAllCarrierSweep(subId: Int, continuous: Boolean = false) {
        val svc = privilegedService ?: run {
            refreshShizukuStatus()
            return
        }
        val ratMode = if (continuous) 1 else 0
        val reply = runCatching { svc.startAllCarrierScan(subId, ratMode) }
            .getOrElse { "ERROR: ${it.message}" }
        _state.update {
            it.copy(
                rilScanActive = !reply.startsWith("ERROR"),
                rilPhaseIndex = if (!reply.startsWith("ERROR")) 1 else it.rilPhaseIndex,
                rilActiveStageLabel = if (!reply.startsWith("ERROR")) "All 5G NR + LTE Hardware Bands" else it.rilActiveStageLabel,
                rilStatusMessage = reply
            )
        }
    }

    fun stopRilSweep() {
        val svc = privilegedService ?: return
        runCatching { svc.stopAllCarrierScan() }
        pollPrivilegedTelemetry()
    }

    fun setRilContinuousMode(enabled: Boolean) {
        val svc = privilegedService ?: return
        runCatching { svc.setContinuousMode(enabled) }
    }

    fun clearDiscoveredRilCells() {
        val svc = privilegedService ?: return
        runCatching { svc.clearDiscoveredScanCells() }
        pollPrivilegedTelemetry()
    }

    /**
     * Called on every 1 Hz tick when Shizuku is READY: parses structured live phase/timer/PLMN
     * progress telemetry, discovered RIL CellInfo + operator PLMNs, and PhysicalChannelConfig bandwidths.
     */
    fun pollPrivilegedTelemetry(): PrivilegedTelemetryBundle {
        val svc = privilegedService ?: return PrivilegedTelemetryBundle(emptyList(), "", emptyList())
        return runCatching {
            val rawStatus = svc.pollScanStatus().orEmpty()
            // STATE|TOTAL_COUNT|PHASE_NUM|PHASE_TOTAL|ELAPSED_SEC|PLMN_CSV|STAGE_LABEL|HEADLINE_AND_TRACE
            val parts = rawStatus.split("|", limit = 8)
            val active = parts.getOrNull(0) == "ACTIVE"
            val count = parts.getOrNull(1)?.toIntOrNull() ?: 0
            val phaseIdx = parts.getOrNull(2)?.toIntOrNull() ?: 1
            val phaseTot = parts.getOrNull(3)?.toIntOrNull() ?: 3
            val elapsedSec = parts.getOrNull(4)?.toIntOrNull() ?: 0
            val plmns = parts.getOrNull(5).orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }
            val stageLbl = parts.getOrNull(6).orEmpty()
            val msg = parts.getOrNull(7).orEmpty().ifBlank { _state.value.rilStatusMessage }

            val cells = svc.discoveredScanCells.orEmpty()
            val opsPayload = runCatching { svc.discoveredOperatorsPayload.orEmpty() }.getOrDefault("")
            val physRaw = svc.physicalChannelSummary.orEmpty()
            val physRecords = parsePhysSummary(physRaw)
            val fiDiag = runCatching { svc.modemAndFiDiagnostics.orEmpty() }.getOrDefault("")

            _state.update {
                it.copy(
                    state = ShizukuConnectionState.READY,
                    rilScanActive = active,
                    rilDiscoveredCount = count,
                    rilPhaseIndex = phaseIdx,
                    rilPhaseTotal = phaseTot,
                    rilElapsedSeconds = elapsedSec,
                    rilActiveStageLabel = stageLbl,
                    rilDiscoveredPlmns = plmns,
                    rilStatusMessage = msg,
                    physicalChannels = physRecords,
                    modemFiDiagnostics = fiDiag
                )
            }
            PrivilegedTelemetryBundle(cells, opsPayload, physRecords)
        }.getOrElse {
            PrivilegedTelemetryBundle(emptyList(), "", emptyList())
        }
    }

    private fun parsePhysSummary(summary: String): List<PhysicalChannelRecord> {
        if (summary.isBlank()) return emptyList()
        return summary.split(";").mapNotNull { item ->
            val cols = item.split("|")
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

    fun cleanup() {
        onServiceBoundReady = null
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permResultListener)
        }
    }
}
