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

# Patch config for arm64 (aarch64), installed NDK, and Python 3.12-compatible talloc 2.4.2.
sed -i "s|^NDK=.*|NDK='${NDK_DIR}'|" ./config
sed -i "s|^ARCHS=.*|ARCHS='aarch64'|" ./config
sed -i "s|^TALLOC_V=.*|TALLOC_V='2.4.2'|" ./config
# Match app minSdk 26 so bionic provides telldir/seekdir and modern POSIX APIs
sed -i 's|else API=21|else API=26|' ./config

# Avoid talloc 2.4.2 requiring python3 dev headers when cross-compiling static libtalloc.a.
# Also soften NDK 27 stricter clang warnings on older upstream C code.
sed -i 's|-Werror=implicit-function-declaration|-Wno-implicit-function-declaration -Wno-int-conversion -Wno-incompatible-pointer-types|g' ./make-proot-for-apk.sh

./get-talloc.sh
./get-proot.sh

# talloc 2.4.2 ships waf expecting `python` on some steps; make sure python3 is used cleanly
export PYTHON=python3
if ! command -v python >/dev/null 2>&1; then
  mkdir -p "$WORK_DIR/pybin"
  ln -sf "$(command -v python3)" "$WORK_DIR/pybin/python"
  export PATH="$WORK_DIR/pybin:$PATH"
fi

# Relax talloc cross-answers if 2.4.2 asks extra checks by adding defaults
sed -i 's|./configure build|./configure build --without-gettext|' ./make-talloc-static.sh || true

./make-talloc-static.sh
./make-proot-for-apk.sh

APK_BIN_DIR="${WORK_DIR}/build/root-aarch64/root-apk/bin"
if [ ! -f "${APK_BIN_DIR}/libproot.so" ] || [ ! -f "${APK_BIN_DIR}/libproot-loader.so" ]; then
  echo "ERROR: Expected APK proot artifacts missing in ${APK_BIN_DIR}"
  find "${WORK_DIR}/build" -maxdepth 5 -type f 2>/dev/null | head -n 80
  exit 1
fi

cp -f "${APK_BIN_DIR}/libproot.so" "${OUT_DIR}/libproot.so"
cp -f "${APK_BIN_DIR}/libproot-loader.so" "${OUT_DIR}/libproot-loader.so"
chmod 755 "${OUT_DIR}/libproot.so" "${OUT_DIR}/libproot-loader.so"

if [ -f "${APK_BIN_DIR}/libproot-loader32.so" ]; then
  cp -f "${APK_BIN_DIR}/libproot-loader32.so" "${OUT_DIR}/libproot-loader32.so"
  chmod 755 "${OUT_DIR}/libproot-loader32.so"
fi

echo "Built and installed native proot binaries:"
ls -lh "$OUT_DIR"
file "${OUT_DIR}"/*.so || true
