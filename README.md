# Pure-RF Infrastructure & Android NTN Scanner

An on-device, zero-internet Android RF analyzer (`com.example.purerfscanner`) that maps physical cellular infrastructure (AT&T, Verizon, T-Mobile) and 3GPP Non-Terrestrial Network (NTN) satellite bands directly from baseband telemetry and optional Shizuku `UID 2000` RIL hardware sweeps.

**Current Version:** `2.9.5` (`versionCode = 59`)  
**Targets:** `minSdk = 30` (Android 11) · `compileSdk = 35` · `targetSdk = 35`

## Privacy & Security Architecture

- **Zero `INTERNET` Permission:** Neither `android.permission.INTERNET` nor `android.permission.ACCESS_NETWORK_STATE` is declared in `AndroidManifest.xml`—the app has no internet or IP socket access.
- **Zero GPS Fix Calls:** `LocationManager` is never queried for coordinates. `ACCESS_FINE_LOCATION` and `READ_PHONE_STATE` are requested solely because Android gates `TelephonyManager` cell and Dual-SIM APIs behind them.
- **100% On-Device Inference & Notifications:** All PLMN resolution, spectrum math, carrier inference, and scan-completion notifications run locally on the device without external databases or internet calls.

## How It Works

1. **Live Baseband Acquisition & OS RAT Filtering (`DualSimCellScanner`, `PreferredNetworkFilter`, `CellInfoMapper`):** Queries each active SIM slot (`getAllCellInfo()`, `ServiceState`, `NetworkSelectionState`, and OS `Preferred network type` bitmasks) to capture primary and secondary serving cells, signal metrics (`RSRP`, `RSRQ`, `SINR`, `RSSI`), native AOSP NTN state, and enabled RATs.
2. **Optional Shizuku Hardware RIL Sweep (`PrivilegedRfUserService`, `RilSweepRunner`, `RilSweepCatalog`):** Binds a `UID 2000` (`com.android.shell`) `UserService` driving `ITelephony.requestNetworkScan` across a declarative 5-phase band DAG (`1 · NTN` → `2 · 5G Sub3` → `3 · 5G C-Bnd` → `4 · LTE` → `5 · LAA/mmW`), using pinpoint FCC block-center EARFCNs in Phase 4 (`30s` across 87 exact channels with automatic full-band fallbacks) so terrestrial LTE resolves cleanly even under 5G SA Inter-RAT gap throttling, skipping stages disabled by the OS Preferred Network Type, and reporting a live per-band countdown timer.
3. **Live + RIL Fusion & Manual-Only Background Completion (`ObservationFusion`, `BackgroundScanPolicy`, `RfSweepForegroundService`):** Merges live serving cells with SIB1-decoded RIL discoveries on `Dispatchers.IO`, filtering out disabled RATs and stale non-RIL neighbor clutter. Single-shot manual scans continue in the background via a location-typed Foreground Service with a live status-bar progress card and post a local completion notification when finished, whereas **Continuous Mode** is strictly paused/stopped whenever the app leaves the foreground.
4. **Table-Driven Spectrum Math & 5-Tier RAN Inference (`SpectrumMath`, `SpectrumCatalog`, `PlmnRegistry`, `PureRfInferenceEngine`, `RfHeuristics`):** Maps channels and PLMNs using declarative tables under `app/src/main/resources/rf/`, collapses MVNO/overlay broadcasts (FirstNet, Boost, Google Fi, Visible, ex-Sprint) onto physical RAN owners, and resolves unlabelled cells via SIB1, cross-SIM cache, exclusive spectrum rules, co-sector/SSS/sub-block RF heuristics, and primary-network secondary grouping.
5. **Spectrum Instrument UI (`PureRfScreen` & sections):** Logarithmic `600 MHz – 39 GHz` spectrum timeline with band-locked multi-window sweep bars and distinct `PCell` (solid green diamond `◆`) vs. `SCell` (solid green circle `●`) markers matching the band cards below, 5-phase progress bar with per-band countdown badge, Dual-SIM readiness cards (`LTE*` + expanded `5G ULI` telemetry), collapsible MNO hierarchy, and plain-text report export (`RfReportFormatter`).

## Project Structure

