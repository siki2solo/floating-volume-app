# Floating Volume — Studio Branch Bundle (`studio-web`)

This archive is exported for the `studio-web` branch (synced to **v7.7 · code 45**, `api34-35-hardened-v1`) and intentionally omits `.github/workflows/build-apk.yml` so pushing studio configuration and documentation updates will not trigger an Android release build.

## Included Files
- `studio-config.json` — Complete live settings, toolchain metadata, ADB hardening revision, and runtime snapshot.
- `CUSTOM_INSTRUCTIONS.md` — Concise (<10 KB) standalone migration rules & verified green-build invariants.
- `06_adb_pipeline_and_v69_notes.txt` — Current FERRITE v7.7 & Android 14–15 Wireless ADB stabilization summary.
- `WORKFLOW_GUIDE.txt` — Consolidated Studio → Termux → GitHub Actions workflow reference.
- `01_*.txt` .. `05_*.txt` — Modular architecture & CI guide documents.

## Termux Push Command (`studio-web`)
```bash
mkdir -p ~/FLOATING_VOL_STUDIO && cd ~/FLOATING_VOL_STUDIO && rm -rf * .github && unzip -o ~/storage/downloads/floating-volume-studio-app*.zip && git init && git config user.name "siki2solo" && git config user.email "siki2solo@gmail.com" && git add . && (git commit -m "Update Floating Volume Studio v7.7 config and ADB hardening docs" || true) && git branch -M studio-web && (git remote set-url origin https://github.com/siki2solo/floating-volume-app.git 2>/dev/null || git remote add origin https://github.com/siki2solo/floating-volume-app.git) && git push -u origin studio-web --force
```
