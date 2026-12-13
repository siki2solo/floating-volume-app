# Floating Volume — Studio Branch Bundle (`studio-web`)

This archive is exported for the `studio-web` branch and intentionally omits `.github/workflows/build-apk.yml` so pushing studio configuration and documentation updates will not trigger an Android release build.

## Included Files
- `studio-config.json` — Complete live settings & runtime snapshot synced from Simulator and Code Workbench.
- `CUSTOM_INSTRUCTIONS.md` — Concise (<10 KB) standalone AI Studio migration rules & verified green-build invariants.
- `WORKFLOW_GUIDE.txt` — Consolidated Studio → Termux → GitHub Actions workflow reference.
- `01_*.txt` .. `05_*.txt` — Modular architecture & CI guide documents.

## Termux Push Command (`studio-web`)
```bash
mkdir -p ~/FLOATING_VOL_STUDIO && cd ~/FLOATING_VOL_STUDIO && rm -rf * .github && unzip -o ~/storage/downloads/floating-volume-studio-app*.zip && git init && git config user.name "siki2solo" && git config user.email "siki2solo@gmail.com" && git add . && (git commit -m "Update FloatingVolume Studio config and guides" || true) && git branch -M studio-web && (git remote set-url origin https://github.com/siki2solo/floating-volume-app.git 2>/dev/null || git remote add origin https://github.com/siki2solo/floating-volume-app.git) && git push -u origin studio-web --force
```
