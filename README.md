# Pure-RF Infrastructure & Android NTN Scanner

An air-gapped, zero-network Android RF analyzer (`com.example.purerfscanner`) that maps physical cellular infrastructure (AT&T, Verizon, T-Mobile) and 3GPP Non-Terrestrial Network (NTN) satellite bands directly from baseband telemetry and optional Shizuku UID 2000 RIL hardware sweeps.

**Current Version:** `2.7.29` (`versionCode = 43`)  
**Targets:** `minSdk = 30` (Android 11) · `compileSdk = 35` · `targetSdk = 35`

## Privacy & Security Architecture

- **Zero `INTERNET` Permission:** Neither `android.permission.INTERNET` nor `android.permission.ACCESS_NETWORK_STATE` is declared in `AndroidManifest.xml`.
- **Zero GPS Fix Calls:** `LocationManager` is never queried for coordinates. `ACCESS_FINE_LOCATION` and `READ_PHONE_STATE` are requested solely because Android gates `TelephonyManager` cell and Dual-SIM APIs behind them.
- **100% On-Device Inference:** All PLMN resolution, spectrum math, and carrier inference run locally without external databases or network lookups.

## Key Capabilities

- **Dual-SIM Baseband Telemetry (`DualSimCellScanner`):** Reads per-subscription `TelephonyManager` cell snapshots, distinguishes `PRIMARY_SERVING` vs. `SECONDARY_SERVING` vs. `NEIGHBOR` cells, and tracks `ServiceState.isUsingNonTerrestrialNetwork()` and `NetworkSelectionState`.
- **5-Tier Physical Infrastructure Inference (`PureRfInferenceEngine`):**
  - **Tier 1 (`BROADCAST_PLMN`):** Direct SIB1 PLMN decoding, collapsing virtual/MVNO overlays (e.g., FirstNet `313-100` onto AT&T `310-410`, ex-Sprint `311-490` onto T-Mobile `310-260`).
  - **Tier 2 (`CROSS_SIM_CACHE`):** Cross-SIM and session frequency/PCI correlation.
  - **Tier 3 (`SPECTRUM_EXCLUSIVE`):** Post-2026 single-operator spectrum math (`SpectrumMath`).
  - **Tier 4 (`RF_HEURISTIC_LOCK`):** Co-sector PCI, 3-sector SSS group, CLR 850 A/B complement, C-Band sub-block, and NR PCS signature heuristics.
  - **Tier 5 (`SHARED_CANDIDATES`):** Shared-spectrum candidates; unlabelled live modem cells eligible for the SIM's primary network are temporarily grouped under that primary carrier as assumed secondaries until a RIL sweep decodes SIB1.
- **Shizuku UID 2000 Unified RIL Sweep (`PrivilegedRfUserService`, `ShizukuController`):**
  - Runs a 5-phase `ITelephony.requestNetworkScan` DAG (`1 · NTN`, `2 · 5G Sub3`, `3 · 5G C-Bnd`, `4 · LTE`, `5 · LAA/mmW`) across US terrestrial and NTN satellite bands (`EMTC_NTN`, `NR_NTN`, `NB_IOT_NTN`, `PROPRIETARY`).
  - Parses `dumpsys telephony.registry` `PhysicalChannelConfig` bandwidths and `dumpsys phone` `SatelliteController` NTN state.
  - Automatically pauses active sweeps when backgrounding or closing the app (`MainActivity.onStop()` / `PureRfViewModel.onCleared()`), resuming on foreground only if Continuous mode was enabled.
- **Instrument UI (`PureRfScreen`):** Logarithmic spectrum timeline (600 MHz – mmWave), 5-phase progress bar, Dual-SIM readiness cards, carrier-grouped expandable telemetry rows, Demo RF mode, and one-tap plain-text report export.

## Project Structure

```text
app/src/main/kotlin/com/example/purerfscanner/
├── MainActivity.kt                  # Edge-to-edge Compose host & onResume/onStop lifecycle hooks
├── model/RfModels.kt                # Core models, NTN enums, InferenceTier, CarrierGroup
├── rf/
│   ├── DualSimCellScanner.kt        # TelephonyManager Dual-SIM scanner & CellInfo mapper
│   ├── PlmnRegistry.kt              # Physical RAN & NTN PLMN registry
│   ├── PureRfInferenceEngine.kt     # 5-tier inference, twin collapsing, primary assumption
│   ├── ScanModeEvaluator.kt         # Manual vs. Auto network selection readiness evaluator
│   ├── SpectrumMath.kt              # ARFCN/EARFCN frequency & US band/sub-block math
│   └── DemoRfSnapshots.kt           # Synthetic Dual-SIM + Starlink EMTC_NTN demo dataset
├── shizuku/
│   ├── PrivilegedRfUserService.kt   # Shizuku UID 2000 service (5-phase RIL DAG & dumpsys parser)
│   └── ShizukuController.kt         # Binder lifecycle, status polling, sweep control
└── ui/
    ├── PureRfViewModel.kt           # Live/RIL merge, connected-carrier filtering, sweep monitor
    ├── PureRfScreen.kt              # Spectrum instrument UI & telemetry cards
    └── PureRfTheme.kt               # Matte graphite palette & carrier/tier colors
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
