package com.example.purerfscanner.rf

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.SystemClock
import android.telephony.CellInfo
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.NetworkSelectionState
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.SecurityAuditStatus
import com.example.purerfscanner.model.SimSubscriptionSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.coroutines.resume

data class LiveBasebandScanOutput(
    val subscriptions: List<SimSubscriptionSnapshot>,
    val observations: List<RawCellObservation>,
    val isSystemLocationToggleOn: Boolean,
    val scannedAtEpochMs: Long,
    val warnings: List<String>
)

/**
 * Hardware baseband reader for active Dual-SIM `TelephonyManager` slots.
 * Cell mapping and Shizuku fusion live in `CellInfoMapper` and `ObservationFusion`.
 */
class DualSimCellScanner(private val context: Context) {

    private data class AsyncCellSnapshot(
        val receivedElapsedMs: Long,
        val cells: List<CellInfo>
    )

    private data class SimTarget(
        val subscriptionId: Int,
        val slotIndex: Int,
        val telephonyManager: TelephonyManager,
        val explicitSimPlmn: String?,
        val idleFallbackLabel: String
    )

    private val callbackExecutor = Executors.newCachedThreadPool()
    private val latestAsyncCells = ConcurrentHashMap<Int, AsyncCellSnapshot>()
    private val inFlightSinceElapsedMs = ConcurrentHashMap<Int, Long>()

