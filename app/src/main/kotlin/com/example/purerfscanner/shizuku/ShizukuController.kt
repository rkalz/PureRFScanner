package com.example.purerfscanner.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.telephony.CellInfo
import com.example.purerfscanner.BuildConfig
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RilPhase
import com.example.purerfscanner.rf.PreferredNetworkFilter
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

data class PrivilegedTelemetryBundle(
    val rilCells: List<CellInfo>,
    val operatorsPayload: String,
    val physicalChannels: List<PhysicalChannelRecord>,
    val allowedRatsBySub: Map<Int, Set<RatType>> = emptyMap()
)

data class ShizukuUiSnapshot(
    val state: ShizukuConnectionState = ShizukuConnectionState.NOT_RUNNING,
    val privilegedUid: Int? = null,
    val rilScanActive: Boolean = false,
    val rilDiscoveredCount: Int = 0,
    val rilPhaseIndex: Int = 0,
    val rilPhaseTotal: Int = RilPhase.TOTAL_COUNT,
    val rilElapsedSeconds: Int = 0,
    val rilStageRemainingSeconds: Int = 0,
    val allowedRatsBySub: Map<Int, Set<RatType>> = emptyMap(),
    val rilActiveStageLabel: String = "",
    val rilDiscoveredPlmns: List<String> = emptyList(),
    val rilStatusMessage: String = "Start Shizuku to enable hardware RIL band sweeps.",
    val physicalChannels: List<PhysicalChannelRecord> = emptyList(),
    val modemFiDiagnostics: String = ""
)

class ShizukuController(context: Context) {

    private val appContext = context.applicationContext

    private val _state = MutableStateFlow(ShizukuUiSnapshot())
    val state: StateFlow<ShizukuUiSnapshot> = _state.asStateFlow()

    @Volatile private var privilegedService: IPrivilegedRfService? = null
    @Volatile private var autoSweepLaunchedForBinding: Boolean = false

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
                0 -> "UID 0 (root)"
                2000 -> "UID 2000 (shell)"
                else -> "UID ${uid ?: "?"}"
            }
            _state.update {
                it.copy(
                    state = ShizukuConnectionState.READY,
                    privilegedUid = uid,
                    rilStatusMessage = "Shizuku ready ($who) · Starting sweep..."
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
                rilStageRemainingSeconds = 0,
                rilStatusMessage = "Shizuku disconnected."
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
                    rilStatusMessage = "Shizuku permission denied."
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
                    rilScanActive = false,
                    rilStageRemainingSeconds = 0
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
                    rilStatusMessage = "Shizuku active · Authorize to enable RIL sweeps."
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
                rilStatusMessage = "Binding Shizuku RIL service..."
            )
        }
        runCatching {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        }.onFailure { e ->
            _state.update {
                it.copy(
                    state = ShizukuConnectionState.PERMISSION_REQUIRED,
                    rilStatusMessage = "Shizuku bind failed: ${e.message}"
                )
            }
        }
    }

    fun startRilAllCarrierSweep(
        subId: Int,
        continuous: Boolean = false,
        allowedRatsHint: Set<RatType> = PreferredNetworkFilter.ALL_RATS
    ) {
        val svc = privilegedService ?: run {
            refreshShizukuStatus()
            return
        }
        val reply = runCatching { svc.startAllCarrierScan(subId, if (continuous) 1 else 0) }
            .getOrElse { "ERROR: ${it.message}" }
        val ok = !reply.startsWith("ERROR") && !reply.startsWith("Skipped")
        val firstStage = RilSweepCatalog.firstEnabledStage(allowedRatsHint)
        _state.update {
            it.copy(
                rilScanActive = ok,
                rilPhaseIndex = if (ok) (firstStage?.phase?.number ?: 1) else it.rilPhaseIndex,
                rilStageRemainingSeconds = if (ok) (firstStage?.dwellSec ?: 0) else 0,
                rilActiveStageLabel = if (ok) (firstStage?.label ?: "") else it.rilActiveStageLabel,
                rilStatusMessage = reply
            )
        }
        if (ok) {
            pollPrivilegedTelemetry()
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

    fun pollPrivilegedTelemetry(): PrivilegedTelemetryBundle {
        val svc = privilegedService ?: return PrivilegedTelemetryBundle(emptyList(), "", emptyList())
        return runCatching {
            val status = RilIpcCodec.decodeScanStatus(
                raw = svc.pollScanStatus().orEmpty(),
                fallbackMessage = _state.value.rilStatusMessage
            )
            val cells = svc.discoveredScanCells.orEmpty()
            val opsPayload = runCatching { svc.discoveredOperatorsPayload.orEmpty() }.getOrDefault("")
            val physRecords = RilIpcCodec.decodePhysicalChannels(svc.physicalChannelSummary.orEmpty())
            val fiDiag = runCatching { svc.modemAndFiDiagnostics.orEmpty() }.getOrDefault("")

            _state.update {
                it.copy(
                    state = ShizukuConnectionState.READY,
                    rilScanActive = status.isActive,
                    rilDiscoveredCount = status.discoveredCount,
                    rilPhaseIndex = status.phaseIndex,
                    rilPhaseTotal = status.phaseTotal,
                    rilElapsedSeconds = status.elapsedSeconds,
                    rilStageRemainingSeconds = status.stageRemainingSeconds,
                    allowedRatsBySub = status.allowedRatsBySub,
                    rilActiveStageLabel = status.activeStageLabel,
                    rilDiscoveredPlmns = status.discoveredPlmns,
                    rilStatusMessage = status.statusMessage,
                    physicalChannels = physRecords,
                    modemFiDiagnostics = fiDiag
                )
            }
            PrivilegedTelemetryBundle(cells, opsPayload, physRecords, status.allowedRatsBySub)
        }.getOrElse {
            PrivilegedTelemetryBundle(emptyList(), "", emptyList())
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
