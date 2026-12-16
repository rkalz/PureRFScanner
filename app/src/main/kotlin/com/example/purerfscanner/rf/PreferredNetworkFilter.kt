package com.example.purerfscanner.rf

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.provider.Settings
import android.telephony.TelephonyManager
import com.example.purerfscanner.model.RatType

/**
 * Resolves the OS-configured "Preferred network type" into allowed `RatType` sets so disabled
 * radio technologies (e.g., 5G NR when the SIM is locked to LTE) are excluded from scanning.
 */
object PreferredNetworkFilter {

    val ALL_RATS: Set<RatType> = RatType.entries.toSet()

    // Exact AOSP TelephonyManager.NETWORK_TYPE_BITMASK_* values (1L shl (NETWORK_TYPE - 1))
    const val REASON_USER: Int = 0
    const val REASON_CARRIER: Int = 2

    private const val BITMASK_NR: Long = 1L shl 19 // NETWORK_TYPE_NR (20)
    private const val BITMASK_LTE: Long =
        (1L shl 12) or // NETWORK_TYPE_LTE (13)
            (1L shl 18) // NETWORK_TYPE_LTE_CA (19)
    private const val BITMASK_WCDMA: Long =
        (1L shl 2) or  // UMTS (3)
            (1L shl 7) or  // HSDPA (8)
            (1L shl 8) or  // HSUPA (9)
            (1L shl 9) or  // HSPA (10)
            (1L shl 14) or // HSPAP (15)
            (1L shl 16)    // TD_SCDMA (17)
    private const val BITMASK_GSM: Long =
        (1L shl 0) or  // GPRS (1)
            (1L shl 1) or  // EDGE (2)
            (1L shl 3) or  // CDMA (4)
            (1L shl 4) or  // EVDO_0 (5)
            (1L shl 5) or  // EVDO_A (6)
            (1L shl 6) or  // 1xRTT (7)
            (1L shl 11) or // EVDO_B (12)
            (1L shl 13) or // EHRPD (14)
            (1L shl 15)    // GSM (16)

    fun bitmaskToAllowedRats(bitmask: Long): Set<RatType> {
        if (bitmask <= 0L) return ALL_RATS
        val out = linkedSetOf<RatType>()
        if ((bitmask and BITMASK_NR) != 0L) out += RatType.NR
        if ((bitmask and BITMASK_LTE) != 0L) out += RatType.LTE
        if ((bitmask and BITMASK_WCDMA) != 0L) out += RatType.WCDMA
        if ((bitmask and BITMASK_GSM) != 0L) out += RatType.GSM
        return out.ifEmpty { ALL_RATS }
    }

    /**
     * Maps AOSP `RILConstants.NETWORK_MODE_*` (`0..33`) to enabled `RatType`s.
     */
    fun legacyModeToAllowedRats(mode: Int): Set<RatType> = when (mode) {
        0, 3, 4, 7, 16, 18 -> setOf(RatType.WCDMA, RatType.GSM)
        1, 5 -> setOf(RatType.GSM)
        2, 6, 13, 14 -> setOf(RatType.WCDMA)
        8, 9, 10, 12, 17, 19, 20, 21, 22 -> setOf(RatType.LTE, RatType.WCDMA, RatType.GSM)
        11 -> setOf(RatType.LTE)
        15 -> setOf(RatType.LTE, RatType.WCDMA)
        23 -> setOf(RatType.NR)
        24 -> setOf(RatType.NR, RatType.LTE)
        in 25..33 -> ALL_RATS
        else -> ALL_RATS
    }

    fun parseSettingsGlobalMode(rawValue: String?, slotIndex: Int = 0): Set<RatType>? {
        val cleaned = rawValue?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return null
        val parts = cleaned.split(',').mapNotNull { it.trim().toIntOrNull() }
        val mode = parts.getOrNull(slotIndex) ?: parts.firstOrNull() ?: return null
        return if (mode >= 0) legacyModeToAllowedRats(mode) else null
    }

    @SuppressLint("MissingPermission")
    fun queryUnprivilegedAllowedRats(
        context: Context,
        tm: TelephonyManager,
        subId: Int,
        slotIndex: Int
    ): Set<RatType> {
        if (Build.VERSION.SDK_INT >= 31) {
            val userMask = runCatching { tm.getAllowedNetworkTypesForReason(REASON_USER) }.getOrDefault(-1L)
            if (userMask > 0L) {
                val carrierMask = runCatching { tm.getAllowedNetworkTypesForReason(REASON_CARRIER) }.getOrDefault(-1L)
                val effective = if (carrierMask > 0L) (userMask and carrierMask) else userMask
                if (effective > 0L) return bitmaskToAllowedRats(effective)
            }
        }
        val resolver = context.contentResolver
        if (subId > 0) {
            val perSub = runCatching {
                Settings.Global.getString(resolver, "preferred_network_mode$subId")
            }.getOrNull()
            parseSettingsGlobalMode(perSub, 0)?.let { return it }
        }
        val global = runCatching {
            Settings.Global.getString(resolver, "preferred_network_mode")
        }.getOrNull()
        return parseSettingsGlobalMode(global, slotIndex) ?: ALL_RATS
    }
}
