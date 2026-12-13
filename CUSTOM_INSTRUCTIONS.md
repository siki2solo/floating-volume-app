# Floating Volume Studio · Standalone Blueprint (<10 KB)

## 1. Purpose & Branch Isolation
- **`main` branch**: Root-level Android Gradle project (`floating-volume-android-project.zip`) including `.github/workflows/build-apk.yml`.
- **`studio-web` branch**: Web Studio & standalone generator archive (`floating-volume-studio-app.zip`) with NO `.github/workflows/*.yml` so commits never trigger Android APK builds.

## 2. Hardened Android Build Invariants
- **AGP / Kotlin / Gradle**: `8.5.2` / `1.9.24` / `8.7` (`--no-daemon`).
- **SDK & NDK**: `compileSdk = 34`, `targetSdk = 34`, `minSdk = 26`, NDK `28.0.13004108`, CMake `3.22.1`.
- **ABI & 16 KB Page Alignment**: `arm64-v8a` only, `useLegacyPackaging = false`, `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`, linker flag `-Wl,-z,max-page-size=16384`.
- **Uncompressed Model Assets**: `noCompress += listOf("gguf", "bin", "tflite")`.
- **Native Engine Bridge**: `llama.cpp` shallow-cloned in CI with `libmtmd` multimodal vision projection, Qwen3.5 DeltaNet support, and C++17 SFINAE `configureModelParamsCompat()`.
- **Root-Level ZIP**: Never include `gradle-wrapper.jar` or an outer wrapper folder.

## 3. Shared Studio State Snapshot
- Package ID: `com.example.floatingvolume`
- App Name: `Floating Volume` (v5.2 · code 20)
- RAM Ceiling: 1200 MB · Context: 1536 · Threads: 4 · Backend: auto
- Active Model ID: `qwen3_0_6b_q8_0_asm`
