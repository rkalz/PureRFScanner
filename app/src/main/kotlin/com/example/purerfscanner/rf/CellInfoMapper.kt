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
import android.telephony.NetworkRegistrationInfo
import android.telephony.ServiceState
import android.telephony.TelephonyDisplayInfo
import com.example.purerfscanner.model.AndroidNtRadioTechnology
import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.ServingRadioMode
import com.example.purerfscanner.shizuku.PhysicalChannelRecord
import com.example.purerfscanner.shizuku.RilIpcCodec

/**
 * Pure mapping and sanitization of Android `CellInfo` & Shizuku RIL telemetry into `RawCellObservation`.
 */
object CellInfoMapper {

    private val NR_CONNECTED_REGEX = Regex("nrState\\s*=\\s*CONNECTED", RegexOption.IGNORE_CASE)
    private val NR_ULI_REGEX = Regex(
        "(?:nrState\\s*=\\s*(?:NOT_RESTRICTED|RESTRICTED)|isEndcAvailable\\s*=\\s*true)",
        RegexOption.IGNORE_CASE
    )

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

    internal fun is5gDisplayOverride(overrideNetworkType: Int): Boolean =
        overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA ||
            overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA_MMWAVE ||
            overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED

    internal fun extractServiceStateNrState(serviceState: ServiceState?): Int? = runCatching {
        val regList = serviceState?.networkRegistrationInfoList ?: return@runCatching null
        var best: Int? = null
        for (nri in regList) {
            val state = runCatching {
                nri.javaClass.getMethod("getNrState").invoke(nri) as? Int
            }.getOrNull() ?: runCatching {
                val f = nri.javaClass.getDeclaredField("mNrState")
                f.isAccessible = true
                f.getInt(nri)
            }.getOrNull()
            if (state != null && state > (best ?: -1)) {
                best = state
            }
        }
        best
    }.getOrNull()

    /**
     * True when the SIM is camped purely on LTE (no active NR carrier) while Android displays a 5G
     * status-bar icon via `TelephonyDisplayInfo` (`OVERRIDE_NETWORK_TYPE_NR_NSA` / `NR_ADVANCED`)
     * or `ServiceState` `SIB2` `upperLayerIndication-r15` (retail `user` builds mask
     * `NetworkRegistrationInfo.toString()` to `nrState=****`, so `overrideNetworkType` is primary).
     */
    internal fun isNrUliWithoutActiveNr(
        dataNetworkType: Int,
        serviceStateText: String?,
        observations: List<RawCellObservation>,
        nrAllowedByOs: Boolean = true,
        overrideNetworkType: Int = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE,
        extractedNrState: Int? = null,
        hasActiveNrPhysChannel: Boolean = false
    ): Boolean {
        if (!nrAllowedByOs) return false
        if (dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_IWLAN) return false
        val serving = observations.filter { it.isServingOrRegistered }
        val hasAnyNr = serving.any { it.rat == RatType.NR } ||
            dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_NR ||
            hasActiveNrPhysChannel
        val hasServingLte = serving.any { it.rat == RatType.LTE } ||
            dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_LTE
        if (!hasServingLte || hasAnyNr) return false

        val nrConnected = extractedNrState == NetworkRegistrationInfo.NR_STATE_CONNECTED ||
            (serviceStateText != null && NR_CONNECTED_REGEX.containsMatchIn(serviceStateText))
        if (nrConnected) return false

        if (is5gDisplayOverride(overrideNetworkType)) return true
        if (extractedNrState == NetworkRegistrationInfo.NR_STATE_NOT_RESTRICTED ||
            extractedNrState == NetworkRegistrationInfo.NR_STATE_RESTRICTED
        ) {
            return true
        }
        return serviceStateText != null && NR_ULI_REGEX.containsMatchIn(serviceStateText)
    }

