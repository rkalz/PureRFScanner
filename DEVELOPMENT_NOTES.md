# Development Notes — Issues, Root Causes & Fixes

This document records the major RF, UI, lifecycle, and Shizuku RIL issues identified during development of **Pure-RF Infrastructure & Android NTN Scanner** (`v1.0` – `v2.9.5`), why each occurred, and how it was resolved.

---

### 0. `StepAdv` Result-Flush Harvesting, Single-Band `B66`/`B12` Split, Stale Neighbor Purge & Faster DAG (`v2.9.5`)
- **Symptoms Observed in Field Traces (`Sweeps #1757 & #116`):**
  1. Unlabelled `getAllCellInfo()` Verizon `n77`/`n5` neighbor echoes survived **Clear** and popped up immediately at `t = 0s` during Phase 1 `1 · NTN` via uncleared Tier-2 session channel cache entries (`Cached Channels: 32`).
  2. `StepAdv[LTE_TMO_CH](7s)` logged `IgnMsg(what=1,id=3014!=act=-1)`, discarding the modem's final flushed `CALLBACK_SCAN_RESULTS` bundle triggered by `stopNetworkScan()`.
  3. Multi-band `LTE_AWS_CH` (`B66,12`) and overlapping `LTE_AWS12` (`B66,4,12`) both short-circuited in `~350ms` with `0` cells while camped on 5G SA, and `NR_CBRS` (`n48,n78` `12s`, already covered inside `n77` `3300–4200 MHz`) + `LTE_USX` (`B26/29/7/38`) pushed total sweep time to `119s`.
- **Fixes:**
  - **Session Cache Reset & Shizuku Neighbor Gating (`PureRfViewModel`, `ObservationFusion`):** Both **Clear** and **Scan All Now** now flush `inferenceEngine.clearSessionCache()`, and when Shizuku RIL is `READY`, `ObservationFusion` restricts live `getAllCellInfo()` strictly to active **serving** cells across all carriers so neighbor towers only appear when freshly discovered by RIL.
  - **Late-Flush Callback Harvesting (`RilSweepRunner`):** Tracked `generationScanStages` (`scanId -> RilStage`) for the active `sweepGeneration` so `what=1`/`what=4` cell payloads flushed after `StepAdv` calls `stopNetworkScan()` are harvested (`FlushCb1[...]`) while still ignoring late `what=2`/`what=3` completion events.
  - **Single-Band `B66` + `B12` Channel Stages & Leaner 28-Stage DAG (`ril_stages.tsv`):** Split `p1_lte_aws_ch` into single-band `p1_lte_b66_ch` (`7s`, 19 ch `66486..67086`, `B66`-only fallback) and `p1_lte_b12_ch` (`5s`, 6 ch `5035..5145`, `B12`-only fallback), removed the duplicate `n48,n78` pass (keeping `n48` strictly as `onErrorId` fallback for `n77`), and trimmed ~30s of redundant re-sweeps.

---

### 0. Dual-SIM Device-Wide `CellInfo` Partitioning, `PLMN` Sort Overflow & Card Layout Fixes (`v2.9.4`)
- **Symptoms Observed Upon Activating Dual-SIM (T-Mobile SIM 1 Manual/Uncamped + Verizon SIM 2 Auto/`B13`):**
  1. Two identical `◆ LTE B13 Low PRIMARY` cards (`SIM 1+2 · Primary (PCell)`) appeared under `Verizon CONNECTED`, and uncamped SIM 1 (`net = —`) falsely reported `5G NSA` and `1S/1N`.
  2. Narrow Dual-SIM cards wrapped `"311-480 (Verizon) · 1S/1N"` mid-token (`1S/\n1N`), creating uneven card heights.
  3. Under `T-Mobile`, a bandless `5G [PLMN]` stub (`primaryDbm == null`) sorted **first** ahead of real `-129 dBm` cells.
- **Root Causes:**
  1. In AOSP (`PhoneInterfaceManager.getAllCellInfo`), `TelephonyManager.createForSubscriptionId(subId).allCellInfo` queries **all** `Phone` instances on the device and returns the combined cell list from both SIM slots—cloning SIM 2's Verizon `LTE B13` primary cell onto SIM 1.
  2. `ObservationFusion` keyed live-vs-RIL deduplication on `SimSectorKey` (including `simSlotIndex`), allowing a RIL scan on SIM 1 to duplicate SIM 2's sector, and retained bandless `arfcn == null` RIL callbacks even when real frequency-resolved cells existed for that carrier.
  3. `AntennaGrouping` sorted signal descending via `-(primaryDbm ?: Int.MIN_VALUE)`, where `-Int.MIN_VALUE` overflowed in 32-bit two's-complement back to `Int.MIN_VALUE` (`-2147483648 < +129`), placing `null`-dBm `PLMN` stubs ahead of real `-64..-129 dBm` towers.
