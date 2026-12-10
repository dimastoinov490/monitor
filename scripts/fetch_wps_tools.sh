#!/usr/bin/env bash
set -euo pipefail

# Сборка WPS-инструментов для Pixie Dust (arm64-v8a, Android Bionic):
#   reaver + wash — из исходников t6x/reaver-wps-fork-t6x 1.6.6, статически с libpcap;
#   pixiewps      — готовый бинарник Termux (root repo) 1.4.2.
#
# Требуется Android NDK (r26+). Скрипт скачивает libpcap/libpcap-static и pixiewps .deb
# из packages.termux.dev, собирает reaver и раскладывает файлы в:
#   app/src/main/jniLibs/arm64-v8a/lib{reaver,wash,pixiewps}.so
#   app/src/main/assets/bin/arm64-v8a/{reaver,wash,pixiewps}
#
# Лицензии: reaver — GPL-2.0, pixiewps — GPL-3.0+. Исходники:
#   https://github.com/t6x/reaver-wps-fork-t6x
#   https://github.com/wiire-a/pixiewps
#
# Переменные:
#   ANDROID_NDK_HOME — путь к NDK (иначе ищется в ANDROID_HOME/ndk);
#   ANDROID_API_LEVEL — API (по умолчанию 26);
#   REAVER_VERSION, PIXIEWPS_VERSION — версии.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ABI="arm64-v8a"
JNI_DIR="$ROOT_DIR/app/src/main/jniLibs/$ABI"
ASSETS_BIN_DIR="$ROOT_DIR/app/src/main/assets/bin/$ABI"
WORK_DIR="${TMPDIR:-/tmp}/wps_tools_build"
API="${ANDROID_API_LEVEL:-26}"
REAVER_VERSION="${REAVER_VERSION:-1.6.6}"
PIXIEWPS_VERSION="${PIXIEWPS_VERSION:-1.4.2}"
TERMUX_MAIN="${TERMUX_MAIN_MIRROR:-https://packages.termux.dev/apt/termux-main}"
TERMUX_ROOT="${TERMUX_ROOT_MIRROR:-https://packages.termux.dev/apt/termux-root}"

log() { echo "[fetch_wps_tools] $*"; }
fail() {
  echo "[fetch_wps_tools] ERROR: $*" >&2
  exit 1
}
require_cmd() { command -v "$1" >/dev/null 2>&1 || fail "Не найдена утилита '$1'."; }

for cmd in curl tar make dpkg-deb python3; do require_cmd "$cmd"; done
command -v patchelf >/dev/null 2>&1 || fail "Нужен patchelf (pip install --user patchelf)."

find_android_ndk() {
  local candidates=()
  [[ -n "${ANDROID_NDK_HOME:-}" ]] && candidates+=("$ANDROID_NDK_HOME")
  [[ -n "${ANDROID_NDK_ROOT:-}" ]] && candidates+=("$ANDROID_NDK_ROOT")
  for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "/opt/android/sdk" "/usr/local/lib/android/sdk"; do
    [[ -n "$sdk" && -d "$sdk/ndk" ]] || continue
    while IFS= read -r d; do candidates+=("$d"); done < <(find "$sdk/ndk" -mindepth 1 -maxdepth 1 -type d | sort -Vr)
  done
  for c in "${candidates[@]}"; do
    [[ -d "$c/toolchains/llvm/prebuilt" ]] && { echo "$c"; return 0; }
  done
  return 1
}

NDK_HOME="$(find_android_ndk)" || fail "Android NDK не найден. Задайте ANDROID_NDK_HOME."
HOST_TAG="$(uname -s | tr '[:upper:]' '[:lower:]')-$(uname -m)"
TOOLCHAIN="$NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG"
[[ -d "$TOOLCHAIN" ]] || TOOLCHAIN="$(find "$NDK_HOME/toolchains/llvm/prebuilt" -mindepth 1 -maxdepth 1 -type d | head -n1)"
CC="$TOOLCHAIN/bin/aarch64-linux-android${API}-clang"
STRIP="$TOOLCHAIN/bin/llvm-strip"
AR="$TOOLCHAIN/bin/llvm-ar"
[[ -x "$CC" ]] || fail "Не найден компилятор NDK: $CC"

mkdir -p "$WORK_DIR" "$JNI_DIR" "$ASSETS_BIN_DIR" "$WORK_DIR/fakelibs"
"$AR" rcs "$WORK_DIR/fakelibs/libpthread.a"

