# Third-Party Notices

This repository contains original Android application code (`com.niooon.opencode`), UI resources, loopback proxy, bootstrap scripts, and build configuration licensed under the [MIT License](./LICENSE). **No Termux app source code is included.**

The following third-party components are compiled in CI or downloaded directly from official upstream sources during first-run setup and remain governed by their own licenses:

| Component | Version / Source | License | How Used |
| --- | --- | --- | --- |
| [PRoot (`termux/proot`)](https://github.com/termux/proot) | `v5.1.107.105` | GPLv2 | Compiled in GitHub Actions to `libproot.so` and `libproot-loader.so` (`arm64-v8a`). |
| [libtalloc](https://talloc.samba.org/) | `2.4.2` | LGPL-3.0-or-later | Statically linked into `libproot.so` during CI build. |
| [Ubuntu 24.04 Base (`arm64`)](https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/) | Latest `24.04.x` point release | Various (Canonical / OSS) | Downloaded directly on device on first launch and verified via `SHA256SUMS`. |
| [OpenCode CLI (`@opencode/cli`)](https://opencode.ai/) | Latest via npm | MIT / upstream | Installed inside the embedded Ubuntu runtime on first launch. |
| [Node.js LTS](https://nodejs.org/) | `22.x` (NodeSource APT) | MIT | Installed inside Ubuntu for OpenCode and the loopback proxy. |
| [GitHub CLI (`gh`)](https://cli.github.com/) | Latest (official APT repo) | MIT | Installed inside Ubuntu for Git/GitHub Actions workflows. |
| AndroidX (`core-ktx`, `appcompat`, `webkit`, `browser`) | Maven Central | Apache 2.0 | Android shell UI, WebView security APIs, and Chrome Custom Tabs. |
| Kotlin Coroutines & Apache Commons Compress | Maven Central | Apache 2.0 | Background runtime supervision and safe tar.gz extraction. |

All Ubuntu packages installed during bootstrap (`git`, `python3`, `ripgrep`, `jq`, `curl`, `openssh-client`, etc.) are fetched directly from official Ubuntu repositories and remain under their respective open-source licenses.