- **Fixes:**
  - Added `DualSimCellAttributor` (`DualSimCellScanner`) to fetch the device-wide `CellInfo` pool once, check per-SIM WWAN registration (`ServiceState` + `NetworkRegistrationInfo.cellIdentity`), attribute serving cells strictly to the registered SIM(s) that own them, and label unregistered SIMs `No Service` / `Searching` (`0S`, `SIM 310-240`).
  - Updated `ObservationFusion` to deduplicate RIL against live cells by physical `(SectorKey, PLMN)` across slots and drop bandless `arfcn == null` stubs when real band cells exist for that carrier.
  - Replaced `Int.MIN_VALUE` negation in `AntennaGrouping` with `MISSING_DBM_SORT_FLOOR = -9999`, redesigned `DualSimSplitRow` (`SimStatusCards`) with `IntrinsicSize.Max` equal-height cards and non-wrapping bottom `1S/1N` counts, and preferred the `MANUAL` SIM for Shizuku RIL sweeps in `PureRfViewModel`.

---

### 0. Status-Bar Branding Match on Bars + `5G SA` / `5G NSA` / `LTE*` in Expanded Details (`v2.9.3`)
- **Symptom:** On retail Android 13–17 `user` builds (`Build.IS_DEBUGGABLE == false`), `NetworkRegistrationInfo.toString()` redacts `mNrState` to `nrState=****`, so `LTE*` missed while SystemUI displayed `5G` over a lone `LTE B66` anchor—and showing `LTE*` on the surface bar diverged from the phone's status-bar branding.
- **Fix:** Registered per-subscription `TelephonyCallback.DisplayInfoListener` trackers in `DualSimCellScanner` (`TelephonyDisplayInfo.getOverrideNetworkType()`) and split surface branding (`resolveCarrierBrandingLabel` -> `5GUC`, `5GUW`, `5G+`, `5G`, `5GE`, `LTE+`, `LTE`) from underlying radio architecture (`resolveServingRadioMode` -> `5G SA`, `5G NSA`, `LTE*`, `LTE`). SIM cards and primary/serving band bars now match the phone's status-bar branding, while expanded cell details include a dedicated **`RADIO MODE`** row (`5G SA`, `5G NSA (LTE Anchor)` / `5G NSA (NR Carrier)`, `LTE* (5G ULI · No NR)`, `LTE (5GE Branding)`, `LTE`) and explanatory callout.

---

### 0. Transparent `LOW` / `MID` / `HI` Graph Sections & Broadcast MVNO PLMNs (`v2.9.2`)
- **Spectrum Tier Sections (`SpectrumBandTimeline`):** Added proportional logarithmic `LOW` (`< 1 GHz`), `MID` (`1–24 GHz`), and `HI` (`24+ GHz` FR2 mmWave) transparent watermark sections and dashed `1 GHz` / `24 GHz` boundary dividers behind active sweep bars and carrier stems/markers.
- **Broadcast MVNO & Cable CBRS PLMNs (`plmns.tsv`, `alpha_aliases.tsv`, `PlmnRegistry`, `ObservationFusion`, `TelemetryPrimitives`):** Added explicit `plmnOwner` mappings for US MVNOs, Cable CBRS offload networks, and MOCN overlays (`Xfinity Mobile`, `Spectrum Mobile`, `Cox Mobile`, `Google Fi`, `Optimum Mobile`, `Cricket`, `Metro`, `Boost`, `Boost / Dish`, `UScellular`, `Helium Mobile`, `TracFone`, `FirstNet`), replaced `IGNORE_MVNO` stripping with `MVNO_HOST` rules so uncataloged MVNO PLMNs retain their MVNO brand name, and merged RIL-decoded `additionalPlmns` onto live serving cells in `ObservationFusion`.

---

### 0. Cleaned-Up Expanded Telemetry & Inference Descriptions (`v2.9.1`)
- **Symptom:** Expanded cell cards rendered redundant arrow strings such as `"SIB1 PLMN 311-490 (T-Mobile) -> T-Mobile."` (repeating the owner name after `PlmnRegistry.formatWithOwner()` was introduced), raw Android SDK constant names (`NT_RADIO_TECHNOLOGY_EMTC_NTN`), nested parentheses on 600 MHz `B71`/`n71` spectrum notes, and debug-style `->` arrows in Tier 4 heuristics.
- **Fix:** Rewrote Tier 1–5 reasoning builders (`PureRfInferenceEngine`, `RfHeuristics`, `us_spectrum_rules.tsv`) into natural, non-redundant prose (`"Confirmed T-Mobile from broadcast SIB1 PLMN 311-490."` when owner matches RAN vs. `"Broadcast SIB1 PLMN 312-190 (T-Mobile) operates on Starlink satellite RAN (eMTC-NTN)."` when an HNI radiates over another RAN), fixed `SIM 1 (SIM 1 reg)` cache stutters and 600 MHz nested parentheses, and replaced raw `ConnectionRole` / NTN enum constants in the expanded grid with human-readable labels (`Primary (PCell)`, `Secondary (SCell)`, `eMTC-NTN`, `Poor (1/4)`).

