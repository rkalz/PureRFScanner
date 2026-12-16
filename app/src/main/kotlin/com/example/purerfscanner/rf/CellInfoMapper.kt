package com.example.purerfscanner.rf

import android.telephony.CellIdentityGsm
import android.telephony.CellIdentityLte
import android.telephony.CellIdentityNr
import android.telephony.CellIdentityWcdma
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthNr
import com.example.purerfscanner.model.AndroidNtRadioTechnology
import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.shizuku.PhysicalChannelRecord
import com.example.purerfscanner.shizuku.RilIpcCodec

/**
 * Pure mapping and sanitization of Android `CellInfo` & Shizuku RIL telemetry into `RawCellObservation`.
 */
object CellInfoMapper {

    fun mapCellInfo(
        info: CellInfo,
        subId: Int,
        slotIndex: Int,
        simCarrier: String,
        regNetPlmn: String?,
        fromShizukuRil: Boolean = false,
        modemNtnFlag: Boolean = false,
        hasExplicitPrimaryOnSim: Boolean = false
    ): RawCellObservation? {
        val registered = if (fromShizukuRil) false else info.isRegistered
        val role = resolveConnectionRole(info, fromShizukuRil, hasExplicitPrimaryOnSim)
        val activeNtn = modemNtnFlag && role.isServing

        return when (info) {
            is CellInfoNr -> mapNr(info, subId, slotIndex, simCarrier, regNetPlmn, registered, role, fromShizukuRil, activeNtn)
            is CellInfoLte -> mapLte(info, subId, slotIndex, simCarrier, regNetPlmn, registered, role, fromShizukuRil, activeNtn)
            is CellInfoWcdma -> mapWcdma(info, subId, slotIndex, simCarrier, regNetPlmn, registered, role, fromShizukuRil, activeNtn)
            is CellInfoGsm -> mapGsm(info, subId, slotIndex, simCarrier, regNetPlmn, registered, role, fromShizukuRil, activeNtn)
            else -> null
        }
    }

    fun mapShizukuRilCells(cells: List<CellInfo>, subId: Int, slotIndex: Int): List<RawCellObservation> =
        cells.mapNotNull { mapCellInfo(it, subId, slotIndex, "Shizuku RIL Sweep", null, fromShizukuRil = true) }