# --- libpcap (Termux, заголовки + статическая библиотека) ---
fetch_termux_deb() {
  local repo="$1" path="$2" out="$3"
  [[ -s "$out" ]] || curl -fsSL --retry 3 --connect-timeout 20 --max-time 180 "$repo/$path" -o "$out" \
    || fail "Не удалось скачать $repo/$path"
}
fetch_termux_deb "$TERMUX_MAIN" "pool/main/libp/libpcap/libpcap_1.11.1_aarch64.deb" "$WORK_DIR/libpcap.deb"
fetch_termux_deb "$TERMUX_MAIN" "pool/main/libp/libpcap-static/libpcap-static_1.11.1_aarch64.deb" "$WORK_DIR/libpcap-static.deb"
rm -rf "$WORK_DIR/pcap" "$WORK_DIR/pcapstatic"
mkdir -p "$WORK_DIR/pcap" "$WORK_DIR/pcapstatic"
dpkg-deb -x "$WORK_DIR/libpcap.deb" "$WORK_DIR/pcap"
dpkg-deb -x "$WORK_DIR/libpcap-static.deb" "$WORK_DIR/pcapstatic"
PCAP_INC="$WORK_DIR/pcap/data/data/com.termux/files/usr/include"
PCAP_A="$WORK_DIR/pcapstatic/data/data/com.termux/files/usr/lib/libpcap.a"
[[ -f "$PCAP_A" && -d "$PCAP_INC" ]] || fail "libpcap из Termux распакован не полностью."

# --- reaver + wash ---
REAVER_DIR="$WORK_DIR/reaver-wps-fork-t6x-$REAVER_VERSION"
if [[ ! -d "$REAVER_DIR" ]]; then
  curl -fsSL --retry 3 --connect-timeout 20 --max-time 120 \
    "https://github.com/t6x/reaver-wps-fork-t6x/archive/refs/tags/v${REAVER_VERSION}.tar.gz" \
    -o "$WORK_DIR/reaver.tar.gz" || fail "Не удалось скачать reaver $REAVER_VERSION."
  tar -xzf "$WORK_DIR/reaver.tar.gz" -C "$WORK_DIR"
fi
[[ -d "$REAVER_DIR/src" ]] || fail "Не найден каталог reaver после распаковки."

cd "$REAVER_DIR/src"
# Bionic не содержит ualarm: добавляем shim через setitimer.
cat > ualarm_shim.h <<'EOF'
#ifndef UALARM_SHIM_H
#define UALARM_SHIM_H
unsigned int ualarm(unsigned int usec, unsigned int interval);
#endif
EOF
cat > ualarm_shim.c <<'EOF'
#include <sys/time.h>
#include "ualarm_shim.h"
unsigned int ualarm(unsigned int usec, unsigned int interval) {
  struct itimerval it;
  it.it_value.tv_sec = usec / 1000000;
  it.it_value.tv_usec = usec % 1000000;
  it.it_interval.tv_sec = interval / 1000000;
  it.it_interval.tv_usec = interval % 1000000;
  return setitimer(ITIMER_REAL, &it, 0);
}
EOF
"$CC" -include "$PWD/ualarm_shim.h" -c -O2 -fPIE ualarm_shim.c -o ualarm_shim.o
make clean >/dev/null 2>&1 || true
make -j"$(nproc)" CC="$CC" CONFDIR=/data/local/tmp \
  CFLAGS_USER="-O2 -fPIE -D_GNU_SOURCE -I$PCAP_INC -include $PWD/ualarm_shim.h" \
  LDFLAGS="-pie -Wl,-z,max-page-size=16384 -static-libgcc -L$WORK_DIR/fakelibs $PCAP_A ualarm_shim.o -lm"
[[ -f reaver ]] || fail "reaver не собрался."

# --- pixiewps (готовый бинарник Termux root repo) ---
fetch_termux_deb "$TERMUX_ROOT" "pool/stable/p/pixiewps/pixiewps_${PIXIEWPS_VERSION}-3_aarch64.deb" "$WORK_DIR/pixiewps.deb"
rm -rf "$WORK_DIR/px"
mkdir -p "$WORK_DIR/px"
dpkg-deb -x "$WORK_DIR/pixiewps.deb" "$WORK_DIR/px"
PIXIEWPS_BIN="$WORK_DIR/px/data/data/com.termux/files/usr/bin/pixiewps"
[[ -f "$PIXIEWPS_BIN" ]] || fail "В .deb не найден бинарник pixiewps."

# --- установка ---
install -m0755 "$REAVER_DIR/src/reaver" "$JNI_DIR/libreaver.so"
install -m0755 "$REAVER_DIR/src/reaver" "$JNI_DIR/libwash.so"
install -m0755 "$PIXIEWPS_BIN" "$JNI_DIR/libpixiewps.so"
install -m0755 "$REAVER_DIR/src/reaver" "$ASSETS_BIN_DIR/reaver"
install -m0755 "$REAVER_DIR/src/reaver" "$ASSETS_BIN_DIR/wash"
install -m0755 "$PIXIEWPS_BIN" "$ASSETS_BIN_DIR/pixiewps"

for f in "$JNI_DIR/libreaver.so" "$JNI_DIR/libwash.so" "$JNI_DIR/libpixiewps.so" \
         "$ASSETS_BIN_DIR/reaver" "$ASSETS_BIN_DIR/wash" "$ASSETS_BIN_DIR/pixiewps"; do
  patchelf --set-rpath '$ORIGIN' "$f"
  "$STRIP" --strip-unneeded "$f" 2>/dev/null || true
  chmod 0755 "$f"
  log "Готово: ${f#"$ROOT_DIR/"}"
done

log "Проверка: ./gradlew :app:checkWpsBinaries"