    /**
     * Resolves the true underlying radio connection architecture (`5G SA`, `5G NSA`, `LTE*`, `LTE`, etc.)
     * shown in expanded cell details and diagnostic reports.
     */
    internal fun resolveServingRadioMode(
        dataNetworkType: Int,
        serviceStateText: String?,
        observations: List<RawCellObservation>,
        carrierGroup: CarrierGroup = CarrierGroup.UNKNOWN,
        nrAllowedByOs: Boolean = true,
        overrideNetworkType: Int = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE,
        extractedNrState: Int? = null,
        hasActiveNrPhysChannel: Boolean = false
    ): ServingRadioMode {
        val serving = observations.filter { it.isServingOrRegistered }
        val hasPrimaryNr = serving.any { it.rat == RatType.NR && it.connectionRole == ConnectionRole.PRIMARY_SERVING }
        val hasAnyNr = serving.any { it.rat == RatType.NR } || hasActiveNrPhysChannel
        val servingLteCells = serving.filter { it.rat == RatType.LTE }
        val hasServingLte = servingLteCells.isNotEmpty()
        val nrConnected = extractedNrState == NetworkRegistrationInfo.NR_STATE_CONNECTED ||
            (serviceStateText != null && NR_CONNECTED_REGEX.containsMatchIn(serviceStateText))

        return when {
            nrAllowedByOs && (hasPrimaryNr || (dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_NR && !hasServingLte)) ->
                ServingRadioMode.NR_SA
            nrAllowedByOs && (
                (hasServingLte && hasAnyNr) ||
                    (hasServingLte && nrConnected) ||
                    (dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_NR && hasServingLte)
                ) ->
                ServingRadioMode.NR_NSA
            isNrUliWithoutActiveNr(
                dataNetworkType = dataNetworkType,
                serviceStateText = serviceStateText,
                observations = observations,
                nrAllowedByOs = nrAllowedByOs,
                overrideNetworkType = overrideNetworkType,
                extractedNrState = extractedNrState,
                hasActiveNrPhysChannel = hasActiveNrPhysChannel
            ) ->
                ServingRadioMode.LTE_STAR
            dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_LTE || hasServingLte -> {
                val isAtt5Ge = carrierGroup == CarrierGroup.ATT && (
                    overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_ADVANCED_PRO ||
                        servingLteCells.any { cell ->
                            val spec = SpectrumMath.resolve(cell.rat, cell.arfcn, cell.reportedBands)
                            SpectrumMath.carrierRatLabel(RatType.LTE, CarrierGroup.ATT, spec?.bandNumber, spec?.downlinkMhz) == "5GE"
                        }
                    )
                when {
                    isAtt5Ge -> ServingRadioMode.LTE_5GE
                    servingLteCells.size > 1 || overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA ->
                        ServingRadioMode.LTE_CA
                    else -> ServingRadioMode.LTE
                }
            }
            dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_HSPAP ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_HSPA ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_HSDPA ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_UMTS ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_EDGE ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_GPRS ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_GSM ||
                serving.any { it.rat == RatType.WCDMA || it.rat == RatType.GSM } ->
                ServingRadioMode.LEGACY
            else -> ServingRadioMode.IDLE
        }
    }

