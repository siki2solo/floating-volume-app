# Ferrite Architecture & Quality Overhaul Status (v8.2)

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

## v8.1 Deep Audit v2 (Stage 0 + Phases A–D)
- **Stage 0 Core Reliability & 5 Features**: Fixed `mediaProjection` FGS boolean gating + abort-on-reject, DND/mute double-write & 30s cooldown, `set_volume` routed through `safeSetStreamVolume`, BT rules pinned to `STREAM_MUSIC` with active-call suppression, `ContentObserver` + `isVolumeFixed` guards, cutout modes on secondary/brightness overlays, `STREAM_NOTIFICATION` + 3-way Ring/Vibrate/Silent strip, persisted `preMuteVolumes` + optional Unplug Mute Guard, multi-app volume restore map + schedule-exit preset restore, DST/weekday-safe `ScheduleRuleEngine.computeNextScheduleWindowMs`, `BootRecoveryState.REASON_UNKNOWN` + post-update recovery notification, Honor MagicOS `OemAutostartHelper`, hashed per-BT ceilings, Home **Core Health Self-Check** card, **Volume Lock / Pocket Guard**, truthful *"Remember pill height per app"* label, and `CoreReliabilityV81Test.kt`.
- **Security, Memory & Build Hardening**: Moved `largeHeap="true"` strictly to `app/src/full/AndroidManifest.xml`, delegated `NoBackupSecretStore` to atomic `0600` writes, fixed `ArchiveInspectorSheet` zip-slip prefix + 256 MB byte cap, closed `ImageReader` in `finally` with `OutOfMemoryError` handling, offloaded `FerriteApplication.onTrimMemory`/`onLowMemory` disk I/O to `FerriteExecutors.executeIo`, split `ScheduleWindowTickReceiver` (`exported="false"`), checked Lens origin + cleared URI post-upload, switched keypad scramble to `SecureRandom`, aligned `::1` in `network_security_config.xml`, added `-Wl,-z,relro,-z,now` + `-Wl,--exclude-libs,ALL`, failed release builds missing keystore unless `-PallowDebugSigning=true`, enabled `org.gradle.parallel=true`, and applied neutral privacy-safe fresh-install defaults + **Restore Safe Defaults**.
- **Core / Full Decoupling & Spin-Out Prep**: Added `CoreDecouplingContracts.kt` (`OverlayFeatureHooks`, `TabRegistry`, `AppLockGate`), flavor-scoped `app/src/full/proguard-rules.pro`, and `docs/SPINOUT_AND_GLIDE_MATRIX.md`.

## v8.1 Deep Audit v3 (P0–P3 Hardening Pass)
- **P0 Critical Fixes (7/7)**: Replaced `LinearLayout` alpha target in `PresetPickerWidgetProvider` / `widget_preset_picker.xml` with `FrameLayout` + `ImageView` background; fixed `ExperienceTierManager` identical `Tier.POWER` branches and mapped real module keys; fixed invalid JSON regex escape + fallback in `TextLogEditorSheet`; prevented same-directory Cut+Paste deletion in `ZArchiverController` with `SAME_LOCATION_SENTINEL`; added compressed-size/bomb/truncation guards in `PureArchiveEngine`; guarded `LlmAsmEngineImpl` native handle lifecycle with `ReentrantReadWriteLock` and atomic swap; guarded `WhisperCppJni` / `WhisperStreamingEngine` abort vs free with a mutex-backed native active handle registry.
- **P1/P2/P3 Core, Security, Media, AI & CI Fixes**: Fixed Sleep Timer `+30m` double-extend and fade restore, `VOLUME_CHANGED_ACTION` stream filtering + async history write, `ACL_DISCONNECTED` MAC check, DND Quiet Hours ordering, Clipboard Vault OTP keyword context, `HeadphoneSafetyGuard` key constants in `MainActivity`, `MainActivity.onDestroy()` + `FerriteBannerHost` detach cleanup, `PrivacyFrameAndroidHelper` `HARDWARE` bitmap copy, per-package `AppLockManager` lockout counters, `llm_asm_jni_bridge.cpp` `int64_t` RGB math + `std::nothrow`, `FilesThumbnailLoader` key/`WeakReference`/audio-art sampling, `SmartScreenshotController` `newReader` leak, `GoogleLensSearchClient` callback & async cookie flush, `SystemToolsController` `Uid mode:` parsing + exit-0 `Failure [` check + `grantd` typo, `FeedMemoryCatcher` duress guard + downsampling, `LoopbackVoiceAsrClient` HTTP status-line check, `NativeAsrBridge` `OfflineRecognizer` check, `LiteRtEngineImpl` 180s timeout, `EmbeddingGemmaEngineImpl` executor shutdown + normalized cosine, `CrashLogStore` atomic `0600` write, `SocTopologyHelper` Emergency/Shutdown labels, `PREF_TOP_K`/display-mode/`arg_intensity` alignment, safe fresh-install defaults (`oem_autostart_confirmed`, proactive sensors, clipboard nudge, voice auto-continue = `false`), `Locale.ROOT` hardening, and CI `semver_key` / `llvm-readelf` `R E` / `contents: read` fixes.

## v8.2 (build 51) Master Audit & Build-Readiness Pass
- **Compile-Error Fix**: Added missing `import android.graphics.Typeface` and `import android.widget.Switch` in `HomeDashboardController.kt` (caught by full 219-file cross-import sweep).
- **CI Gate Hardening**: Added non-empty `assert loads` guard in `Verify 16 KB ELF, RELRO & Zip Alignment` and deterministic `sort` before `head -n 1` in `Rename Signed Release APKs`.
- **Archive & Null-Safety Hardening**: Threaded `maxOutBytes` and `entryName` through encrypted WinZip AES / ZipCrypto inflate paths in `PureArchiveEngine.kt`; replaced `liveDragStart!!` / `liveDragEnd!!` in `SmartScreenshotController.kt` with safe local captures; added `ExperienceTierManager.initDefaultForFreshInstall(prefs)` matching existing KDoc.
- **Locale Hardening & Regression Tests**: Added `Locale.ROOT` / `Locale.US` to hex, timestamp, byte-size, and schedule `String.format(...)` calls across core/utility files; added `OverhaulContractsTest` fresh-install & upgrade-signal tests plus pure-JVM regex compilation verification; bumped to `versionCode = 51`, `versionName = "8.2"`.
