# Ferrite Architecture & Quality Overhaul Status (v8.1)

## Implemented Immediately
- **Wave 0 Security, Manifest & CI Gates**
  - Added all OEM autostart/battery packages to `<queries>` in `AndroidManifest.xml` (exact **19** `<uses-permission>` preserved).
  - Replaced `requestBackgroundAutostartPermission()` with `OemAutostartHelper` fallback chain and removed the false `"already enabled"` toast.
  - Fixed `STATE_STORAGE_SUB_TAB` restore clamp (`0..2` -> `0..3`) so `LIBRARY` survives process death.
  - Added duress isolation guards to `LocalMcpBridgeClient.kt`, `SystemToolsController.kt`, and `AsmChatPanelController.kt`.
  - Added `NoBackupSecretStore.kt` (`no_backup/secrets/`, `0600`) for `mcp_bearer_token` + excluded `no_backup/secrets/` in `backup_rules.xml` & `data_extraction_rules.xml`.
  - Removed nonexistent `MainActivityDiscreet` class keep rule from `proguard-rules.pro`.
  - Hardened `.github/workflows/build-apk.yml`: `concurrency`, `timeout-minutes: 45`, fail-fast permanent keystore check, Ferrite Static Invariants Gate, `verifyJniSymbols`, and 16 KB ELF + `GNU_RELRO` + `zipalign -P 16` check.
- **Wave 1 Experience, Diagnostics & Accessibility**
  - Added `ExperienceTierManager.kt` (`Essential` / `Creator` / `Power`) and stopped eager pre-warming of disabled tabs on cold launch.
  - Added `ProcessHealthReporter.kt` (API 30+ `ApplicationExitInfo`, API 35+ `ApplicationStartInfo`) and wired unexpected-exit recovery hint into `Home`.
  - Added `contentDescription` on all 5 header `ImageButton`s + `48dp` hit targets across `activity_main.xml` and `tab_home.xml`.
  - Added `accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE` on `FerriteBannerHost`.
  - Migrated autostart and external Google Lens fallback alerts from `Toast` to `FerriteBannerHost`.
  - Added `res/xml/locales_config.xml` and wired `android:localeConfig="@xml/locales_config"`.
- **Wave 4A Safe Slice**
  - Added `MainActivity.onStop()` override for clean lifecycle state flushing.

## Next Isolated-Branch Milestones
- **Wave 2**: Full `406` -> `FerriteBannerHost` toast sweep, full `550` hardcoded `android:text` extraction, `<include>` split of `tab_home.xml` / `include_orbs_screenshot.xml`, `kotlinter-gradle:5.4.0` + `lint-baseline.xml`.
- **Wave 3**: Add `recyclerview:1.4.0`, `lifecycle-*-ktx:2.11.0`, `robolectric:4.18.1`; migrate top 8 lists to `ListAdapter`; strangler-fig decomposition of the 7 god-classes.
- **Wave 4B**: Isolated branch for `AGP 8.7.3 -> 8.13.0`, `compileSdk/targetSdk = 36`, `litertlm-android:0.19.1 -> 0.21.0` (checking `#5211` transitive collision & removing reflection), and optional `sideload` / `play` flavors.

## v7.6 CI & Unit-Test Fixes
- Excluded upstream `llama.cpp` Android example wrapper from the `gradle-wrapper.jar` static invariant check.
- Fixed Kotlin compile errors in `DeviceAppLockOverlay.kt`, `OverlayAndStateActions.kt`, `ChessPgn.kt`, and `ArcadeGameHostActivity.kt`.
- Updated `SketchProTest.kt` (`FINE_PAPER`, `rawSlices`, `LINEAR`) and `ChessSuiteTest.kt` (`lines.first().move`) to match current production APIs.

## v7.7 Hardening & AI Grounding (Pass 1 + Pass 2)
- **Pass 1**: Added `MemoryPressureGuard.kt` (+ API 34+/29+ `MemoryPressureAndroidHelper.kt`), `LogScrubber.kt` (512-entry LRU, Luhn PAN, word-boundary short tokens, `selfTest()`), `PrivacyFrameGuard.kt` (+ single-copy `#E4E9EF` `PrivacyFrameAndroidHelper.kt`, 32x32 luma check, 64-entry SHA-256 stamp LRU), `ReadinessDiagnostics.kt` (+ `48dp+` Export Readiness JSON button in `SystemToolsController`), hardened `TermuxHttpBridge.kt` (`Origin` 403, strict `host:port`, `Transfer-Encoding` 400, 1 MB / 16 KB body split), and `V77HardeningCoreTest.kt`.
- **Pass 2**: Preserved `flagDefault|flagReportViewIds|flagRetrieveInteractiveWindows|flagInputMethodEditor` in `accessibility_service_config.xml` (+ API 33+ `FLAG_INPUT_METHOD_EDITOR` in `onServiceConnected()`), added `TypedTextMatcher.kt` (4-level typing cascade + hard password/secret clipboard ban), `AgentGroundingCore.kt` (Set-of-Mark `1..48`, `DELTA:` diff with `>65%` full fallback, `7,200`-char cap, `StaleTreeVerifier` with `85 ms` settle / `12 dp` tolerance, `DispatchStateGuard` no-retry lock), `V77AgentGroundingTest.kt`, and bumped `versionCode = 45`, `versionName = "7.7"`.

## v8.1 Consistency Cleanup Pass
- Aligned native `nativeLoadModelStudioEx` JNI knobs (wired `nBatch`, `nUbatch`, `flashAttn`, `loadMode`, `minP`, `seed`; marked `tmplOverride`, `loraPath`, `draftPath`, and `corePinMode` as Pending native support in `ModelStudioSheet.kt`), documented reserved ARM64 NEON assembly symbols, updated stale PBKDF2/Chess/NeuralVoiceFacade KDocs, made the CI static-invariants banner parse `versionName` dynamically from `app/build.gradle.kts`, and bumped to `versionCode = 50`, `versionName = "8.1"`.
