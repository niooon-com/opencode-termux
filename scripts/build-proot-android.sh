#!/usr/bin/env bash
set -euo pipefail

# Builds arm64-v8a libproot.so and libproot-loader.so from upstream
# green-green-avk/build-proot-android (statically linked libtalloc, GPLv2).
# No Termux source code is used.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="${ROOT_DIR}/app/src/main/jniLibs/arm64-v8a"
WORK_DIR="${PROOT_BUILD_DIR:-/tmp/build-proot-android}"

mkdir -p "$OUT_DIR"

if [ -f "${OUT_DIR}/libproot.so" ] && [ -f "${OUT_DIR}/libproot-loader.so" ]; then
  echo "Existing arm64-v8a proot libraries found in ${OUT_DIR}; skipping rebuild."
  exit 0
fi

NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR" ]; then
  echo "ERROR: ANDROID_NDK_HOME (or ANDROID_NDK_ROOT) must point to an installed Android NDK."
  exit 1
fi

rm -rf "$WORK_DIR"
echo "Cloning green-green-avk/build-proot-android..."
git clone --depth 1 https://github.com/green-green-avk/build-proot-android.git "$WORK_DIR"

cd "$WORK_DIR"

# Configure build for arm64-v8a only using the installed NDK.
if [ -f ./config ]; then
  sed -i "s|^NDK=.*|NDK=\"${NDK_DIR}\"|" ./config || true
  sed -i "s|^ARCHS=.*|ARCHS=\"arm64-v8a\"|" ./config || true
fi

export NDK="$NDK_DIR"
export ANDROID_NDK="$NDK_DIR"
export ARCHS="arm64-v8a"

if [ -x ./build.sh ]; then
  ./build.sh
else
  bash ./build.sh
fi

PROOT_BIN="$(find "$WORK_DIR" -type f \( -name 'proot' -o -name 'libproot.so' \) -path '*arm64*' | head -n 1 || true)"
LOADER_BIN="$(find "$WORK_DIR" -type f \( -name 'loader' -o -name 'libproot-loader.so' \) -path '*arm64*' ! -name '*32*' | head -n 1 || true)"
LOADER32_BIN="$(find "$WORK_DIR" -type f \( -name 'loader32' -o -name 'libproot-loader32.so' \) -path '*arm64*' | head -n 1 || true)"

if [ -z "$PROOT_BIN" ] || [ -z "$LOADER_BIN" ]; then
  echo "ERROR: Could not locate compiled arm64 proot or loader artifacts in ${WORK_DIR}"
  find "$WORK_DIR" -maxdepth 5 -type f | head -n 60
  exit 1
fi

cp -f "$PROOT_BIN" "${OUT_DIR}/libproot.so"
cp -f "$LOADER_BIN" "${OUT_DIR}/libproot-loader.so"
chmod 755 "${OUT_DIR}/libproot.so" "${OUT_DIR}/libproot-loader.so"

if [ -n "$LOADER32_BIN" ]; then
  cp -f "$LOADER32_BIN" "${OUT_DIR}/libproot-loader32.so"
  chmod 755 "${OUT_DIR}/libproot-loader32.so"
fi

echo "Built and installed native proot binaries:"
ls -lh "$OUT_DIR"
