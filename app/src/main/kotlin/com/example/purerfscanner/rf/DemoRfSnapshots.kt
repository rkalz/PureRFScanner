package com.example.purerfscanner.rf

import com.example.purerfscanner.model.AndroidNtRadioTechnology
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.NetworkSelectionState
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.SimSubscriptionSnapshot

object DemoRfSnapshots {

    val subscriptions = listOf(
        SimSubscriptionSnapshot(
            subscriptionId = 1,
            simSlotIndex = 0,
            simCarrierName = "Verizon",
            simPlmn = "311-480",
            networkPlmn = "311-480",
            networkOperatorName = "Verizon",
            dataRatLabel = "5G NR",
            selectionState = NetworkSelectionState.AUTO,
            servingCount = 2,
            neighborCount = 4
        ),
        SimSubscriptionSnapshot(
            subscriptionId = 2,
            simSlotIndex = 1,
            simCarrierName = "T-Mobile",
            simPlmn = "310-260",
            networkPlmn = "310-260",
            networkOperatorName = "T-Mobile",
            dataRatLabel = "5G NR",
            selectionState = NetworkSelectionState.MANUAL,
            servingCount = 2,
            neighborCount = 6
        )
    )

    val observations = listOf(
        RawCellObservation(
            subscriptionId = 1, simSlotIndex = 0, simCarrierName = "Verizon", registeredNetworkPlmn = "311-480",
            rat = RatType.NR, isRegistered = true, connectionRole = ConnectionRole.PRIMARY_SERVING,
            mcc = "311", mnc = "480", additionalPlmns = emptyList(), operatorAlpha = "Verizon",
            arfcn = 648672, reportedBands = listOf(77), pciOrCode = 318, tacOrLac = 14201,
            cellIdentityLong = 419840021L, bandwidthKhz = null,
            primaryDbm = -84, rsrqDb = -10, sinrDb = 21, csiRsrpDbm = -83, csiSinrDb = 22,
            rssiDbm = null, cqi = null, timingAdvance = null, signalLevel = 4
        ),
        RawCellObservation(
            subscriptionId = 1, simSlotIndex = 0, simCarrierName = "Verizon", registeredNetworkPlmn = "311-480",
            rat = RatType.LTE, isRegistered = true, connectionRole = ConnectionRole.SECONDARY_SERVING,
            mcc = "311", mnc = "480", additionalPlmns = emptyList(), operatorAlpha = "Verizon",
            arfcn = 2560, reportedBands = listOf(5), pciOrCode = 144, tacOrLac = 14201,
            cellIdentityLong = 26811906L, bandwidthKhz = 10000,
            primaryDbm = -82, rsrqDb = -9, sinrDb = 18, csiRsrpDbm = null, csiSinrDb = null,
            rssiDbm = -60, cqi = 13, timingAdvance = 4, signalLevel = 4
        ),
        RawCellObservation(
            subscriptionId = 2, simSlotIndex = 1, simCarrierName = "T-Mobile", registeredNetworkPlmn = "310-260",
            rat = RatType.NR, isRegistered = true, connectionRole = ConnectionRole.PRIMARY_SERVING,
            mcc = "310", mnc = "260", additionalPlmns = listOf("311-490"), operatorAlpha = "T-Mobile",
            arfcn = 519000, reportedBands = listOf(41), pciOrCode = 509, tacOrLac = 21980,
            cellIdentityLong = 901775361L, bandwidthKhz = null,
            primaryDbm = -79, rsrqDb = -9, sinrDb = 25, csiRsrpDbm = -78, csiSinrDb = 26,
            rssiDbm = null, cqi = null, timingAdvance = null, signalLevel = 4
        ),
        RawCellObservation(
            subscriptionId = 2, simSlotIndex = 1, simCarrierName = "T-Mobile", registeredNetworkPlmn = "310-260",
            rat = RatType.LTE, isRegistered = true, connectionRole = ConnectionRole.SECONDARY_SERVING,
            mcc = "310", mnc = "260", additionalPlmns = emptyList(), operatorAlpha = "T-Mobile",
            arfcn = 900, reportedBands = listOf(2), pciOrCode = 212, tacOrLac = 21980,
            cellIdentityLong = 19451138L, bandwidthKhz = 20000,
            primaryDbm = -86, rsrqDb = -10, sinrDb = 18, csiRsrpDbm = null, csiSinrDb = null,
            rssiDbm = -61, cqi = 14, timingAdvance = 3, signalLevel = 4
        ),
        RawCellObservation(
            subscriptionId = 1, simSlotIndex = 0, simCarrierName = "Verizon", registeredNetworkPlmn = "311-480",
            rat = RatType.LTE, isRegistered = false, connectionRole = ConnectionRole.NEIGHBOR,
            mcc = null, mnc = null, additionalPlmns = emptyList(), operatorAlpha = null,
            arfcn = 900, reportedBands = listOf(2), pciOrCode = 212, tacOrLac = null,
            cellIdentityLong = null, bandwidthKhz = null,
            primaryDbm = -87, rsrqDb = -11, sinrDb = 15, csiRsrpDbm = null, csiSinrDb = null,
            rssiDbm = null, cqi = null, timingAdvance = null, signalLevel = 4
        ),
        RawCellObservation(
            subscriptionId = 2, simSlotIndex = 1, simCarrierName = "T-Mobile", registeredNetworkPlmn = "310-260",
            rat = RatType.NR, isRegistered = false, connectionRole = ConnectionRole.NEIGHBOR,
            mcc = null, mnc = null, additionalPlmns = emptyList(), operatorAlpha = null,
            arfcn = 631668, reportedBands = listOf(77), pciOrCode = 404, tacOrLac = null,
            cellIdentityLong = null, bandwidthKhz = null,
            primaryDbm = -88, rsrqDb = -10, sinrDb = 16, csiRsrpDbm = null, csiSinrDb = null,
            rssiDbm = null, cqi = null, timingAdvance = null, signalLevel = 4
        ),
        RawCellObservation(
            subscriptionId = 1, simSlotIndex = 0, simCarrierName = "Verizon", registeredNetworkPlmn = "311-480",
            rat = RatType.LTE, isRegistered = false, connectionRole = ConnectionRole.NEIGHBOR,
            mcc = null, mnc = null, additionalPlmns = emptyList(), operatorAlpha = null,
            arfcn = 5330, reportedBands = listOf(14), pciOrCode = 88, tacOrLac = null,
            cellIdentityLong = null, bandwidthKhz = 10000,
            primaryDbm = -90, rsrqDb = -11, sinrDb = 13, csiRsrpDbm = null, csiSinrDb = null,
            rssiDbm = null, cqi = null, timingAdvance = null, signalLevel = 3
        ),
        RawCellObservation(
            subscriptionId = 2, simSlotIndex = 1, simCarrierName = "T-Mobile", registeredNetworkPlmn = "310-260",
            rat = RatType.LTE, isRegistered = false, connectionRole = ConnectionRole.NEIGHBOR,
            mcc = null, mnc = null, additionalPlmns = emptyList(), operatorAlpha = null,
            arfcn = 67086, reportedBands = listOf(66), pciOrCode = 88, tacOrLac = null,
            cellIdentityLong = null, bandwidthKhz = 20000,
            primaryDbm = -93, rsrqDb = -11, sinrDb = 12, csiRsrpDbm = null, csiSinrDb = null,
            rssiDbm = null, cqi = null, timingAdvance = null, signalLevel = 3
        ),
        RawCellObservation(
            subscriptionId = 1, simSlotIndex = 0, simCarrierName = "Verizon", registeredNetworkPlmn = "311-480",
            rat = RatType.LTE, isRegistered = false, connectionRole = ConnectionRole.NEIGHBOR,
            mcc = null, mnc = null, additionalPlmns = emptyList(), operatorAlpha = null,
            arfcn = 66911, reportedBands = listOf(66), pciOrCode = 145, tacOrLac = null,
            cellIdentityLong = null, bandwidthKhz = 15000,
            primaryDbm = -89, rsrqDb = -10, sinrDb = 14, csiRsrpDbm = null, csiSinrDb = null,
            rssiDbm = null, cqi = null, timingAdvance = null, signalLevel = 3
        ),
        RawCellObservation(
            subscriptionId = 2, simSlotIndex = 1, simCarrierName = "T-Mobile", registeredNetworkPlmn = "310-260",
            rat = RatType.LTE, isRegistered = false, connectionRole = ConnectionRole.NEIGHBOR,
            mcc = null, mnc = null, additionalPlmns = emptyList(), operatorAlpha = null,
            arfcn = 2450, reportedBands = listOf(5), pciOrCode = 301, tacOrLac = null,
            cellIdentityLong = null, bandwidthKhz = 10000,
            primaryDbm = -88, rsrqDb = -10, sinrDb = 14, csiRsrpDbm = null, csiSinrDb = null,
            rssiDbm = null, cqi = null, timingAdvance = null, signalLevel = 3
        ),
        RawCellObservation(
            subscriptionId = 2, simSlotIndex = 1, simCarrierName = "T-Mobile", registeredNetworkPlmn = "310-260",
            rat = RatType.NR, isRegistered = false, connectionRole = ConnectionRole.NEIGHBOR,
            mcc = null, mnc = null, additionalPlmns = emptyList(), operatorAlpha = null,
            arfcn = 389000, reportedBands = listOf(25), pciOrCode = 611, tacOrLac = null,
            cellIdentityLong = null, bandwidthKhz = null,
            primaryDbm = -91, rsrqDb = -11, sinrDb = 15, csiRsrpDbm = null, csiSinrDb = null,
            rssiDbm = null, cqi = null, timingAdvance = null, signalLevel = 3
        ),
        RawCellObservation(
            subscriptionId = 2, simSlotIndex = 1, simCarrierName = "Shizuku RIL Sweep", registeredNetworkPlmn = "310-260",
            rat = RatType.LTE, isRegistered = false, connectionRole = ConnectionRole.NEIGHBOR,
            mcc = "310", mnc = "830", additionalPlmns = emptyList(), operatorAlpha = "SpaceX Starlink",
            arfcn = 8665, reportedBands = listOf(25), pciOrCode = 391, tacOrLac = 50830,
            cellIdentityLong = 104859120L, bandwidthKhz = 5000,
            primaryDbm = -119, rsrqDb = -14, sinrDb = 3, csiRsrpDbm = null, csiSinrDb = null,
            rssiDbm = null, cqi = null, timingAdvance = null, signalLevel = 1,
            isFromShizukuRilScan = true, isNtnSatellite = true,
            serviceStateNtnActive = false, ntRadioTechnology = AndroidNtRadioTechnology.EMTC_NTN
        ),
        RawCellObservation(
            subscriptionId = 1, simSlotIndex = 0, simCarrierName = "Verizon", registeredNetworkPlmn = "311-480",
            rat = RatType.LTE, isRegistered = false, connectionRole = ConnectionRole.NEIGHBOR,
            mcc = null, mnc = null, additionalPlmns = emptyList(), operatorAlpha = null,
            arfcn = 1125, reportedBands = listOf(2), pciOrCode = 433, tacOrLac = null,
            cellIdentityLong = null, bandwidthKhz = null,
            primaryDbm = -109, rsrqDb = -15, sinrDb = 2, csiRsrpDbm = null, csiSinrDb = null,
            rssiDbm = null, cqi = null, timingAdvance = null, signalLevel = 1
        )
    )
}
