package com.example.purerfscanner.shizuku

import android.content.Context
import android.os.Process
import android.telephony.CellInfo
import androidx.annotation.Keep
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Shizuku `UserService` AIDL endpoint (`UID 2000` `com.android.shell` or `UID 0` root).
 * Delegates RIL sweep execution to `RilSweepRunner` and caches asynchronous `dumpsys` snapshots.
 */
@Keep
class PrivilegedRfUserService : IPrivilegedRfService.Stub {

    @Suppress("unused")
    private var injectedContext: Context? = null

    private val runner = RilSweepRunner()
    private val diagExecutor = Executors.newSingleThreadExecutor()

    @Volatile private var lastPhysDumpMs: Long = 0L
    @Volatile private var cachedPhysSummary: String = ""
    private val physRefreshInFlight = AtomicBoolean(false)

    @Volatile private var lastFiDiagMs: Long = 0L
    @Volatile private var cachedFiDiag: String = ""
    private val fiDiagRefreshInFlight = AtomicBoolean(false)

    @Keep constructor() : super()

    @Keep constructor(context: Context) : super() {
        this.injectedContext = context
    }

    override fun destroy() {
        runner.shutdown()
        runCatching { diagExecutor.shutdownNow() }
        exitProcess(0)
    }

    override fun getPrivilegedUid(): Int = Process.myUid()

    override fun startAllCarrierScan(subId: Int, ratMode: Int): String {
        triggerAsyncPhysRefresh()
        triggerAsyncFiDiagRefresh()
        return runner.start(subId = subId, continuous = (ratMode == 1))
    }

    override fun stopAllCarrierScan() = runner.stop()

    override fun setContinuousMode(enabled: Boolean) = runner.setContinuous(enabled)

    override fun pollScanStatus(): String = runner.encodeStatus()

    override fun getDiscoveredScanCells(): MutableList<CellInfo> = runner.snapshotCells()

    override fun getDiscoveredOperatorsPayload(): String = runner.snapshotOperatorsPayload()

    override fun clearDiscoveredScanCells() = runner.clearDiscovered()

    override fun getPrivilegedCellInfo(subId: Int): MutableList<CellInfo> =
        ArrayList(TelephonyBinderBridge.getPrivilegedAllCellInfo())

    override fun getPhysicalChannelSummary(): String {
        if (System.currentTimeMillis() - lastPhysDumpMs >= 4500L) {
            triggerAsyncPhysRefresh()
        }
        return cachedPhysSummary
    }

    override fun getModemAndFiDiagnostics(): String {
        if (System.currentTimeMillis() - lastFiDiagMs >= 5500L) {
            triggerAsyncFiDiagRefresh()
        }
        val base = cachedFiDiag.ifEmpty {
            "UID=${Process.myUid()} pkg=${TelephonyBinderBridge.callerPackageForUid()} " +
                "scanId=${runner.activeScanId} ${runner.shellPermDiag}"
        }
        return buildString {
            append(base)
            runner.appendDiagnosticsSummary(this)
        }.trim()
    }

    private fun triggerAsyncPhysRefresh() {
        if (!physRefreshInFlight.compareAndSet(false, true)) return
        diagExecutor.execute {
            try {
                cachedPhysSummary = ModemDumpsysParser.parsePhysicalChannelsFromDumpsys()
                lastPhysDumpMs = System.currentTimeMillis()
            } finally {
                physRefreshInFlight.set(false)
            }
        }
    }

    private fun triggerAsyncFiDiagRefresh() {
        if (!fiDiagRefreshInFlight.compareAndSet(false, true)) return
        diagExecutor.execute {
            try {
                cachedFiDiag = ModemDumpsysParser.buildModemDiagnosticsSnapshot(
                    activeScanId = runner.activeScanId,
                    activeScanSubId = runner.activeScanSubId,
                    shellPermDiag = runner.shellPermDiag
                )
                lastFiDiagMs = System.currentTimeMillis()
            } finally {
                fiDiagRefreshInFlight.set(false)
            }
        }
    }
}
