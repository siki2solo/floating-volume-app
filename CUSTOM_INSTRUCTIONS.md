# Floating Volume Studio · Standalone Blueprint (<10 KB)

## 1. Purpose & Branch Isolation
- **`main` branch**: Root-level Android Gradle project (`floating-volume-android-project.zip`) including `.github/workflows/build-apk.yml`.
- **`studio-web` branch**: Web Studio & standalone generator archive (`floating-volume-studio-app.zip`) with NO `.github/workflows/*.yml` so commits never trigger Android APK builds.

## 2. Hardened Android Build Invariants (v7.7 · code 45)
- **AGP / Kotlin / Gradle**: `8.7.3` / `2.3.0` / `8.11.1` (`--no-daemon`).
- **SDK & NDK**: `compileSdk = 35`, `targetSdk = 35`, `minSdk = 26`, NDK `28.0.13004108`, CMake `3.22.1`.
- **Flavors & Permissions**: `full` + `core` flavors, exactly **19** manifest permissions (`MANAGE_EXTERNAL_STORAGE` + `USE_BIOMETRIC` kept, `QUERY_ALL_PACKAGES` absent), zero new Gradle deps, zero extra native `.so` binaries.
- **ABI & 16 KB Page Alignment**: `arm64-v8a` only, `useLegacyPackaging = false`, `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`, linker flag `-Wl,-z,max-page-size=16384`.
- **Uncompressed Model Assets**: `noCompress += listOf("gguf", "bin", "tflite")`.
- **Native Engine Bridge**: Shallow-cloned C++17 native runtime with `libmtmd` multimodal vision projection, DeltaNet support, and SFINAE compatibility guards.
- **Root-Level ZIP**: Never include `gradle-wrapper.jar` or an outer wrapper folder.

## 3. Wireless ADB & Detached Daemon Pipeline (`api34-35-hardened-v1`)
- **Strict `SO_PEERCRED` Auth**: Daemon socket accepts `ownerUid` ONLY (UID `2000` rejected). Starter spawns child, checks immediate exit (`250ms`), prints `OK LAUNCHED`, and exits; `DaemonTransportClient` polls heartbeat as `ownerUid` up to `8000ms`.
- **Transport Pacing**: `ShellV2StdinPacer` enforces strictly one in-flight `A_WRTE` per stream awaiting `A_OKAY`; `streamIoLock` serializes concurrent reads and disconnects cleanly on EOF/socket failure.
- **API 33–35 FGS Safety**: `POST_NOTIFICATIONS` checked before any `startForegroundService()` call; pairing success transitions directly into `_adb-tls-connect._tcp` discovery with scoped API 34+ NSD callback unregistration and deduplicated auto-start.
- **Restart & Diagnostics**: `startLock` serializes launches, waits up to `800ms` for abstract socket release before respawn, preserves exact STLS/TLS/mDNS/launch errors, and reports true Wireless ADB connected/disconnected state.

## 4. Shared Studio State Snapshot
- Package ID: `com.example.floatingvolume`
- App Name: `Floating Volume` (v7.7 · code 45)
- RAM Ceiling: 3968 MB · Context: 2048 · Threads: 3 · Backend: auto
- Active Model ID: `functiongemma_270m_litert`
