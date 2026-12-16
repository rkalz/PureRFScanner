# Development Notes — Issues, Root Causes & Fixes

This document records the major RF, UI, lifecycle, and Shizuku RIL issues identified during development of **Pure-RF Infrastructure & Android NTN Scanner** (`v2.7.10` – `v2.7.29`), why each occurred, and how it was resolved.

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
