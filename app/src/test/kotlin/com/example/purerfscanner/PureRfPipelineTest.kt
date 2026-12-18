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
        assertEquals(28, stages.size)
        assertEquals(RilPhase.entries.toSet(), stages.values.map { it.phase }.toSet())
        for (stage in stages.values) {
            stage.onCompleteId?.let { assertNotNull("Missing onComplete target $it", stages[it]) }
            stage.onErrorId?.let { assertNotNull("Missing onError target $it", stages[it]) }
            assertTrue(stage.bands.isNotEmpty())
            assertTrue("Stage ${stage.id} exceeds AOSP MAX_BANDS=8", stage.bands.size <= 8)
            assertTrue("Stage ${stage.id} exceeds AOSP MAX_CHANNELS=32", stage.channels.size <= 32)
            for (ch in stage.channels) {
                assertNotNull(
                    "Channel $ch in stage ${stage.id} does not belong to declared bands ${stage.bands}",
                    stage.matchDeclaredBandForChannel(ch)
                )
            }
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
    fun resolveSimDataRatLabel_distinguishes5gSaNsaAndLteStarUliInExpandedRows() {
        val ltePrimary = sampleObs(rat = RatType.LTE, role = ConnectionRole.PRIMARY_SERVING, mcc = "310", mnc = "260", arfcn = 66786)
        val nrSecondary = sampleObs(rat = RatType.NR, role = ConnectionRole.SECONDARY_SERVING, mcc = "310", mnc = "260", arfcn = 519000)
        val nrPrimary = sampleObs(rat = RatType.NR, role = ConnectionRole.PRIMARY_SERVING, mcc = "310", mnc = "260", arfcn = 519000)

        // 13 = NETWORK_TYPE_LTE, 20 = NETWORK_TYPE_NR
        assertEquals("5G SA", CellInfoMapper.resolveSimDataRatLabel(20, "nrState=NONE", listOf(nrPrimary)))
        assertEquals("5G NSA", CellInfoMapper.resolveSimDataRatLabel(13, "nrState=CONNECTED", listOf(ltePrimary, nrSecondary)))
        assertEquals("LTE*", CellInfoMapper.resolveSimDataRatLabel(13, "mNrFrequencyRange=0, nrState=NOT_RESTRICTED", listOf(ltePrimary)))
        assertEquals("LTE", CellInfoMapper.resolveSimDataRatLabel(13, "mNrFrequencyRange=0, nrState=NOT_RESTRICTED", listOf(ltePrimary), nrAllowedByOs = false))
        assertEquals("LTE", CellInfoMapper.resolveSimDataRatLabel(13, "nrState=NONE", listOf(ltePrimary)))

        // Retail Android 13–17 `user` builds mask ServiceState.toString() to `nrState=****` while
        // TelephonyDisplayInfo reports OVERRIDE_NETWORK_TYPE_NR_NSA (3) or NR_ADVANCED (5)
        assertEquals(
            "LTE*",
            CellInfoMapper.resolveSimDataRatLabel(
                dataNetworkType = 13,
                serviceStateText = "{mDomain=PS, accessNetworkTechnology=LTE, nrState=****}",
                observations = listOf(ltePrimary),
                overrideNetworkType = android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA
            )
        )
        assertEquals(
            "LTE*",
            CellInfoMapper.resolveSimDataRatLabel(
                dataNetworkType = 13,
                serviceStateText = "{mDomain=PS, accessNetworkTechnology=LTE, nrState=****}",
                observations = listOf(ltePrimary),
                overrideNetworkType = android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED
            )
        )
        // If Shizuku PhysicalChannelConfig confirms an active serving NR carrier, upgrade to 5G NSA instead of LTE*
        assertEquals(
            "5G NSA",
            CellInfoMapper.resolveSimDataRatLabel(
                dataNetworkType = 13,
                serviceStateText = "{mDomain=PS, accessNetworkTechnology=LTE, nrState=****}",
                observations = listOf(ltePrimary),
                overrideNetworkType = android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA,
                hasActiveNrPhysChannel = true
            )
        )

        assertTrue(CellInfoMapper.isNrUliWithoutActiveNr(13, "nrState=NOT_RESTRICTED", listOf(ltePrimary)))
        assertTrue(
            CellInfoMapper.isNrUliWithoutActiveNr(
                dataNetworkType = 13,
                serviceStateText = "nrState=****",
                observations = listOf(ltePrimary),
                overrideNetworkType = android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA
            )
        )
        assertFalse(CellInfoMapper.isNrUliWithoutActiveNr(13, "nrState=CONNECTED", listOf(ltePrimary, nrSecondary)))

        // Surface branding matches status bar ("5G" / "5GUC" / "5GE") while expanded Radio Mode specifies 5G SA, 5G NSA, or LTE*
        assertEquals(
            "5G",
            CellInfoMapper.resolveCarrierBrandingLabel(
                dataNetworkType = 13,
                serviceStateText = "nrState=****",
                observations = listOf(ltePrimary),
                carrierGroup = CarrierGroup.TMOBILE,
                overrideNetworkType = android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_NSA
            )
        )
        assertEquals(
            "5GUC",
            CellInfoMapper.resolveCarrierBrandingLabel(
                dataNetworkType = 13,
                serviceStateText = "nrState=****",
                observations = listOf(ltePrimary, nrSecondary),
                carrierGroup = CarrierGroup.TMOBILE,
                overrideNetworkType = android.telephony.TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_NR_ADVANCED
            )
        )

        val engine = PureRfInferenceEngine()
        val uliCell = engine.processScanBatch(
            listOf(
                ltePrimary.copy(
                    has5gUliWithoutNr = true,
                    servingBrandingLabel = "5G",
                    servingRadioMode = com.example.purerfscanner.model.ServingRadioMode.LTE_STAR
                )
            )
        ).single()
        val nsaAnchorCell = engine.processScanBatch(
            listOf(
                ltePrimary.copy(
                    servingBrandingLabel = "5GUC",
                    servingRadioMode = com.example.purerfscanner.model.ServingRadioMode.NR_NSA
                ),
                nrSecondary.copy(
                    servingBrandingLabel = "5GUC",
                    servingRadioMode = com.example.purerfscanner.model.ServingRadioMode.NR_NSA
                )
            )
        )
        val plainCell = engine.processScanBatch(
            listOf(ltePrimary.copy(servingBrandingLabel = "LTE", servingRadioMode = com.example.purerfscanner.model.ServingRadioMode.LTE))
        ).single()

        val uliRows = com.example.purerfscanner.ui.buildTelemetryRows(uliCell)
        val nsaLteRows = com.example.purerfscanner.ui.buildTelemetryRows(nsaAnchorCell.first { it.raw.rat == RatType.LTE })
        val nsaNrRows = com.example.purerfscanner.ui.buildTelemetryRows(nsaAnchorCell.first { it.raw.rat == RatType.NR })
        val plainRows = com.example.purerfscanner.ui.buildTelemetryRows(plainCell)

        assertTrue(uliRows.contains("Radio Mode" to "LTE* (5G ULI · No NR)"))
        assertTrue(nsaLteRows.contains("Radio Mode" to "5G NSA (LTE Anchor)"))
        assertTrue(nsaNrRows.contains("Radio Mode" to "5G NSA (NR Carrier)"))
        assertTrue(plainRows.contains("Radio Mode" to "LTE"))
    }

    @Test
    fun preferredNetworkFilter_andSweepCatalog_skipDisabledRatsAndDecodeCountdown() {
        // LTE + LTE_CA + UMTS + GSM bitmask (no NETWORK_TYPE_NR bit 19)
        val lteMask = (1L shl 12) or (1L shl 18) or (1L shl 2) or (1L shl 15)
        val lteAllowed = com.example.purerfscanner.rf.PreferredNetworkFilter.bitmaskToAllowedRats(lteMask)
        assertFalse(RatType.NR in lteAllowed)
        assertTrue(RatType.LTE in lteAllowed)

        // NR + LTE bitmask
        val nrLteMask = lteMask or (1L shl 19)
        val nrLteAllowed = com.example.purerfscanner.rf.PreferredNetworkFilter.bitmaskToAllowedRats(nrLteMask)
        assertTrue(RatType.NR in nrLteAllowed)
        assertTrue(RatType.LTE in nrLteAllowed)

        // Legacy NETWORK_MODE_LTE_CDMA_EVDO_GSM_WCDMA (10) -> no NR; NETWORK_MODE_NR_ONLY (23) -> NR only
        assertFalse(RatType.NR in com.example.purerfscanner.rf.PreferredNetworkFilter.legacyModeToAllowedRats(10))
        assertEquals(setOf(RatType.NR), com.example.purerfscanner.rf.PreferredNetworkFilter.legacyModeToAllowedRats(23))

        // Walking the RIL DAG happy-path spine in LTE-only mode visits all 8 primary EUTRAN stages and 0 NGRAN stages
        val walkedLteStages = mutableListOf<com.example.purerfscanner.shizuku.RilStage>()
        var curr = RilSweepCatalog.firstEnabledStage(lteAllowed)
        while (curr != null) {
            walkedLteStages += curr
            curr = RilSweepCatalog.nextEnabledStage(curr.onCompleteId, lteAllowed)
        }
        assertEquals(8, walkedLteStages.size)
        assertTrue(walkedLteStages.all { it.accessRat.ratType == RatType.LTE })
        assertTrue(walkedLteStages.any { it.id == "p1_lte_av_ch" && it.channels.containsAll(listOf(5230, 5330, 9820)) })
        assertTrue(walkedLteStages.any { it.id == "p1_lte_b66_ch" && it.bands == listOf(66) && it.channels.size == 19 })
        assertTrue(walkedLteStages.any { it.id == "p1_lte_b12_ch" && it.bands == listOf(12) && it.channels.size == 6 })
        assertEquals("p2_starlink_b25_full", RilSweepCatalog.nextEnabledStage("p2_starlink_b25_full", lteAllowed)?.id)
        assertFalse(RilPhase.NR_SUB3.isEnabledFor(lteAllowed))
        assertFalse(RilPhase.NR_CBAND.isEnabledFor(lteAllowed))
        assertTrue(RilPhase.LTE_CORE.isEnabledFor(lteAllowed))

        // Walking the happy-path spine in NR-only mode visits all 8 primary NGRAN stages (no duplicate n78 pass)
        val nrOnly = setOf(RatType.NR)
        val walkedNrStages = mutableListOf<com.example.purerfscanner.shizuku.RilStage>()
        var nrCurr = RilSweepCatalog.firstEnabledStage(nrOnly)
        while (nrCurr != null) {
            walkedNrStages += nrCurr
            nrCurr = RilSweepCatalog.nextEnabledStage(nrCurr.onCompleteId, nrOnly)
        }
        assertEquals(8, walkedNrStages.size)
        assertTrue(walkedNrStages.all { it.accessRat.ratType == RatType.NR })

        // RilIpcCodec round-trip for stageRemainingSeconds and allowedRatsBySub
        val allowedMap = mapOf(1 to setOf(RatType.LTE, RatType.WCDMA, RatType.GSM), 2 to setOf(RatType.NR, RatType.LTE))
        val wire = RilIpcCodec.encodeScanStatus(
            isActive = true,
            discoveredCount = 9,
            phaseIndex = 4,
            elapsedSeconds = 22,
            stageRemainingSeconds = 11,
            allowedRatsBySub = allowedMap,
            discoveredPlmns = listOf("310-260"),
            stageLabel = "Core US LTE · B2",
            statusMessage = "Phase 4/5 · Core US LTE · B2"
        )
        val decoded = RilIpcCodec.decodeScanStatus(wire)
        assertEquals(11, decoded.stageRemainingSeconds)
        assertEquals(allowedMap, decoded.allowedRatsBySub)

        // ObservationFusion drops disabled NR cells (both live and RIL) when OS Preferred Network Type is LTE
        val engine = PureRfInferenceEngine()
        val lteSub = SimSubscriptionSnapshot(1, 0, "T-Mobile", "310-260", "310-260", "T-Mobile", "LTE", allowedRats = lteAllowed)
        val liveLte = sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.PRIMARY_SERVING, mcc = "310", mnc = "260", arfcn = 66786, pci = 12)
        val staleLiveNr = sampleObs(slot = 0, rat = RatType.NR, role = ConnectionRole.SECONDARY_SERVING, mcc = "310", mnc = "260", arfcn = 519000, pci = 509)
        val rilNr = sampleObs(slot = 0, rat = RatType.NR, role = ConnectionRole.NEIGHBOR, mcc = "311", mnc = "480", arfcn = 648672, pci = 318, fromRil = true)
        val rilLte = sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.NEIGHBOR, mcc = "311", mnc = "480", arfcn = 5180, pci = 211, fromRil = true)

        val fused = ObservationFusion.fuseAndResolve(
            subscriptions = listOf(lteSub),
            liveObservations = listOf(liveLte, staleLiveNr),
            rilObservations = listOf(rilNr, rilLte),
            operatorObservations = emptyList(),
            physicalChannels = emptyList(),
            engine = engine,
            scannedAtEpochMs = 1_700_000_000_000L,
            allowedRatsBySub = mapOf(1 to lteAllowed)
        )
        assertEquals(2, fused.size)
        assertTrue(fused.all { it.raw.rat == RatType.LTE })
    }

    @Test
    fun backgroundScanPolicy_allowsOnlyManualScansNeverContinuousAndRemovesAirGappedCopy() {
        // Manual foreground-initiated scan with Continuous OFF -> allowed
        assertTrue(
            com.example.purerfscanner.service.BackgroundScanPolicy.canContinueInBackground(
                continuousScanEnabled = false,
                manualSweepInitiatedInForeground = true,
                isScanRunningOrBinding = true
            )
        )
        // Continuous mode ON -> NEVER allowed in background, even if initiated in foreground
        assertFalse(
            com.example.purerfscanner.service.BackgroundScanPolicy.canContinueInBackground(
                continuousScanEnabled = true,
                manualSweepInitiatedInForeground = true,
                isScanRunningOrBinding = true
            )
        )
        // Not initiated as a foreground manual scan -> NEVER allowed
        assertFalse(
            com.example.purerfscanner.service.BackgroundScanPolicy.canContinueInBackground(
                continuousScanEnabled = false,
                manualSweepInitiatedInForeground = false,
                isScanRunningOrBinding = true
            )
        )

        val (progTitle, progBody) = com.example.purerfscanner.service.BackgroundScanPolicy.formatProgressNotification(
            phaseIndex = 3,
            phaseTotal = 5,
            stageLabel = "5G NR C-Band / DoD (n77)",
            stageRemainingSeconds = 14,
            discoveredCount = 8
        )
        assertEquals("Scanning RF Spectrum · Phase 3/5", progTitle)
        assertEquals("5G NR C-Band / DoD (n77) · 14s left · 8 bands", progBody)

        val engine = PureRfInferenceEngine()
        val cells = engine.processScanBatch(
            listOf(
                sampleObs(slot = 0, rat = RatType.NR, role = ConnectionRole.PRIMARY_SERVING, mcc = "310", mnc = "260", arfcn = 519000, pci = 509),
                sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.NEIGHBOR, mcc = "312", mnc = "190", arfcn = 8665, pci = 121, fromRil = true, isNtn = true)
            )
        )
        val (doneTitle, doneBody) = com.example.purerfscanner.service.BackgroundScanPolicy.formatCompletionNotification(
            cells = cells,
            elapsedSeconds = 68
        )
        assertEquals("RF Scan Complete · 2 bands / towers", doneTitle)
        assertEquals("T-Mobile, Starlink · 68s", doneBody)

        val report = RfReportFormatter.format(PureRfUiState(allCells = cells, scanCount = 1), "2.8.4")
        assertFalse(report.contains("Air-Gapped", ignoreCase = true))
        assertTrue(report.contains("Permissions Audit: INTERNET=false, GPS=0"))
    }

    @Test
    fun spectrumBandTimeline_resolvesExaggeratedAndDisjointMultiBandSweepWindowsAndConnectedPins() {
        // Every stage in ril_stages.tsv resolves valid 3GPP downlink MHz ranges
        for (stage in RilSweepCatalog.stages.values) {
            val ranges = stage.downlinkMhzRanges()
            assertTrue("Stage ${stage.id} had empty MHz ranges", ranges.isNotEmpty())
        }

        // Narrow channel-locked stage (Starlink B25 G-block EARFCNs 8655..8675 -> ~1991.5..1993.5 MHz)
        // exaggerates to a single visible >= 5.5% sweep window centered near 1.99 GHz
        val starlinkStage = RilSweepCatalog.stages.getValue("p2_starlink_b25_ch")
        val starlinkWins = com.example.purerfscanner.ui.computeSweepWindows(starlinkStage.downlinkMhzRanges())
        assertEquals(1, starlinkWins.size)
        assertTrue(starlinkWins.single().widthFrac >= 0.054f)
        val center1992 = com.example.purerfscanner.ui.freqToXFraction(1992.5)
        assertTrue(center1992 in starlinkWins.single().startFrac..starlinkWins.single().endFrac)

        // Disjoint 2-band stage: T-Mobile n71 (600 MHz) + n25 (1900 MHz) -> 2 separate non-overlapping sweep bars
        val tmoLowMid = RilSweepCatalog.stages.getValue("p1_nr_tmobile_lp")
        val tmoWins = com.example.purerfscanner.ui.computeSweepWindows(tmoLowMid.downlinkMhzRanges())
        assertEquals(2, tmoWins.size)
        assertTrue(tmoWins[0].endFrac < tmoWins[1].startFrac)

        // Disjoint 3-cluster stage: AT&T/Verizon pinpoint LTE channels (700/850 MHz + 2.3 GHz B30 + 3.6 GHz B48) -> 3 separate sweep bars
        val avLte = RilSweepCatalog.stages.getValue("p1_lte_av_ch")
        val avWins = com.example.purerfscanner.ui.computeSweepWindows(avLte.downlinkMhzRanges())
        assertEquals(3, avWins.size)
        assertTrue(avWins[0].endFrac < avWins[1].startFrac && avWins[1].endFrac < avWins[2].startFrac)

        // Disjoint FR2 mmWave stage: n258/n261 (24-28 GHz) + n260 (39 GHz) -> 2 separate mmWave sweep bars
        val mmwStage = RilSweepCatalog.stages.getValue("p1_nr_mmwave")
        val mmwWins = com.example.purerfscanner.ui.computeSweepWindows(mmwStage.downlinkMhzRanges())
        assertEquals(2, mmwWins.size)
        assertTrue(mmwWins[0].endFrac < mmwWins[1].startFrac)

        // Stage lookup handles live label and "Modem busy · Retrying ..." prefix
        assertEquals("p1_nr_tmobile_lp", RilSweepCatalog.resolveStageByLabelOrId(tmoLowMid.label)?.id)
        assertEquals(
            "p1_nr_tmobile_lp",
            RilSweepCatalog.resolveStageByLabelOrId("Modem busy · Retrying ${tmoLowMid.label}")?.id
        )

        // Plotted pins distinguish NEIGHBOR, SECONDARY_SERVING (SCell), and PRIMARY_SERVING (PCell),
        // sorting NEIGHBOR -> SCell -> PCell (topmost) and demoting duplicate PRIMARY_SERVING on the same SIM slot
        val engine = PureRfInferenceEngine()
        val pins = com.example.purerfscanner.ui.buildPlottedCellPins(
            engine.processScanBatch(
                listOf(
                    sampleObs(slot = 0, rat = RatType.NR, role = ConnectionRole.NEIGHBOR, mcc = "311", mnc = "480", arfcn = 648672, pci = 318, dbm = -72, fromRil = true),
                    sampleObs(slot = 0, rat = RatType.NR, role = ConnectionRole.SECONDARY_SERVING, mcc = "310", mnc = "260", arfcn = 505000, pci = 120, dbm = -84),
                    sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.PRIMARY_SERVING, mcc = "310", mnc = "260", arfcn = 66786, pci = 509, dbm = -88),
                    sampleObs(slot = 0, rat = RatType.LTE, role = ConnectionRole.PRIMARY_SERVING, mcc = "310", mnc = "260", arfcn = 900, pci = 509, dbm = -95)
                )
            )
        )
        assertEquals(4, pins.size)
        assertEquals(com.example.purerfscanner.ui.PinRole.NEIGHBOR, pins[0].role)
        assertFalse(pins[0].isConnected)
        assertEquals(com.example.purerfscanner.ui.PinRole.SECONDARY_SERVING, pins[1].role)
        assertEquals(com.example.purerfscanner.ui.PinRole.SECONDARY_SERVING, pins[2].role)
        assertEquals(com.example.purerfscanner.ui.PinRole.PRIMARY_SERVING, pins[3].role)
        assertTrue(pins[3].isConnected)
        assertEquals(com.example.purerfscanner.ui.RfColors.forCarrier(CarrierGroup.TMOBILE), pins[3].lineColor)

        // PLMN owner formatting preserves physical RAN grouping while showing HNI registrant
        assertEquals("312-190 (T-Mobile)", PlmnRegistry.formatWithOwner("312-190"))
        assertEquals("310-830 (T-Mobile)", PlmnRegistry.formatWithOwner("310-830"))
        assertEquals("316-100 (Starlink)", PlmnRegistry.formatWithOwner("316-100"))
        assertEquals("313-100 (FirstNet)", PlmnRegistry.formatWithOwner("313-100"))
        assertEquals("311-480 (Verizon)", PlmnRegistry.formatWithOwner("311-480"))

        val starlink312 = engine.processScanBatch(
            listOf(sampleObs(mcc = "312", mnc = "190", arfcn = 8665, pci = 121, isNtn = true, ntTech = AndroidNtRadioTechnology.EMTC_NTN))
        ).single()
        assertEquals("Starlink", starlink312.inference.headlineCarrier)
        assertEquals(
            "Broadcast SIB1 PLMN 312-190 (T-Mobile) operates on Starlink satellite RAN (eMTC-NTN).",
            starlink312.inference.reasoning
        )
        val rows312 = com.example.purerfscanner.ui.buildTelemetryRows(starlink312)
        assertTrue(rows312.contains("SIB1 PLMN" to "312-190 (T-Mobile)"))
        assertTrue(rows312.contains("NTN Tech" to "eMTC-NTN"))

        // Own-RAN PLMN descriptions never stutter "(T-Mobile) -> T-Mobile" or emit ASCII "->" arrows
        val tmo311490 = engine.processScanBatch(
            listOf(sampleObs(mcc = "311", mnc = "490", additionalPlmns = listOf("310-260"), arfcn = 519000, rat = RatType.NR))
        ).single()
        assertEquals(
            "Confirmed T-Mobile from broadcast SIB1 PLMN 311-490, also broadcasting 310-260.",
            tmo311490.inference.reasoning
        )
        assertFalse(tmo311490.inference.reasoning.contains("->"))

        val n71Excl = engine.inferSingleCell(sampleObs(rat = RatType.NR, arfcn = 126400))
        assertFalse(n71Excl.reasoning.contains("(Block"))
        assertFalse(n71Excl.reasoning.contains("->"))

        // Transparent LOW / MID / HI spectrum timeline sections partition [0, 1] at 1 GHz and 24 GHz
        val sections = com.example.purerfscanner.ui.buildSpectrumTierSections()
        assertEquals(listOf("LOW", "MID", "HI"), sections.map { it.label })
        assertEquals(0f, sections[0].startFrac, 1e-5f)
        assertEquals(1f, sections[2].endFrac, 1e-5f)
        assertEquals(1.0, sections.sumOf { it.widthFrac.toDouble() }, 1e-5)
        assertTrue(com.example.purerfscanner.ui.freqToXFraction(751.0) in sections[0].startFrac..sections[0].endFrac)
        assertTrue(com.example.purerfscanner.ui.freqToXFraction(2540.0) in sections[1].startFrac..sections[1].endFrac)
        assertTrue(com.example.purerfscanner.ui.freqToXFraction(28000.0) in sections[2].startFrac..sections[2].endFrac)

        // Broadcast MVNO / Cable CBRS PLMNs preserve MVNO owner names and merge RIL additionalPlmns onto live cells
        assertEquals("313-380 (Spectrum Mobile)", PlmnRegistry.formatWithOwner("313-380"))
        assertEquals("312-590 (Xfinity Mobile)", PlmnRegistry.formatWithOwner("312-590"))
        assertEquals("312-580 (Google Fi)", PlmnRegistry.formatWithOwner("312-580"))
        assertEquals("313-390 (Optimum Mobile)", PlmnRegistry.formatWithOwner("313-390"))
        assertEquals("314-990 (Mint Mobile)", PlmnRegistry.formatWithOwner("314-990", "Mint Mobile"))
        assertEquals(CarrierGroup.TMOBILE, PlmnRegistry.resolve("314-990", "Mint Mobile")?.group)

        val liveServingNoExtra = sampleObs(
            slot = 0, rat = RatType.NR, role = ConnectionRole.PRIMARY_SERVING,
            regNetPlmn = "310-260", mcc = "310", mnc = "260", arfcn = 519000, pci = 509, dbm = -79
        )
        val rilSameSectorWithMvno = sampleObs(
            slot = 0, rat = RatType.NR, role = ConnectionRole.NEIGHBOR,
            mcc = "310", mnc = "260", additionalPlmns = listOf("312-580", "313-390"),
            arfcn = 519000, pci = 509, dbm = -80, fromRil = true
        )
        val fusedMvno = ObservationFusion.fuseAndResolve(
            subscriptions = listOf(SimSubscriptionSnapshot(1, 0, "T-Mobile", "310-260", "310-260", "T-Mobile", "5G SA")),
            liveObservations = listOf(liveServingNoExtra),
            rilObservations = listOf(rilSameSectorWithMvno),
            operatorObservations = emptyList(),
            physicalChannels = emptyList(),
            engine = engine,
            scannedAtEpochMs = 1_700_000_000_000L
        ).single()
        assertEquals(listOf("312-580", "313-390"), fusedMvno.inference.mocnPlmns)
        assertTrue(fusedMvno.inference.reasoning.contains("312-580 (Google Fi)"))
        assertTrue(fusedMvno.inference.reasoning.contains("313-390 (Optimum Mobile)"))

        // Dual-SIM device-wide CellInfo partitioning: uncamped Manual SIM 1 (T-Mobile) never steals
        // SIM 2's (Verizon) serving LTE B13 cell, preventing duplicate PRIMARY B13 cards
        val sim1UncampedTmo = com.example.purerfscanner.rf.SimSlotProfile(
            subscriptionId = 3,
            slotIndex = 0,
            carrierDisplayName = "T-Mobile",
            isWwanRegistered = false,
            simPlmn = "310-240",
            netPlmn = null,
            simGroup = CarrierGroup.TMOBILE,
            netGroup = null,
            isManualSelection = true,
            has5gOrNrData = false,
            allowedRats = RatType.entries.toSet()
        )
        val sim2CampedVzw = com.example.purerfscanner.rf.SimSlotProfile(
            subscriptionId = 4,
            slotIndex = 1,
            carrierDisplayName = "Verizon",
            isWwanRegistered = true,
            simPlmn = "311-480",
            netPlmn = "311-480",
            simGroup = CarrierGroup.VERIZON,
            netGroup = CarrierGroup.VERIZON,
            isManualSelection = false,
            has5gOrNrData = true,
            allowedRats = RatType.entries.toSet(),
            registeredSectors = setOf(com.example.purerfscanner.model.SectorKey(RatType.LTE, 5230, 53))
        )
        val vzwPrimaryB13 = sampleObs(
            slot = 0, rat = RatType.LTE, role = ConnectionRole.PRIMARY_SERVING,
            mcc = "311", mnc = "480", arfcn = 5230, pci = 53, dbm = -116
        )
        val vzwNeighborN5 = sampleObs(
            slot = 0, rat = RatType.NR, role = ConnectionRole.NEIGHBOR,
            mcc = "311", mnc = "480", arfcn = 176300, pci = 53, dbm = -122
        )
        val dedupedDevicePool = com.example.purerfscanner.rf.DualSimCellAttributor.deduplicateDeviceObservations(
            listOf(vzwPrimaryB13, vzwPrimaryB13.copy(simSlotIndex = 1), vzwNeighborN5)
        )
        assertEquals(2, dedupedDevicePool.size)
        val attributed = com.example.purerfscanner.rf.DualSimCellAttributor.attributeToSimSlots(
            dedupedPool = dedupedDevicePool,
            profiles = listOf(sim1UncampedTmo, sim2CampedVzw)
        )
        assertEquals(0, attributed.getValue(3).count { it.isServingOrRegistered })
        assertEquals(1, attributed.getValue(4).count { it.isServingOrRegistered })
        assertEquals(1, attributed.getValue(4).single { it.isServingOrRegistered }.simSlotIndex)

        // Cross-slot RIL deduplication & bandless 5G [PLMN] stub suppression + null-dBm sort overflow check
        val rilDupVzwB13OnSlot0 = sampleObs(
            slot = 0, rat = RatType.LTE, role = ConnectionRole.NEIGHBOR,
            mcc = "311", mnc = "480", arfcn = 5230, pci = 53, dbm = -117, fromRil = true
        )
        val rilTmoRealB2 = sampleObs(
            slot = 0, rat = RatType.LTE, role = ConnectionRole.NEIGHBOR,
            mcc = "310", mnc = "260", arfcn = 925, pci = 386, dbm = -129, fromRil = true
        )
        val rilTmoBandlessStub = sampleObs(
            slot = 0, rat = RatType.NR, role = ConnectionRole.NEIGHBOR,
            mcc = "310", mnc = "260", arfcn = null, pci = null, dbm = null, fromRil = true
        )
        val dualSubs = listOf(
            SimSubscriptionSnapshot(3, 0, "T-Mobile", "310-240", null, "T-Mobile", "No Service", NetworkSelectionState.MANUAL, 0, 0),
            SimSubscriptionSnapshot(4, 1, "Verizon", "311-480", "311-480", "Verizon", "5G", NetworkSelectionState.AUTO, 1, 1)
        )
        val dualFused = ObservationFusion.fuseAndResolve(
            subscriptions = dualSubs,
            liveObservations = attributed.values.flatten(),
            rilObservations = listOf(rilDupVzwB13OnSlot0, rilTmoRealB2, rilTmoBandlessStub),
            operatorObservations = emptyList(),
            physicalChannels = emptyList(),
            engine = engine,
            scannedAtEpochMs = 1_700_000_000_000L
        )
        // Only ONE Verizon B13 cell (SIM 2's live PCell), and T-Mobile's bandless 5G [PLMN] stub is suppressed
        assertEquals(1, dualFused.count { it.raw.arfcn == 5230 })
        assertEquals(1, dualFused.single { it.raw.arfcn == 5230 }.raw.simSlotIndex)
        assertFalse(dualFused.any { it.inference.primaryGroup == CarrierGroup.TMOBILE && it.raw.arfcn == null })

        // Even when a null-dBm cell exists alongside a -129 dBm cell, -129 dBm sorts FIRST (no -Int.MIN_VALUE overflow)
        val nullDbmGroup = groupAndSortAntennae(
            engine.processScanBatch(listOf(rilTmoBandlessStub, rilTmoRealB2))
        ).single()
        assertEquals(-129, nullDbmGroup.cells.first().raw.primaryDbm)
        assertEquals(null, nullDbmGroup.cells.last().raw.primaryDbm)

        // When Shizuku RIL is READY, stale unlabelled getAllCellInfo() neighbors for unconnected carriers
        // (e.g. cached Verizon n77 echoes after Clear or at t=0s of Scan All Now) are dropped completely
        val staleBasebandVzwNeighbor = sampleObs(
            slot = 0, rat = RatType.NR, role = ConnectionRole.NEIGHBOR,
            arfcn = 653952, pci = 774, dbm = -81, fromRil = false
        )
        val liveTmoPrimary = sampleObs(
            slot = 0, rat = RatType.NR, role = ConnectionRole.PRIMARY_SERVING,
            regNetPlmn = "310-260", mcc = "310", mnc = "260", arfcn = 507870, pci = 411, dbm = -75
        )
        val afterClearFused = ObservationFusion.fuseAndResolve(
            subscriptions = listOf(SimSubscriptionSnapshot(3, 0, "T-Mobile", "310-240", "310-260", "T-Mobile", "5GUC")),
            liveObservations = listOf(liveTmoPrimary, staleBasebandVzwNeighbor),
            rilObservations = emptyList(),
            operatorObservations = emptyList(),
            physicalChannels = emptyList(),
            engine = engine,
            scannedAtEpochMs = 1_700_000_000_000L,
            shizukuRilReady = true
        )
        assertEquals(1, afterClearFused.size)
        assertEquals(507870, afterClearFused.single().raw.arfcn)
    }
}