---

### 0. Phase 4 Pinpoint US Block-Center EARFCN Probes Under Strong 5G SA (`v2.9.0`)
- **Symptom:** In areas with strong 5G SA coverage, terrestrial LTE cells frequently did not appear at all during Phase 4 (`4 · LTE`), even though Phase 1 Starlink LTE (`EARFCN 8665`) succeeded and Phase 4 spent `68s` sweeping `B13/14/17/30/5/48`, `B2`, `B66/4/12`, `B71/25`, and `B41`.
- **Root Cause:** While `RRC_CONNECTED` on strong 5G SA, live `getAllCellInfo()` suppresses inter-RAT LTE measurements via `s-NonIntraSearch`, and RIL `NetworkScan` throttles `NR -> LTE` retuning gaps—causing full-band blind rasters (~5,200 100 kHz EARFCN steps) to hit the `12–18s` stage dwell cutoff before flushing results, whereas Phase 1 Starlink tuned directly to 5 explicit EARFCNs and finished in ~1–2s.
- **Fix:** Added 4 pinpoint Phase 4 stages (`p1_lte_av_ch` `8s`, `p1_lte_pcs_ch` `7s`, `p1_lte_aws_ch` `8s`, `p1_lte_tmo_ch` `7s` — `30s` total across 87 exact US FCC block-center EARFCNs, cutting **38s** off every sweep while wiring `onErrorId` to the full-band fallback stages) and partitioned multi-band channel lists into per-band `RadioAccessSpecifier`s (`<= 8` specifiers, `<= 32` channels per request).

---

### 0a. PLMN Owner Attribution Next to Broadcast Codes (`v2.8.9`)
- **Change:** Added an explicit `plmnOwner` column to `plmns.tsv` and `PlmnRegistry.formatWithOwner()` so every displayed PLMN code renders its registered HNI owner alongside the numeric code—e.g., **`312-190 (T-Mobile)`** and **`310-830 (T-Mobile)`** on **Starlink** Direct-to-Cell beams, **`316-100 (Starlink)`** on Starlink's own HNI, **`313-100 (FirstNet)`** and **`313-340 (Dish)`** on AT&T RAN—across `SIB1 PLMN`, `Extra PLMNs`, SIM cards, RIL diagnostics, and exported reports while keeping physical RAN grouping unchanged.

---

