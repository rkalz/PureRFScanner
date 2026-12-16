package com.example.purerfscanner

import com.example.purerfscanner.model.AndroidNtRadioTechnology
import com.example.purerfscanner.model.AndroidNtnSignalStrengthLevel
import com.example.purerfscanner.model.CarrierGroup
import com.example.purerfscanner.model.ConnectionRole
import com.example.purerfscanner.model.InferenceTier
import com.example.purerfscanner.model.NetworkSelectionState
import com.example.purerfscanner.model.RatType
import com.example.purerfscanner.model.RawCellObservation
import com.example.purerfscanner.model.RilPhase
import com.example.purerfscanner.model.ScanModeReadiness
import com.example.purerfscanner.model.SimSubscriptionSnapshot
import com.example.purerfscanner.rf.CellInfoMapper
import com.example.purerfscanner.rf.ObservationFusion
import com.example.purerfscanner.rf.PlmnRegistry
import com.example.purerfscanner.rf.PureRfInferenceEngine
import com.example.purerfscanner.rf.ScanModeEvaluator
import com.example.purerfscanner.rf.SpectrumMath
import com.example.purerfscanner.shizuku.ModemDumpsysParser
import com.example.purerfscanner.shizuku.RilIpcCodec
import com.example.purerfscanner.shizuku.RilSweepCatalog
import com.example.purerfscanner.ui.PureRfUiState
import com.example.purerfscanner.ui.RfReportFormatter
import com.example.purerfscanner.ui.RoleFilter
import com.example.purerfscanner.ui.SimFilter
import com.example.purerfscanner.ui.filterAntennaCells
import com.example.purerfscanner.ui.groupAndSortAntennae
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PureRfPipelineTest {

    private fun sampleObs(
        slot: Int = 0,
        rat: RatType = RatType.LTE,
        role: ConnectionRole = ConnectionRole.NEIGHBOR,
        regNetPlmn: String? = null,
        mcc: String? = null,
        mnc: String? = null,
        additionalPlmns: List<String> = emptyList(),
        operatorAlpha: String? = null,
        arfcn: Int? = null,
        pci: Int? = 100,
        bwKhz: Int? = null,
        dbm: Int? = -88,
        signalLevel: Int = 3,
        fromRil: Boolean = false,
        isNtn: Boolean = false,
        ntTech: AndroidNtRadioTechnology? = null
    ) = RawCellObservation(
        subscriptionId = slot + 1,
        simSlotIndex = slot,
        simCarrierName = "SIM ${slot + 1}",
        registeredNetworkPlmn = regNetPlmn,
        rat = rat,
        isRegistered = !fromRil && role.isServing,
        connectionRole = if (fromRil) ConnectionRole.NEIGHBOR else role,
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
        isFromShizukuRilScan = fromRil,
        isNtnSatellite = isNtn,
        ntRadioTechnology = ntTech
    )

    @Test
    fun tier1_collapsesVirtualMvnoAndLegacyPlmnsStrictlyToPhysicalInfrastructureOwners() {
        val engine = PureRfInferenceEngine()

        val legacyUsc = sampleObs(mcc = "311", mnc = "580", arfcn = 2450)
        val outUsc = engine.processScanBatch(listOf(legacyUsc)).single()
        assertEquals(InferenceTier.BROADCAST_PLMN, outUsc.inference.tier)
        assertEquals(CarrierGroup.TMOBILE, outUsc.inference.primaryGroup)
        assertEquals("T-Mobile", outUsc.inference.headlineCarrier)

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
        assertEquals(CarrierGroup.STARLINK, n70.primaryGroup)
        assertEquals("Starlink", n70.headlineCarrier)

        val skyloLBand = engine.inferSingleCell(sampleObs(rat = RatType.LTE, arfcn = 228841))
        assertEquals(InferenceTier.SPECTRUM_EXCLUSIVE, skyloLBand.tier)
        assertEquals(CarrierGroup.SKYLO, skyloLBand.primaryGroup)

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

        val starlinkMain = sampleObs(mcc = "310", mnc = "830", arfcn = 8665, pci = 391, bwKhz = 5000, dbm = -119, signalLevel = 1, isNtn = true, ntTech = AndroidNtRadioTechnology.EMTC_NTN)
        val starlinkTxt911 = sampleObs(mcc = "312", mnc = "190", arfcn = 8665, pci = 121, bwKhz = 5000, dbm = -119, signalLevel = 1, isNtn = true, ntTech = AndroidNtRadioTechnology.EMTC_NTN)
        val skylo = sampleObs(mcc = "901", mnc = "98", arfcn = 228841, dbm = -124, signalLevel = 2, isNtn = true, ntTech = AndroidNtRadioTechnology.NB_IOT_NTN)
        val ast = sampleObs(rat = RatType.NR, mcc = "901", mnc = "57", arfcn = 174770, dbm = -115, signalLevel = 2, isNtn = true, ntTech = AndroidNtRadioTechnology.NR_NTN)
        val elveo = sampleObs(mcc = "314", mnc = "590", arfcn = 7550, dbm = -118, signalLevel = 1, isNtn = true, ntTech = AndroidNtRadioTechnology.EMTC_NTN)

        val batch = engine.processScanBatch(listOf(starlinkMain, starlinkTxt911, skylo, ast, elveo))
        val mainResolved = batch.first { it.raw.mnc == "830" }
        val txt911Resolved = batch.first { it.raw.mnc == "190" }
        assertEquals(CarrierGroup.STARLINK, mainResolved.inference.primaryGroup)
        assertEquals("Starlink", mainResolved.inference.headlineCarrier)
        assertEquals(AndroidNtnSignalStrengthLevel.POOR, mainResolved.raw.ntnSignalStrengthLevel)
        assertEquals(CarrierGroup.STARLINK, txt911Resolved.inference.primaryGroup)
        assertEquals("Starlink", txt911Resolved.inference.headlineCarrier)
        assertTrue(PlmnRegistry.isKnownSatellitePlmn("312-190"))
        assertTrue(PlmnRegistry.isKnownSatellitePlmn("316-100"))
        assertEquals(
            AndroidNtRadioTechnology.EMTC_NTN,
            CellInfoMapper.classifyNtnTechnology("312", "190", RatType.LTE, 8665, listOf(25), false)
        )
        assertEquals(CarrierGroup.SKYLO, batch.first { it.raw.mnc == "98" }.inference.primaryGroup)
        assertEquals("NT_RADIO_TECHNOLOGY_NB_IOT_NTN", batch.first { it.raw.mnc == "98" }.raw.ntRadioTechnology?.constantName)
        assertEquals(CarrierGroup.AST_SPACEMOBILE, batch.first { it.raw.mnc == "57" }.inference.primaryGroup)
        assertEquals(CarrierGroup.AST_SPACEMOBILE, PlmnRegistry.resolve("316-070")?.group)
        assertEquals(CarrierGroup.ELVEO, batch.first { it.raw.mnc == "590" }.inference.primaryGroup)
        assertEquals(
            AndroidNtRadioTechnology.NR_NTN,
            CellInfoMapper.classifyNtnTechnology(null, null, RatType.NR, 401500, emptyList(), false)
        )
        assertEquals(
            AndroidNtRadioTechnology.NB_IOT_NTN,
            CellInfoMapper.classifyNtnTechnology(null, null, RatType.LTE, 228841, emptyList(), false)
        )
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

        assertEquals(listOf(CarrierGroup.TMOBILE, CarrierGroup.VERIZON, CarrierGroup.ATT), groups.map { it.carrierGroup })
        assertTrue(groups[0].isConnected)
        assertFalse(groups[1].isConnected)
        assertEquals(-94, groups[0].headerDbm)
        assertEquals(-70, groups[1].headerDbm)
        assertEquals(listOf(12, 13, 11, 14), groups[0].cells.map { it.raw.pciOrCode })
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
        val sharedB2 = sampleObs(slot = 0, rat = RatType.LTE, arfcn = 900, pci = 333, dbm = -95)
        val res = engine.inferSingleCell(sharedB2)
        assertEquals(CarrierGroup.MULTIPLE, res.primaryGroup)
        assertEquals("Uncertain", res.primaryGroup.displayName)

        val unknownPlmn = PlmnRegistry.resolve("200-01")!!
        assertEquals(CarrierGroup.UNKNOWN, unknownPlmn.group)
        assertEquals("Unknown", unknownPlmn.operatorName)
    }

    @Test
    fun carrierRatLabelAndBandTierLabel_matchCarrierSpecAndSpectrumTiers() {
        assertEquals("5G+", SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.ATT, 77, 3760.0))
        assertEquals("5G+", SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.ATT, 260, 39000.0))
        assertEquals("5G", SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.ATT, 5, 880.0))

        assertEquals("5GUW", SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.VERIZON, 77, 3730.0))
        assertEquals("5GUW", SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.VERIZON, 261, 28000.0))
        assertEquals("5G", SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.VERIZON, 5, 880.0))

        assertEquals("5GUC", SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.TMOBILE, 41, 2540.0))
        assertEquals("5G", SpectrumMath.carrierRatLabel(RatType.NR, CarrierGroup.TMOBILE, 71, 632.0))
        assertEquals("LTE", SpectrumMath.carrierRatLabel(RatType.LTE, CarrierGroup.ATT, 14, 763.0))
        assertEquals("5GE", SpectrumMath.carrierRatLabel(RatType.LTE, CarrierGroup.ATT, 30, 2355.0))
        assertEquals("LTE", SpectrumMath.carrierRatLabel(RatType.LTE, CarrierGroup.TMOBILE, 71, 632.0))
        assertEquals("LTE", SpectrumMath.carrierRatLabel(RatType.LTE, CarrierGroup.VERIZON, 13, 751.0))

        assertEquals("Low", SpectrumMath.bandTierLabel(71, 632.0))
        assertEquals("Mid", SpectrumMath.bandTierLabel(77, 3760.0))
        assertEquals("Mid", SpectrumMath.bandTierLabel(2, 1960.0))
        assertEquals("mmWave", SpectrumMath.bandTierLabel(261, 28000.0))
        assertEquals(null, SpectrumMath.bandTierLabel(null, null))
    }

    @Test
    fun nrBandNormalization_fixesMislabeledN1AndOverlappingInternationalBands() {
        val awsFromN1 = SpectrumMath.resolve(RatType.NR, 429000, listOf(1))!!
        assertEquals(66, awsFromN1.bandNumber)
        assertEquals("n66", awsFromN1.bandLabel)

        val awsFromN65 = SpectrumMath.resolve(RatType.NR, 429000, listOf(65, 66))!!
        assertEquals(66, awsFromN65.bandNumber)
        assertEquals("n66", awsFromN65.bandLabel)

        val mmWaveFromN257 = SpectrumMath.resolve(RatType.NR, 2079167, listOf(257))!!
        assertEquals(261, mmWaveFromN257.bandNumber)
        assertEquals("n261", mmWaveFromN257.bandLabel)

        val clrFromN26 = SpectrumMath.resolve(RatType.NR, 176000, listOf(26))!!
        assertEquals(5, clrFromN26.bandNumber)
        assertEquals("n5", clrFromN26.bandLabel)
    }

    @Test
    fun observationFusion_supersedesUnlabelledModemCellWithRilPlmnAndKeepsRilAsNeighbor() {
        val engine = PureRfInferenceEngine()
        val subs = listOf(
            SimSubscriptionSnapshot(1, 0, "T-Mobile", "310-260", "310-260", "T-Mobile", "5G NR")
        )
        val livePrimary = sampleObs(
            slot = 0, rat = RatType.NR, role = ConnectionRole.PRIMARY_SERVING,
            regNetPlmn = "310-260", mcc = "310", mnc = "260", arfcn = 519000, pci = 509, dbm = -79
        )
        val liveUnlabelledN2 = sampleObs(
            slot = 0, rat = RatType.NR, role = ConnectionRole.NEIGHBOR,
            regNetPlmn = "310-260", arfcn = 389070, pci = 250, dbm = -92
        )
        val liveStaleCachedTmoNeighbor = sampleObs(
            slot = 0, rat = RatType.NR, role = ConnectionRole.NEIGHBOR,
            regNetPlmn = "310-260", arfcn = 520000, pci = 310, dbm = -104
        )
        val rilDecodedN25 = sampleObs(
            slot = 0, rat = RatType.NR, role = ConnectionRole.NEIGHBOR,
            mcc = "310", mnc = "260", arfcn = 389070, pci = 250, dbm = -91, fromRil = true
        )
        val rilUncampedSharedAws = sampleObs(
            slot = 0, rat = RatType.LTE, role = ConnectionRole.NEIGHBOR,
            arfcn = 66911, pci = 145, dbm = -95, fromRil = true
        )

        val fused = ObservationFusion.fuseAndResolve(
            subscriptions = subs,
            liveObservations = listOf(livePrimary, liveUnlabelledN2, liveStaleCachedTmoNeighbor),
            rilObservations = listOf(rilDecodedN25, rilUncampedSharedAws),
            operatorObservations = emptyList(),
            physicalChannels = RilIpcCodec.decodePhysicalChannels("NR|41|519000|509|100000|PrimaryServing"),
            engine = engine,
            scannedAtEpochMs = 1_700_000_000_000L
        )

        // Cached non-RIL T-Mobile neighbor (520000) is dropped, while primary + RIL cells remain
        assertFalse(fused.any { it.raw.arfcn == 520000 })
        // Duplicate ARFCN 389070 / PCI 250 collapsed into single Tier-1 RIL entry
        val pcsMatches = fused.filter { it.raw.arfcn == 389070 }
        assertEquals(1, pcsMatches.size)
        assertEquals(InferenceTier.BROADCAST_PLMN, pcsMatches.single().inference.tier)
        assertEquals(ConnectionRole.NEIGHBOR, pcsMatches.single().raw.connectionRole)
        // RIL shared-spectrum cell is never promoted to SECONDARY_SERVING
        val rilAws = fused.single { it.raw.arfcn == 66911 }
        assertEquals(ConnectionRole.NEIGHBOR, rilAws.raw.connectionRole)
        assertFalse(rilAws.raw.isRegistered)
        // PhysicalChannelConfig bandwidth enriched onto primary NR cell
        assertEquals(100000, fused.single { it.raw.arfcn == 519000 }.raw.bandwidthKhz)
    }

    @Test
    fun rilSweepCatalogAndIpcCodec_validateAllStagesAndWireRoundTrips() {
        val stages = RilSweepCatalog.stages
        assertEquals(25, stages.size)
        assertEquals(RilPhase.entries.toSet(), stages.values.map { it.phase }.toSet())
        for (stage in stages.values) {
            stage.onCompleteId?.let { assertNotNull("Missing onComplete target $it", stages[it]) }
            stage.onErrorId?.let { assertNotNull("Missing onError target $it", stages[it]) }
            assertTrue(stage.bands.isNotEmpty())
        }

        val wire = RilIpcCodec.encodeScanStatus(
            isActive = true,
            discoveredCount = 14,
            phaseIndex = 2,
            elapsedSeconds = 19,
            discoveredPlmns = listOf("310-260", "311-480"),
            stageLabel = "T-Mobile 5G NR | n41",
            statusMessage = "Phase 2/5 · T-Mobile n41"
        )
        val decoded = RilIpcCodec.decodeScanStatus(wire)
        assertTrue(decoded.isActive)
        assertEquals(14, decoded.discoveredCount)
        assertEquals(2, decoded.phaseIndex)
        assertEquals(5, decoded.phaseTotal)
        assertEquals(listOf("310-260", "311-480"), decoded.discoveredPlmns)
        assertEquals("T-Mobile 5G NR / n41", decoded.activeStageLabel)

        val dumpLine = "PhysicalChannelConfig={mConnectionStatus=PrimaryServing,mCellBandwidthDownlinkKhz=100000,mNetworkType=NR,mBand=77,mDownlinkChannelNumber=648672,mPhysicalCellId=318}"
        val parsedPhys = RilIpcCodec.decodePhysicalChannels(ModemDumpsysParser.parsePhysicalChannelLines(listOf(dumpLine)))
        assertEquals(1, parsedPhys.size)
        assertEquals(100000, parsedPhys.single().bandwidthKhz)
        assertEquals(648672, parsedPhys.single().arfcn)
    }

    @Test
    fun filterAndReportFormatter_produceConciseOutput() {
        val engine = PureRfInferenceEngine()
        val cells = engine.processScanBatch(
            listOf(
                sampleObs(slot = 0, rat = RatType.NR, role = ConnectionRole.PRIMARY_SERVING, mcc = "310", mnc = "260", arfcn = 519000, pci = 509, dbm = -79),
                sampleObs(slot = 1, rat = RatType.NR, role = ConnectionRole.NEIGHBOR, mcc = "310", mnc = "260", arfcn = 519000, pci = 509, dbm = -81)
            )
        )
        assertEquals(1, filterAntennaCells(cells, deduplicateCrossSimTwins = true).size)
        assertEquals(1, filterAntennaCells(cells, simFilter = SimFilter.SIM_1).size)
        assertEquals(1, filterAntennaCells(cells, roleFilter = RoleFilter.SERVING).size)

        val report = RfReportFormatter.format(PureRfUiState(allCells = cells, scanCount = 1), "2.8.1")
        assertTrue(report.contains("Pure-RF Scanner v2.8.1"))
        assertFalse(report.contains("DEMO"))
    }

    @Test
    fun resolveSimDataRatLabel_distinguishes5gSaNsaAndLte5gUli() {
        val ltePrimary = sampleObs(rat = RatType.LTE, role = ConnectionRole.PRIMARY_SERVING, mcc = "310", mnc = "260", arfcn = 66786)
        val nrSecondary = sampleObs(rat = RatType.NR, role = ConnectionRole.SECONDARY_SERVING, mcc = "310", mnc = "260", arfcn = 519000)
        val nrPrimary = sampleObs(rat = RatType.NR, role = ConnectionRole.PRIMARY_SERVING, mcc = "310", mnc = "260", arfcn = 519000)

        // 13 = NETWORK_TYPE_LTE, 20 = NETWORK_TYPE_NR
        assertEquals("5G SA", CellInfoMapper.resolveSimDataRatLabel(20, "nrState=NONE", listOf(nrPrimary)))
        assertEquals("5G NSA", CellInfoMapper.resolveSimDataRatLabel(13, "nrState=CONNECTED", listOf(ltePrimary, nrSecondary)))
        assertEquals("LTE (5G ULI)", CellInfoMapper.resolveSimDataRatLabel(13, "mNrFrequencyRange=0, nrState=NOT_RESTRICTED", listOf(ltePrimary)))
        assertEquals("LTE", CellInfoMapper.resolveSimDataRatLabel(13, "nrState=NONE", listOf(ltePrimary)))
    }
}
