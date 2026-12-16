package com.example.purerfscanner

import com.example.purerfscanner.model.AndroidNtRadioTechnology
import com.example.purerfscanner.model.AndroidNtnSignalStrengthLevel
import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.InferenceTier
import com.example.purerfscanner.model.NetworkSelectionState
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.ScanModeReadiness
import com.example.purerfscanner.model.SimSubscriptionSnapshot
import com.example.purerfscanner.rf.PureRfInferenceEngine
import com.example.purerfscanner.rf.ScanModeEvaluator
import com.example.purerfscanner.ui.groupAndSortAntennae
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PureRfPipelineTest {

    private fun sampleObs(
        slot: Int = 0,
        rat: RatType = RatType.LTE,
        role: ConnectionRole = ConnectionRole.NEIGHBOR,
        mcc: String? = null,
        mnc: String? = null,
        additionalPlmns: List<String> = emptyList(),
        operatorAlpha: String? = null,
        arfcn: Int? = null,
        pci: Int? = 100,
        bwKhz: Int? = null,
        dbm: Int? = -88,
        signalLevel: Int = 3,
        isNtn: Boolean = false,
        ntTech: AndroidNtRadioTechnology? = null
    ) = RawCellObservation(
        subscriptionId = slot + 1,
        simSlotIndex = slot,
        simCarrierName = "SIM ${slot + 1}",
        registeredNetworkPlmn = null,
        rat = rat,
        isRegistered = role != ConnectionRole.NEIGHBOR,
        connectionRole = role,
        mcc = mcc,
        mnc = mnc,
        additionalPlmns = additionalPlmns,
        operatorAlpha = operatorAlpha,
        arfcn = arfcn,
        reportedBands = emptyList(),
        pciOrCode = pci,
        tacOrLac = null,
        cellIdentityLong = null,
        bandwidthKhz = bwKhz,
        primaryDbm = dbm,
        rsrqDb = -10,
        sinrDb = 15,
        csiRsrpDbm = null,
        csiSinrDb = null,
        rssiDbm = null,
        cqi = null,
        timingAdvance = null,
        signalLevel = signalLevel,
        isNtnSatellite = isNtn,
        ntRadioTechnology = ntTech
    )

    @Test
    fun tier1_collapsesVirtualMvnoAndLegacyPlmnsStrictlyToPhysicalInfrastructureOwners() {
        val engine = PureRfInferenceEngine()

        // Legacy UScellular PLMN 311-580 -> physical RAN owner T-Mobile (no MVNO/legacy label)
        val legacyUsc = sampleObs(mcc = "311", mnc = "580", arfcn = 2450)
        val outUsc = engine.processScanBatch(listOf(legacyUsc)).single()
        assertEquals(InferenceTier.BROADCAST_PLMN, outUsc.inference.tier)
        assertEquals(CarrierGroup.TMOBILE, outUsc.inference.primaryGroup)
        assertEquals("T-Mobile", outUsc.inference.headlineCarrier)

        // FirstNet 313-100 + AT&T 310-410 twin broadcast on same physical sector -> 1 single AT&T card!
        val attMain = sampleObs(mcc = "310", mnc = "410", operatorAlpha = "Google Fi", arfcn = 5110, pci = 174, dbm = -85)
        val firstNetOverlay = sampleObs(mcc = "313", mnc = "100", operatorAlpha = "FirstNet", arfcn = 5110, pci = 174, dbm = -85)
        val collapsed = engine.processScanBatch(listOf(firstNetOverlay, attMain))
        assertEquals(1, collapsed.size)
        assertEquals(CarrierGroup.ATT, collapsed.single().inference.primaryGroup)
        assertEquals("AT&T", collapsed.single().inference.headlineCarrier)
        assertFalse(collapsed.single().inference.headlineCarrier.contains("FirstNet"))
        assertTrue(collapsed.single().inference.resolvedPlmns.containsAll(listOf("310-410", "313-100")))
    }

    @Test
    fun tier2_crossSimCorrelationUnmasksOppositeSimNeighbor() {
        val engine = PureRfInferenceEngine()
        val sim2Serving = sampleObs(slot = 1, rat = RatType.LTE, role = ConnectionRole.PRIMARY_SERVING, mcc = "310", mnc = "260", arfcn = 900, pci = 212)
        val sim1Neighbor = sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.NEIGHBOR, arfcn = 900, pci = 212)
        val results = engine.processScanBatch(listOf(sim1Neighbor, sim2Serving))
        val neighborResolved = results.first { it.raw.connectionRole == ConnectionRole.NEIGHBOR }
        assertEquals(InferenceTier.CROSS_SIM_CACHE, neighborResolved.inference.tier)
        assertEquals("T-Mobile", neighborResolved.inference.headlineCarrier)
    }

    @Test
    fun tier3_post2026DivestituresAndMultiConstellationNtnSpectrumResolveToInfrastructureOwners() {
        val engine = PureRfInferenceEngine()

        val dod = engine.inferSingleCell(sampleObs(rat = RatType.NR, arfcn = 631668))
        assertEquals(InferenceTier.SPECTRUM_EXCLUSIVE, dod.tier)
        assertEquals(CarrierGroup.ATT, dod.primaryGroup)

        val b14 = engine.inferSingleCell(sampleObs(rat = RatType.LTE, arfcn = 5330))
        assertEquals(InferenceTier.SPECTRUM_EXCLUSIVE, b14.tier)
        assertEquals(CarrierGroup.ATT, b14.primaryGroup)
        assertEquals("AT&T", b14.headlineCarrier)

        val n70 = engine.inferSingleCell(sampleObs(rat = RatType.NR, arfcn = 401500))
        assertEquals(InferenceTier.SPECTRUM_EXCLUSIVE, n70.tier)
        assertEquals(CarrierGroup.SPACEX_STARLINK, n70.primaryGroup)

        // Skylo NB_IOT_NTN L-Band B255 (EARFCN 228841)
        val skyloLBand = engine.inferSingleCell(sampleObs(rat = RatType.LTE, arfcn = 228841))
        assertEquals(InferenceTier.SPECTRUM_EXCLUSIVE, skyloLBand.tier)
        assertEquals(CarrierGroup.SKYLO, skyloLBand.primaryGroup)

        // Globalstar S-Band n53 (NR-ARFCN 497800 -> 2489.0 MHz)
        val globalstarS = engine.inferSingleCell(sampleObs(rat = RatType.NR, arfcn = 497800))
        assertEquals(InferenceTier.SPECTRUM_EXCLUSIVE, globalstarS.tier)
        assertEquals(CarrierGroup.GLOBALSTAR, globalstarS.primaryGroup)

        val b26Esmr = engine.inferSingleCell(sampleObs(rat = RatType.LTE, arfcn = 8740))
        assertEquals(InferenceTier.SPECTRUM_EXCLUSIVE, b26Esmr.tier)
        assertEquals(CarrierGroup.GRAIN_DIVESTED, b26Esmr.primaryGroup)
    }

    @Test
    fun tier4_coSectorPciAndSssGroupAndSubBlockHeuristicsLockSingleCarrier() {
        val engine = PureRfInferenceEngine()

        val attB14 = sampleObs(slot = 0, rat = RatType.LTE, arfcn = 5330, pci = 88, dbm = -89)
        val sharedAwsExactPci = sampleObs(slot = 1, rat = RatType.LTE, arfcn = 67086, pci = 88, dbm = -92)
        val sharedPcsSssGroup = sampleObs(slot = 1, rat = RatType.LTE, arfcn = 900, pci = 89, dbm = -91)
        val vzw850B = sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.PRIMARY_SERVING, mcc = "311", mnc = "480", arfcn = 2560, pci = 144, dbm = -82)
        val clr850A = sampleObs(slot = 1, rat = RatType.LTE, arfcn = 2450, pci = 301, dbm = -88)
        val nrPcs = sampleObs(slot = 1, rat = RatType.NR, arfcn = 389000, pci = 611, dbm = -90)
        val isolatedPcs = sampleObs(slot = 0, rat = RatType.LTE, arfcn = 1125, pci = 433, dbm = -109)

        val out = engine.processScanBatch(listOf(attB14, sharedAwsExactPci, sharedPcsSssGroup, vzw850B, clr850A, nrPcs, isolatedPcs))

        assertEquals(CarrierGroup.ATT, out.first { it.raw.arfcn == 67086 }.inference.primaryGroup)
        assertEquals(CarrierGroup.ATT, out.first { it.raw.arfcn == 900 }.inference.primaryGroup)
        assertEquals(CarrierGroup.ATT, out.first { it.raw.arfcn == 2450 }.inference.primaryGroup)
        assertEquals(CarrierGroup.TMOBILE, out.first { it.raw.arfcn == 389000 }.inference.primaryGroup)

        val isolatedRes = out.first { it.raw.arfcn == 1125 }.inference
        assertEquals(InferenceTier.SHARED_CANDIDATES, isolatedRes.tier)
        assertFalse(isolatedRes.candidateCarriers.any { it.contains("FirstNet") || it.contains("UScellular") || it.contains("Dish") })
    }

    @Test
    fun scanModeEvaluator_reportsHybridOptimalAndRestrictedModes() {
        val autoOnly = listOf(
            SimSubscriptionSnapshot(1, 0, "Verizon", "311-480", "311-480", "Verizon", "5G NR", NetworkSelectionState.AUTO)
        )
        assertEquals(ScanModeReadiness.RESTRICTED_AUTO_SELECT, ScanModeEvaluator.evaluate(autoOnly).readiness)

        val hybrid = autoOnly + SimSubscriptionSnapshot(2, 1, "T-Mobile", "310-260", "310-260", "T-Mobile", "5G NR", NetworkSelectionState.MANUAL)
        assertEquals(ScanModeReadiness.OPTIMAL_HYBRID_DUAL_SIM, ScanModeEvaluator.evaluate(hybrid).readiness)
    }

    @Test
    fun multiConstellationNtnPlmnsAndAndroidNtnEnumsResolveCleanly() {
        val engine = PureRfInferenceEngine()

        val starlink = sampleObs(mcc = "310", mnc = "830", arfcn = 8665, bwKhz = 5000, dbm = -119, signalLevel = 1, isNtn = true, ntTech = AndroidNtRadioTechnology.EMTC_NTN)
        val skylo = sampleObs(mcc = "901", mnc = "98", arfcn = 228841, dbm = -124, signalLevel = 2, isNtn = true, ntTech = AndroidNtRadioTechnology.NB_IOT_NTN)
        val ast = sampleObs(rat = RatType.NR, mcc = "901", mnc = "57", arfcn = 174770, dbm = -115, signalLevel = 2, isNtn = true, ntTech = AndroidNtRadioTechnology.NR_NTN)
        val elveo = sampleObs(mcc = "314", mnc = "590", arfcn = 7550, dbm = -118, signalLevel = 1, isNtn = true, ntTech = AndroidNtRadioTechnology.EMTC_NTN)

        val batch = engine.processScanBatch(listOf(starlink, skylo, ast, elveo))
        assertEquals(CarrierGroup.SPACEX_STARLINK, batch.first { it.raw.mnc == "830" }.inference.primaryGroup)
        assertEquals(AndroidNtnSignalStrengthLevel.POOR, batch.first { it.raw.mnc == "830" }.raw.ntnSignalStrengthLevel)
        assertEquals(CarrierGroup.SKYLO, batch.first { it.raw.mnc == "98" }.inference.primaryGroup)
        assertEquals("NT_RADIO_TECHNOLOGY_NB_IOT_NTN", batch.first { it.raw.mnc == "98" }.raw.ntRadioTechnology?.constantName)
        assertEquals(CarrierGroup.AST_SPACEMOBILE, batch.first { it.raw.mnc == "57" }.inference.primaryGroup)
        assertEquals(CarrierGroup.ELVEO, batch.first { it.raw.mnc == "590" }.inference.primaryGroup)
    }

    @Test
    fun mnoGroupingAndSorting_putsConnectedMnoAndServingTowersFirstThenSortsBySignal() {
        val engine = PureRfInferenceEngine()

        val tmoNeighborStrong = sampleObs(slot = 0, rat = RatType.NR, role = ConnectionRole.NEIGHBOR, mcc = "310", mnc = "260", arfcn = 500000, pci = 11, dbm = -79)
        val tmoServingWeaker = sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.PRIMARY_SERVING, mcc = "310", mnc = "260", arfcn = 66786, pci = 12, dbm = -94)
        val tmoSecondary = sampleObs(slot = 0, rat = RatType.NR, role = ConnectionRole.SECONDARY_SERVING, mcc = "310", mnc = "260", arfcn = 124500, pci = 13, dbm = -88)
        val tmoNeighborWeak = sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.NEIGHBOR, mcc = "310", mnc = "260", arfcn = 5110, pci = 14, dbm = -105)

        val vzwNeighborVeryStrong = sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.NEIGHBOR, mcc = "311", mnc = "480", arfcn = 2560, pci = 21, dbm = -70)
        val attNeighborMedium = sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.NEIGHBOR, mcc = "310", mnc = "410", arfcn = 5330, pci = 31, dbm = -85)

        val batch = engine.processScanBatch(
            listOf(tmoNeighborWeak, attNeighborMedium, tmoNeighborStrong, vzwNeighborVeryStrong, tmoServingWeaker, tmoSecondary)
        )
        val groups = groupAndSortAntennae(batch)

        // Connected MNO (T-Mobile) first, then Verizon (-70 dBm), then AT&T (-85 dBm)
        assertEquals(listOf(CarrierGroup.TMOBILE, CarrierGroup.VERIZON, CarrierGroup.ATT), groups.map { it.carrierGroup })
        assertTrue(groups[0].isConnected)
        assertFalse(groups[1].isConnected)
        // Connected MNO header shows connected tower's signal (-94), not stronger neighbor (-79)
        assertEquals(-94, groups[0].headerDbm)
        assertEquals(-70, groups[1].headerDbm)

        // Within T-Mobile: PRIMARY_SERVING (-94) -> SECONDARY_SERVING (-88) -> NEIGHBOR (-79) -> NEIGHBOR (-105)
        val tmoOrder = groups[0].cells.map { it.raw.pciOrCode }
        assertEquals(listOf(12, 13, 11, 14), tmoOrder)
    }

    @Test
    fun groupAndSortAntennae_preservesAllBandsForSamePciWithinMno() {
        val engine = PureRfInferenceEngine()
        val pcellB66 = sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.PRIMARY_SERVING, mcc = "310", mnc = "260", arfcn = 66786, pci = 120, dbm = -91)
        val scellB2 = sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.SECONDARY_SERVING, mcc = "310", mnc = "260", arfcn = 900, pci = 120, dbm = -87)
        val scellN41 = sampleObs(slot = 0, rat = RatType.NR, role = ConnectionRole.SECONDARY_SERVING, mcc = "310", mnc = "260", arfcn = 505000, pci = 120, dbm = -84)
        val otherTower = sampleObs(slot = 0, rat = RatType.NR, role = ConnectionRole.NEIGHBOR, mcc = "310", mnc = "260", arfcn = 505000, pci = 222, dbm = -98)

        val batch = engine.processScanBatch(listOf(scellB2, scellN41, pcellB66, otherTower))
        val grouped = groupAndSortAntennae(batch)
        assertEquals(4, grouped.single().cells.size)
        assertEquals(ConnectionRole.PRIMARY_SERVING, grouped.single().cells[0].raw.connectionRole)
        assertEquals(120, grouped.single().cells[0].raw.pciOrCode)
    }

    @Test
    fun uncertainAndUnknownLabels_matchUserFacingNaming() {
        val engine = PureRfInferenceEngine()
        // Shared B2 without PLMN -> CarrierGroup.MULTIPLE ("Uncertain")
        val sharedB2 = sampleObs(slot = 0, rat = RatType.LTE, arfcn = 900, pci = 333, dbm = -95)
        val res = engine.inferSingleCell(sharedB2)
        assertEquals(CarrierGroup.MULTIPLE, res.primaryGroup)
        assertEquals("Uncertain", res.primaryGroup.displayName)

        // Unmapped PLMN 200-01 -> CarrierGroup.UNKNOWN ("Unknown")
        val unknownPlmn = com.example.purerfscanner.rf.PlmnRegistry.resolve("200-01")!!
        assertEquals(CarrierGroup.UNKNOWN, unknownPlmn.group)
        assertEquals("Unknown", unknownPlmn.operatorName)
    }

    @Test
    fun carrierRatLabelAndBandTierLabel_matchCarrierSpecAndSpectrumTiers() {
        assertEquals("5G+", com.example.purerfscanner.rf.SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.ATT, 77, 3760.0))
        assertEquals("5G+", com.example.purerfscanner.rf.SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.ATT, 260, 39000.0))
        assertEquals("5G", com.example.purerfscanner.rf.SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.ATT, 5, 880.0))

        assertEquals("5GUW", com.example.purerfscanner.rf.SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.VERIZON, 77, 3730.0))
        assertEquals("5GUW", com.example.purerfscanner.rf.SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.VERIZON, 261, 28000.0))
        assertEquals("5G", com.example.purerfscanner.rf.SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.VERIZON, 5, 880.0))

        assertEquals("5GUC", com.example.purerfscanner.rf.SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.TMOBILE, 41, 2540.0))
        assertEquals("5G", com.example.purerfscanner.rf.SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.TMOBILE, 71, 632.0))
        assertEquals("LTE", com.example.purerfscanner.rf.SpectrumMath.carrierRatLabel(RatType.LTE, CarrierGroup.ATT, 14, 763.0))
        assertEquals("5GE", com.example.purerfscanner.rf.SpectrumMath.carrierRatLabel(RatType.LTE, CarrierGroup.ATT, 30, 2355.0))
        assertEquals("LTE", com.example.purerfscanner.rf.SpectrumMath.carrierRatLabel(RatType.LTE, CarrierGroup.TMOBILE, 71, 632.0))
        assertEquals("LTE", com.example.purerfscanner.rf.SpectrumMath.carrierRatLabel(RatType.LTE, CarrierGroup.VERIZON, 13, 751.0))

        assertEquals("Low", com.example.purerfscanner.rf.SpectrumMath.bandTierLabel(71, 632.0))
        assertEquals("Mid", com.example.purerfscanner.rf.SpectrumMath.bandTierLabel(77, 3760.0))
        assertEquals("Mid", com.example.purerfscanner.rf.SpectrumMath.bandTierLabel(2, 1960.0))
        assertEquals("mmWave", com.example.purerfscanner.rf.SpectrumMath.bandTierLabel(261, 28000.0))
        assertEquals(null, com.example.purerfscanner.rf.SpectrumMath.bandTierLabel(null, null))
    }

    @Test
    fun nrBandNormalization_fixesMislabeledN1AndOverlappingInternationalBands() {
        // NR-ARFCN 429000 -> 2145.0 MHz (AWS-1): modem often tags as n1; should normalize to n66
        val awsFromN1 = com.example.purerfscanner.rf.SpectrumMath.resolve(RatType.NR, 429000, listOf(1))!!
        assertEquals(66, awsFromN1.bandNumber)
        assertEquals("n66", awsFromN1.bandLabel)

        val awsFromN65 = com.example.purerfscanner.rf.SpectrumMath.resolve(RatType.NR, 429000, listOf(65, 66))!!
        assertEquals(66, awsFromN65.bandNumber)
        assertEquals("n66", awsFromN65.bandLabel)

        // NR-ARFCN 2079167 -> ~28000.08 MHz: n257 -> n261 in US 28 GHz window
        val mmWaveFromN257 = com.example.purerfscanner.rf.SpectrumMath.resolve(RatType.NR, 2079167, listOf(257))!!
        assertEquals(261, mmWaveFromN257.bandNumber)
        assertEquals("n261", mmWaveFromN257.bandLabel)

        // NR-ARFCN 176000 -> 880.0 MHz (850 CLR): n26 -> n5
        val clrFromN26 = com.example.purerfscanner.rf.SpectrumMath.resolve(RatType.NR, 176000, listOf(26))!!
        assertEquals(5, clrFromN26.bandNumber)
        assertEquals("n5", clrFromN26.bandLabel)
    }
}
