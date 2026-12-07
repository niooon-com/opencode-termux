# OpenCode Termux

A fork of [Termux](https://github.com/termux/termux-app) that replaces the terminal-first UI with a native
Android chat experience for [opencode](https://opencode.ai). The terminal engine, package environment and
Termux service stay intact behind the scenes; the launcher screen is a native chat UI connected to a local
opencode server.

> This is an independent fork. It is not affiliated with or endorsed by the Termux project or the opencode
> team. The app keeps the `com.termux` package name so the Termux execution model continues to work.

## How it works

1. The Termux bootstrap installs on first launch (upstream behaviour).
2. The chat screen offers a one-tap **Install OpenCode** action. It installs the latest opencode release
   inside a Debian environment powered by `proot-distro`.
3. The app starts `opencode serve` on `127.0.0.1:4096` inside Termux and talks to its HTTP API from a
   native Java/XML chat UI (`ChatActivity` + `OpenCodeClient`).
4. The original Termux terminal remains available from the menu for authentication
   (`opencode auth login`), updates and advanced configuration.

## Features

- Native chat UI: no WebView, Markdown rendering for replies, session persistence, retry flows.
- First-run onboarding: detects whether opencode is installed and shows an install button with live logs.
- Automatic local server start and health polling after installation.
- Bundled installer and server scripts; opencode is kept current via the official installer.
- Terminal menu for advanced setup and authentication.

## Installation

Debug APKs are built by GitHub Actions on every push to `main` and published as releases
(`build-<run id>`). Open the repository's **Releases** page, download the APK and sideload it.

Requirements:

- Android 5.0 (API 21) or newer; a 64-bit (arm64) device is recommended.
- Around 2 GB of free storage for Debian + opencode.
- Internet access during the initial installation.

Notes:

- The app targets Android 9 APIs on purpose, because Android 10+ blocks executing binaries from app data
  for newer target SDKs. For that reason it cannot be published on Google Play.
- Because the package id is `com.termux`, this fork replaces Termux instead of living next to it.
  GitHub debug builds of Termux use the same signing key, so installing this APK over a GitHub Termux
  install keeps its data. Builds from F-Droid or Google Play use a different key and must be uninstalled
  first (uninstalling also removes their data).
- After installing opencode, authenticate a provider from the Terminal menu, for example:

  ```bash
  proot-distro login debian -- bash -lc 'export PATH="$HOME/.opencode/bin:$PATH"; opencode auth login'
  ```

## Building

The included GitHub Actions workflow (`.github/workflows/build-apk.yml`) builds a universal debug APK.

Local build requirements:

- JDK 17
- Android SDK 36, build-tools 36.0.0
- NDK 29.0.14206865

```bash
TERMUX_SPLIT_APKS_FOR_DEBUG_BUILDS=0 ./gradlew :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/`.

## Changes compared to upstream Termux

- `com.termux.app.ChatActivity` is the new launcher: native chat screen, native Material UI.
- `com.termux.app.chat.*`: opencode HTTP client, message model and RecyclerView adapter.
- Bundled installer/server scripts under `app/src/main/assets/opencode/`.
- Localhost cleartext access for the opencode API (`network_security_config.xml`).
- GitHub Actions APK build/publish workflow.

Everything else — terminal emulator, bootstrap installer, sessions, plugins and execution environment —
comes from upstream Termux.

## License

This fork is licensed under the **GNU GPLv3**, the same license as Termux. See [LICENSE.md](LICENSE.md).
Upstream Termux copyright and attribution are retained. Source for this fork is published in this
repository, as required by the GPL.
