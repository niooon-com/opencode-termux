#!/data/data/com.termux/files/usr/bin/bash
# Installs the latest opencode inside a Debian proot environment managed by Termux.
# This script is executed by the Termux app through the RUN_COMMAND API.

DIR="/data/data/com.termux/files/home/.opencode-termux"
LOG="$DIR/install.log"
export DEBIAN_FRONTEND=noninteractive
export PATH="/data/data/com.termux/files/usr/bin:$PATH"

mkdir -p "$DIR"

if command -v tee >/dev/null 2>&1; then
    exec > >(tee -a "$LOG") 2>&1
else
    exec >>"$LOG" 2>&1
fi

termux-wake-lock >/dev/null 2>&1 || true
trap 'termux-wake-unlock >/dev/null 2>&1 || true' EXIT

echo "=== OpenCode installer started: $(date) ==="
echo "Prefix: $PREFIX"

AVAILABLE_KB=$(df -k "$HOME" 2>/dev/null | awk 'NR==2 {print $4}')
if [ -n "$AVAILABLE_KB" ] && [ "$AVAILABLE_KB" -lt 1500000 ]; then
    echo "ERROR: Not enough free storage. At least ~1.5 GB is required, found $((AVAILABLE_KB / 1024)) MB."
    exit 1
fi

echo "--- Updating Termux package lists ---"
pkg update -y || true

echo "--- Installing proot-distro ---"
if ! command -v proot-distro >/dev/null 2>&1; then
    pkg install -y proot-distro || { echo "ERROR: could not install proot-distro"; exit 1; }
fi

if ! proot-distro login debian -- true >/dev/null 2>&1; then
    echo "--- Installing Debian rootfs (this may take a while) ---"
    proot-distro install debian || { echo "ERROR: could not install Debian rootfs"; exit 1; }
fi

echo "--- Installing latest opencode inside Debian ---"
proot-distro login debian -- bash -lc '
set -e
export DEBIAN_FRONTEND=noninteractive
apt-get update
apt-get install -y curl ca-certificates unzip
curl -fsSL https://opencode.ai/install | bash
'
INSTALL_STATUS=$?
if [ $INSTALL_STATUS -ne 0 ]; then
    echo "ERROR: opencode installer failed with status $INSTALL_STATUS"
    exit $INSTALL_STATUS
fi

OC_PATH=$(proot-distro login debian -- bash -lc 'for p in /root/.opencode/bin/opencode /root/.local/bin/opencode /usr/local/bin/opencode; do if [ -x "$p" ]; then echo "$p"; exit 0; fi; done; command -v opencode 2>/dev/null || true' | tr -d '\r' | head -n 1)
if [ -z "$OC_PATH" ]; then
    echo "ERROR: opencode binary was not found after installation"
    exit 1
fi
echo "$OC_PATH" > "$DIR/opencode-path"
echo "opencode binary: $OC_PATH"

OC_VERSION=$(proot-distro login debian -- "$OC_PATH" --version 2>/dev/null | tr -d '\r' | head -n 1)
if [ -z "$OC_VERSION" ]; then
    OC_VERSION="unknown"
fi
echo "$OC_VERSION" > "$DIR/version"
echo "opencode version: $OC_VERSION"

touch "$DIR/installed"
echo "=== OpenCode installer finished: $(date) ==="