    fun mapDiscoveredOperatorsPayload(payload: String, subId: Int, slotIndex: Int): List<RawCellObservation> =
        RilIpcCodec.decodeOperatorsPayload(payload).map { rec ->
            val ntnTech = classifyNtnTechnology(rec.mcc, rec.mnc, RatType.LTE, null, emptyList(), false)
            RawCellObservation(
                subscriptionId = subId,
                simSlotIndex = slotIndex,
                simCarrierName = "Shizuku RIL PLMN Sweep",
                rat = RatType.LTE,
                mcc = rec.mcc,
                mnc = rec.mnc,
                operatorAlpha = rec.operatorAlpha,
                isFromShizukuRilScan = true,
                isNtnSatellite = ntnTech != null,
                ntRadioTechnology = ntnTech
            )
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
                    (p.pci != null && p.pci == obs.pciOrCode && obs.connectionRole.isServing)
            }
            if (matched != null) obs.copy(bandwidthKhz = matched.bandwidthKhz) else obs
        }
    }

    /**
     * True when the SIM is camped purely on LTE (no active NR carrier) while the LTE tower
     * broadcasts 3GPP `SIB2` `upperLayerIndication-r15` (`nrState=NOT_RESTRICTED` / `RESTRICTED`).
     */
    internal fun isNrUliWithoutActiveNr(
        dataNetworkType: Int,
        serviceStateText: String?,
        observations: List<RawCellObservation>,
        nrAllowedByOs: Boolean = true
    ): Boolean {
        if (!nrAllowedByOs) return false
        if (dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_IWLAN) return false
        val serving = observations.filter { it.isServingOrRegistered }
        val hasAnyNr = serving.any { it.rat == RatType.NR } ||
            dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_NR
        val hasServingLte = serving.any { it.rat == RatType.LTE } ||
            dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_LTE
        if (!hasServingLte || hasAnyNr) return false

        val nrConnected = serviceStateText?.contains("nrState=CONNECTED", ignoreCase = true) == true
        if (nrConnected) return false

        return serviceStateText != null && (
            serviceStateText.contains("nrState=NOT_RESTRICTED", ignoreCase = true) ||
                serviceStateText.contains("nrState=RESTRICTED", ignoreCase = true)
            )
    }

    /**
     * Resolves a compact baseband data RAT label (`5G SA`, `5G NSA`, `LTE*`, `LTE`)
     * by combining `TelephonyManager.getDataNetworkType()`, `ServiceState` `nrState`, and live
     * serving `CellInfo` RATs—marking `LTE*` when Android's status bar shows `5G` purely from
     * LTE `SIB2` `upperLayerIndication-r15` without an active NR carrier.
     */
    internal fun resolveSimDataRatLabel(
        dataNetworkType: Int,
        serviceStateText: String?,
        observations: List<RawCellObservation>,
        nrAllowedByOs: Boolean = true
    ): String {
        if (dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_IWLAN) {
            return "Wi-Fi Calling (IWLAN)"
        }
        val serving = observations.filter { it.isServingOrRegistered }
        val hasPrimaryNr = serving.any { it.rat == RatType.NR && it.connectionRole == ConnectionRole.PRIMARY_SERVING }
        val hasAnyNr = serving.any { it.rat == RatType.NR }
        val hasServingLte = serving.any { it.rat == RatType.LTE }
        val nrConnected = serviceStateText?.contains("nrState=CONNECTED", ignoreCase = true) == true

        return when {
            hasPrimaryNr || (dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_NR && !hasServingLte) ->
                "5G SA"
            nrAllowedByOs && (
                (hasServingLte && hasAnyNr) ||
                    (hasServingLte && nrConnected) ||
                    (dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_NR && hasServingLte)
                ) ->
                "5G NSA"
            isNrUliWithoutActiveNr(dataNetworkType, serviceStateText, observations, nrAllowedByOs) ->
                "LTE*"
            dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_LTE || hasServingLte ->
                "LTE"
            dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_HSPAP ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_HSPA ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_HSDPA ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_UMTS ->
                "WCDMA / HSPA+"
            dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_EDGE ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_GPRS ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_GSM ->
                "GSM / EDGE"
            else -> "Idle / Standby"
        }
    }

    internal fun classifyNtnTechnology(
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
        val isNrNtnBand = rat == RatType.NR && SpectrumMath.isNrNtnChannel(arfcn, reportedBands)
        val isNbIotNtnBand = rat == RatType.LTE && SpectrumMath.isNbIotNtnChannel(arfcn, reportedBands)

        if (!serviceStateNtn && !isKnownSatPlmn && !isNrNtnBand && !isNbIotNtnBand) return null

        return when {
            group == CarrierGroup.SKYLO || isNbIotNtnBand -> AndroidNtRadioTechnology.NB_IOT_NTN
            group == CarrierGroup.GLOBALSTAR && rat != RatType.NR -> AndroidNtRadioTechnology.PROPRIETARY
            rat == RatType.NR || isNrNtnBand -> AndroidNtRadioTechnology.NR_NTN
            rat == RatType.LTE -> AndroidNtRadioTechnology.EMTC_NTN
            else -> AndroidNtRadioTechnology.UNKNOWN
        }
    }

    private fun resolveConnectionRole(
        info: CellInfo,
        fromShizukuRil: Boolean,
        hasExplicitPrimaryOnSim: Boolean
    ): ConnectionRole = when {
        fromShizukuRil -> ConnectionRole.NEIGHBOR
        info.cellConnectionStatus == CellInfo.CONNECTION_PRIMARY_SERVING -> ConnectionRole.PRIMARY_SERVING
        info.cellConnectionStatus == CellInfo.CONNECTION_SECONDARY_SERVING -> ConnectionRole.SECONDARY_SERVING
        info.isRegistered -> if (hasExplicitPrimaryOnSim) ConnectionRole.SECONDARY_SERVING else ConnectionRole.PRIMARY_SERVING
        else -> ConnectionRole.NEIGHBOR
    }

    private fun mapNr(
        info: CellInfoNr,
        subId: Int,
        slotIndex: Int,
        simCarrier: String,
        regNetPlmn: String?,
        registered: Boolean,
        role: ConnectionRole,
        fromRil: Boolean,
        activeNtn: Boolean
    ): RawCellObservation? {
        val id = info.cellIdentity as? CellIdentityNr ?: return null
        val sig = info.cellSignalStrength as? CellSignalStrengthNr
        val mcc = cleanPlmnPart(id.mccString)
        val mnc = cleanPlmnPart(id.mncString)
        val nrarfcn = validPositive(id.nrarfcn)
        val bands = id.bands.filter { it in 1..500 }
        val ntnTech = classifyNtnTechnology(mcc, mnc, RatType.NR, nrarfcn, bands, activeNtn)

        return RawCellObservation(
            subscriptionId = subId,
            simSlotIndex = slotIndex,
            simCarrierName = simCarrier,
            registeredNetworkPlmn = regNetPlmn,
            rat = RatType.NR,
            isRegistered = registered,
            connectionRole = role,
            mcc = mcc,
            mnc = mnc,
            additionalPlmns = id.additionalPlmns.mapNotNull(PlmnRegistry::normalize),
            operatorAlpha = cleanAlpha(id.operatorAlphaLong, id.operatorAlphaShort),
            arfcn = nrarfcn,
            reportedBands = bands,
            pciOrCode = validRange(id.pci, 0, 1007),
            tacOrLac = validRange(id.tac, 0, 0xFFFFFF),
            cellIdentityLong = validLong(id.nci),
            primaryDbm = validDbm(sig?.ssRsrp) ?: validDbm(sig?.dbm),
            rsrqDb = validRange(sig?.ssRsrq, -45, 20),
            sinrDb = validRange(sig?.ssSinr, -30, 50),
            csiRsrpDbm = validDbm(sig?.csiRsrp),
            csiSinrDb = validRange(sig?.csiSinr, -30, 50),
            signalLevel = (sig?.level ?: 0).coerceIn(0, 4),
            isFromShizukuRilScan = fromRil,
            isNtnSatellite = ntnTech != null,
            serviceStateNtnActive = activeNtn,
            ntRadioTechnology = ntnTech
        )
    }

    private fun mapLte(
        info: CellInfoLte,
        subId: Int,
        slotIndex: Int,
        simCarrier: String,
        regNetPlmn: String?,
        registered: Boolean,
        role: ConnectionRole,
        fromRil: Boolean,
        activeNtn: Boolean
    ): RawCellObservation {
        val id: CellIdentityLte = info.cellIdentity
        val sig = info.cellSignalStrength
        val mcc = cleanPlmnPart(id.mccString)
        val mnc = cleanPlmnPart(id.mncString)
        val earfcn = validRange(id.earfcn, 0, 262143)
        val bands = id.bands.filter { it in 1..300 }
        val ntnTech = classifyNtnTechnology(mcc, mnc, RatType.LTE, earfcn, bands, activeNtn)

        return RawCellObservation(
            subscriptionId = subId,
            simSlotIndex = slotIndex,
            simCarrierName = simCarrier,
            registeredNetworkPlmn = regNetPlmn,
            rat = RatType.LTE,
            isRegistered = registered,
            connectionRole = role,
            mcc = mcc,
            mnc = mnc,
            additionalPlmns = id.additionalPlmns.mapNotNull(PlmnRegistry::normalize),
            operatorAlpha = cleanAlpha(id.operatorAlphaLong, id.operatorAlphaShort),
            arfcn = earfcn,
            reportedBands = bands,
            pciOrCode = validRange(id.pci, 0, 503),
            tacOrLac = validRange(id.tac, 0, 0xFFFF),
            cellIdentityLong = validRange(id.ci, 0, 0xFFFFFFF)?.toLong(),
            bandwidthKhz = validRange(id.bandwidth, 200, 100000),
            primaryDbm = validDbm(sig.rsrp) ?: validDbm(sig.dbm),
            rsrqDb = validRange(sig.rsrq, -40, 10),
            sinrDb = validRange(sig.rssnr, -30, 50),
            rssiDbm = validDbm(sig.rssi),
            cqi = validRange(sig.cqi, 0, 15),
            timingAdvance = validRange(sig.timingAdvance, 0, 1282),
            signalLevel = sig.level.coerceIn(0, 4),
            isFromShizukuRilScan = fromRil,
            isNtnSatellite = ntnTech != null,
            serviceStateNtnActive = activeNtn,
            ntRadioTechnology = ntnTech
        )
    }

    private fun mapWcdma(
        info: CellInfoWcdma,
        subId: Int,
        slotIndex: Int,
        simCarrier: String,
        regNetPlmn: String?,
        registered: Boolean,
        role: ConnectionRole,
        fromRil: Boolean,
        activeNtn: Boolean
    ): RawCellObservation {
        val id: CellIdentityWcdma = info.cellIdentity
        val sig = info.cellSignalStrength
        return RawCellObservation(
            subscriptionId = subId,
            simSlotIndex = slotIndex,
            simCarrierName = simCarrier,
            registeredNetworkPlmn = regNetPlmn,
            rat = RatType.WCDMA,
            isRegistered = registered,
            connectionRole = role,
            mcc = cleanPlmnPart(id.mccString),
            mnc = cleanPlmnPart(id.mncString),
            additionalPlmns = id.additionalPlmns.mapNotNull(PlmnRegistry::normalize),
            operatorAlpha = cleanAlpha(id.operatorAlphaLong, id.operatorAlphaShort),
            arfcn = validRange(id.uarfcn, 0, 16383),
            pciOrCode = validRange(id.psc, 0, 511),
            tacOrLac = validRange(id.lac, 0, 0xFFFF),
            cellIdentityLong = validRange(id.cid, 0, 0xFFFFFFF)?.toLong(),
            bandwidthKhz = 5000,
            primaryDbm = validDbm(sig.dbm),
            rsrqDb = validRange(sig.ecNo, -30, 0),
            signalLevel = sig.level.coerceIn(0, 4),
            isFromShizukuRilScan = fromRil,
            isNtnSatellite = activeNtn,
            serviceStateNtnActive = activeNtn,
            ntRadioTechnology = if (activeNtn) AndroidNtRadioTechnology.UNKNOWN else null
        )
    }

    private fun mapGsm(
        info: CellInfoGsm,
        subId: Int,
        slotIndex: Int,
        simCarrier: String,
        regNetPlmn: String?,
        registered: Boolean,
        role: ConnectionRole,
        fromRil: Boolean,
        activeNtn: Boolean
    ): RawCellObservation {
        val id: CellIdentityGsm = info.cellIdentity
        val sig = info.cellSignalStrength
        return RawCellObservation(
            subscriptionId = subId,
            simSlotIndex = slotIndex,
            simCarrierName = simCarrier,
            registeredNetworkPlmn = regNetPlmn,
            rat = RatType.GSM,
            isRegistered = registered,
            connectionRole = role,
            mcc = cleanPlmnPart(id.mccString),
            mnc = cleanPlmnPart(id.mncString),
            additionalPlmns = id.additionalPlmns.mapNotNull(PlmnRegistry::normalize),
            operatorAlpha = cleanAlpha(id.operatorAlphaLong, id.operatorAlphaShort),
            arfcn = validRange(id.arfcn, 0, 1023),
            pciOrCode = validRange(id.bsic, 0, 63),
            tacOrLac = validRange(id.lac, 0, 0xFFFF),
            cellIdentityLong = validRange(id.cid, 0, 0xFFFF)?.toLong(),
            bandwidthKhz = 200,
            primaryDbm = validDbm(sig.rssi) ?: validDbm(sig.dbm),
            rssiDbm = validDbm(sig.rssi),
            timingAdvance = validRange(sig.timingAdvance, 0, 219),
            signalLevel = sig.level.coerceIn(0, 4),
            isFromShizukuRilScan = fromRil,
            isNtnSatellite = activeNtn,
            serviceStateNtnActive = activeNtn,
            ntRadioTechnology = if (activeNtn) AndroidNtRadioTechnology.UNKNOWN else null
        )
    }

    private fun cleanPlmnPart(value: String?): String? =
        value?.trim()?.takeIf { it.isNotEmpty() && it != "2147483647" && it.all(Char::isDigit) }

    private fun cleanAlpha(longName: CharSequence?, shortName: CharSequence?): String? {
        val l = longName?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
        val s = shortName?.toString()?.trim()?.takeIf { it.isNotEmpty() && it != "null" }
        return l ?: s
    }

    private fun validPositive(v: Int?): Int? =
        v?.takeIf { it > 0 && it != CellInfo.UNAVAILABLE && it != Int.MAX_VALUE }

    private fun validRange(v: Int?, min: Int, max: Int): Int? =
        v?.takeIf { it != CellInfo.UNAVAILABLE && it != Int.MAX_VALUE && it in min..max }

    private fun validLong(v: Long?): Long? =
        v?.takeIf { it > 0L && it != CellInfo.UNAVAILABLE_LONG && it != Long.MAX_VALUE }

    private fun validDbm(v: Int?): Int? = validRange(v, -155, -25)
}
