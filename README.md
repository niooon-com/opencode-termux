# OpenCode Termux

A native Android chat client for [opencode](https://opencode.ai) that uses the official
[Termux](https://github.com/termux/termux-app) app as its execution environment.

The app package is **`com.niooon.opencodetermux`**, so Android shows our own package name in the
installer and in App info. All shell work — installing opencode, running the local server — happens
inside Termux through its public `RUN_COMMAND` API.

> Independent project. Not affiliated with or endorsed by the Termux project or the opencode team.

## How it works

1. Termux hosts the Debian environment created with `proot-distro` and runs `opencode serve` on
   `127.0.0.1:4096`.
2. This app sends setup commands to `com.termux.app.RunCommandService` using the Termux
   `RUN_COMMAND` API, and receives captured output through a `PendingIntent`.
3. The native Java/XML chat UI (`ChatActivity` + `OpenCodeClient`) talks to the local HTTP API.
4. The Termux app remains available for authentication, updates and logs.

## Features

- Native chat UI: no WebView, Markdown rendering, session persistence and retry handling.
- Guided first run: detects Termux, the command permission and `allow-external-apps`, then offers a
  one-tap opencode installation.
- Install output is captured from Termux and shown in the app when something fails.
- Automatic `opencode serve` startup and health polling.
- Existing installations from earlier versions of this project are reused (`~/.opencode-termux`).

## Requirements

- Android 5.0 (API 21) or newer, 64-bit device recommended.
- Official Termux installed (`com.termux`).
- Around 2 GB of free storage for Debian + opencode.
- Internet access during the initial opencode installation.

## Setup

1. Install **Termux** from its GitHub releases and open it once. Using the GitHub build lets it
   update an existing `com.termux` install without losing data.
2. Install this APK. It lives next to Termux and does not replace it.
3. Open the app and follow the setup card:
   - grant the Termux command permission;
   - enable external commands in Termux:
     ```bash
     mkdir -p ~/.termux && echo "allow-external-apps=true" >> ~/.termux/termux.properties && termux-reload-settings
     ```
   - tap **Install OpenCode**.
4. Authenticate a provider from the Termux menu:

   ```bash
   proot-distro login debian -- bash -lc 'export PATH="$HOME/.opencode/bin:$PATH"; opencode auth login'
   ```

## Installation

Debug APKs are built by GitHub Actions on every push to `main` and published as releases
(`build-<run id>`). Download the APK from the repository's **Releases** page and sideload it.

Notes:

- The app targets Android 9 APIs on purpose because Android 10+ restricts executing binaries from
  app data for newer target SDKs. It is not intended for Google Play.
- Because the package id is `com.niooon.opencodetermux`, it can be installed alongside Termux.
- Termux must not be force-stopped; keep its background notification alive while the server runs.

## Building

The GitHub Actions workflow (`.github/workflows/build-apk.yml`) builds a universal debug APK.

Local build requirements:

- JDK 17
- Android SDK 36, build-tools 36.0.0

```bash
./gradlew :client:assembleDebug
```

The APK is written to `client/build/outputs/apk/debug/`.

## Project layout

- `client/` — the companion chat app (`com.niooon.opencodetermux`).
  - `ChatActivity` — setup state machine, chat screen and server health polling.
  - `TermuxBridge` — `RUN_COMMAND` client and setup checks.
  - `RunResultReceiver` — receives captured stdout/stderr from Termux.
  - `chat/` — opencode HTTP client, message model and RecyclerView adapter.
  - `assets/opencode/` — installer and server scripts executed inside Termux.
- `app/`, `termux-shared/`, `terminal-emulator/`, `terminal-view/` — previous bundled fork kept for
  reference only; they are not part of the current build.

## License

This project is licensed under the **GNU GPLv3**, the same license as Termux. See [LICENSE.md](LICENSE.md).
Upstream Termux copyright and attribution are retained.
