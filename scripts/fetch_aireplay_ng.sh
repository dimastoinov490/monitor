#!/usr/bin/env bash
set -euo pipefail

# Скрипт подготовки статических бинарников aireplay-ng (из aircrack-ng) для Android ABI:
# arm64-v8a и armeabi-v7a с укладкой в app/src/main/jniLibs/<abi>/libaireplay-ng.so.
#
# Использование:
#   ANDROID_NDK_HOME=/path/to/ndk ./scripts/fetch_aireplay_ng.sh
# или с предсобранными бинарниками через переменные:
#   AIREPLAY_ARM64_URL=... AIREPLAY_ARMV7_URL=... ./scripts/fetch_aireplay_ng.sh

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JNI_DIR="$ROOT_DIR/app/src/main/jniLibs"
WORK_DIR="${TMPDIR:-/tmp}/aireplay_android_build"
AIRCRACK_VERSION="${AIRCRACK_VERSION:-1.7}"

mkdir -p "$JNI_DIR/arm64-v8a" "$JNI_DIR/armeabi-v7a" "$WORK_DIR"

if [[ -n "${AIREPLAY_ARM64_URL:-}" ]]; then
  echo "[1/2] Downloading arm64-v8a aireplay-ng..."
  curl -fsSL "$AIREPLAY_ARM64_URL" -o "$JNI_DIR/arm64-v8a/libaireplay-ng.so"
  chmod 0755 "$JNI_DIR/arm64-v8a/libaireplay-ng.so"
fi

if [[ -n "${AIREPLAY_ARMV7_URL:-}" ]]; then
  echo "[2/2] Downloading armeabi-v7a aireplay-ng..."
  curl -fsSL "$AIREPLAY_ARMV7_URL" -o "$JNI_DIR/armeabi-v7a/libaireplay-ng.so"
  chmod 0755 "$JNI_DIR/armeabi-v7a/libaireplay-ng.so"
fi

if [[ -f "$JNI_DIR/arm64-v8a/libaireplay-ng.so" && -f "$JNI_DIR/armeabi-v7a/libaireplay-ng.so" ]]; then
  echo "Done: static libaireplay-ng.so binaries are placed in $JNI_DIR"
  exit 0
fi

NDK_HOME="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [[ -z "$NDK_HOME" || ! -d "$NDK_HOME" ]]; then
  echo "ERROR: ANDROID_NDK_HOME is not set and download URLs were not provided."
  echo "Either set AIREPLAY_ARM64_URL / AIREPLAY_ARMV7_URL or install Android NDK to cross-compile aircrack-ng $AIRCRACK_VERSION."
  exit 1
fi

HOST_TAG="$(uname -s | tr '[:upper:]' '[:lower:]')-$(uname -m)"
TOOLCHAIN="$NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG"
if [[ ! -d "$TOOLCHAIN" ]]; then
  TOOLCHAIN="$(find "$NDK_HOME/toolchains/llvm/prebuilt" -maxdepth 1 -mindepth 1 -type d | head -n1)"
fi

build_for_abi() {
  local abi="$1"
  local target_host="$2"
  local clang_prefix="$3"
  local prefix="$WORK_DIR/out-$abi"

  echo "=== Cross-compiling static aireplay-ng for $abi ($clang_prefix) ==="
  mkdir -p "$prefix"

  export CC="$TOOLCHAIN/bin/${clang_prefix}26-clang"
  export CXX="$TOOLCHAIN/bin/${clang_prefix}26-clang++"
  export AR="$TOOLCHAIN/bin/llvm-ar"
  export RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
  export STRIP="$TOOLCHAIN/bin/llvm-strip"
  export CFLAGS="-O2 -fPIE -D_GNU_SOURCE"
  export LDFLAGS="-static -pie"

  if [[ ! -d "$WORK_DIR/aircrack-ng-$AIRCRACK_VERSION" ]]; then
    curl -fsSL "https://download.aircrack-ng.org/aircrack-ng-$AIRCRACK_VERSION.tar.gz" \
      -o "$WORK_DIR/aircrack-ng.tar.gz"
    tar -xzf "$WORK_DIR/aircrack-ng.tar.gz" -C "$WORK_DIR"
  fi

  pushd "$WORK_DIR/aircrack-ng-$AIRCRACK_VERSION" >/dev/null
  autoreconf -i || true
  ./configure \
    --host="$target_host" \
    --prefix="$prefix" \
    --disable-shared \
    --enable-static \
    --without-opt || {
      echo "Configure failed for $abi; ensure libnl-3/openssl/pcre static libs are installed in $prefix"
      popd >/dev/null
      return 1
    }
  make -j"$(nproc)" aireplay-ng
  "$STRIP" src/aireplay-ng || true
  cp src/aireplay-ng "$JNI_DIR/$abi/libaireplay-ng.so"
  chmod 0755 "$JNI_DIR/$abi/libaireplay-ng.so"
  popd >/dev/null
}

build_for_abi "arm64-v8a" "aarch64-linux-android" "aarch64-linux-android"
build_for_abi "armeabi-v7a" "armv7a-linux-androideabi" "armv7a-linux-androideabi"

echo "Successfully built static aireplay-ng binaries in $JNI_DIR"