### 0a. Distinct `PCell` (`◆`) vs. `SCell` (`●`) Solid Green Markers (`v2.8.6` – `v2.8.8`)
- **Change:** Differentiated primary (`PCell`) and secondary (`SCell` — CA / EN-DC / NR-DC) serving icons on both `SpectrumBandTimeline` and `AntennaTelemetryRow` cards: **`PCell`** renders as a **solid green diamond (`◆`, `AccentMint`)** while **`SCell`** renders as a **solid green circle (`●`, `AccentMint`)** (matching neighbor cells' solid circle silhouette while using connected green) atop its carrier-colored stem and at the leading edge of secondary serving band cards. `PureRfInferenceEngine` also normalizes at most one `PRIMARY_SERVING` cell per SIM slot so modems that omit `CONNECTION_PRIMARY_SERVING` never render duplicate `PCell` markers.

---

### 0a. Band-Locked Multi-Window Spectrum Sweep Bars & Green-Tipped Connected Pins (`v2.8.5`)
- **Range-Locked Sweep Windows (`SpectrumBandTimeline`, `RilSweepCatalog`, `SpectrumMath`):** Instead of sweeping one cursor endlessly across the entire `600 MHz – 39 GHz` bar regardless of what the modem is probing, `RilStage.downlinkMhzRanges()` maps each active stage's 3GPP channels/bands from `eutra_bands.tsv` and `nr_bands.tsv` into exact logarithmic x-axis windows via `computeSweepWindows()`. Narrow bands/channels expand to a visible `5.5%` minimum window width, contiguous bands merge before exaggeration, and disjoint multi-band stages (such as `n71 + n25`, `n255 + n256`, `B13/14/17/5 + B30 + B48`, and `n258/n261 + n260`) render **2–3 simultaneous synchronized sweep bars** strictly inside the active spectrum slices.
- **Connected Pin Green Dot:** Connected serving pins (`isServingOrRegistered`) on `SpectrumBandTimeline` now keep their carrier-colored vertical stem, draw on top of neighbor pins, and render a vibrant green dot (`RfColors.AccentMint` with a dark `BgDeep` collar) at the top of the stem.

---

### 0a. Manual-Only Background Scan Completion, Local Notifications & Wording Cleanup (`v2.8.4`)
- **Background Manual Sweeps (`BackgroundScanPolicy`, `RfSweepForegroundService`, `PureRfViewModel`):** Single-shot manual scans (`!continuousScanEnabled`) initiated in the foreground now promote a location-typed Foreground Service during `MainActivity.onPause()`, display a silent live progress notification (`Phase X/5 · <Stage> · Ys left`) with a **Stop** button, automatically tear down the foreground service as soon as Phase 5 finishes, and post a high-priority local completion notification summarizing the discovered towers/operators (opening `singleTop` `MainActivity` directly to the results). **Continuous Mode** (`continuousScanEnabled == true`) is strictly blocked from running in the background and pauses immediately on `onStop()`.
- **Removed "Air-Gapped" Wording:** Replaced inaccurate "air-gapped" / "zero-network" phrasing across `RfReportFormatter`, `InstrumentTopBar`, `SimStatusCards`, `AndroidManifest.xml`, and `README.md` with accurate "zero-internet / no `INTERNET` permission" terminology (since the handset itself is attached to public cellular networks).

---

### 0a. Compact `LTE*` Badge with Expanded `5G ULI` Telemetry (`v2.8.3`)
- **Change:** Replaced the wordy `LTE (5G ULI)` label with **`LTE*`** on both the SIM card and the primary serving LTE anchor row whenever `ServiceState` advertises `SIB2` `upperLayerIndication-r15` (`nrState=NOT_RESTRICTED` / `RESTRICTED`) with no active 5G NR carrier, moving the `5G ULI` details (`SIB2 Idle (No NR)` + footnote) into the expanded antenna view.

---

### 0a. OS Preferred Network Type RAT Filtering & Per-Band Scan Countdown (`v2.8.2`)
- **Symptom:** Even when a SIM's Android OS "Preferred network type" was explicitly set to **LTE** (disabling 5G NR), the Shizuku RIL sweep still spent ~35–40s scanning 13 `NGRAN` 5G NR stages across Phases 1–3 and Phase 5, and the scan console did not display how many seconds remained on the active band stage.
- **Root Cause:** On Android 14–17, `TelephonyManager.getAllowedNetworkTypesForReason(REASON_USER)` requires `READ_PRIVILEGED_PHONE_STATE` and throws `SecurityException` in unprivileged apps while SIM preferences live in `TelephonyDatabase` rather than legacy `Settings.Global`, and `RilSweepCatalog` walked `ril_stages.tsv` unconditionally without checking enabled RATs or publishing per-stage deadlines over `RilIpcCodec`.
- **Fix:**
  - Added `PreferredNetworkFilter` (`bitmaskToAllowedRats`, `legacyModeToAllowedRats`, `queryUnprivilegedAllowedRats`) plus `UID 2000` `TelephonyBinderBridge.queryAllowedRatsByActiveSub` (`ITelephony.getAllowedNetworkTypesForReason` for `REASON_USER` & `REASON_CARRIER` with `getAllowedNetworkTypesBitmask`, `getPreferredNetworkType`, and `settings get global` fallbacks), transmitted back over `RilIpcCodec`.
  - Updated `RilSweepCatalog.firstEnabledStage` / `nextEnabledStage` and `RilSweepRunner` to skip disabled RAT stages and prune disabled RAT cells, updated `DualSimCellScanner` and `ObservationFusion` to filter disabled RAT observations, dimmed skipped phases in `PhaseSegmentBar` and hid disabled RAT filter pills in `FilterBarSection`, and lowered `RIL_POLL_INTERVAL_MS` to `1000L` to drive a live `Xs` countdown `TagChip` directly beside the active band description in `SpectrumSweepConsole`.

---

### 0b. Field-Discovered Starlink `312-190` Text-to-911 PLMN, `Starlink` Rename & `5G ULI` Detection (`v2.8.1`)
- **Symptom:** A live Shizuku RIL sweep detected both `SpaceX Starlink` (`310-830`, `-119 dBm`) and an `Unknown` LTE B25 cell on the exact same `EARFCN 8665` (`1992.5 MHz` PCS Block G, `PCI 121`, `TAC 55603`, `-119 dBm`) broadcasting SIB1 PLMN `312-190`; the expanded `QUALITY` grid cell truncated `SINR` (`RSRQ -11 dB · SINR 1 ...`); and Android's status bar sometimes displayed `5G` while camped purely on T-Mobile LTE.
- **Root Cause:** Starlink Direct-to-Cell beams broadcast `312-190` (`T-Mobile TXT911` / off-grid Text-to-911 emergency satellite service, provisioned as `312190=[3]` `EMTC_NTN` in Android carrier config) alongside `310-830` (`T-Satellite`), and `312-190` / `316-100` (`Starlink Mobile, LLC`) were missing from `plmns.tsv`. On terrestrial LTE, T-Mobile LTE anchors broadcast 3GPP `SIB2` `upperLayerIndication-r15` (`nrState=NOT_RESTRICTED`), causing Android's status bar to show `5G` even with zero active NR carrier.
- **Fix:** Renamed `SpaceX Starlink` (`SPACEX_STARLINK`) to `Starlink` (`STARLINK`), added `312-190` and `316-100` to `Starlink` (plus `316-070` to `AST SpaceMobile`) in `plmns.tsv`, shortened dual-metric `Quality` formatting to `RSRQ -11 · SINR 1 dB`, and upgraded `CellInfoMapper.resolveSimDataRatLabel()` to distinguish `5G SA`, `5G NSA`, `LTE (5G ULI)`, and `LTE` on SIM cards.

---

### 0b. Modular Architecture Refactor, TSV Catalogs & Demo Removal (`v2.8.0`)
- **Symptom:** Core classes had grown into 550–1,586-line monoliths (`PrivilegedRfUserService`, `PureRfScreen`, `DualSimCellScanner`, `SpectrumMath`, `PureRfInferenceEngine`, `PureRfViewModel`), static RF/PLMN/RIL tables were hardcoded inline in Kotlin logic, status/reasoning copy was overly wordy (including raw RIL trace tails appended onto the main console status), idle infinite animations ran continuously, and synthetic Demo mode added unused UI/state overhead.
- **Fix:**
  - Externalized PLMN, alpha-alias, E-UTRA, NR, US spectrum, and 25-stage 5-phase RIL DAG tables into `app/src/main/resources/rf/*.tsv` (`-keepdirectories rf/**`), loaded via pure-Kotlin `RfResourceTables`.
  - Split `shizuku/`, `rf/`, and `ui/` into single-responsibility modules (<400 lines each), extracted unit-tested `ObservationFusion` and `RilIpcCodec`, separated RIL trace diagnostics from console status copy, gated infinite sweep animations on `isSweeping`, shut down executors on teardown, and removed Demo mode completely.

---

### 1. Shizuku RIL Sweep Cells Showing Connected Borders (`v2.7.29`, `1db4acb`)
- **Symptom:** Every T-Mobile 5G band discovered during a Shizuku RIL sweep rendered with the active connected border and green serving dot, even when tools like LTE Discovery showed the modem was only connected to a single tower/carrier.
- **Root Cause:** Android's `NetworkScan` (RIL) populates `CellInfo.isRegistered = true` and `CONNECTION_PRIMARY_SERVING` on scanned cells that match the SIM's registered PLMN (`310-260`). `DualSimCellScanner.mapCellInfo()` was copying those flags verbatim onto RIL sweep results, and `PureRfInferenceEngine` could also promote uncertain cells to `SECONDARY_SERVING`.
- **Fix:**
  - `DualSimCellScanner.mapCellInfo()` now forces `isRegistered = false` and `connectionRole = ConnectionRole.NEIGHBOR` whenever `fromShizukuRil = true`, leaving live `getAllCellInfo()` as the sole source of truth for active serving connections.
  - `PureRfInferenceEngine.processScanBatch()` skips secondary promotion when `obs.isFromShizukuRilScan` is `true`.

---

### 2. Inconsistent `SECONDARY` Badges vs. Unified Serving Borders (`v2.7.28`, `0e13bd7`)
- **Symptom:** Certain secondary serving cells and assumed uncertain secondaries had inconsistent `SECONDARY` chips depending on `connectionRole` and tier.
- **Root Cause:** `PureRfScreen.kt` checked `raw.connectionRole == ConnectionRole.SECONDARY_SERVING`, which missed extra `PRIMARY_SERVING`/`isRegistered` cells and added visual noise compared to a clean border distinction.
- **Fix:** Removed the `SECONDARY` `TagChip` from `AntennaTelemetryRow` in `PureRfScreen.kt`. Only the primary serving cell displays `PRIMARY`; both certain and uncertain secondaries (`connectionRole != NEIGHBOR || isRegistered`) share the same elevated card surface and carrier-colored border.

---

### 3. Background/Close Sweep Drain & Unlabelled `n66` "Uncertain" Cells (`v2.7.27`, `9c4bcf6`)
- **Symptom:**
  1. Switching to another app or closing Pure-RF left the Shizuku UID 2000 hardware `NetworkScan` running in the background.
  2. Hitting **Clear** (or running in live mode before RIL decoded SIB1) showed a T-Mobile `n41` primary cell alongside two separate `Uncertain` `n66` entries.
- **Root Cause:**
  1. `MainActivity` hooked `onPause()` (which fires on transient system/permission dialogs), `PureRfViewModel.onAppBackground()` was empty, and `onCleared()` did not stop the separate Shizuku `UserService` scan.
  2. Live `getAllCellInfo()` frequently omits `mcc`/`mnc` on secondary `n66` carriers and reports them as `NEIGHBOR`, causing `SpectrumMath` to classify them as `SHARED_CANDIDATES` (`CarrierGroup.MULTIPLE`, i.e., "Uncertain").
- **Fix:**
  - Moved the background trigger to `MainActivity.onStop()` gated by `!isChangingConfigurations`, cancelled polling and called `shizukuController.stopRilSweep()` in `onAppBackground()` and `onCleared()` (auto-resuming on foreground only if Continuous mode was enabled).
  - Added `assumePrimaryNetworkForUncertain()` in `PureRfInferenceEngine.kt` to group eligible `SHARED_CANDIDATES`/`UNRESOLVED_RF` live cells under the SIM's primary connected carrier as `SECONDARY_SERVING` while preserving their `T5 UNCERTAIN` badge in expanded details until RIL decodes SIB1.

---

### 4. Intra-Carrier Neighbor Bloat, `n2`/`n25` Duplicates & 5-Phase RIL (`v2.7.24`–`v2.7.26`)
- **Symptom:**
  1. Restoring all `getAllCellInfo()` neighbors flooded the connected carrier (T-Mobile) with cached, non-RIL neighbor entries.
  2. The same physical PCS 5G NR sector (`ARFCN 389070 / PCI 250`) appeared twice—once as an unlabelled `n2` from `getAllCellInfo()` and once as Tier 1 `n25` (`310-260`) from Shizuku RIL.
  3. The original 3-phase progress bar spent most of the ~50s sweep stuck in Phase 1.
- **Root Cause:**
  1. Unlabelled `n2` vs. SIB1-decoded `n25` had different `primaryPlmn` values (`null` vs. `"310-260"`), bypassing exact-PLMN deduplication.
  2. `n41` + `n71/n25`, `B2` + `B66/B12`, and `B71/B25` + `B41` were bundled into single long stages inside a 3-phase UI.
- **Fix:**
  - Refactored `PrivilegedRfUserService.buildUnifiedAllSpectrumDag()`, `ShizukuController.kt`, and `PureRfScreen.kt` into 5 balanced phases: `1 · NTN`, `2 · 5G Sub3`, `3 · 5G C-Bnd`, `4 · LTE`, `5 · LAA/mmW` (`v2.7.25`, `4409b76`).
  - Split `LTE_TMO` into `LTE_71_25` and `LTE_B41`, and `NR_n41` / `LTE_B2` into dedicated stages (`2dc01e3`, `4409b76`).
  - Added `rilPhysWithPlmn` deduplication in `PureRfViewModel.executeLiveSnapshot()` so Tier 1 `BROADCAST_PLMN` RIL cells supersede unlabelled modem entries on the same `(simSlotIndex, rat, arfcn, pci)`.
  - Restored the `connectedGroups` neighbor filter in `v2.7.26` (`a2e255f`) so only live serving/registered cells plus Shizuku RIL discoveries are retained for connected networks.

---

### 5. Earlier RIL, Spectrum & UI Fixes (`v2.7.15`–`v2.7.23`)
- **International Band Mislabeling (`v2.7.20`, `436dc77`):** `TelephonyManager` occasionally reported US PCS/AWS/mmWave NR cells under overlapping international band numbers (`n1`, `n65`, `n257`, `n26`); `SpectrumMath.inferNrBand()` now normalizes these to US bands (`n2`/`n25`, `n66`, `n261`, etc.).
- **Span-Weighted Stage Dwell Times (`v2.7.21`–`v2.7.22`, `ea4b047`, `8860c88`):** Wide-span bands (`n77` 900 MHz, `n48/n78`, `LTE_AV`) received longer dwell budgets while duplicate band sweeps were removed.
- **Trace Truncation (`v2.7.23`, `e467c19`):** Expanded `rilTraceLog` capacity to `80` entries (`takeLast(60)` in diagnostics) so full multi-phase RIL traces remain inspectable in reports.
- **MOCN & `PRIMARY` Badge Cleanup (`v2.7.16`–`v2.7.18`):** Fixed false `RESTRICTED` flags on shared `B2/B66/B12` MOCN sectors, enforced a single `PRIMARY` badge per carrier group, and ultimately removed the noisy `RESTRICTED` badge.

---

### 6. Observed UI Behavior: Phase 5 (`5 · LAA/mmW`) Progress Bar
- **Observation:** During most sweeps, the `5 · LAA/mmW` bar rarely turns mint green while sweeping.
- **Reason:** When no 5 GHz LTE-LAA (`B46`) or FR2 mmWave (`n261/n260/n258`) cells are in range, the modem completes all Phase 5 stages in ~60 ms total—faster than the ViewModel's `1,500 ms` poll interval—jumping directly from Phase 4 to sweep completion.

---

### 7. RIL Trace Diagnostics & Cleared-State Partial Data
- **Benign `IgnMsg` Entries After `StepAdv`:** In Sweeps #36–#37, the RIL trace logged `IgnMsg(what=1/3, id=...!=act=-1)` immediately after `StepAdv[LTE_B41](12s)`. When `earlyAdvanceAfterSec` stops a stage early at 12s and resets `activeScanId = INVALID_SCAN_ID (-1)`, late `CALLBACK_SCAN_RESULTS (1)` and `CALLBACK_SCAN_COMPLETE (3)` IPC messages still arriving from the modem are safely discarded and recorded as `IgnMsg` rather than leaking into the next stage.
- **Cleared-State `n41` + `Uncertain` `n66` Entries:** Hitting **Clear** purges cached RIL SIB1 discoveries and falls back to live `getAllCellInfo()`, which omits `mcc`/`mnc` on secondary `n66` carriers until a new RIL `NetworkScan` decodes SIB1—the direct motivation for the `v2.7.27` primary-network assumption.

---

### 8. Build, Git & Remote-Tooling Gotchas
- **Gradle Requires Network Permission Even Offline:** Local Gradle builds fail with `Operation not permitted` when `RequiresNetworkAccess` is `false`, even with `--offline`, because Gradle's daemon/worker processes bind loopback sockets.
- **macOS Keychain `git push` Error:** Running `git push` from the sandboxed tool environment fails with `osxkeychain` error `-50`; commits are recorded locally and pushed from Terminal (`git push origin main`).
- **Mobile Network-Prompt Session Drop:** Responding to a `RequiresNetworkAccess: true` permission prompt on mobile closed the remote Mac tool session mid-call (`REMOTE_TOOL_EXECUTION_ERROR`) before it automatically re-established on subsequent turns.

---

### 9. Early Git Era Fixes (`v2.6.1` – `v2.7.14`)
- **On-Demand Sweeps, No Button Flicker & Hierarchy (`v2.6.1`–`v2.7.1`, `b421314`, `84112af`, `9495584`):** Removed the continuous 1 Hz `tickerJob` polling loop and `Live 1s` toggle in favor of on-demand sweeps on app launch / **Scan All Now** tap, removed the `enabled = !state.isScanning` toggle to stop **Scan All Now** from flickering during sweeps, and grouped antennae into a two-level collapsible MNO hierarchy sorted connected-first by signal with connected MNO dBm ratings.
- **Local Mac Build Repos (`7615262`):** Switched `settings.gradle.kts` / `build.gradle.kts` to standard Maven, Google, and Gradle repositories for local Mac builds.
- **Unified Scan Layout & Timeouts (`v2.7.2`–`v2.7.6`, `3f6d79b`–`6e3d563`):** Unified the scan section, collapsed antennae by default, cleared stale lists on scan, raised Phase 1 timeouts (`50–55s`), added targeted AT&T/Verizon US-band sweeps, added Continuous mode, undid PCI sector dedupe, and fixed the Phase 1 `StepAdv` double-launch race.
- **Carrier-Specific 5G/LTE Labels (`v2.7.7`–`v2.7.9`, `4d21cfc`–`c92696f`):** Added `5G+` / `5GUW` / `5G UC`, `5GE` / `4G LTE` / `LTE`, Low/Mid/High pills, and standardized spacing.
- **Matte Graphite Spectrum UI & Continuous In-Place Toggle (`v2.7.10`–`v2.7.14`, `a512587`–`5293082`):** Searched 5G NR before LTE, remade the UI as a matte graphite spectrum instrument (`600 MHz – 39 GHz` timeline + linear dBm meters), fixed Continuous mode resetting to Phase 1 (`setContinuousMode` in-place), ran NTN phases first, and added connected-carrier `getAllCellInfo()` neighbor filtering.

---

### 10. Pre-Git Era Fixes (`v1.0` – `v2.6.0`)
- **Initial Unprivileged Scanner (`v1.0`):** Built the Kotlin 2.0 + Jetpack Compose Dual-SIM RF scanner (`minSdk = 30`, `targetSdk = 35`) with zero `INTERNET` permission, zero GPS fix calls, and the initial 4-tier carrier inference pipeline (`BROADCAST_PLMN`, `CROSS_SIM_CACHE`, `SPECTRUM_EXCLUSIVE`, `SHARED_CANDIDATES`).
- **1 Hz Live Polling & Auto Network Select Diagnostics (`v1.2`, `versionCode 3`):** Added 1-second (`1 Hz`) live UI updates with non-blocking modem nudges and per-SIM `getNetworkSelectionMode()` diagnostics (`Restricted Scan` vs. `Right Scan Mode`) with a 1-tap `Network Select` shortcut.
- **Post-2026 Spectrum Consolidation & Tier 4 RF Heuristics (`v1.3`, `versionCode 4`):** Updated US spectrum ownership for UScellular, EchoStar/Dish, and T-Mobile divestitures/acquisitions (promoting `n77 DoD`, `600 MHz`, and `n70`/AWS-4) and added 5 `RF_HEURISTIC_LOCK` passes (exact PCI co-sector, 3GPP SSS 3-sector `floor(PCI/3)`, sub-block/C-Band Phase I splits, RAT/bandwidth fingerprints, and Dual-SIM SIB5 absence).
- **Shizuku `UID 2000` Hardware RIL & Starlink D2C (`v2.1`, `versionCode 6`):** Integrated Shizuku (`UID 2000`) `requestNetworkScan` sweeps with 3-pass single-RAT fallback to discover uncamped AT&T, Verizon, and CBRS towers while camped on Google Fi, added `isub`/`PhoneSwitcher` and `PhysicalChannelConfig` diagnostics, and added Starlink D2C (`310-830`, Band 25 G-Block + `n70`, `n255`) detection and probe mode.
- **MediaTek RIL Hardening & Strict NTN Badges (`v2.2`, `versionCode 7`):** Added a 5-stage `requestNetworkScan()` fallback cascade with non-null parameters and `ScanCallback.onError(...)` trace logging, hardened Android 17 `dumpsys` regexes (`parsePhysicalChannelsFromDumpsys()`), and locked `STARLINK D2C • NTN` badges strictly to real `isUsingNonTerrestrialNetwork()`, `310-830`, or `n70`/`n255` ARFCNs.
- **Silent Home-SIM Filter Bypass (`v2.3`, `versionCode 8`):** Self-granted `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `ACCESS_BACKGROUND_LOCATION`, and `FINE_LOCATION` AppOps to `com.android.shell` (`UID 2000`) to bypass `NetworkScanRequestTracker`'s silent `CALLBACK_RESTRICTED_SCAN_RESULTS` filter; fixed `opPackageName` attribution; added a fast single-RAT 8-band LTE pass.
- **Direct `ITelephony` / `ISub` Binder IPC (`v2.4`, `versionCode 9`):** Bypassed `ContextImpl` (which leaked `"android"` `UID 1000` and caused `NullScan#1..3` and `ActiveSubs=0`) using direct Binder calls to `phone` and `isub` with `callingPackage = "com.android.shell"`, plus AOSP-style wildcard specifiers and `ITelephony.getCellNetworkScanResults` fallback.
- **Unified Radar Sweep & ADB Key Fix (`v2.5.0`, `versionCode 10`):** Replaced manual scanner subset chips with a unified 3-phase sweep, added a 60 FPS radar scope + 3-phase progress bar, and fixed the Mac `adbkey` writable-path issue for Wireless Debugging.
- **Zero-Jank Off-Main-Thread Polling & MOCN Duplicate-Key Fix (`v2.5.1`):** Moved 1 Hz polling/inference to `Dispatchers.IO` and refreshed `dumpsys` asynchronously in the `UID 2000` daemon (eliminating ~600–800 ms UI pauses), fixed Compose duplicate-key resets when AT&T (`310-410`) and FirstNet (`313-100`) shared `(ARFCN, PCI, Cell ID)`, and tuned Phase 1 to skip the empty 4-RAT `2G/3G` wildcard on MediaTek M90.
- **Infrastructure-Only Filtering & AOSP NTN Constants (`v2.6.0`):** Mapped MVNOs/overlays (`FirstNet`, `Boost`, `Google Fi`, `Xfinity`, `Visible`) strictly to physical RAN owners, collapsed same-sector twin broadcasts, aligned labels with official `SatelliteManager` / `NtnSignalStrength` constants, and added Skylo NTN, AST SpaceMobile, and Elveo Mobile support.