```text
app/src/main/
├── resources/rf/
│   ├── plmns.tsv                     # Physical RAN & NTN satellite PLMN catalog
│   ├── alpha_aliases.tsv             # MVNO filter tokens & operator alpha matchers
│   ├── eutra_bands.tsv               # 3GPP TS 36.101 / 36.102 E-UTRA EARFCN table
│   ├── nr_bands.tsv                  # 3GPP TS 38.104 / 38.101-5 NR band & normalization table
│   ├── us_spectrum_rules.tsv         # Post-2026 US exclusive & shared spectrum rules
│   └── ril_stages.tsv                # 5-phase 25-stage Shizuku RIL sweep DAG
└── kotlin/com/example/purerfscanner/
    ├── MainActivity.kt               # Edge-to-edge Compose host & lifecycle hooks
    ├── model/
    │   ├── RfModels.kt               # Domain models, typed sector keys, NTN & tier enums
    │   └── RilPhase.kt               # Shared 5-phase RIL schedule enum
    ├── service/
    │   ├── BackgroundScanPolicy.kt   # Manual-only background policy & notification copy
    │   └── RfSweepForegroundService.kt # Foreground service & local completion notifications
    ├── rf/
    │   ├── RfResourceTables.kt       # Pure-Kotlin classpath TSV loader
    │   ├── PlmnRegistry.kt           # Table-driven physical RAN & NTN PLMN resolver
    │   ├── SpectrumCatalog.kt        # Lazy 3GPP band & US spectrum TSV loaders
    │   ├── SpectrumMath.kt           # ARFCN/EARFCN & US sub-block math engine
    │   ├── PreferredNetworkFilter.kt # OS Preferred Network Type bitmask -> allowed RatType filter
    │   ├── PureRfInferenceEngine.kt  # Stateful cache, twin collapse & 5-tier pipeline
    │   ├── RfHeuristics.kt           # Tier-4 co-sector/SSS/sub-block heuristics
    │   ├── CellInfoMapper.kt         # CellInfo sanitizer, NTN classifier & BW enricher
    │   ├── ObservationFusion.kt      # Live + Shizuku RIL deduplication & neighbor filter
    │   ├── DualSimCellScanner.kt     # TelephonyManager Dual-SIM baseband reader
    │   └── ScanModeEvaluator.kt      # Auto vs. Manual network selection evaluator
    ├── shizuku/
    │   ├── RilSweepCatalog.kt        # Declarative RIL stage loader
    │   ├── RilIpcCodec.kt            # Shared AIDL status, channel & operator wire codec
    │   ├── TelephonyBinderBridge.kt  # Direct ITelephony / ISub Binder reflection helpers
    │   ├── ModemDumpsysParser.kt     # Shell grants & pre-compiled dumpsys parsers
    │   ├── RilSweepRunner.kt         # 5-phase HandlerThread RIL sweep state machine
    │   ├── PrivilegedRfUserService.kt # UID 2000 AIDL service & async dumpsys cache
    │   └── ShizukuController.kt      # Binder lifecycle & telemetry poller
    └── ui/
        ├── PureRfViewModel.kt        # UI state & sweep lifecycle coordinator
        ├── AntennaGrouping.kt        # Pure cell filtering & MNO hierarchy sorting
        ├── RfReportFormatter.kt      # Concise plain-text clipboard report builder
        ├── PureRfScreen.kt           # Screen scaffold & list composition
        ├── InstrumentTopBar.kt       # Header bar, sweep timer & action pills
        ├── SpectrumConsoleSection.kt # 5-phase sweep controls & RIL diagnostics
        ├── SpectrumBandTimeline.kt   # Log 600 MHz – 39 GHz spectrum canvas & phase bars
        ├── SimStatusCards.kt         # Permission, warning, readiness & Dual-SIM cards
        ├── FilterBarSection.kt       # Quick filter strip
        ├── AntennaCards.kt           # MNO group headers & expandable telemetry cards
        ├── TelemetryPrimitives.kt    # Signal meters, chips & telemetry grid rows
        └── PureRfTheme.kt            # Matte graphite palette & carrier/tier colors
```

## Build, Verify & Deploy

```bash
# Unit tests + signed release APK (offline)
gradle --offline testDebugUnitTest assembleRelease

# Verify APK signing & zero INTERNET permission
apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
aapt2 dump permissions app/build/outputs/apk/release/app-release.apk

# Install & launch via ADB
adb install -r app/build/outputs/apk/release/app-release.apk
adb shell am start -n com.example.purerfscanner/.MainActivity
```
