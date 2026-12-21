# OpenCode Mobile (`com.niooon.opencode`)

A custom-branded Android application built from scratch—**without any Termux source code**—that runs an embedded **Ubuntu 24.04 (`arm64`)** Linux environment locally and hosts the full-screen **OpenCode Web UI** inside a hardened Android WebView.

## Architecture

- **Android Shell (`com.niooon.opencode`, Kotlin):**
  - Full-screen `WebView` locked to local loopback (`http://127.0.0.1:4096`) with per-install random Basic Auth (`SecureRandom`, stored in `noBackupFilesDir`).
  - `RuntimeService` (`ForegroundService` with `specialUse` + bounded `WakeLock`) keeps Ubuntu and OpenCode running in the background with automatic restart backoff.
  - Discreet floating corner control dot for reloading the UI, viewing redacted live logs, restarting the runtime, or stopping the service.
- **Ubuntu 24.04 (`arm64`) Runtime:**
  - Downloaded directly from `cdimage.ubuntu.com` on first launch and verified with `SHA256SUMS` before safe extraction.
  - Executed via `proot` (`libproot.so` + `libproot-loader.so` packaged inside `jniLibs/arm64-v8a/` so modern Android W^X security policies are respected).
  - First-boot script (`runtime-setup.sh`) installs `git`, `gh` (GitHub CLI), `python3`, `ripgrep`, **Node.js 22 LTS**, and **`@opencode/cli`**, defaulting to OpenCode's free model (`opencode/deepseek-v4.1-flash-free`).
  - Persistent workspace lives at `/root/workspace` inside app storage so code and chat history remain across restarts.
- **CI Build (GitHub Actions):**
  - Compiles `libproot.so` and `libproot-loader.so` for `arm64-v8a` with Android NDK 27.
  - Runs static validation (`./scripts/validate-project.sh`).
  - Builds and uploads `app-debug.apk` as a downloadable Actions artifact.

## Build via GitHub Actions

The ready-to-use workflow is stored at `ci-templates/build-apk.yml` (kept outside `.github/workflows/` until your GitHub token has the `workflow` scope).

1. Move or copy `ci-templates/build-apk.yml` to `.github/workflows/build-apk.yml` (either directly on GitHub's web UI or after running `gh auth refresh -s workflow`).
2. Open the **Actions** tab on GitHub and run **Build OpenCode Mobile APK**.
3. Download `opencode-mobile-arm64-debug-apk` from the finished run and install it on a 64-bit (`arm64-v8a`) Android 8.0+ device.

## First Launch Notes

- Requires an active internet connection and roughly **500 MB–1 GB** of free storage for Ubuntu 24.04, Node.js 22, Git/GitHub CLI, and OpenCode.
- Subsequent launches skip installation and start immediately.
- For heavy builds (APKs, Docker, large test suites), use `git` and `gh` inside OpenCode's terminal to offload work to GitHub Actions.

## Security Defaults

- HTTPS enforced globally; cleartext HTTP is restricted strictly to `127.0.0.1` and `localhost`.
- Archive extraction blocks path traversal and verifies Ubuntu's official SHA-256 digest before unpacking.
- WebView disables file/content access and only answers HTTP Basic Auth challenges for loopback `127.0.0.1`/`localhost`.
- Server passwords and token patterns are automatically redacted from runtime logs.

## Third-Party Notice

- Your Kotlin application, UI, bootstrap scripts, and branding are original to this project (no Termux app source code is included).
- Native `proot` (`libproot.so` / `libproot-loader.so`) is compiled in CI from `green-green-avk/build-proot-android` (PRoot, GPLv2).
