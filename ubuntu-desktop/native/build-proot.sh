#!/usr/bin/env bash
# Builds proot (termux fork) + its loader for Android with the NDK, talloc linked statically.
# Output: app/src/main/jniLibs/<abi>/libproot.so, libproot-loader.so (and libproot-loader32.so on arm64).
#
# Usage: NDK=/path/to/android-ndk-r27c PROOT_SRC=/path/to/termux-proot TALLOC_SRC=/path/to/talloc-2.4.2 \
#        ./native/build-proot.sh [out-dir] [--host-static]
#   --host-static additionally builds a static x86_64 proot that runs on a normal Linux host (for testing).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(dirname "$HERE")"
OUT="${1:-$ROOT/app/src/main/jniLibs}"
HOST_STATIC="${2:-}"
: "${NDK:?set NDK}"; : "${PROOT_SRC:?set PROOT_SRC}"; : "${TALLOC_SRC:?set TALLOC_SRC}"
API=24
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
WORK="${WORK:-$(mktemp -d)}"
VERSION="$(git -C "$PROOT_SRC" describe --tags --always 2>/dev/null || echo termux)"

build_one() { # abi triple static(0/1) dest
  local abi="$1" triple="$2" static="$3" dest="$4"
  local cc="$TC/${triple}${API}-clang"
  local b="$WORK/$abi-$static"
  rm -rf "$b"; mkdir -p "$b/talloc"; cp -r "$PROOT_SRC" "$b/proot"
  # missing include in upstream file (bionic headers don't pull string.h transitively)
  sed -i '1i #include <string.h>' "$b/proot/src/extension/ashmem_memfd/ashmem_memfd.c"
  local sflag=""; [ "$static" = 1 ] && sflag="-static"
  # talloc (single translation unit + shim for samba's lib/replace)
  "$cc" -O2 -fPIC -I"$HERE/talloc-shim" -I"$TALLOC_SRC" -c "$TALLOC_SRC/talloc.c" -o "$b/talloc/talloc.o"
  "$TC/llvm-ar" rcs "$b/talloc/libtalloc.a" "$b/talloc/talloc.o"
  cp "$TALLOC_SRC/talloc.h" "$b/talloc/"
  # proot
  make -s -C "$b/proot/src" \
      CC="$cc" STRIP="$TC/llvm-strip" OBJCOPY="$TC/llvm-objcopy" OBJDUMP="$TC/llvm-objdump" \
      CFLAGS="-I$b/talloc -O2 -DARG_MAX=131072 -DVERSION=\\\"$VERSION\\\"" \
      LDFLAGS="-L$b/talloc -ltalloc -Wl,-z,noexecstack $sflag" proot >/dev/null
  mkdir -p "$dest"
  "$TC/llvm-strip" -o "$dest/libproot.so" "$b/proot/src/proot"
  "$TC/llvm-strip" -o "$dest/libproot-loader.so" "$b/proot/src/loader/loader"
  if [ -f "$b/proot/src/loader/loader-m32" ]; then
    "$TC/llvm-strip" -o "$dest/libproot-loader32.so" "$b/proot/src/loader/loader-m32"
  fi
  echo "built $abi (static=$static) -> $dest"; ls -la "$dest"
}

build_one arm64-v8a aarch64-linux-android 0 "$OUT/arm64-v8a"
build_one x86_64 x86_64-linux-android 0 "$OUT/x86_64"
if [ "$HOST_STATIC" = "--host-static" ]; then
  build_one host-x86_64 x86_64-linux-android 1 "$WORK/host-static"
fi
