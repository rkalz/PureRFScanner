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
import android.telephony.ServiceState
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
 * Fetches the device-wide `CellInfo` pool and partitions observations per SIM via `DualSimCellAttributor`
 * so Dual-SIM setups never clone serving cells onto uncamped/opposite SIM slots.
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

    private data class PerSimRadioState(
        val target: SimTarget,
        val serviceState: ServiceState?,
        val serviceStateText: String?,
        val extractedNrState: Int?,
        val modemNtn: Boolean,
        val dataNetType: Int,
        val overrideNetType: Int,
        val selectionState: NetworkSelectionState,
        val profile: SimSlotProfile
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

            // Read per-subscription ServiceState / DisplayInfo in parallel with a single device-wide CellInfo fetch
            val (simStates, rawCellInfos) = coroutineScope {
                val statesDeferred = targets.map { target -> async { readPerSimRadioState(target) } }
                val primaryFetchTarget = targets.firstOrNull()
                val cellsDeferred = async {
                    if (primaryFetchTarget != null) {
                        fetchCellsFastOrBlocking(primaryFetchTarget.subscriptionId, primaryFetchTarget.telephonyManager, blockingModemWait)
                    } else {
                        emptyList()
                    }
                }
                statesDeferred.awaitAll() to cellsDeferred.await()
            }

            val anyModemNtn = simStates.any { it.modemNtn }
            val hasExplicitPrimary = rawCellInfos.any {
                it.cellConnectionStatus == CellInfo.CONNECTION_PRIMARY_SERVING
            }
            val rawMappedPool = rawCellInfos.mapNotNull { info ->
                CellInfoMapper.mapCellInfo(
                    info = info,
                    subId = 0,
                    slotIndex = 0,
                    simCarrier = "",
                    regNetPlmn = null,
                    modemNtnFlag = anyModemNtn,
                    hasExplicitPrimaryOnSim = hasExplicitPrimary
                )
            }
            val dedupedPool = DualSimCellAttributor.deduplicateDeviceObservations(rawMappedPool)
            val cellsBySubId = DualSimCellAttributor.attributeToSimSlots(
                dedupedPool = dedupedPool,
                profiles = simStates.map { it.profile }
            )

            val snapshots = ArrayList<SimSubscriptionSnapshot>(simStates.size)
            val allObservations = ArrayList<RawCellObservation>(dedupedPool.size)

            for (st in simStates) {
                val prof = st.profile
                val subCells = cellsBySubId[prof.subscriptionId].orEmpty()
                val (snap, enrichedCells) = finalizeSubscriptionCells(st, subCells)
                snapshots += snap
                allObservations += enrichedCells
            }

            if (allObservations.isEmpty() && locationToggleOn) {
                warnings += "No cells reported. Check that Airplane Mode is OFF."
            }

            LiveBasebandScanOutput(
                subscriptions = snapshots,
                observations = allObservations,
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
    private suspend fun readPerSimRadioState(target: SimTarget): PerSimRadioState {
        val tm = target.telephonyManager
        val simPlmn = PlmnRegistry.normalize(target.explicitSimPlmn ?: runCatching { tm.simOperator }.getOrNull())
        val rawNetOp = runCatching { tm.networkOperator }.getOrNull()
        val serviceState = runCatching { tm.serviceState }.getOrNull()
        val isWwanReg = DualSimCellAttributor.isSimWwanRegistered(serviceState, rawNetOp)
        val netPlmn = if (isWwanReg) DualSimCellAttributor.extractRegisteredPlmn(serviceState, rawNetOp) else null
        val modemNtn = isWwanReg && runCatching { serviceState?.isUsingNonTerrestrialNetwork ?: false }.getOrDefault(false)

        val simGroup = PlmnRegistry.resolve(simPlmn)?.group
        val netGroup = if (isWwanReg) PlmnRegistry.resolve(netPlmn)?.group ?: simGroup else null
        val infraName = PlmnRegistry.resolve(netPlmn)?.operatorName
            ?: PlmnRegistry.resolve(simPlmn)?.operatorName
            ?: target.idleFallbackLabel

        val allowedRats = PreferredNetworkFilter.queryUnprivilegedAllowedRats(
            context = context,
            tm = tm,
            subId = target.subscriptionId,
            slotIndex = target.slotIndex
        )
        val overrideNetType = queryDisplayOverrideNetworkType(target.subscriptionId, tm)
        val dataNetType = if (isWwanReg) runCatching { tm.dataNetworkType }.getOrDefault(0) else 0
        val selectionState = querySelectionState(tm, serviceState)
        val (regSectors, regCellIds) = DualSimCellAttributor.extractRegisteredAnchors(serviceState)

        val profile = SimSlotProfile(
            subscriptionId = target.subscriptionId,
            slotIndex = target.slotIndex,
            carrierDisplayName = infraName,
            isWwanRegistered = isWwanReg,
            simPlmn = simPlmn,
            netPlmn = netPlmn,
            simGroup = simGroup,
            netGroup = netGroup,
            isManualSelection = selectionState == NetworkSelectionState.MANUAL,
            has5gOrNrData = isWwanReg && (
                dataNetType == TelephonyManager.NETWORK_TYPE_NR ||
                    CellInfoMapper.is5gDisplayOverride(overrideNetType)
                ),
            allowedRats = allowedRats,
            registeredSectors = regSectors,
            registeredCellIds = regCellIds
        )

        return PerSimRadioState(
            target = target,
            serviceState = serviceState,
            serviceStateText = serviceState?.toString(),
            extractedNrState = CellInfoMapper.extractServiceStateNrState(serviceState),
            modemNtn = modemNtn,
            dataNetType = dataNetType,
            overrideNetType = overrideNetType,
            selectionState = selectionState,
            profile = profile
        )
    }

    private fun finalizeSubscriptionCells(
        st: PerSimRadioState,
        mapped: List<RawCellObservation>
    ): Pair<SimSubscriptionSnapshot, List<RawCellObservation>> {
        val prof = st.profile
        val servingCount = mapped.count { it.connectionRole != ConnectionRole.NEIGHBOR }
        val nrAllowed = RatType.NR in prof.allowedRats

        if (!prof.isWwanRegistered && servingCount == 0) {
            val unregisteredLabel = if (prof.isManualSelection) "No Service" else "Searching"
            val snapshot = SimSubscriptionSnapshot(
                subscriptionId = prof.subscriptionId,
                simSlotIndex = prof.slotIndex,
                simCarrierName = prof.carrierDisplayName,
                simPlmn = prof.simPlmn,
                networkPlmn = null,
                networkOperatorName = prof.carrierDisplayName,
                dataRatLabel = unregisteredLabel,
                selectionState = st.selectionState,
                servingCount = 0,
                neighborCount = mapped.size,
                isUsingNonTerrestrialNetwork = false,
                has5gUliWithoutNr = false,
                actualRadioMode = ServingRadioMode.IDLE,
                allowedRats = prof.allowedRats
            )
            return snapshot to mapped
        }

        val effectiveGroup = prof.netGroup ?: prof.simGroup ?: CarrierGroup.UNKNOWN
        val actualMode = CellInfoMapper.resolveServingRadioMode(
            dataNetworkType = st.dataNetType,
            serviceStateText = st.serviceStateText,
            observations = mapped,
            carrierGroup = effectiveGroup,
            nrAllowedByOs = nrAllowed,
            overrideNetworkType = st.overrideNetType,
            extractedNrState = st.extractedNrState
        )
        val brandingLabel = CellInfoMapper.resolveCarrierBrandingLabel(
            dataNetworkType = st.dataNetType,
            serviceStateText = st.serviceStateText,
            observations = mapped,
            carrierGroup = effectiveGroup,
            nrAllowedByOs = nrAllowed,
            overrideNetworkType = st.overrideNetType,
            extractedNrState = st.extractedNrState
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
                    servingRadioMode = actualMode,
                    serviceStateNtnActive = st.modemNtn,
                    isNtnSatellite = obs.isNtnSatellite || st.modemNtn
                )
            }
        }
        val snapshot = SimSubscriptionSnapshot(
            subscriptionId = prof.subscriptionId,
            simSlotIndex = prof.slotIndex,
            simCarrierName = prof.carrierDisplayName,
            simPlmn = prof.simPlmn,
            networkPlmn = prof.netPlmn,
            networkOperatorName = prof.carrierDisplayName,
            dataRatLabel = brandingLabel,
            selectionState = st.selectionState,
            servingCount = servingCount,
            neighborCount = finalMapped.size - servingCount,
            isUsingNonTerrestrialNetwork = st.modemNtn,
            has5gUliWithoutNr = uliOnly,
            actualRadioMode = actualMode,
            allowedRats = prof.allowedRats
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
    private fun querySelectionState(tm: TelephonyManager, serviceState: ServiceState?): NetworkSelectionState {
        val mode = runCatching { tm.networkSelectionMode }
            .getOrDefault(TelephonyManager.NETWORK_SELECTION_MODE_UNKNOWN)
        val manualFlag = runCatching { serviceState?.isManualSelection }.getOrNull()
        return ScanModeEvaluator.mapAndroidSelectionMode(mode, manualFlag)
    }
}
