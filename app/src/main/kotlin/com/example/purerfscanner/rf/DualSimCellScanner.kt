package com.example.purerfscanner.rf

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.SystemClock
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthGsm
import android.telephony.CellSignalStrengthLte
import android.telephony.CellSignalStrengthNr
import android.telephony.CellSignalStrengthWcdma
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.example.purerfscanner.model.AndroidNtRadioTechnology
import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.NetworkSelectionState
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.SecurityAuditStatus
import com.example.purerfscanner.model.SimSubscriptionSnapshot
import com.example.purerfscanner.shizuku.PhysicalChannelRecord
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

class DualSimCellScanner(private val context: Context) {

    private data class AsyncCellSnapshot(
        val receivedElapsedMs: Long,
        val cells: List<CellInfo>
    )

    private val callbackExecutor = Executors.newCachedThreadPool()
    private val latestAsyncCells = ConcurrentHashMap<Int, AsyncCellSnapshot>()
    private val inFlightSinceElapsedMs = ConcurrentHashMap<Int, Long>()

    fun hasRequiredPermissions(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val phone = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) ==
            PackageManager.PERMISSION_GRANTED
        return fine && phone
    }

    fun isSystemLocationEnabled(): Boolean {
        val lm = context.getSystemService(LocationManager::class.java)
        return lm?.isLocationEnabled ?: true
    }

    private fun auditManifestSecurity33(): SecurityAuditStatus {
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
        )
        val perms = pkgInfo.requestedPermissions?.toList().orEmpty()
        val hasInternet = perms.any {
            it == Manifest.permission.INTERNET || it == "android.permission.ACCESS_NETWORK_STATE"
        }
        return SecurityAuditStatus(
            hasInternetPermission = hasInternet,
            requestedPermissions = perms.map { it.substringAfterLast('.') }
        )
    }

    private fun auditManifestCompat(): SecurityAuditStatus {
        @Suppress("DEPRECATION")
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        val perms = pkgInfo.requestedPermissions?.toList().orEmpty()
        val hasInternet = perms.any {
            it == Manifest.permission.INTERNET || it == "android.permission.ACCESS_NETWORK_STATE"
        }
        return SecurityAuditStatus(
            hasInternetPermission = hasInternet,
            requestedPermissions = perms.map { it.substringAfterLast('.') }
        )
    }

    fun getSecurityAudit(): SecurityAuditStatus =
        if (android.os.Build.VERSION.SDK_INT >= 33) auditManifestSecurity33() else auditManifestCompat()

    @SuppressLint("MissingPermission")
    suspend fun scanAllSubscriptions(blockingModemWait: Boolean = false): LiveBasebandScanOutput =
        withContext(Dispatchers.IO) {
            val warnings = mutableListOf<String>()
            val locationToggleOn = isSystemLocationEnabled()
            if (!locationToggleOn) {
                warnings += "Android's system Location switch is OFF. Android blocks baseband CellInfo until Location is toggled ON (Pure-RF Scanner still reads zero GPS coordinates)."
            }

            val baseTm = context.getSystemService(TelephonyManager::class.java)
            val subMgr = context.getSystemService(SubscriptionManager::class.java)

            if (baseTm == null) {
                return@withContext LiveBasebandScanOutput(
                    subscriptions = emptyList(),
                    observations = emptyList(),
                    isSystemLocationToggleOn = locationToggleOn,
                    scannedAtEpochMs = System.currentTimeMillis(),
                    warnings = warnings + "TelephonyManager unavailable on this device."
                )
            }

            val activeSubs: List<SubscriptionInfo> = runCatching {
                val complete = runCatching { subMgr?.completeActiveSubscriptionInfoList }.getOrNull()
                val visible = subMgr?.activeSubscriptionInfoList.orEmpty()
                val opps = if (android.os.Build.VERSION.SDK_INT >= 29) {
                    runCatching { subMgr?.opportunisticSubscriptions.orEmpty() }.getOrDefault(emptyList())
                } else emptyList()
                (complete ?: (visible + opps)).distinctBy { it.subscriptionId }.sortedBy { it.simSlotIndex }
            }.getOrElse { e ->
                warnings += "Could not enumerate Dual-SIM subscriptions: ${e.message}"
                emptyList()
            }

            if (activeSubs.isEmpty()) {
                val defaultSubId = SubscriptionManager.DEFAULT_SUBSCRIPTION_ID
                val cells = fetchCellsFastOrBlocking(defaultSubId, baseTm, blockingModemWait)
                val netPlmn = PlmnRegistry.normalize(baseTm.networkOperator)
                val modemNtn = isModemOnNtnSatellite(baseTm)
                val infraOpName = PlmnRegistry.resolve(netPlmn)?.operatorName
                    ?: "Searching / Camped"
                val obs = cells.mapNotNull {
                    mapCellInfo(
                        info = it,
                        subId = defaultSubId,
                        slotIndex = 0,
                        simCarrier = infraOpName,
                        regNetPlmn = netPlmn,
                        modemNtnFlag = modemNtn
                    )
                }
                val serving = obs.count { it.connectionRole != ConnectionRole.NEIGHBOR }
                val snap = SimSubscriptionSnapshot(
                    subscriptionId = defaultSubId,
                    simSlotIndex = 0,
                    simCarrierName = infraOpName,
                    simPlmn = PlmnRegistry.normalize(baseTm.simOperator),
                    networkPlmn = netPlmn,
                    networkOperatorName = infraOpName,
                    dataRatLabel = networkTypeLabel(runCatching { baseTm.dataNetworkType }.getOrDefault(0)),
                    selectionState = querySelectionState(baseTm),
                    servingCount = serving,
                    neighborCount = obs.size - serving,
                    isUsingNonTerrestrialNetwork = modemNtn
                )
                return@withContext LiveBasebandScanOutput(
                    subscriptions = listOf(snap),
                    observations = obs,
                    isSystemLocationToggleOn = locationToggleOn,
                    scannedAtEpochMs = System.currentTimeMillis(),
                    warnings = warnings
                )
            }

            val perSimResults = coroutineScope {
                activeSubs.map { sub ->
                    async {
                        val subId = sub.subscriptionId
                        val slotIdx = sub.simSlotIndex.coerceAtLeast(0)
                        val tm = baseTm.createForSubscriptionId(subId)
                        val simPlmn = PlmnRegistry.normalize(
                            if (!sub.mccString.isNullOrBlank() && !sub.mncString.isNullOrBlank()) {
                                "${sub.mccString}-${sub.mncString}"
                            } else {
                                tm.simOperator
                            }
                        )
                        val netPlmn = PlmnRegistry.normalize(tm.networkOperator)
                        val modemNtn = isModemOnNtnSatellite(tm)

                        // Always resolve to the physical RAN / Satellite infrastructure operator (never MVNO SIM branding like Google Fi or FirstNet)
                        val infraNetName = PlmnRegistry.resolve(netPlmn)?.operatorName
                            ?: PlmnRegistry.resolve(simPlmn)?.operatorName
                            ?: "Idle / Searching"

                        val ratName = networkTypeLabel(runCatching { tm.dataNetworkType }.getOrDefault(0))
                        val cellInfos = fetchCellsFastOrBlocking(subId, tm, blockingModemWait)
                        val hasExplicitPrimary = cellInfos.any {
                            it.cellConnectionStatus == CellInfo.CONNECTION_PRIMARY_SERVING
                        }
                        val mapped = cellInfos.mapNotNull { info ->
                            mapCellInfo(
                                info = info,
                                subId = subId,
                                slotIndex = slotIdx,
                                simCarrier = infraNetName,
                                regNetPlmn = netPlmn,
                                modemNtnFlag = modemNtn,
                                hasExplicitPrimaryOnSim = hasExplicitPrimary
                            )
                        }

                        val serving = mapped.count { it.connectionRole != ConnectionRole.NEIGHBOR }
                        val snapshot = SimSubscriptionSnapshot(
                            subscriptionId = subId,
                            simSlotIndex = slotIdx,
                            simCarrierName = infraNetName,
                            simPlmn = simPlmn,
                            networkPlmn = netPlmn,
                            networkOperatorName = infraNetName,
                            dataRatLabel = ratName,
                            selectionState = querySelectionState(tm),
                            servingCount = serving,
                            neighborCount = mapped.size - serving,
                            isUsingNonTerrestrialNetwork = modemNtn
                        )
                        snapshot to mapped
                    }
                }.awaitAll()
            }

            val allSnapshots = perSimResults.map { it.first }
            val allObs = perSimResults.flatMap { it.second }
            if (allObs.isEmpty() && locationToggleOn) {
                warnings += "Modem returned 0 CellInfo entries. Ensure Airplane Mode is OFF, or tap 'Demo RF' to test the 5-tier 1 Hz pipeline."
            }

            LiveBasebandScanOutput(
                subscriptions = allSnapshots,
                observations = allObs,
                isSystemLocationToggleOn = locationToggleOn,
                scannedAtEpochMs = System.currentTimeMillis(),
                warnings = warnings
            )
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
                        latestAsyncCells[subId] = AsyncCellSnapshot(
                            receivedElapsedMs = SystemClock.elapsedRealtime(),
                            cells = cellInfo.toList()
                        )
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

    fun mapShizukuRilCells(
        cells: List<CellInfo>,
        subId: Int,
        slotIndex: Int
    ): List<RawCellObservation> = cells.mapNotNull { info ->
        mapCellInfo(
            info = info,
            subId = subId,
            slotIndex = slotIndex,
            simCarrier = "Shizuku RIL Sweep",
            regNetPlmn = null,
            fromShizukuRil = true
        )
    }

    fun mapDiscoveredOperatorsPayload(
        payload: String,
        subId: Int,
        slotIndex: Int
    ): List<RawCellObservation> {
        if (payload.isBlank()) return emptyList()
        return payload.split(";").mapNotNull { entry ->
            val cols = entry.split("|")
            val normPlmn = PlmnRegistry.normalize(cols.getOrNull(0)) ?: return@mapNotNull null
            val parts = normPlmn.split("-")
            if (parts.size != 2) return@mapNotNull null
            val mcc = parts[0]
            val mnc = parts[1]
            val alphaLong = cols.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
            val alphaShort = cols.getOrNull(2)?.trim()?.takeIf { it.isNotEmpty() }
            val ntnTech = classifyAndroidNtRadioTechnology(
                mcc = mcc,
                mnc = mnc,
                rat = RatType.LTE,
                arfcn = null,
                reportedBands = emptyList(),
                serviceStateNtn = false
            )
            RawCellObservation(
                subscriptionId = subId,
                simSlotIndex = slotIndex,
                simCarrierName = "Shizuku RIL PLMN Sweep",
                registeredNetworkPlmn = null,
                rat = RatType.LTE,
                isRegistered = false,
                connectionRole = ConnectionRole.NEIGHBOR,
                mcc = mcc,
                mnc = mnc,
                additionalPlmns = emptyList(),
                operatorAlpha = alphaLong ?: alphaShort,
                arfcn = null,
                reportedBands = emptyList(),
                pciOrCode = null,
                tacOrLac = null,
                cellIdentityLong = null,
                bandwidthKhz = null,
                primaryDbm = null,
                rsrqDb = null,
                sinrDb = null,
                csiRsrpDbm = null,
                csiSinrDb = null,
                rssiDbm = null,
                cqi = null,
                timingAdvance = null,
                signalLevel = 0,
                isFromShizukuRilScan = true,
                isNtnSatellite = ntnTech != null,
                serviceStateNtnActive = false,
                ntRadioTechnology = ntnTech
            )
        }
    }

    fun enrichWithPhysicalBandwidths(
        observations: List<RawCellObservation>,
        physChannels: List<PhysicalChannelRecord>
    ): List<RawCellObservation> {
        if (physChannels.isEmpty()) return observations
        return observations.map { obs ->
            if (obs.bandwidthKhz != null) return@map obs
            val matched = physChannels.firstOrNull { p ->
                (p.arfcn != null && p.arfcn == obs.arfcn) ||
                    (p.pci != null && p.pci == obs.pciOrCode && obs.connectionRole != ConnectionRole.NEIGHBOR)
            }
            if (matched != null) obs.copy(bandwidthKhz = matched.bandwidthKhz) else obs
        }
    }

    /**
     * Maps genuine Non-Terrestrial Network (NTN) observations strictly to official Android AOSP
     * `SatelliteManager.@NTRadioTechnology` enum values (`NT_RADIO_TECHNOLOGY_*`).
     * Returns `null` for terrestrial cellular observations.
     */
    private fun classifyAndroidNtRadioTechnology(
        mcc: String?,
        mnc: String?,
        rat: RatType,
        arfcn: Int?,
        reportedBands: List<Int>,
        serviceStateNtn: Boolean
    ): AndroidNtRadioTechnology? {
        val plmn = if (!mcc.isNullOrBlank() && !mnc.isNullOrBlank()) "$mcc-$mnc" else null
        val group = PlmnRegistry.resolve(plmn)?.group
        val isKnownSatPlmn = PlmnRegistry.isKnownSatellitePlmn(plmn)

        val isNrNtnBand = rat == RatType.NR && (
            reportedBands.any { it in setOf(70, 254, 255, 256) } ||
                (arfcn != null && (arfcn in 305000..311800 || arfcn in 399000..404000))
            )
        val isNbIotNtnBand = rat == RatType.LTE && (
            reportedBands.any { it in setOf(255, 256) } ||
                (arfcn != null && arfcn in 228436..229250)
            )

        if (!serviceStateNtn && !isKnownSatPlmn && !isNrNtnBand && !isNbIotNtnBand) {
            return null
        }

        return when {
            group == CarrierGroup.SKYLO || isNbIotNtnBand ->
                AndroidNtRadioTechnology.NB_IOT_NTN
            group == CarrierGroup.GLOBALSTAR && rat != RatType.NR ->
                AndroidNtRadioTechnology.PROPRIETARY
            rat == RatType.NR || isNrNtnBand ->
                AndroidNtRadioTechnology.NR_NTN
            rat == RatType.LTE ->
                AndroidNtRadioTechnology.EMTC_NTN
            else ->
                AndroidNtRadioTechnology.UNKNOWN
        }
    }

    private fun mapCellInfo(
        info: CellInfo,
        subId: Int,
        slotIndex: Int,
        simCarrier: String,
        regNetPlmn: String?,
        fromShizukuRil: Boolean = false,
        modemNtnFlag: Boolean = false,
        hasExplicitPrimaryOnSim: Boolean = false
    ): RawCellObservation? {
        val effectiveRegistered = if (fromShizukuRil) false else info.isRegistered
        val role = if (fromShizukuRil) {
            ConnectionRole.NEIGHBOR
        } else {
            when {
                info.cellConnectionStatus == CellInfo.CONNECTION_PRIMARY_SERVING -> ConnectionRole.PRIMARY_SERVING
                info.cellConnectionStatus == CellInfo.CONNECTION_SECONDARY_SERVING -> ConnectionRole.SECONDARY_SERVING
                info.isRegistered -> if (hasExplicitPrimaryOnSim) ConnectionRole.SECONDARY_SERVING else ConnectionRole.PRIMARY_SERVING
                else -> ConnectionRole.NEIGHBOR
            }
        }
        // Only apply ServiceState.isUsingNonTerrestrialNetwork() to the actively registered serving cell
        val activeCellNtn = modemNtnFlag && role != ConnectionRole.NEIGHBOR

        return when (info) {
            is CellInfoNr -> {
                val id = info.cellIdentity as? CellIdentityNr ?: return null
                val sig = info.cellSignalStrength as? CellSignalStrengthNr
                val mcc = cleanPlmnPart(id.mccString)
                val mnc = cleanPlmnPart(id.mncString)
                val nrarfcn = validPositive(id.nrarfcn)
                val bands = id.bands.filter { it in 1..500 }
                val ntnTech = classifyAndroidNtRadioTechnology(mcc, mnc, RatType.NR, nrarfcn, bands, activeCellNtn)
                RawCellObservation(
                    subscriptionId = subId,
                    simSlotIndex = slotIndex,
                    simCarrierName = simCarrier,
                    registeredNetworkPlmn = regNetPlmn,
                    rat = RatType.NR,
                    isRegistered = effectiveRegistered,
                    connectionRole = role,
                    mcc = mcc,
                    mnc = mnc,
                    additionalPlmns = id.additionalPlmns.mapNotNull { PlmnRegistry.normalize(it) },
                    operatorAlpha = cleanAlpha(id.operatorAlphaLong, id.operatorAlphaShort),
                    arfcn = nrarfcn,
                    reportedBands = bands,
                    pciOrCode = validNonNeg(id.pci, max = 1007),
                    tacOrLac = validNonNeg(id.tac, max = 0xFFFFFF),
                    cellIdentityLong = validLong(id.nci),
                    bandwidthKhz = null,
                    primaryDbm = validDbm(sig?.ssRsrp) ?: validDbm(sig?.dbm),
                    rsrqDb = validMetric(sig?.ssRsrq, -45, 20),
                    sinrDb = validMetric(sig?.ssSinr, -30, 50),
                    csiRsrpDbm = validDbm(sig?.csiRsrp),
                    csiSinrDb = validMetric(sig?.csiSinr, -30, 50),
                    rssiDbm = null,
                    cqi = null,
                    timingAdvance = null,
                    signalLevel = (sig?.level ?: 0).coerceIn(0, 4),
                    isFromShizukuRilScan = fromShizukuRil,
                    isNtnSatellite = ntnTech != null,
                    serviceStateNtnActive = activeCellNtn,
                    ntRadioTechnology = ntnTech
                )
            }
            is CellInfoLte -> {
                val id: CellIdentityLte = info.cellIdentity
                val sig: CellSignalStrengthLte = info.cellSignalStrength
                val mcc = cleanPlmnPart(id.mccString)
                val mnc = cleanPlmnPart(id.mncString)
                val earfcn = validNonNeg(id.earfcn, max = 262143)
                val bands = id.bands.filter { it in 1..300 }
                val ntnTech = classifyAndroidNtRadioTechnology(mcc, mnc, RatType.LTE, earfcn, bands, activeCellNtn)
                RawCellObservation(
                    subscriptionId = subId,
                    simSlotIndex = slotIndex,
                    simCarrierName = simCarrier,
                    registeredNetworkPlmn = regNetPlmn,
                    rat = RatType.LTE,
                    isRegistered = effectiveRegistered,
                    connectionRole = role,
                    mcc = mcc,
                    mnc = mnc,
                    additionalPlmns = id.additionalPlmns.mapNotNull { PlmnRegistry.normalize(it) },
                    operatorAlpha = cleanAlpha(id.operatorAlphaLong, id.operatorAlphaShort),
                    arfcn = earfcn,
                    reportedBands = bands,
                    pciOrCode = validNonNeg(id.pci, max = 503),
                    tacOrLac = validNonNeg(id.tac, max = 0xFFFF),
                    cellIdentityLong = validNonNeg(id.ci, max = 0xFFFFFFF)?.toLong(),
                    bandwidthKhz = validPositive(id.bandwidth)?.takeIf { it in 200..100000 },
                    primaryDbm = validDbm(sig.rsrp) ?: validDbm(sig.dbm),
                    rsrqDb = validMetric(sig.rsrq, -40, 10),
                    sinrDb = validMetric(sig.rssnr, -30, 50),
                    csiRsrpDbm = null,
                    csiSinrDb = null,
                    rssiDbm = validDbm(sig.rssi),
                    cqi = validNonNeg(sig.cqi, max = 15),
                    timingAdvance = validNonNeg(sig.timingAdvance, max = 1282),
                    signalLevel = sig.level.coerceIn(0, 4),
                    isFromShizukuRilScan = fromShizukuRil,
                    isNtnSatellite = ntnTech != null,
                    serviceStateNtnActive = activeCellNtn,
                    ntRadioTechnology = ntnTech
                )
            }
            is CellInfoWcdma -> {
                val id: CellIdentityWcdma = info.cellIdentity
                val sig: CellSignalStrengthWcdma = info.cellSignalStrength
                RawCellObservation(
                    subscriptionId = subId,
                    simSlotIndex = slotIndex,
                    simCarrierName = simCarrier,
                    registeredNetworkPlmn = regNetPlmn,
                    rat = RatType.WCDMA,
                    isRegistered = effectiveRegistered,
                    connectionRole = role,
                    mcc = cleanPlmnPart(id.mccString),
                    mnc = cleanPlmnPart(id.mncString),
                    additionalPlmns = id.additionalPlmns.mapNotNull { PlmnRegistry.normalize(it) },
                    operatorAlpha = cleanAlpha(id.operatorAlphaLong, id.operatorAlphaShort),
                    arfcn = validNonNeg(id.uarfcn, max = 16383),
                    reportedBands = emptyList(),
                    pciOrCode = validNonNeg(id.psc, max = 511),
                    tacOrLac = validNonNeg(id.lac, max = 0xFFFF),
                    cellIdentityLong = validNonNeg(id.cid, max = 0xFFFFFFF)?.toLong(),
                    bandwidthKhz = 5000,
                    primaryDbm = validDbm(sig.dbm),
                    rsrqDb = validMetric(sig.ecNo, -30, 0),
                    sinrDb = null,
                    csiRsrpDbm = null,
                    csiSinrDb = null,
                    rssiDbm = null,
                    cqi = null,
                    timingAdvance = null,
                    signalLevel = sig.level.coerceIn(0, 4),
                    isFromShizukuRilScan = fromShizukuRil,
                    isNtnSatellite = activeCellNtn,
                    serviceStateNtnActive = activeCellNtn,
                    ntRadioTechnology = if (activeCellNtn) AndroidNtRadioTechnology.UNKNOWN else null
                )
            }
            is CellInfoGsm -> {
                val id: CellIdentityGsm = info.cellIdentity
                val sig: CellSignalStrengthGsm = info.cellSignalStrength
                RawCellObservation(
                    subscriptionId = subId,
                    simSlotIndex = slotIndex,
                    simCarrierName = simCarrier,
                    registeredNetworkPlmn = regNetPlmn,
                    rat = RatType.GSM,
                    isRegistered = effectiveRegistered,
                    connectionRole = role,
                    mcc = cleanPlmnPart(id.mccString),
                    mnc = cleanPlmnPart(id.mncString),
                    additionalPlmns = id.additionalPlmns.mapNotNull { PlmnRegistry.normalize(it) },
                    operatorAlpha = cleanAlpha(id.operatorAlphaLong, id.operatorAlphaShort),
                    arfcn = validNonNeg(id.arfcn, max = 1023),
                    reportedBands = emptyList(),
                    pciOrCode = validNonNeg(id.bsic, max = 63),
                    tacOrLac = validNonNeg(id.lac, max = 0xFFFF),
                    cellIdentityLong = validNonNeg(id.cid, max = 0xFFFF)?.toLong(),
                    bandwidthKhz = 200,
                    primaryDbm = validDbm(sig.rssi) ?: validDbm(sig.dbm),
                    rsrqDb = null,
                    sinrDb = null,
                    csiRsrpDbm = null,
                    csiSinrDb = null,
                    rssiDbm = validDbm(sig.rssi),
                    cqi = null,
                    timingAdvance = validNonNeg(sig.timingAdvance, max = 219),
                    signalLevel = sig.level.coerceIn(0, 4),
                    isFromShizukuRilScan = fromShizukuRil,
                    isNtnSatellite = activeCellNtn,
                    serviceStateNtnActive = activeCellNtn,
                    ntRadioTechnology = if (activeCellNtn) AndroidNtRadioTechnology.UNKNOWN else null
                )
            }
            else -> null
        }
    }

    private fun cleanPlmnPart(value: String?): String? {
        val v = value?.trim() ?: return null
        if (v.isEmpty() || v == "2147483647" || !v.all { it.isDigit() }) return null
        return v
    }

    private fun cleanAlpha(longName: CharSequence?, shortName: CharSequence?): String? {
        val l = longName?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
        val s = shortName?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
        return l ?: s
    }

    private fun validPositive(v: Int?): Int? =
        if (v == null || v <= 0 || v == CellInfo.UNAVAILABLE || v == Int.MAX_VALUE) null else v

    private fun validNonNeg(v: Int?, max: Int): Int? =
        if (v == null || v < 0 || v > max || v == CellInfo.UNAVAILABLE || v == Int.MAX_VALUE) null else v

    private fun validLong(v: Long?): Long? =
        if (v == null || v <= 0L || v == CellInfo.UNAVAILABLE_LONG || v == Long.MAX_VALUE) null else v

    private fun validDbm(v: Int?): Int? =
        if (v == null || v == CellInfo.UNAVAILABLE || v !in -155..-25) null else v

    private fun validMetric(v: Int?, min: Int, max: Int): Int? =
        if (v == null || v == CellInfo.UNAVAILABLE || v !in min..max) null else v

    @SuppressLint("MissingPermission")
    private fun isModemOnNtnSatellite(tm: TelephonyManager): Boolean {
        return runCatching {
            val ss = tm.serviceState ?: return@runCatching false
            ss.isUsingNonTerrestrialNetwork
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    private fun querySelectionState(tm: TelephonyManager): NetworkSelectionState {
        val mode = runCatching { tm.networkSelectionMode }
            .getOrDefault(TelephonyManager.NETWORK_SELECTION_MODE_UNKNOWN)
        val manualFlag = runCatching { tm.serviceState?.isManualSelection }.getOrNull()
        return ScanModeEvaluator.mapAndroidSelectionMode(mode, manualFlag)
    }

    private fun networkTypeLabel(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_NR -> "5G NR"
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_HSPAP,
        TelephonyManager.NETWORK_TYPE_HSPA,
        TelephonyManager.NETWORK_TYPE_HSDPA,
        TelephonyManager.NETWORK_TYPE_UMTS -> "WCDMA / HSPA+"
        TelephonyManager.NETWORK_TYPE_EDGE,
        TelephonyManager.NETWORK_TYPE_GPRS,
        TelephonyManager.NETWORK_TYPE_GSM -> "GSM / EDGE"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "Wi-Fi Calling (IWLAN)"
        else -> "Idle / Standby"
    }
}
