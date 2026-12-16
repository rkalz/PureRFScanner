package com.example.purerfscanner.shizuku

import android.annotation.SuppressLint
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Parcelable
import android.os.Process
import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.NetworkScan
import android.telephony.NetworkScanRequest
import android.telephony.SubscriptionInfo
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.rf.PlmnRegistry
import com.example.purerfscanner.rf.PreferredNetworkFilter
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Direct Binder IPC bridge to Android's `phone` (`ITelephony`) and `isub` (`ISub`) services
 * from inside Shizuku's `UID 2000` (`com.android.shell`) or `UID 0` process.
 */
internal object TelephonyBinderBridge {

    const val INVALID_SCAN_ID = -1
    private const val SCAN_RESULT_KEY = "scanResult"

    fun callerPackageForUid(): String =
        if (Process.myUid() == 0) "com.android.phone" else "com.android.shell"

    @SuppressLint("PrivateApi")
    fun obtainITelephony(): Any? = obtainStub("phone", "com.android.internal.telephony.ITelephony\$Stub")

    @SuppressLint("PrivateApi")
    fun obtainISub(): Any? = obtainStub("isub", "com.android.internal.telephony.ISub\$Stub")

    @SuppressLint("PrivateApi")
    private fun obtainStub(serviceName: String, stubClassName: String): Any? = runCatching<Any?> {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, serviceName) as? IBinder
            ?: return@runCatching null
        Class.forName(stubClassName).getMethod("asInterface", IBinder::class.java).invoke(null, binder)
    }.getOrNull()

    fun resolveValidSubId(requestedSubId: Int): Int {
        if (requestedSubId > 0) return requestedSubId
        queryActiveSubscriptions(callerPackageForUid()).firstOrNull()?.subscriptionId
            ?.takeIf { it > 0 }
            ?.let { return it }
        return runCatching {
            val iSub = obtainISub()
            (iSub?.javaClass?.getMethod("getDefaultSubId")?.invoke(iSub) as? Int)?.takeIf { it > 0 }
        }.getOrNull() ?: 1
    }

    fun queryActiveSubscriptions(callingPkg: String): List<SubscriptionInfo> =
        runCatching<List<SubscriptionInfo>> {
            val iSub = obtainISub() ?: return@runCatching emptyList()
            for (m in iSub.javaClass.methods.filter { it.name == "getActiveSubscriptionInfoList" }) {
                val res = runCatching {
                    when (m.parameterCount) {
                        3 -> m.invoke(iSub, callingPkg, null, true)
                        2 -> m.invoke(iSub, callingPkg, null)
                        1 -> m.invoke(iSub, callingPkg)
                        else -> null
                    }
                }.getOrNull()
                if (res is List<*>) return@runCatching res.filterIsInstance<SubscriptionInfo>()
            }
            emptyList()
        }.getOrDefault(emptyList())

    fun queryOpportunisticSubscriptions(callingPkg: String): List<SubscriptionInfo> =
        runCatching<List<SubscriptionInfo>> {
            val iSub = obtainISub() ?: return@runCatching emptyList()
            val m = iSub.javaClass.methods.firstOrNull { it.name == "getOpportunisticSubscriptions" }
                ?: return@runCatching emptyList()
            val res = when (m.parameterCount) {
                2 -> m.invoke(iSub, callingPkg, null)
                1 -> m.invoke(iSub, callingPkg)
                else -> null
            }
            (res as? List<*>)?.filterIsInstance<SubscriptionInfo>().orEmpty()
        }.getOrDefault(emptyList())

    /**
     * Queries OS-allowed RATs for a SIM subscription using `UID 2000` `ITelephony` privileges
     * (`getAllowedNetworkTypesForReason` -> `getAllowedNetworkTypesBitmask` -> `getPreferredNetworkType`
     * -> `settings get global preferred_network_mode`).
     */
    fun queryAllowedRatsForSub(iTelephony: Any?, subId: Int, slotIndex: Int = 0): Set<RatType> {
        if (iTelephony != null && subId > 0) {
            val userMask = invokeAllowedTypesForReason(iTelephony, subId, PreferredNetworkFilter.REASON_USER)
            if (userMask != null && userMask > 0L) {
                val carrierMask = invokeAllowedTypesForReason(iTelephony, subId, PreferredNetworkFilter.REASON_CARRIER)
                val effective = if (carrierMask != null && carrierMask > 0L) (userMask and carrierMask) else userMask
                if (effective > 0L) return PreferredNetworkFilter.bitmaskToAllowedRats(effective)
            }

            val bitmask = runCatching {
                val m = iTelephony.javaClass.methods.firstOrNull {
                    it.name == "getAllowedNetworkTypesBitmask" && it.parameterCount == 1
                }
                (m?.invoke(iTelephony, subId) as? Number)?.toLong()
            }.getOrNull()
            if (bitmask != null && bitmask > 0L) {
                return PreferredNetworkFilter.bitmaskToAllowedRats(bitmask)
            }

            val prefMode = runCatching {
                val m = iTelephony.javaClass.methods.firstOrNull {
                    it.name == "getPreferredNetworkType" && it.parameterCount == 1
                }
                (m?.invoke(iTelephony, subId) as? Number)?.toInt()
            }.getOrNull()
            if (prefMode != null && prefMode >= 0) {
                return PreferredNetworkFilter.legacyModeToAllowedRats(prefMode)
            }
        }

        readGlobalSetting("preferred_network_mode$subId")?.let { raw ->
            PreferredNetworkFilter.parseSettingsGlobalMode(raw, 0)?.let { return it }
        }
        readGlobalSetting("preferred_network_mode")?.let { raw ->
            PreferredNetworkFilter.parseSettingsGlobalMode(raw, slotIndex)?.let { return it }
        }
        return PreferredNetworkFilter.ALL_RATS
    }

    fun queryAllowedRatsByActiveSub(iTelephony: Any?, fallbackSubId: Int): Map<Int, Set<RatType>> {
        val subs = queryActiveSubscriptions(callerPackageForUid())
        if (subs.isEmpty()) {
            return if (fallbackSubId > 0) {
                mapOf(fallbackSubId to queryAllowedRatsForSub(iTelephony, fallbackSubId, 0))
            } else {
                emptyMap()
            }
        }
        return buildMap {
            for (sub in subs) {
                val sid = sub.subscriptionId
                if (sid > 0) {
                    put(sid, queryAllowedRatsForSub(iTelephony, sid, sub.simSlotIndex.coerceAtLeast(0)))
                }
            }
            if (fallbackSubId > 0 && fallbackSubId !in this) {
                put(fallbackSubId, queryAllowedRatsForSub(iTelephony, fallbackSubId, 0))
            }
        }
    }

    private fun invokeAllowedTypesForReason(iTelephony: Any, subId: Int, reason: Int): Long? =
        runCatching<Long?> {
            val pkg = callerPackageForUid()
            for (m in iTelephony.javaClass.methods.filter { it.name == "getAllowedNetworkTypesForReason" }) {
                val res = when (m.parameterCount) {
                    2 -> m.invoke(iTelephony, subId, reason)
                    3 -> m.invoke(iTelephony, subId, reason, pkg)
                    4 -> m.invoke(iTelephony, subId, reason, pkg, null)
                    else -> null
                }
                if (res is Number) return@runCatching res.toLong()
            }
            null
        }.getOrNull()

    private fun readGlobalSetting(key: String): String? = runCatching {
        val proc = Runtime.getRuntime().exec(arrayOf("/system/bin/settings", "get", "global", key))
        val out = BufferedReader(InputStreamReader(proc.inputStream)).use { it.readLine()?.trim() }
        proc.waitFor(800, TimeUnit.MILLISECONDS)
        out?.takeIf { it.isNotEmpty() && it != "null" }
    }.getOrNull()

    fun queryCarrierSatellitePlmns(iTelephony: Any?, subId: Int): List<String> =
        runCatching<List<String>> {
            if (iTelephony == null || subId <= 0) return@runCatching emptyList()
            val m = iTelephony.javaClass.methods.firstOrNull {
                it.name == "getSatellitePlmnsForCarrier" && it.parameterCount == 1
            } ?: return@runCatching emptyList()
            (m.invoke(iTelephony, subId) as? List<*>)?.filterIsInstance<String>().orEmpty()
        }.getOrDefault(emptyList())

    fun getPrivilegedAllCellInfo(): List<CellInfo> =
        runCatching<List<CellInfo>> {
            val iTel = obtainITelephony() ?: return@runCatching emptyList()
            val pkg = callerPackageForUid()
            val m = iTel.javaClass.methods.firstOrNull { it.name == "getAllCellInfo" }
            val list = when (m?.parameterCount) {
                2 -> m.invoke(iTel, pkg, null) as? List<*>
                1 -> m.invoke(iTel, pkg) as? List<*>
                else -> null
            }
            list?.filterIsInstance<CellInfo>().orEmpty()
        }.getOrDefault(emptyList())

    fun requestNetworkScan(
        iTelephony: Any,
        subId: Int,
        request: NetworkScanRequest,
        messenger: Messenger
    ): Int {
        val callingPackage = callerPackageForUid()
        val binder: IBinder = Binder()
        val candidates = iTelephony.javaClass.methods.filter { it.name == "requestNetworkScan" }
        if (candidates.isEmpty()) throw NoSuchMethodException("ITelephony.requestNetworkScan not found")

        candidates.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 7 &&
                p[0] == Int::class.javaPrimitiveType &&
                p[1] == Boolean::class.javaPrimitiveType &&
                p[2] == NetworkScanRequest::class.java
        }?.let { m ->
            return (m.invoke(iTelephony, subId, false, request, messenger, binder, callingPackage, null) as? Int)
                ?: INVALID_SCAN_ID
        }

        candidates.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 8 && p[0] == Int::class.javaPrimitiveType
        }?.let { m ->
            val p = m.parameterTypes
            var strIdx = 0
            val args = Array(8) { i ->
                when (p[i]) {
                    Int::class.javaPrimitiveType -> if (i == 0) subId else 0
                    Boolean::class.javaPrimitiveType -> false
                    NetworkScanRequest::class.java -> request
                    Messenger::class.java -> messenger
                    IBinder::class.java -> binder
                    String::class.java -> if (strIdx++ == 0) callingPackage else null
                    else -> null
                }
            }
            return (m.invoke(iTelephony, *args) as? Int) ?: INVALID_SCAN_ID
        }

        candidates.firstOrNull { m ->
            val p = m.parameterTypes
            p.size == 6 && p[0] == Int::class.javaPrimitiveType && p[1] == NetworkScanRequest::class.java
        }?.let { m ->
            return (m.invoke(iTelephony, subId, request, messenger, binder, callingPackage, null) as? Int)
                ?: INVALID_SCAN_ID
        }

        val sigs = candidates.joinToString("; ") { m ->
            "${m.name}(${m.parameterTypes.joinToString(",") { it.simpleName }})"
        }
        throw NoSuchMethodException("Unmatched requestNetworkScan signature: $sigs")
    }

    fun stopNetworkScan(iTelephony: Any?, subId: Int, scanId: Int) {
        if (iTelephony == null || scanId == INVALID_SCAN_ID) return
        runCatching {
            iTelephony.javaClass.methods
                .firstOrNull { it.name == "stopNetworkScan" && it.parameterCount == 2 }
                ?.invoke(iTelephony, subId, scanId)
        }
    }

    fun querySyncNetworkOperators(
        iTelephony: Any,
        subId: Int
    ): Pair<Int, List<Pair<String, String>>>? {
        val pkg = callerPackageForUid()
        val m = iTelephony.javaClass.methods.firstOrNull { it.name == "getCellNetworkScanResults" }
            ?: return null
        val resObj = when (m.parameterCount) {
            3 -> m.invoke(iTelephony, subId, pkg, null)
            2 -> m.invoke(iTelephony, subId, pkg)
            else -> null
        } ?: return null

        val status = (resObj.javaClass.getMethod("getStatus").invoke(resObj) as? Int) ?: -1
        val ops = resObj.javaClass.getMethod("getOperators").invoke(resObj) as? List<*>
        val encoded = mutableListOf<Pair<String, String>>()
        for (op in ops.orEmpty()) {
            if (op == null) continue
            val numeric = runCatching { op.javaClass.getMethod("getOperatorNumeric").invoke(op) as? String }.getOrNull()
            val normPlmn = PlmnRegistry.normalize(numeric) ?: continue
            val alphaLong = runCatching { op.javaClass.getMethod("getOperatorAlphaLong").invoke(op) as? String }.getOrNull().orEmpty()
            val alphaShort = runCatching { op.javaClass.getMethod("getOperatorAlphaShort").invoke(op) as? String }.getOrNull().orEmpty()
            encoded += normPlmn to RilIpcCodec.encodeOperatorRecord(normPlmn, alphaLong, alphaShort)
        }
        return status to encoded
    }

    @Suppress("DEPRECATION")
    fun extractCellsFromMessage(msg: Message, onError: (Throwable) -> Unit): List<CellInfo> =
        runCatching<List<CellInfo>> {
            val bundle = msg.data ?: return@runCatching emptyList()
            bundle.classLoader = CellInfo::class.java.classLoader
            val arr: Array<Parcelable>? = if (Build.VERSION.SDK_INT >= 33) {
                bundle.getParcelableArray(SCAN_RESULT_KEY, Parcelable::class.java)
            } else {
                bundle.getParcelableArray(SCAN_RESULT_KEY)
            }
            arr?.filterIsInstance<CellInfo>().orEmpty()
        }.onFailure(onError).getOrDefault(emptyList())

    fun extractCellPlmn(c: CellInfo): String? {
        val (mcc, mnc) = when (c) {
            is CellInfoNr -> {
                val id = c.cellIdentity as? CellIdentityNr
                id?.mccString to id?.mncString
            }
            is CellInfoLte -> c.cellIdentity.mccString to c.cellIdentity.mncString
            is CellInfoWcdma -> c.cellIdentity.mccString to c.cellIdentity.mncString
            is CellInfoGsm -> c.cellIdentity.mccString to c.cellIdentity.mncString
            else -> null to null
        }
        return if (!mcc.isNullOrBlank() && !mnc.isNullOrBlank()) PlmnRegistry.normalize("$mcc-$mnc") else null
    }

    fun cellKey(info: CellInfo): String = when (info) {
        is CellInfoNr -> {
            val id = info.cellIdentity as? CellIdentityNr
            "NR:${id?.nrarfcn}:${id?.pci}:${id?.nci}:${id?.tac}:${id?.mccString}-${id?.mncString}"
        }
        is CellInfoLte -> {
            val id: CellIdentityLte = info.cellIdentity
            "LTE:${id.earfcn}:${id.pci}:${id.ci}:${id.tac}:${id.mccString}-${id.mncString}"
        }
        is CellInfoWcdma -> {
            val id: CellIdentityWcdma = info.cellIdentity
            "WCDMA:${id.uarfcn}:${id.psc}:${id.cid}:${id.mccString}-${id.mncString}"
        }
        is CellInfoGsm -> {
            val id: CellIdentityGsm = info.cellIdentity
            "GSM:${id.arfcn}:${id.bsic}:${id.cid}:${id.mccString}-${id.mncString}"
        }
        else -> "${info.javaClass.simpleName}:${info.hashCode()}"
    }

    fun rilErrorName(code: Int): String = when (code) {
        NetworkScan.ERROR_MODEM_ERROR -> "ERROR_MODEM_ERROR(1)"
        NetworkScan.ERROR_INVALID_SCAN -> "ERROR_INVALID_SCAN(2)"
        NetworkScan.ERROR_MODEM_UNAVAILABLE -> "ERROR_MODEM_UNAVAILABLE(3)"
        NetworkScan.ERROR_UNSUPPORTED -> "ERROR_UNSUPPORTED(4)"
        NetworkScan.ERROR_RADIO_INTERFACE_ERROR -> "ERROR_RADIO_INTERFACE_ERROR(10000)"
        NetworkScan.ERROR_INVALID_SCANID -> "ERROR_INVALID_SCANID(10001)"
        NetworkScan.ERROR_INTERRUPTED -> "ERROR_INTERRUPTED(10002)"
        else -> "ERROR($code)"
    }
}
