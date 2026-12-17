package com.example.purerfscanner.rf

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.CellInfo
import android.telephony.PhoneStateListener
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyCallback
import android.telephony.TelephonyDisplayInfo
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.NetworkSelectionState
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.SecurityAuditStatus
import com.example.purerfscanner.model.ServingRadioMode
import com.example.purerfscanner.model.SimSubscriptionSnapshot
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

data class LiveBasebandScanOutput(
    val subscriptions: List<SimSubscriptionSnapshot>,
    val observations: List<RawCellObservation>,
    val isSystemLocationToggleOn: Boolean,
    val scannedAtEpochMs: Long,
    val warnings: List<String>
)

/**
 * Hardware baseband reader for active Dual-SIM `TelephonyManager` slots.
 * Tracks sticky `TelephonyDisplayInfo` overrides per subscription so surface bars match Android's
 * status-bar branding (`5GUC`, `5GUW`, `5G+`, `5G`, `5GE`, `LTE`) while expanded details report
 * true `5G SA`, `5G NSA`, or `LTE*` (`SIB2` `upperLayerIndication-r15` without NR).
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

    @RequiresApi(Build.VERSION_CODES.S)
    private class DisplayInfoCallbackTracker(
        private val onUpdate: (TelephonyDisplayInfo) -> Unit
    ) : TelephonyCallback(), TelephonyCallback.DisplayInfoListener {
        override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) {
            onUpdate(telephonyDisplayInfo)
        }
    }

    private val callbackExecutor = Executors.newCachedThreadPool()
    private val latestAsyncCells = ConcurrentHashMap<Int, AsyncCellSnapshot>()
    private val inFlightSinceElapsedMs = ConcurrentHashMap<Int, Long>()
    private val latestDisplayOverrideBySub = ConcurrentHashMap<Int, Int>()
    private val displayListenerUnregisterBySub = ConcurrentHashMap<Int, () -> Unit>()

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
        for (unregister in displayListenerUnregisterBySub.values) {
            runCatching { unregister() }
        }
        displayListenerUnregisterBySub.clear()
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

        val resolvedSimGroup = PlmnRegistry.resolve(netPlmn)?.group
            ?: PlmnRegistry.resolve(simPlmn)?.group
            ?: CarrierGroup.UNKNOWN
        val infraName = PlmnRegistry.resolve(netPlmn)?.operatorName
            ?: PlmnRegistry.resolve(simPlmn)?.operatorName
            ?: target.idleFallbackLabel

        val allowedRats = PreferredNetworkFilter.queryUnprivilegedAllowedRats(
            context = context,
            tm = tm,
            subId = target.subscriptionId,
            slotIndex = target.slotIndex
        )
        val displayOverrideDeferred = coroutineScope {
            async { queryDisplayOverrideNetworkType(target.subscriptionId, tm) }
        }
        val cellInfos = fetchCellsFastOrBlocking(target.subscriptionId, tm, blockingModemWait)
        val overrideNetType = displayOverrideDeferred.await()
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
        val extractedNrState = CellInfoMapper.extractServiceStateNrState(serviceState)
        val nrAllowed = RatType.NR in allowedRats
        val actualMode = CellInfoMapper.resolveServingRadioMode(
            dataNetworkType = dataNetType,
            serviceStateText = serviceStateText,
            observations = mapped,
            carrierGroup = resolvedSimGroup,
            nrAllowedByOs = nrAllowed,
            overrideNetworkType = overrideNetType,
            extractedNrState = extractedNrState
        )
        val brandingLabel = CellInfoMapper.resolveCarrierBrandingLabel(
            dataNetworkType = dataNetType,
            serviceStateText = serviceStateText,
            observations = mapped,
            carrierGroup = resolvedSimGroup,
            nrAllowedByOs = nrAllowed,
            overrideNetworkType = overrideNetType,
            extractedNrState = extractedNrState
        )
        val uliOnly = actualMode == ServingRadioMode.LTE_STAR
        val anchorIdx = mapped.indexOfFirst {
            it.rat == RatType.LTE && it.connectionRole == ConnectionRole.PRIMARY_SERVING
        }.takeIf { it >= 0 } ?: mapped.indexOfFirst {
            it.rat == RatType.LTE && it.isServingOrRegistered
        }
        val finalMapped = mapped.mapIndexed { idx, obs ->
            if (!obs.isServingOrRegistered) {
                obs
            } else {
                val isLteAnchor = idx == anchorIdx
                obs.copy(
                    has5gUliWithoutNr = uliOnly && isLteAnchor,
                    servingBrandingLabel = brandingLabel,
                    servingRadioMode = actualMode
                )
            }
        }
        val snapshot = SimSubscriptionSnapshot(
            subscriptionId = target.subscriptionId,
            simSlotIndex = target.slotIndex,
            simCarrierName = infraName,
            simPlmn = simPlmn,
            networkPlmn = netPlmn,
            networkOperatorName = infraName,
            dataRatLabel = brandingLabel,
            selectionState = querySelectionState(tm),
            servingCount = servingCount,
            neighborCount = finalMapped.size - servingCount,
            isUsingNonTerrestrialNetwork = modemNtn,
            has5gUliWithoutNr = uliOnly,
            actualRadioMode = actualMode,
            allowedRats = allowedRats
        )
        return snapshot to finalMapped
    }

    @SuppressLint("MissingPermission")
    private suspend fun queryDisplayOverrideNetworkType(subId: Int, tm: TelephonyManager): Int {
        if (displayListenerUnregisterBySub.containsKey(subId)) {
            return latestDisplayOverrideBySub[subId] ?: TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE
        }

        val initialDeferred = CompletableDeferred<Int>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val tracker = DisplayInfoCallbackTracker { info ->
                    val overrideType = info.overrideNetworkType
                    latestDisplayOverrideBySub[subId] = overrideType
                    initialDeferred.complete(overrideType)
                }
                tm.registerTelephonyCallback(callbackExecutor, tracker)
                val prev = displayListenerUnregisterBySub.putIfAbsent(subId) {
                    runCatching { tm.unregisterTelephonyCallback(tracker) }
                }
                if (prev != null) {
                    runCatching { tm.unregisterTelephonyCallback(tracker) }
                }
            }.onFailure {
                initialDeferred.complete(TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE)
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching {
                val mainHandler = Handler(Looper.getMainLooper())
                mainHandler.post {
                    runCatching {
                        val listener = object : PhoneStateListener() {
                            @Deprecated("Deprecated in API 31")
                            override fun onDisplayInfoChanged(telephonyDisplayInfo: TelephonyDisplayInfo) {
                                val overrideType = telephonyDisplayInfo.overrideNetworkType
                                latestDisplayOverrideBySub[subId] = overrideType
                                initialDeferred.complete(overrideType)
                            }
                        }
                        tm.listen(listener, PhoneStateListener.LISTEN_DISPLAY_INFO_CHANGED)
                        val prev = displayListenerUnregisterBySub.putIfAbsent(subId) {
                            mainHandler.post {
                                runCatching { tm.listen(listener, PhoneStateListener.LISTEN_NONE) }
                            }
                        }
                        if (prev != null) {
                            runCatching { tm.listen(listener, PhoneStateListener.LISTEN_NONE) }
                        }
                    }.onFailure {
                        initialDeferred.complete(TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE)
                    }
                }
            }.onFailure {
                initialDeferred.complete(TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE)
            }
        }

        return withTimeoutOrNull(250L) { initialDeferred.await() }
            ?: latestDisplayOverrideBySub[subId]
            ?: TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE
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
