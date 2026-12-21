#!/usr/bin/env bash
set -euo pipefail

# Builds arm64-v8a libproot.so and libproot-loader.so from upstream
# termux/proot (v5.1.107.105, GPLv2 — standalone PRoot, NO Termux app code),
# statically linked against libtalloc (talloc 2.4.2) using the Android NDK.
# Fixes modern Android + Ubuntu 24.04 syscall issues (statx, openat2, clone3, fchmodat2, f2fs).

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="${ROOT_DIR}/app/src/main/jniLibs/arm64-v8a"
WORK_DIR="${PROOT_BUILD_DIR:-/tmp/build-proot-v5}"
TALLOC_V="2.4.2"
PROOT_V="5.1.107.105"

mkdir -p "$OUT_DIR"

NDK_DIR="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR" ]; then
  echo "ERROR: ANDROID_NDK_HOME (or ANDROID_NDK_ROOT) must point to an installed Android NDK."
  exit 1
fi

TOOLCHAIN="${NDK_DIR}/toolchains/llvm/prebuilt/linux-$(uname -m)"
API=26
export AR="${TOOLCHAIN}/bin/llvm-ar"
export CC="${TOOLCHAIN}/bin/aarch64-linux-android${API}-clang"
export CXX="${TOOLCHAIN}/bin/aarch64-linux-android${API}-clang++"
export LD="${CC}"
export RANLIB="${TOOLCHAIN}/bin/llvm-ranlib"
export STRIP="${TOOLCHAIN}/bin/llvm-strip"
export OBJCOPY="${TOOLCHAIN}/bin/llvm-objcopy"
export OBJDUMP="${TOOLCHAIN}/bin/llvm-objdump"
export READELF="${TOOLCHAIN}/bin/llvm-readelf"

rm -rf "$WORK_DIR"
mkdir -p "$WORK_DIR/static/include" "$WORK_DIR/static/lib" "$WORK_DIR/pybin"

if ! command -v python >/dev/null 2>&1; then
  ln -sf "$(command -v python3)" "$WORK_DIR/pybin/python"
  export PATH="$WORK_DIR/pybin:$PATH"
fi
export PYTHON=python3

echo "=== 1/3 Building static libtalloc ${TALLOC_V} (arm64-v8a, API ${API}) ==="
cd "$WORK_DIR"
git clone --depth 1 https://github.com/green-green-avk/build-proot-android.git "$WORK_DIR/bpa-helpers"
curl -fsSL "https://download.samba.org/pub/talloc/talloc-${TALLOC_V}.tar.gz" | tar -xz -C "$WORK_DIR"
cd "$WORK_DIR/talloc-${TALLOC_V}"

cat > cross-answers.txt <<'CROSS'
Checking uname sysname type: "Linux"
Checking uname machine type: "aarch64"
Checking uname release type: "dontcare"
Checking uname version type: "dontcare"
Checking simple C program: OK
rpath library support: OK
-Wl,--version-script support: FAIL
Checking getconf LFS_CFLAGS: OK
Checking for large file support without additional flags: OK
Checking for -D_FILE_OFFSET_BITS=64: OK
Checking for -D_LARGE_FILES: OK
Checking correct behavior of strtoll: OK
Checking for working strptime: OK
Checking for C99 vsnprintf: OK
Checking for HAVE_SHARED_MMAP: OK
Checking for HAVE_MREMAP: OK
Checking for HAVE_INCOHERENT_MMAP: OK
Checking for HAVE_SECURE_MKSTEMP: OK
Checking getconf large file support flags work: OK
Checking for HAVE_IFACE_IFCONF: FAIL
CROSS

PATH="${WORK_DIR}/bpa-helpers/target-mock-bin:${PATH}" \
  ./configure build --without-gettext --prefix="${WORK_DIR}/static" --disable-rpath --disable-python \
  --cross-compile --cross-answers=cross-answers.txt

"${AR}" rcs "${WORK_DIR}/static/lib/libtalloc.a" bin/default/talloc*.o
cp -f talloc.h "${WORK_DIR}/static/include/"

echo "=== 2/3 Building termux/proot v${PROOT_V} (arm64-v8a, API ${API}) ==="
cd "$WORK_DIR"
curl -fsSL "https://github.com/termux/proot/archive/refs/tags/v${PROOT_V}.tar.gz" | tar -xz -C "$WORK_DIR"
cd "$WORK_DIR/proot-${PROOT_V}/src"

export CPPFLAGS="-D_FILE_OFFSET_BITS=64 -D_GNU_SOURCE -DARG_MAX=131072 -DVERSION=\\\"${PROOT_V}\\\" -DPROOT_UNBUNDLE_LOADER=\\\".\\\" -I. -I./ -I${WORK_DIR}/static/include"
export CFLAGS="-O2 -Wno-implicit-function-declaration -Wno-int-conversion -Wno-incompatible-pointer-types -Wno-deprecated-declarations -Wno-unused-parameter -Wno-sign-compare"
export LDFLAGS="-L${WORK_DIR}/static/lib -ltalloc -Wl,-z,noexecstack"

make -j"$(nproc)" V=1 \
  CC="$CC" LD="$LD" AR="$AR" STRIP="$STRIP" OBJCOPY="$OBJCOPY" OBJDUMP="$OBJDUMP" \
  PROOT_UNBUNDLE_LOADER=. \
  CPPFLAGS="$CPPFLAGS" CFLAGS="$CFLAGS" LDFLAGS="$LDFLAGS" \
  proot loader/loader

echo "=== 3/3 Packaging native libraries into ${OUT_DIR} ==="
rm -f "${OUT_DIR}/libproot-loader32.so"
cp -f proot "${OUT_DIR}/libproot.so"
cp -f loader/loader "${OUT_DIR}/libproot-loader.so"
"$STRIP" "${OUT_DIR}/libproot.so"
"$STRIP" "${OUT_DIR}/libproot-loader.so"
chmod 755 "${OUT_DIR}/libproot.so" "${OUT_DIR}/libproot-loader.so"

ls -lh "$OUT_DIR"
file "${OUT_DIR}"/*.so || true