    /**
     * Resolves the status-bar carrier branding label (`5GUC`, `5GUW`, `5G+`, `5G`, `5GE`, `LTE+`, `LTE`)
     * displayed on the SIM card and primary serving band bar so the surface UI matches the phone's
     * status bar while expanded details specify `5G SA`, `5G NSA`, or `LTE*`.
     */
    internal fun resolveCarrierBrandingLabel(
        dataNetworkType: Int,
        serviceStateText: String?,
        observations: List<RawCellObservation>,
        carrierGroup: CarrierGroup = CarrierGroup.UNKNOWN,
        nrAllowedByOs: Boolean = true,
        overrideNetworkType: Int = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE,
        extractedNrState: Int? = null,
        hasActiveNrPhysChannel: Boolean = false
    ): String {
        if (dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_IWLAN) {
            return "Wi-Fi Calling"
        }
        val mode = resolveServingRadioMode(
            dataNetworkType = dataNetworkType,
            serviceStateText = serviceStateText,
            observations = observations,
            carrierGroup = carrierGroup,
            nrAllowedByOs = nrAllowedByOs,
            overrideNetworkType = overrideNetworkType,
            extractedNrState = extractedNrState,
            hasActiveNrPhysChannel = hasActiveNrPhysChannel
        )
        val serving = observations.filter { it.isServingOrRegistered }
        val effectiveGroup = if (carrierGroup.isConcreteOperator) {
            carrierGroup
        } else {
            serving.firstNotNullOfOrNull { PlmnRegistry.resolve(it.primaryPlmn ?: it.registeredNetworkPlmn)?.group }
                ?: CarrierGroup.UNKNOWN
        }

        val nrPlusBrand = when (effectiveGroup) {
            CarrierGroup.TMOBILE -> "5GUC"
            CarrierGroup.VERIZON -> "5GUW"
            CarrierGroup.ATT -> "5G+"
            else -> "5G+"
        }

        if (mode == ServingRadioMode.NR_SA || mode == ServingRadioMode.NR_NSA || mode == ServingRadioMode.LTE_STAR) {
            val isNrAdvancedOverride =
                overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED ||
                    overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA_MMWAVE
            val hasUpperMidOrHighNr = serving.any { cell ->
                if (cell.rat != RatType.NR) return@any false
                val spec = SpectrumMath.resolve(cell.rat, cell.arfcn, cell.reportedBands)
                SpectrumMath.carrierRatLabel(RatType.NR, effectiveGroup, spec?.bandNumber, spec?.downlinkMhz) != "5G"
            }
            return if (isNrAdvancedOverride || hasUpperMidOrHighNr) nrPlusBrand else "5G"
        }

        return when (mode) {
            ServingRadioMode.LTE_5GE -> "5GE"
            ServingRadioMode.LTE_CA -> if (overrideNetworkType == TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_LTE_CA) "LTE+" else "LTE"
            ServingRadioMode.LTE -> "LTE"
            ServingRadioMode.LEGACY -> when (dataNetworkType) {
                android.telephony.TelephonyManager.NETWORK_TYPE_EDGE,
                android.telephony.TelephonyManager.NETWORK_TYPE_GPRS,
                android.telephony.TelephonyManager.NETWORK_TYPE_GSM -> "GSM / EDGE"
                else -> "WCDMA / HSPA+"
            }
            else -> "Idle / Standby"
        }
    }

    /**
     * Backwards-compatible technical radio mode string (`5G SA`, `5G NSA`, `LTE*`, `LTE`).
     */
    internal fun resolveSimDataRatLabel(
        dataNetworkType: Int,
        serviceStateText: String?,
        observations: List<RawCellObservation>,
        nrAllowedByOs: Boolean = true,
        overrideNetworkType: Int = TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NONE,
        extractedNrState: Int? = null,
        hasActiveNrPhysChannel: Boolean = false
    ): String {
        if (dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_IWLAN) {
            return "Wi-Fi Calling (IWLAN)"
        }
        return when (
            resolveServingRadioMode(
                dataNetworkType = dataNetworkType,
                serviceStateText = serviceStateText,
                observations = observations,
                nrAllowedByOs = nrAllowedByOs,
                overrideNetworkType = overrideNetworkType,
                extractedNrState = extractedNrState,
                hasActiveNrPhysChannel = hasActiveNrPhysChannel
            )
        ) {
            ServingRadioMode.NR_SA -> "5G SA"
            ServingRadioMode.NR_NSA -> "5G NSA"
            ServingRadioMode.LTE_STAR -> "LTE*"
            ServingRadioMode.LTE_5GE, ServingRadioMode.LTE_CA, ServingRadioMode.LTE -> "LTE"
            ServingRadioMode.LEGACY -> if (
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_EDGE ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_GPRS ||
                dataNetworkType == android.telephony.TelephonyManager.NETWORK_TYPE_GSM
            ) "GSM / EDGE" else "WCDMA / HSPA+"
            ServingRadioMode.IDLE -> "Idle / Standby"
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
