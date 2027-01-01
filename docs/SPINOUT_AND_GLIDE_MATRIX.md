# Ferrite Deep Audit v2 — Spin-Out Boundaries & Ferrite Glide Migration Matrix

## 1. Core / Full Decoupling Contracts
- `OverlayFeatureHooks`: Decouples `FloatingVolumeService` from screenshot, AI/MCP, AppLock, and optional overlay hooks.
- `TabRegistry`: Exposes `home`, `customize`, and `more` in `CoreTabRegistry`; Full registers optional power tabs separately.
- `AppLockGate`: Decouples sensitive UI masking and duress checks behind a zero-dependency gate (`NoOpAppLockGate` in Core).
- `app/src/full/AndroidManifest.xml`: Reserves `android:largeHeap="true"` and MediaPipe `tools:overrideLibrary` strictly for Full.
- `app/src/full/proguard-rules.pro`: Scopes AI/ASR/MLKit/Vosk/Sherpa/JNA R8 keep rules exclusively to Full.

## 2. Standalone Spin-Out Candidates (Preserve Reusable Work)
- **File Manager / Archive Engine**: `PureArchiveEngine` (hardened canonical paths + WinZip AES) + `ZArchiverController`. Sole driver of `MANAGE_EXTERNAL_STORAGE`.
- **GameHub**: `GameHubActivity`, arcade games, and Chess suite (`GameHubTest`, `ChessSuiteTest`). Zero volume coupling.
- **Sketch Studio**: `SketchMiniActivity`, `SketchEngine`, and pro tools (`SketchTest`, `SketchProTest`).
- **ADB / Shell Daemon**: `FerriteShellDaemon`, `LocalAdb*`, `TermuxHttpBridge`, `SystemToolsController`. Must stay completely out of any Play-distributed Core volume app.

## 3. Ferrite Glide (`dev.ferrite.glide`) Migration Matrix
| Verdict | Modules | Notes |
|---|---|---|
| **Port As-Is** | `LogScrubber`, `MemoryPressureGuard`, `MemoryPressureAndroidHelper`, `PrivacyFrameGuard`, `PrivacyFrameAndroidHelper`, `ModelUrlPolicy`, `SecretBoundaryGuard` | Zero heavy SDK deps; `::1` aligned with `network_security_config.xml`. |
| **Refactor to SPI** | `NoBackupSecretStore`, `Tier0CommandRouter`, `SharedMicFanOutCore`, `FloatingAccessibilityService`, `ScreenCaptureConsentActivity`, `LocalModelManager`, `AsmModelOrchestrator`, `LiteRtEngineImpl`, `NativeAsrBridge`, `VoiceLabCore` (zip/mic subset) | Atomic `0600` secret writes, HF token moved off `SharedPreferences`, strict single-model slot. |
| **Reject / Replace** | `LocalAiAgentController`, RAG chat/studio monoliths, `llm_asm_arm64_neon.S`, `whisper.cpp`, UID-2000 shell daemon, HTTP `/exec`, `GoogleLensSearchClient` WebView | Violate Glide zero-shell / lean-runtime architecture. |

## 4. API 36 & 16 KB ELF Readiness Checklist
- `useLegacyPackaging = false`, `arm64-v8a` only, `-Wl,-z,max-page-size=16384`, `-Wl,-z,relro,-z,now`, `-Wl,--exclude-libs,ALL`.
- Verify third-party prebuilt `.so` files (`litertlm`, `mediapipe`, `mlkit`, `vosk`, `sherpa-onnx`) with `llvm-readelf -Wl` and `zipalign -c -P 16 4` before bumping `targetSdk` to 36.
- Release builds now fail fast when signing keystore is missing unless `-PallowDebugSigning=true` is explicitly passed.