    fun hasRequiredPermissions(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED

    fun isSystemLocationEnabled(): Boolean =
        context.getSystemService(LocationManager::class.java)?.isLocationEnabled ?: true

    fun getSecurityAudit(): SecurityAuditStatus {
        val pkgInfo = fetchPackagePermissionsInfo()
        val perms = pkgInfo.requestedPermissions?.toList().orEmpty()
        val hasInternet = perms.any {
            it == Manifest.permission.INTERNET || it == Manifest.permission.ACCESS_NETWORK_STATE
        }
        return SecurityAuditStatus(
            hasInternetPermission = hasInternet,
            requestedPermissions = perms.map { it.substringAfterLast('.') }
        )
    }

    @SuppressLint("MissingPermission")
    suspend fun scanAllSubscriptions(blockingModemWait: Boolean = false): LiveBasebandScanOutput =
        withContext(Dispatchers.IO) {
            val warnings = mutableListOf<String>()
            val locationToggleOn = isSystemLocationEnabled()
            if (!locationToggleOn) {
                warnings += "System Location is OFF; Android hides CellInfo until enabled (no GPS used)."
            }

            val baseTm = context.getSystemService(TelephonyManager::class.java)
                ?: return@withContext LiveBasebandScanOutput(
                    subscriptions = emptyList(),
                    observations = emptyList(),
                    isSystemLocationToggleOn = locationToggleOn,
                    scannedAtEpochMs = System.currentTimeMillis(),
                    warnings = warnings + "TelephonyManager unavailable."
                )

            val activeSubs = enumerateActiveSubscriptions(warnings)
            val targets = if (activeSubs.isEmpty()) {
                listOf(
                    SimTarget(
                        subscriptionId = SubscriptionManager.DEFAULT_SUBSCRIPTION_ID,
                        slotIndex = 0,
                        telephonyManager = baseTm,
                        explicitSimPlmn = null,
                        idleFallbackLabel = "Searching / Camped"
                    )
                )
            } else {
                activeSubs.map { sub ->
                    val subId = sub.subscriptionId
                    val explicitPlmn = if (!sub.mccString.isNullOrBlank() && !sub.mncString.isNullOrBlank()) {
                        "${sub.mccString}-${sub.mncString}"
                    } else {
                        null
                    }
                    SimTarget(
                        subscriptionId = subId,
                        slotIndex = sub.simSlotIndex.coerceAtLeast(0),
                        telephonyManager = baseTm.createForSubscriptionId(subId),
                        explicitSimPlmn = explicitPlmn,
                        idleFallbackLabel = "Idle / Searching"
                    )
                }
            }

            val results = coroutineScope {
                targets.map { target ->
                    async { scanSingleTarget(target, blockingModemWait) }
                }.awaitAll()
            }

            val observations = results.flatMap { it.second }
            if (observations.isEmpty() && locationToggleOn) {
                warnings += "No cells reported. Check that Airplane Mode is OFF."
            }

            LiveBasebandScanOutput(
                subscriptions = results.map { it.first },
                observations = observations,
                isSystemLocationToggleOn = locationToggleOn,
                scannedAtEpochMs = System.currentTimeMillis(),
                warnings = warnings
            )
        }

    fun close() {
        runCatching { callbackExecutor.shutdownNow() }
    }

    @SuppressLint("MissingPermission")
    private suspend fun scanSingleTarget(
        target: SimTarget,
        blockingModemWait: Boolean
    ): Pair<SimSubscriptionSnapshot, List<RawCellObservation>> {
        val tm = target.telephonyManager
        val simPlmn = PlmnRegistry.normalize(target.explicitSimPlmn ?: tm.simOperator)
        val netPlmn = PlmnRegistry.normalize(tm.networkOperator)
        val serviceState = runCatching { tm.serviceState }.getOrNull()
        val modemNtn = runCatching { serviceState?.isUsingNonTerrestrialNetwork ?: false }.getOrDefault(false)

        val infraName = PlmnRegistry.resolve(netPlmn)?.operatorName
            ?: PlmnRegistry.resolve(simPlmn)?.operatorName
            ?: target.idleFallbackLabel

        val allowedRats = PreferredNetworkFilter.queryUnprivilegedAllowedRats(
            context = context,
            tm = tm,
            subId = target.subscriptionId,
            slotIndex = target.slotIndex
        )
        val cellInfos = fetchCellsFastOrBlocking(target.subscriptionId, tm, blockingModemWait)
        val hasExplicitPrimary = cellInfos.any {
            it.cellConnectionStatus == CellInfo.CONNECTION_PRIMARY_SERVING
        }
        val mapped = cellInfos.mapNotNull { info ->
            CellInfoMapper.mapCellInfo(
                info = info,
                subId = target.subscriptionId,
                slotIndex = target.slotIndex,
                simCarrier = infraName,
                regNetPlmn = netPlmn,
                modemNtnFlag = modemNtn,
                hasExplicitPrimaryOnSim = hasExplicitPrimary
            )
        }.filter { it.rat in allowedRats }

        val servingCount = mapped.count { it.connectionRole != ConnectionRole.NEIGHBOR }
        val dataNetType = runCatching { tm.dataNetworkType }.getOrDefault(0)
        val serviceStateText = serviceState?.toString()
        val nrAllowed = com.example.purerfscanner.model.RatType.NR in allowedRats
        val uliOnly = CellInfoMapper.isNrUliWithoutActiveNr(dataNetType, serviceStateText, mapped, nrAllowed)
        val finalMapped = if (uliOnly) {
            val anchorIdx = mapped.indexOfFirst {
                it.rat == com.example.purerfscanner.model.RatType.LTE &&
                    it.connectionRole == ConnectionRole.PRIMARY_SERVING
            }.takeIf { it >= 0 } ?: mapped.indexOfFirst {
                it.rat == com.example.purerfscanner.model.RatType.LTE && it.isServingOrRegistered
            }
            if (anchorIdx >= 0) {
                mapped.mapIndexed { idx, obs ->
                    if (idx == anchorIdx) obs.copy(has5gUliWithoutNr = true) else obs
                }
            } else {
                mapped
            }
        } else {
            mapped
        }
        val snapshot = SimSubscriptionSnapshot(
            subscriptionId = target.subscriptionId,
            simSlotIndex = target.slotIndex,
            simCarrierName = infraName,
            simPlmn = simPlmn,
            networkPlmn = netPlmn,
            networkOperatorName = infraName,
            dataRatLabel = CellInfoMapper.resolveSimDataRatLabel(dataNetType, serviceStateText, finalMapped, nrAllowed),
            selectionState = querySelectionState(tm),
            servingCount = servingCount,
            neighborCount = finalMapped.size - servingCount,
            isUsingNonTerrestrialNetwork = modemNtn,
            has5gUliWithoutNr = uliOnly,
            allowedRats = allowedRats
        )
        return snapshot to finalMapped
    }

    @SuppressLint("MissingPermission")
    private fun enumerateActiveSubscriptions(warnings: MutableList<String>): List<SubscriptionInfo> =
        runCatching {
            val subMgr = context.getSystemService(SubscriptionManager::class.java)
            val complete = runCatching { subMgr?.completeActiveSubscriptionInfoList }.getOrNull()
            val visible = subMgr?.activeSubscriptionInfoList.orEmpty()
            val opps = runCatching { subMgr?.opportunisticSubscriptions.orEmpty() }.getOrDefault(emptyList())
            (complete ?: (visible + opps)).distinctBy { it.subscriptionId }.sortedBy { it.simSlotIndex }
        }.getOrElse { e ->
            warnings += "Dual-SIM enumeration failed: ${e.message}"
            emptyList()
        }

    @SuppressLint("MissingPermission")
    private suspend fun fetchCellsFastOrBlocking(
        subId: Int,
        tm: TelephonyManager,
        blockingWait: Boolean
    ): List<CellInfo> {
        if (blockingWait) {
            val live = withTimeoutOrNull(1500L) {
                suspendCancellableCoroutine<List<CellInfo>?> { cont ->
                    try {
                        tm.requestCellInfoUpdate(
                            callbackExecutor,
                            object : TelephonyManager.CellInfoCallback() {
                                override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                                    val copy = cellInfo.toList()
                                    latestAsyncCells[subId] = AsyncCellSnapshot(SystemClock.elapsedRealtime(), copy)
                                    if (cont.isActive) cont.resume(copy)
                                }

                                override fun onError(errorCode: Int, detail: Throwable?) {
                                    if (cont.isActive) cont.resume(null)
                                }
                            }
                        )
                    } catch (_: Throwable) {
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
            if (!live.isNullOrEmpty()) return live
        } else {
            nudgeAsyncModemRefresh(subId, tm)
        }

        val syncCells = runCatching { tm.allCellInfo.orEmpty() }.getOrDefault(emptyList())
        val nowElapsed = SystemClock.elapsedRealtime()
        val recentAsync = latestAsyncCells[subId]?.takeIf { nowElapsed - it.receivedElapsedMs <= 1800L }?.cells

        return when {
            syncCells.isEmpty() && !recentAsync.isNullOrEmpty() -> recentAsync
            !recentAsync.isNullOrEmpty() && recentAsync.size > syncCells.size -> recentAsync
            else -> syncCells
        }
    }

    @SuppressLint("MissingPermission")
    private fun nudgeAsyncModemRefresh(subId: Int, tm: TelephonyManager) {
        val now = SystemClock.elapsedRealtime()
        val inFlightAt = inFlightSinceElapsedMs[subId]
        if (inFlightAt != null && now - inFlightAt < 2500L) return
        val lastReceivedAt = latestAsyncCells[subId]?.receivedElapsedMs ?: 0L
        if (now - lastReceivedAt < 950L) return

        inFlightSinceElapsedMs[subId] = now
        try {
            tm.requestCellInfoUpdate(
                callbackExecutor,
                object : TelephonyManager.CellInfoCallback() {
                    override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                        inFlightSinceElapsedMs.remove(subId)
                        latestAsyncCells[subId] = AsyncCellSnapshot(SystemClock.elapsedRealtime(), cellInfo.toList())
                    }

                    override fun onError(errorCode: Int, detail: Throwable?) {
                        inFlightSinceElapsedMs.remove(subId)
                    }
                }
            )
        } catch (_: Throwable) {
            inFlightSinceElapsedMs.remove(subId)
        }
    }

    private fun fetchPackagePermissionsInfo(): PackageInfo =
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(
                context.packageName,
                PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
        }

    @SuppressLint("MissingPermission")
    private fun querySelectionState(tm: TelephonyManager): NetworkSelectionState {
        val mode = runCatching { tm.networkSelectionMode }
            .getOrDefault(TelephonyManager.NETWORK_SELECTION_MODE_UNKNOWN)
        val manualFlag = runCatching { tm.serviceState?.isManualSelection }.getOrNull()
        return ScanModeEvaluator.mapAndroidSelectionMode(mode, manualFlag)
    }
}
