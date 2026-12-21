# Cheat Patcher (Cheat Engine for Android, no root)

Pick an installed game; the app builds a copy with a **speedhack** and a **Cheat Engine style memory editor** built in, signs it, and installs it.
Tap the ⚡ bubble in the game:
- **Speed**: 0.1x to 10000x, turbo (sleep scaling + vsync off), shown-frames skipping, real-speed estimate.
- **Memory editor**: first/next scan (exact, bigger, smaller, between, unknown initial, changed, unchanged, increased, decreased, by value) over byte / 2 / 4 / 8 bytes / float / double, undo, results list, address list with edit and freeze.
It edits the game's own process via `/proc/self/mem`, so no root is needed. It cannot touch other apps, and server-side values are out of reach.

## Layout
- `app/` – the Speed Patcher app (Kotlin + Compose). Patches APKs on-device.
- `agent/` – what gets injected into games: `native/speedhack.c` (time hook) and `java/sh/agent/*` (overlay).
  `agent/build.sh` rebuilds it into `app/src/main/assets/agent/` (needs NDK 27 + build-tools 35).
  `agent/native/test_host.sh` self-checks the hook on a PC.
- `keys/release.p12` – signs the app itself. **Never change it**: updates only install over earlier releases if the key is the same.
- `app/src/main/assets/sign.*` – key that signs patched games (also must stay stable).

## Releasing an update
Push to `main` (changes under `app/` or `agent/`) or run **Actions → Release → Run workflow**.
CI builds the signed APK, publishes a GitHub Release `v1.N`, and updates `update.json` on `main`.
Installed apps read `update.json` (⚙ in the app = check now) and install the new APK over themselves.
Patched games update in place too (same key, no uninstall): open the game in the app → Update.

### One-time setup: repo secrets
Settings → Secrets and variables → Actions → New repository secret:

| Secret | Value |
|---|---|
| `RELEASE_KEYSTORE_B64` | base64 of the app signing keystore (`keys/release.p12`) |
| `RELEASE_KEYSTORE_PASSWORD` | its password |
| `GAME_SIGN_PK8_B64` | base64 of the key that signs patched games (`app/src/main/assets/sign.pk8`) |

Keys live only in secrets and local `keys/` (git-ignored). **Never change them**: updates and in-place game updates only work with the same keys.
Local build: put the files in place, then `./gradlew :app:assembleRelease`.
