<div align="center">

# OpenCode Mobile

**Standalone Android app (`arm64-v8a`) with an embedded Ubuntu 24.04 Linux runtime and full-screen OpenCode Web UI.**

No Termux app required · No root required · Signed with a permanent release key

[![Latest Release](https://img.shields.io/github/v/release/niooon-com/opencode-termux?style=for-the-badge&color=0ea5e9&label=Download%20APK)](https://github.com/niooon-com/opencode-termux/releases/latest)
[![Build APK](https://img.shields.io/github/actions/workflow/status/niooon-com/opencode-termux/build-apk.yml?branch=main&style=for-the-badge&label=CI%20Build)](https://github.com/niooon-com/opencode-termux/actions/workflows/build-apk.yml)
[![Platform](https://img.shields.io/badge/Android-8.0%2B%20(arm64--v8a)-22c55e?style=for-the-badge)](#requirements)
[![License](https://img.shields.io/badge/License-MIT-64748b?style=for-the-badge)](./LICENSE)

[**Download Latest APK →**](https://github.com/niooon-com/opencode-termux/releases/latest) · [Features](#features) · [Architecture](#architecture) · [Build from Source](#build-from-source) · [Security](#security--verification)

</div>

---

## Overview

**OpenCode Mobile** (`com.niooon.opencode`) is a custom-built Kotlin Android application—written from scratch **without Termux app source code**—that runs a real **Ubuntu 24.04 (`arm64`)** userland directly inside app storage via `termux/proot`, starts **OpenCode** locally, and opens the full-screen interface inside a hardened WebView.

Everything runs on-device with persistent `/root/workspace` storage, automatic network recovery during first-run setup, and a permanent APK signing key so future releases update smoothly in place.

---

## Download & Install

1. Open the [**Releases**](https://github.com/niooon-com/opencode-termux/releases/latest) page.
2. Download the latest **`opencode-mobile-v*-arm64.apk`** (and optional `SHA256SUMS.txt`).
3. Install the APK on a 64-bit (`arm64-v8a`) Android 8.0+ phone and launch **OpenCode**.
4. Wait for the one-time first-launch setup (Ubuntu 24.04 + developer tools + OpenCode). Subsequent launches open immediately.

> **Updating from older builds:** All releases starting from **`v0.1.5`** are signed with the same permanent certificate below, so future updates install directly over existing versions without losing your Ubuntu files, workspace, or chats.

---

## Features

- **Embedded Ubuntu 24.04 (`arm64`) Runtime:** Powered by standalone `termux/proot v5.1.107.105` packaged inside `jniLibs/arm64-v8a/` (`useLegacyPackaging = true`) for full compatibility with Android 10–16 W^X policies.
- **Direct OpenCode Web UI:** Zero-dependency loopback proxy (`local-proxy.mjs`) attaches per-install Basic Auth locally so OpenCode opens straight into the workspace without a pairing/password prompt.
- **Resumable & Self-Healing First-Run Setup:**
  - HTTP `Range` resume keeps partial Ubuntu downloads across drops and verifies full-file SHA-256 on completion.
  - Automatic `dpkg --configure -a` and `apt-get install -f` recovery if Android interrupts setup (`Killed` / `signal 9` / `dpkg was interrupted`).
  - Low-memory small-batch package installs and `NODE_OPTIONS=--max-old-space-size=512` reduce OOM kills on mobile devices.
  - Automatically waits for internet connectivity and resumes without losing progress.
- **Modern Mobile UX:**
  - Dark-slate floating runtime control popup (Reload UI, Logs, Restart Runtime, Stop).
  - Live setup/runtime log viewer with selectable text and one-tap **Copy Logs** button.
  - External `https://` links open inside a dark-themed in-app **Chrome Custom Tab**.
  - Optional camera permission strictly scoped to the local loopback app origin.
  - Android `ACTION_GET_CONTENT` integration for picking/uploading files.
- **Persistent Workspace:** Projects and sessions live under `/root/workspace` and `/root/.local/share/opencode`, preserved across restarts and updates.
- **Permanent Release Signing:** Signed via encrypted GitHub Actions Secrets (`v2` and `v3` APK signature schemes verified on every build).

---

## Installed Runtime Tools

On first boot, `runtime-setup.sh` sets up a lightweight, fast development environment inside Ubuntu 24.04:

- **Core:** `bash`, `ca-certificates`, `curl`, `gnupg`, `unzip`, `xz-utils`, `procps`
- **Dev & Git:** `git`, `gh` (GitHub CLI), `openssh-client`, `jq`, `ripgrep`
- **Languages & AI:** **Node.js 22 LTS**, `npm`, `python3`, `python3-pip`, **`@opencode/cli`** (default free model: `opencode/deepseek-v4.1-flash-free`)

Heavy toolchains (such as Docker, GCC, Go, Rust, or Java) are intentionally omitted to keep storage footprint low; use `git` and `gh` inside OpenCode to offload heavy builds to GitHub Actions.

---

## Requirements

- **OS:** Android 8.0 (API 26) or newer (tested up to Android 16 kernel `6.12`)
- **CPU:** 64-bit **`arm64-v8a`**
- **Storage:** ~500 MB–1 GB free space for Ubuntu 24.04, Node.js 22, tools, and workspace
- **Network:** Active internet connection required for the one-time first-run bootstrap

---

## Architecture

```text
Android App (com.niooon.opencode, Kotlin)
├── MainActivity        Hardened WebView (loopback-only) + Custom Tabs + Runtime Popup
├── RuntimeService      Foreground service + WakeLock + network wait & auto-retry supervision
├── RootfsDownloader    HTTPS-only SHA256SUMS fetch, Range resume, safe tar.gz extraction
├── ProotRunner         Launches libproot.so / libproot-loader.so with Ubuntu 24.04 rootfs
└── SecretStore         Per-install SecureRandom server password (noBackupFilesDir)
        │
        ▼
Embedded Ubuntu 24.04 (arm64)
├── local-proxy.mjs     Loopback auth proxy (127.0.0.1:3000 → 127.0.0.1:4096)
└── opencode server     OpenCode Web UI & runtime (/root/workspace)
```

---

## Security & Verification

- **HTTPS Everywhere:** Cleartext HTTP is disabled globally and permitted strictly for `127.0.0.1` and `localhost`.
- **Verified Rootfs:** Ubuntu 24.04 downloads directly from `cdimage.ubuntu.com` and passes full SHA-256 verification before path-traversal-safe extraction.
- **Hardened WebView:** `allowFileAccess = false`, `allowContentAccess = false`, `MIXED_CONTENT_NEVER_ALLOW`, and loopback-only Basic Auth / camera permission grants.
- **Log Redaction:** Server passwords and common API/token patterns are automatically redacted before logs appear in the UI.
- **Encrypted Signing Secrets:** Private signing keys and passwords are never stored in the repository; CI decodes them ephemerally from GitHub Actions Secrets and removes them immediately after signing.

### Official Release Signer Fingerprint (`v0.1.5+`)

```text
DN:      C=BD, O=Niooon, OU=Android, CN=OpenCode Mobile
RSA:     2048-bit (APK Signature Scheme v2 & v3)
SHA-256: 5286b4ed8d5ca7c8e61e466d54819098865147b82f3e22c767ca4c7549f8974c
```

---

## Build from Source

The included GitHub Actions workflow (`.github/workflows/build-apk.yml`) compiles `termux/proot v5.1.107.105` + static `libtalloc 2.4.2` with Android NDK 27, validates the project, signs the APK, verifies its certificate with `apksigner`, and attaches release artifacts when pushing a `v*` tag.

1. Fork this repository.
2. Add these 4 encrypted secrets under **Settings → Secrets and variables → Actions**:
   - `ANDROID_KEYSTORE_BASE64` — base64-encoded PKCS12 keystore (`.p12`)
   - `ANDROID_KEYSTORE_PASSWORD` — keystore password
   - `ANDROID_KEY_ALIAS` — signing key alias
   - `ANDROID_KEY_PASSWORD` — key password (match keystore password for PKCS12)
3. Trigger **Actions → Build OpenCode Mobile APK**, or push a tag (e.g. `git tag v0.1.6 && git push origin v0.1.6`) to publish a signed GitHub Release automatically.

---

## Repository Structure

```text
.
├── .github/workflows/build-apk.yml   CI build, signing, verification & tag auto-release
├── app/
│   ├── build.gradle.kts              Android config, versioning & fixed signingConfigs
│   └── src/main/
│       ├── assets/bootstrap/         runtime-setup.sh, start-opencode.sh, local-proxy.mjs
│       ├── java/com/niooon/opencode/ Kotlin app shell & runtime supervisor
│       └── res/                      Dark UI layouts, vector icons & network security config
├── scripts/
│   ├── build-proot-android.sh        NDK 27 build for termux/proot + static libtalloc
│   └── validate-project.sh           Static syntax, XML, brace & security checks
├── LICENSE                           MIT License (original app source)
├── THIRD_PARTY_NOTICES.md            Upstream licenses (PRoot GPLv2, talloc LGPLv3, etc.)
└── README.md
```

---

## License

- Original application source code, UI, scripts, and CI configuration are licensed under the [**MIT License**](./LICENSE).
- Native runtime components (`termux/proot`, `libtalloc`) and installed Linux tools remain under their respective licenses — see [**THIRD_PARTY_NOTICES.md**](./THIRD_PARTY_NOTICES.md).
