#!/usr/bin/env bash
set -euo pipefail

# Гибридная подготовка Wi-Fi бинарников и разделяемых .so-библиотек для Android (arm64-v8a / Bionic).
#
# Источники:
#   1. Официальные пакеты Termux AArch64 (https://packages.termux.dev/apt/termux-main и termux-root)
#      — загрузка индексов, разрешение зависимостей, проверка SHA256/размера, распаковка .deb.
#   2. Официальный исходный код компонентов, отсутствующих в бинарном индексе Termux
#      (aircrack-ng 1.7 и hostapd 2.11), с кросс-компиляцией через Android NDK против sysroot Termux.
#   3. Полная нормализация SONAME/DT_NEEDED/RUNPATH ($ORIGIN), рекурсивная проверка зависимостей,
#      валидация ELF64 AArch64 (ET_DYN PIE, PT_INTERP=/system/bin/linker64) и символов Android Bionic (API 26+).

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ABI="arm64-v8a"
JNI_DIR="$ROOT_DIR/app/src/main/jniLibs/$ABI"
ASSETS_BIN_DIR="$ROOT_DIR/app/src/main/assets/bin/$ABI"
WORK_DIR="${TMPDIR:-/tmp}/wifi_bins_prep"
SYSROOT="$WORK_DIR/sysroot-arm64"
TERMUX_USR="$SYSROOT/data/data/com.termux/files/usr"
DEBS_DIR="$WORK_DIR/debs"
SRC_DIR="$WORK_DIR/src"

TERMUX_MAIN_MIRROR="${TERMUX_MAIN_MIRROR:-https://packages.termux.dev/apt/termux-main}"
TERMUX_ROOT_MIRROR="${TERMUX_ROOT_MIRROR:-https://packages.termux.dev/apt/termux-root}"

AIRCRACK_VERSION="${AIRCRACK_VERSION:-1.7}"
AIRCRACK_SHA256="05a704e3c8f7792a17315080a21214a4448fd2452c1b0dd5226a3a55f90b58c3"
HOSTAPD_VERSION="${HOSTAPD_VERSION:-2.11}"
HOSTAPD_SHA256="2b3facb632fd4f65e32f4bf82a76b4b72c501f995a4f62e330219fe7aed1747a"
ANDROID_API_LEVEL="${ANDROID_API_LEVEL:-26}"

log() {
  echo "[prepare_wifi_bins] $*"
}

fail() {
  echo "[prepare_wifi_bins] ERROR: $*" >&2
  exit 1
}

require_cmd() {
  local cmd="$1"
  command -v "$cmd" >/dev/null 2>&1 || fail "Не найдена обязательная утилита '$cmd'."
}

for cmd in curl python3 dpkg-deb readelf nm patchelf make autoconf automake libtoolize pkg-config tar; do
  require_cmd "$cmd"
done

find_android_ndk() {
  local candidates=()
  if [[ -n "${ANDROID_NDK_HOME:-}" ]]; then candidates+=("$ANDROID_NDK_HOME"); fi
  if [[ -n "${ANDROID_NDK_ROOT:-}" ]]; then candidates+=("$ANDROID_NDK_ROOT"); fi
  for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "/opt/android/sdk" "/usr/local/lib/android/sdk"; do
    if [[ -n "$sdk" && -d "$sdk/ndk" ]]; then
      while IFS= read -r d; do
        candidates+=("$d")
      done < <(find "$sdk/ndk" -mindepth 1 -maxdepth 1 -type d | sort -Vr)
    fi
  done
  for c in "${candidates[@]}"; do
    if [[ -d "$c/toolchains/llvm/prebuilt" ]]; then
      echo "$c"
      return 0
    fi
  done
  return 1
}

NDK_HOME="$(find_android_ndk)" || fail "Android NDK не найден. Установите NDK или задайте ANDROID_NDK_HOME."
HOST_TAG="$(uname -s | tr '[:upper:]' '[:lower:]')-$(uname -m)"
TOOLCHAIN="$NDK_HOME/toolchains/llvm/prebuilt/$HOST_TAG"
if [[ ! -d "$TOOLCHAIN" ]]; then
  TOOLCHAIN="$(find "$NDK_HOME/toolchains/llvm/prebuilt" -mindepth 1 -maxdepth 1 -type d | head -n1)"
fi
[[ -d "$TOOLCHAIN/bin" ]] || fail "Не найден LLVM toolchain в NDK: $TOOLCHAIN"

NDK_CC="$TOOLCHAIN/bin/aarch64-linux-android${ANDROID_API_LEVEL}-clang"
NDK_CXX="$TOOLCHAIN/bin/aarch64-linux-android${ANDROID_API_LEVEL}-clang++"
NDK_AR="$TOOLCHAIN/bin/llvm-ar"
NDK_RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
NDK_STRIP="$TOOLCHAIN/bin/llvm-strip"
NDK_BIONIC_DIR="$TOOLCHAIN/sysroot/usr/lib/aarch64-linux-android/${ANDROID_API_LEVEL}"

[[ -x "$NDK_CC" ]] || fail "Не найден компилятор NDK: $NDK_CC"
[[ -x "$NDK_CXX" ]] || fail "Не найден C++ компилятор NDK: $NDK_CXX"
[[ -d "$NDK_BIONIC_DIR" ]] || fail "Не найден sysroot Bionic API $ANDROID_API_LEVEL: $NDK_BIONIC_DIR"

log "Используется Android NDK: $NDK_HOME (API $ANDROID_API_LEVEL)"

# 0. Сохраняем заранее собранные бинарники reaver/wash/pixiewps.
#    Их нет в индексе Termux, они лежат в репозитории и не должны теряться
#    при пересоздании каталогов ниже (иначе APK остаётся без WPS-инструментов).
PRESERVED_DIR="$WORK_DIR/preserved"
rm -rf "$PRESERVED_DIR"
mkdir -p "$PRESERVED_DIR/assets" "$PRESERVED_DIR/jni"
for name in reaver wash pixiewps; do
  if [[ -f "$ASSETS_BIN_DIR/$name" ]]; then
    cp -p "$ASSETS_BIN_DIR/$name" "$PRESERVED_DIR/assets/$name"
  fi
done
for name in libreaver.so libwash.so libpixiewps.so; do
  if [[ -f "$JNI_DIR/$name" ]]; then
    cp -p "$JNI_DIR/$name" "$PRESERVED_DIR/jni/$name"
  fi
done

rm -rf "$JNI_DIR" "$ASSETS_BIN_DIR" "$SYSROOT"
mkdir -p "$JNI_DIR" "$ASSETS_BIN_DIR" "$WORK_DIR" "$DEBS_DIR" "$SRC_DIR" "$SYSROOT"

# 1. Загрузка индексов официальных репозиториев Termux AArch64 и распаковка .deb пакетов
MAIN_INDEX="$WORK_DIR/termux-main-aarch64-Packages"
ROOT_INDEX="$WORK_DIR/termux-root-aarch64-Packages"

log "Загрузка индекса Termux main (aarch64): $TERMUX_MAIN_MIRROR"
curl -fsSL --retry 3 --connect-timeout 20 --max-time 60 \
  "$TERMUX_MAIN_MIRROR/dists/stable/main/binary-aarch64/Packages" -o "$MAIN_INDEX" \
  || fail "Не удалось скачать индекс termux-main."
[[ -s "$MAIN_INDEX" ]] || fail "Пустой индекс termux-main."

log "Загрузка индекса Termux root (aarch64): $TERMUX_ROOT_MIRROR"
curl -fsSL --retry 3 --connect-timeout 20 --max-time 60 \
  "$TERMUX_ROOT_MIRROR/dists/root/stable/binary-aarch64/Packages" -o "$ROOT_INDEX" \
  || fail "Не удалось скачать индекс termux-root."
[[ -s "$ROOT_INDEX" ]] || fail "Пустой индекс termux-root."

TERMUX_STATUS_FILE="$WORK_DIR/termux_resolution.env"

python3 - "$MAIN_INDEX" "$ROOT_INDEX" "$TERMUX_MAIN_MIRROR" "$TERMUX_ROOT_MIRROR" "$DEBS_DIR" "$SYSROOT" "$TERMUX_STATUS_FILE" <<'PY'
import hashlib
import os
import subprocess
import sys
import urllib.request

main_idx, root_idx, main_mirror, root_mirror, debs_dir, sysroot, status_file = sys.argv[1:8]

def parse_index(path, mirror):
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        raw = f.read()
    entries = {}
    for block in raw.strip().split("\n\n"):
        pkg = ver = fn = sha = size = None
        deps = []
        for line in block.splitlines():
            if line.startswith("Package: "):
                pkg = line[9:].strip()
            elif line.startswith("Version: "):
                ver = line[9:].strip()
            elif line.startswith("Filename: "):
                fn = line[10:].strip()
            elif line.startswith("SHA256: "):
                sha = line[8:].strip()
            elif line.startswith("Size: "):
                size = int(line[6:].strip())
            elif line.startswith("Depends: "):
                for part in line[9:].split(","):
                    name = part.strip().split("|")[0].split("(")[0].split(":")[0].strip()
                    if name:
                        deps.append(name)
        if pkg and fn and sha:
            entries[pkg] = {
                "pkg": pkg,
                "version": ver or "?",
                "filename": fn,
                "sha256": sha,
                "size": size,
                "deps": deps,
                "mirror": mirror,
            }
    return entries

catalog = {}
catalog.update(parse_index(main_idx, main_mirror))
catalog.update(parse_index(root_idx, root_mirror))

has_aircrack_deb = "aircrack-ng" in catalog
has_hostapd_deb = "hostapd" in catalog
print(f"[prepare_wifi_bins] Наличие в индексе Termux aarch64: aircrack-ng={has_aircrack_deb}, hostapd={has_hostapd_deb}")

required_roots = ["libnl", "openssl", "pcre", "pcre2", "libsqlite", "zlib", "libc++", "libpcap"]
if has_aircrack_deb:
    required_roots.append("aircrack-ng")
if has_hostapd_deb:
    required_roots.append("hostapd")

skip_non_elf = {"ca-certificates", "termux-tools", "dash", "bash", "debianutils"}
visited = set()
queue = list(required_roots)
resolved = []

while queue:
    cur = queue.pop(0)
    if cur in visited or cur in skip_non_elf:
        continue
    if cur not in catalog:
        raise SystemExit(f"Обязательный пакет Termux '{cur}' не найден в индексах aarch64.")
    visited.add(cur)
    resolved.append(catalog[cur])
    for dep in catalog[cur]["deps"]:
        if dep not in visited and dep not in skip_non_elf:
            queue.append(dep)

for item in sorted(resolved, key=lambda x: x["pkg"]):
    pkg = item["pkg"]
    ver = item["version"]
    url = f"{item['mirror']}/{item['filename']}"
    deb_name = os.path.basename(item["filename"]).replace(":", "_")
    deb_path = os.path.join(debs_dir, deb_name)

    need_download = True
    if os.path.isfile(deb_path):
        digest = hashlib.sha256(open(deb_path, "rb").read()).hexdigest()
        if digest == item["sha256"]:
            need_download = False

    if need_download:
        print(f"[prepare_wifi_bins] Скачивание {pkg} ({ver}): {url}")
        req = urllib.request.Request(url, headers={"User-Agent": "Monitor-Build/1.0"})
        with urllib.request.urlopen(req, timeout=60) as resp, open(deb_path, "wb") as out:
            out.write(resp.read())

    data = open(deb_path, "rb").read()
    got_sha = hashlib.sha256(data).hexdigest()
    if got_sha != item["sha256"]:
        raise SystemExit(f"Ошибка целостности SHA256 для {pkg}: получено {got_sha}, ожидалось {item['sha256']}")
    if item["size"] is not None and len(data) != item["size"]:
        raise SystemExit(f"Ошибка размера .deb для {pkg}: получено {len(data)}, ожидалось {item['size']}")

    subprocess.run(["dpkg-deb", "-x", deb_path, sysroot], check=True)
    print(f"[prepare_wifi_bins] Распакован и проверен пакет: {pkg}={ver}")

with open(status_file, "w", encoding="utf-8") as sf:
    sf.write(f"HAS_AIRCRACK_DEB={'1' if has_aircrack_deb else '0'}\n")
    sf.write(f"HAS_HOSTAPD_DEB={'1' if has_hostapd_deb else '0'}\n")
PY

# shellcheck disable=SC1090
source "$TERMUX_STATUS_FILE"
[[ -d "$TERMUX_USR/lib" && -d "$TERMUX_USR/include" ]] || fail "Sysroot Termux не содержит usr/lib или usr/include."

# 2. Получение / сборка aircrack-ng (aireplay-ng, aircrack-ng, airmon-ng)
AIREPLAY_SRC_BIN=""
AIRCRACK_SRC_BIN=""
AIRMON_SRC_SCRIPT=""

if [[ "$HAS_AIRCRACK_DEB" == "1" ]]; then
  AIREPLAY_SRC_BIN="$(find "$SYSROOT" -name "aireplay-ng" -type f | head -n1 || true)"
  AIRCRACK_SRC_BIN="$(find "$SYSROOT" -name "aircrack-ng" -type f | head -n1 || true)"
  AIRMON_SRC_SCRIPT="$(find "$SYSROOT" -name "airmon-ng" -type f | head -n1 || true)"
fi

if [[ -z "$AIREPLAY_SRC_BIN" || -z "$AIRCRACK_SRC_BIN" || -z "$AIRMON_SRC_SCRIPT" ]]; then
  log "Пакет aircrack-ng отсутствует в бинарном индексе Termux (перенесён в disabled-packages); сборка официального aircrack-ng $AIRCRACK_VERSION через Android NDK..."
  AC_TARBALL="$SRC_DIR/aircrack-ng-${AIRCRACK_VERSION}.tar.gz"
  if [[ ! -s "$AC_TARBALL" ]] || [[ "$(sha256sum "$AC_TARBALL" | awk '{print $1}')" != "$AIRCRACK_SHA256" ]]; then
    curl -fsSL --retry 3 --connect-timeout 20 --max-time 120 \
      "https://github.com/aircrack-ng/aircrack-ng/archive/refs/tags/${AIRCRACK_VERSION}.tar.gz" -o "$AC_TARBALL" \
      || curl -fsSL --retry 3 --connect-timeout 20 --max-time 120 \
        "https://download.aircrack-ng.org/aircrack-ng-${AIRCRACK_VERSION}.tar.gz" -o "$AC_TARBALL" \
      || fail "Не удалось скачать исходники aircrack-ng $AIRCRACK_VERSION."
  fi
  GOT_AC_SHA="$(sha256sum "$AC_TARBALL" | awk '{print $1}')"
  [[ "$GOT_AC_SHA" == "$AIRCRACK_SHA256" ]] || fail "SHA256 aircrack-ng не совпадает ($GOT_AC_SHA != $AIRCRACK_SHA256)"

  AC_BUILD_DIR="$SRC_DIR/aircrack-ng-${AIRCRACK_VERSION}"
  rm -rf "$AC_BUILD_DIR"
  tar -xzf "$AC_TARBALL" -C "$SRC_DIR"
  [[ -d "$AC_BUILD_DIR" ]] || fail "Не найден каталог после распаковки $AC_TARBALL"

  (
    cd "$AC_BUILD_DIR"
    export CC="$NDK_CC"
    export CXX="$NDK_CXX"
    export AR="$NDK_AR"
    export RANLIB="$NDK_RANLIB"
    export STRIP="$NDK_STRIP"
    export PKG_CONFIG_SYSROOT_DIR="$SYSROOT"
    export PKG_CONFIG_LIBDIR="$TERMUX_USR/lib/pkgconfig"
    export CPPFLAGS="-I$TERMUX_USR/include -I$TERMUX_USR/include/libnl3"
    export CFLAGS="-O2 -fPIE -D_GNU_SOURCE"
    export CXXFLAGS="-O2 -fPIE -D_GNU_SOURCE"
    export LDFLAGS="-pie -L$TERMUX_USR/lib -Wl,-rpath,\$ORIGIN"

    NOCONFIGURE=1 ./autogen.sh
    ./configure \
      --host="aarch64-linux-android" \
      --prefix="/data/local/tmp/wm_bin" \
      --enable-static \
      --disable-shared \
      --with-static-simd=arm-neon \
      --without-opt \
      --with-libpcap-include="$TERMUX_USR/include" \
      --with-libpcap-lib="$TERMUX_USR/lib" \
      --with-sqlite3="$TERMUX_USR" \
      ac_cv_prog_RFKILL="/system/bin/rfkill"

    make -j"$(nproc)" aireplay-ng aircrack-ng
    make -C scripts airmon-ng
  )

  AIREPLAY_SRC_BIN="$AC_BUILD_DIR/aireplay-ng"
  AIRCRACK_SRC_BIN="$AC_BUILD_DIR/aircrack-ng"
  AIRMON_SRC_SCRIPT="$AC_BUILD_DIR/scripts/airmon-ng"
fi

[[ -f "$AIREPLAY_SRC_BIN" ]] || fail "Бинарник aireplay-ng не получен."
[[ -f "$AIRCRACK_SRC_BIN" ]] || fail "Бинарник aircrack-ng не получен."
[[ -f "$AIRMON_SRC_SCRIPT" ]] || fail "Скрипт airmon-ng не получен."

# 3. Получение / сборка hostapd
HOSTAPD_SRC_BIN=""
if [[ "$HAS_HOSTAPD_DEB" == "1" ]]; then
  HOSTAPD_SRC_BIN="$(find "$SYSROOT" -name "hostapd" -type f | head -n1 || true)"
fi

if [[ -z "$HOSTAPD_SRC_BIN" ]]; then
  log "Пакет hostapd отсутствует в официальном индексе Termux; сборка официального hostapd $HOSTAPD_VERSION (w1.fi) через Android NDK..."
  HP_TARBALL="$SRC_DIR/hostapd-${HOSTAPD_VERSION}.tar.gz"
  if [[ ! -s "$HP_TARBALL" ]] || [[ "$(sha256sum "$HP_TARBALL" | awk '{print $1}')" != "$HOSTAPD_SHA256" ]]; then
    curl -fsSL --retry 3 --connect-timeout 20 --max-time 120 \
      "https://w1.fi/releases/hostapd-${HOSTAPD_VERSION}.tar.gz" -o "$HP_TARBALL" \
      || fail "Не удалось скачать исходники hostapd $HOSTAPD_VERSION."
  fi
  GOT_HP_SHA="$(sha256sum "$HP_TARBALL" | awk '{print $1}')"
  [[ "$GOT_HP_SHA" == "$HOSTAPD_SHA256" ]] || fail "SHA256 hostapd не совпадает ($GOT_HP_SHA != $HOSTAPD_SHA256)"

  HP_BUILD_DIR="$SRC_DIR/hostapd-${HOSTAPD_VERSION}"
  rm -rf "$HP_BUILD_DIR"
  tar -xzf "$HP_TARBALL" -C "$SRC_DIR"
  [[ -d "$HP_BUILD_DIR/hostapd" ]] || fail "Не найден каталог $HP_BUILD_DIR/hostapd"

  (
    cd "$HP_BUILD_DIR/hostapd"
    cp defconfig .config
    sed -i 's/^CONFIG_DRIVER_HOSTAP=.*/# CONFIG_DRIVER_HOSTAP=y/' .config
    sed -i 's/^CONFIG_CTRL_IFACE_DBUS_NEW=.*/# CONFIG_CTRL_IFACE_DBUS_NEW=y/' .config
    sed -i 's/^CONFIG_CTRL_IFACE_DBUS_INTRO=.*/# CONFIG_CTRL_IFACE_DBUS_INTRO=y/' .config
    cat >> .config <<'EOF'
CONFIG_DRIVER_NL80211=y
CONFIG_LIBNL32=y
CONFIG_TLS=openssl
CONFIG_IEEE80211N=y
CONFIG_IEEE80211AC=y
EOF

    export PKG_CONFIG_SYSROOT_DIR="$SYSROOT"
    export PKG_CONFIG_LIBDIR="$TERMUX_USR/lib/pkgconfig"
    make -j"$(nproc)" \
      CC="$NDK_CC" \
      EXTRA_CFLAGS="-O2 -fPIE -I$TERMUX_USR/include -I$TERMUX_USR/include/libnl3" \
      LDFLAGS="-pie -L$TERMUX_USR/lib" \
      LIBS="-lnl-3 -lnl-genl-3 -lssl -lcrypto -ldl" \
      hostapd
  )

  HOSTAPD_SRC_BIN="$HP_BUILD_DIR/hostapd/hostapd"
fi

[[ -f "$HOSTAPD_SRC_BIN" ]] || fail "Бинарник hostapd не получен."

# 4. Укладка бинарников в jniLibs/arm64-v8a и assets/bin/arm64-v8a
cp -L "$AIREPLAY_SRC_BIN" "$JNI_DIR/libaireplay-ng.so"
cp -L "$AIRCRACK_SRC_BIN" "$JNI_DIR/libaircrack-ng.so"
cp -L "$HOSTAPD_SRC_BIN" "$JNI_DIR/libhostapd.so"

cp -L "$AIREPLAY_SRC_BIN" "$ASSETS_BIN_DIR/aireplay-ng"
cp -L "$AIRCRACK_SRC_BIN" "$ASSETS_BIN_DIR/aircrack-ng"
cp -L "$HOSTAPD_SRC_BIN" "$ASSETS_BIN_DIR/hostapd"
cp -L "$AIRMON_SRC_SCRIPT" "$ASSETS_BIN_DIR/airmon-ng"

# Адаптация shebang скрипта airmon-ng под Android (/system/bin/sh)
sed -i '1s|^#!/bin/sh|#!/system/bin/sh|' "$ASSETS_BIN_DIR/airmon-ng"
sed -i '1s|^#!/usr/bin/env sh|#!/system/bin/sh|' "$ASSETS_BIN_DIR/airmon-ng"
chmod 0755 "$ASSETS_BIN_DIR/airmon-ng"

for bin in "$JNI_DIR/libaireplay-ng.so" "$JNI_DIR/libaircrack-ng.so" "$JNI_DIR/libhostapd.so" \
           "$ASSETS_BIN_DIR/aireplay-ng" "$ASSETS_BIN_DIR/aircrack-ng" "$ASSETS_BIN_DIR/hostapd"; do
  "$NDK_STRIP" --strip-unneeded "$bin"
  chmod 0755 "$bin"
done

# 5. Рекурсивное разрешение DT_NEEDED, копирование .so, нормализация SONAME/RUNPATH, проверка ELF и Android Bionic
python3 - "$JNI_DIR" "$ASSETS_BIN_DIR" "$TERMUX_USR/lib" "$NDK_BIONIC_DIR" "$NDK_STRIP" <<'PY'
import os
import re
import shutil
import struct
import subprocess
import sys

jni_dir, assets_dir, termux_lib, bionic_dir, strip_bin = sys.argv[1:6]

BIONIC_PUBLIC_LIBS = {
    "libc.so",
    "libm.so",
    "libdl.so",
    "liblog.so",
    "libandroid.so",
}

FORBIDDEN_GLIBC_LIBS = {
    "libc.so.6",
    "libm.so.6",
    "libdl.so.2",
    "libpthread.so.0",
    "librt.so.1",
    "libstdc++.so.6",
    "ld-linux-aarch64.so.1",
}

def normalize_soname(name: str) -> str:
    return re.sub(r"\.so(\.[0-9]+)+$", ".so", name)

def parse_elf(path: str) -> dict:
    with open(path, "rb") as f:
        data = f.read()
    if len(data) < 64 or data[:4] != b"\x7fELF":
        raise RuntimeError(f"Файл {path} не является ELF.")
    ei_class, ei_data = data[4], data[5]
    if ei_class != 2 or ei_data != 1:
        raise RuntimeError(f"Файл {path} не является ELF64 little-endian (class={ei_class}, data={ei_data}).")
    e_type, e_machine, _, _, e_phoff, e_shoff, _, _, e_phentsize, e_phnum, e_shentsize, e_shnum, _ = struct.unpack_from(
        "<HHIQQQIHHHHHH", data, 16
    )
    if e_machine != 183:
        raise RuntimeError(f"Файл {path} имеет неверную архитектуру e_machine={e_machine} (ожидалось 183 / AArch64).")
    if e_type != 3:
        raise RuntimeError(f"Файл {path} должен быть ET_DYN (PIE или .so), получено e_type={e_type}.")

    interp = None
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, _, p_offset, _, _, p_filesz, _, _ = struct.unpack_from("<IIQQQQQQ", data, off)
        if p_type == 3:
            interp = data[p_offset:p_offset + p_filesz].rstrip(b"\x00").decode("utf-8", errors="replace")

    str_tables = {}
    dyn_off = dyn_size = dyn_link = None
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        _, sh_type, _, _, sh_offset, sh_size, sh_link, _, _, _ = struct.unpack_from("<IIQQQQIIQQ", data, off)
        if sh_type == 3:
            str_tables[i] = data[sh_offset:sh_offset + sh_size]
        elif sh_type == 6:
            dyn_off, dyn_size, dyn_link = sh_offset, sh_size, sh_link

    needed = []
    soname = None
    runpath = None
    rpath = None
    if dyn_off is not None and dyn_link in str_tables:
        dynstr = str_tables[dyn_link]
        def get_str(idx):
            end = dynstr.find(b"\x00", idx)
            return dynstr[idx:end].decode("utf-8", errors="replace")
        for p in range(dyn_off, dyn_off + dyn_size, 16):
            d_tag, d_val = struct.unpack_from("<qQ", data, p)
            if d_tag == 0:
                break
            if d_tag == 1:
                needed.append(get_str(d_val))
            elif d_tag == 14:
                soname = get_str(d_val)
            elif d_tag == 15:
                rpath = get_str(d_val)
            elif d_tag == 29:
                runpath = get_str(d_val)

    return {
        "e_type": e_type,
        "e_machine": e_machine,
        "interp": interp,
        "needed": needed,
        "soname": soname,
        "rpath": rpath,
        "runpath": runpath,
    }

def find_lib(dep_name: str) -> str:
    norm = normalize_soname(dep_name)
    for candidate in (dep_name, norm):
        p = os.path.join(termux_lib, candidate)
        if os.path.exists(p):
            return os.path.realpath(p)
    for entry in sorted(os.listdir(termux_lib)):
        if entry == dep_name or entry.startswith(norm + "."):
            p = os.path.join(termux_lib, entry)
            if os.path.exists(p):
                return os.path.realpath(p)
    raise RuntimeError(f"Не найдена разделяемая библиотека '{dep_name}' в sysroot Termux ({termux_lib}).")

def patch_elf_file(path: str, is_shared_lib: bool, soname: str | None = None):
    info = parse_elf(path)
    for dep in info["needed"]:
        if dep in FORBIDDEN_GLIBC_LIBS:
            raise RuntimeError(f"Обнаружена несовместимая glibc-зависимость '{dep}' в {path}.")
        norm = normalize_soname(dep)
        if dep != norm:
            subprocess.run(["patchelf", "--replace-needed", dep, norm, path], check=True)
    if is_shared_lib and soname:
        info = parse_elf(path)
        if info["soname"] != soname:
            subprocess.run(["patchelf", "--set-soname", soname, path], check=True)
    info = parse_elf(path)
    if info["runpath"] != "$ORIGIN" or info["rpath"] is not None:
        subprocess.run(["patchelf", "--set-rpath", "$ORIGIN", path], check=True)

# Шаг A: патчим основные бинарники и рекурсивно подтягиваем все .so в jniLibs/arm64-v8a
executables_in_jni = {"libaireplay-ng.so", "libaircrack-ng.so", "libhostapd.so"}
processed = set()
queue = [os.path.join(jni_dir, f) for f in sorted(executables_in_jni)]
seen_sonames = {}

while queue:
    elf_path = queue.pop(0)
    if elf_path in processed:
        continue
    processed.add(elf_path)
    base = os.path.basename(elf_path)
    is_exec = base in executables_in_jni
    if not is_exec:
        patch_elf_file(elf_path, is_shared_lib=True, soname=base)
    else:
        patch_elf_file(elf_path, is_shared_lib=False)

    info = parse_elf(elf_path)
    if is_exec and info["interp"] != "/system/bin/linker64":
        raise RuntimeError(f"Неверный загрузчик PT_INTERP у {elf_path}: {info['interp']} (ожидался /system/bin/linker64)")

    for dep in info["needed"]:
        if dep in BIONIC_PUBLIC_LIBS:
            continue
        norm_dep = normalize_soname(dep)
        dest_so = os.path.join(jni_dir, norm_dep)
        if not os.path.exists(dest_so):
            src_so = find_lib(dep)
            shutil.copy2(src_so, dest_so)
            os.chmod(dest_so, 0o755)
            subprocess.run([strip_bin, "--strip-unneeded", dest_so], check=True)
            patch_elf_file(dest_so, is_shared_lib=True, soname=norm_dep)
            # проверяем что после копирования это валидный ELF64 AArch64 shared object
            so_info = parse_elf(dest_so)
            if so_info["interp"] is not None:
                raise RuntimeError(f"Библиотека {dest_so} неожиданно содержит PT_INTERP={so_info['interp']}")
            queue.append(dest_so)

# Шаг B: патчим и проверяем исполняемые ELF-файлы в assets/bin/arm64-v8a
for name in ("aireplay-ng", "aircrack-ng", "hostapd"):
    asset_bin = os.path.join(assets_dir, name)
    patch_elf_file(asset_bin, is_shared_lib=False)
    info = parse_elf(asset_bin)
    if info["interp"] != "/system/bin/linker64":
        raise RuntimeError(f"Неверный загрузчик PT_INTERP у {asset_bin}: {info['interp']}")

# Шаг C: строгая финальная проверка замкнутости DT_NEEDED и отсутствия дубликатов
all_jni_files = sorted(os.listdir(jni_dir))
all_shared_libs = [f for f in all_jni_files if f not in executables_in_jni]
missing_deps = []

for fname in all_jni_files:
    fpath = os.path.join(jni_dir, fname)
    info = parse_elf(fpath)
    if fname not in executables_in_jni:
        if info["soname"] != fname:
            raise RuntimeError(f"SONAME '{info['soname']}' не совпадает с именем файла '{fname}'")
        if info["soname"] in seen_sonames:
            raise RuntimeError(f"Дубликат библиотеки SONAME '{info['soname']}'")
        seen_sonames[info["soname"]] = fpath
    for dep in info["needed"]:
        if dep in BIONIC_PUBLIC_LIBS:
            continue
        if not os.path.isfile(os.path.join(jni_dir, dep)):
            missing_deps.append((fname, dep))

for name in ("aireplay-ng", "aircrack-ng", "hostapd"):
    fpath = os.path.join(assets_dir, name)
    info = parse_elf(fpath)
    for dep in info["needed"]:
        if dep in BIONIC_PUBLIC_LIBS:
            continue
        if not os.path.isfile(os.path.join(jni_dir, dep)):
            missing_deps.append((f"assets/{name}", dep))

if missing_deps:
    details = ", ".join(f"{src} -> {dep}" for src, dep in missing_deps)
    raise SystemExit(f"Обнаружены недостающие зависимости: {details}")

# Шаг D: проверка всех сильных (U) динамических символов против NDK Bionic API 26 + bundled .so
def nm_syms(path, flag):
    out = subprocess.check_output(["nm", "-D", flag, path], text=True, errors="replace")
    syms = set()
    for line in out.splitlines():
        parts = line.split()
        if not parts:
            continue
        if flag == "--undefined-only":
            # Игнорируем слабые символы ('w'), проверяем только обязательные ('U')
            if len(parts) >= 2 and parts[0] == "U":
                syms.add(parts[-1].split("@")[0])
        else:
            syms.add(parts[-1].split("@")[0])
    return syms

bionic_syms = (
    nm_syms(os.path.join(bionic_dir, "libc.so"), "--defined-only")
    | nm_syms(os.path.join(bionic_dir, "libm.so"), "--defined-only")
    | nm_syms(os.path.join(bionic_dir, "libdl.so"), "--defined-only")
)
bundled_syms = set()
for lib_name in all_shared_libs:
    bundled_syms |= nm_syms(os.path.join(jni_dir, lib_name), "--defined-only")

symbol_errors = []
for check_path in [os.path.join(jni_dir, f) for f in all_jni_files] + [os.path.join(assets_dir, n) for n in ("aireplay-ng", "aircrack-ng", "hostapd")]:
    undef = nm_syms(check_path, "--undefined-only")
    unresolved = sorted(undef - bionic_syms - bundled_syms)
    if unresolved:
        symbol_errors.append((os.path.basename(check_path), unresolved))

if symbol_errors:
    msg = "; ".join(f"{name}: {syms[:8]}" for name, syms in symbol_errors)
    raise SystemExit(f"Несовместимые или отсутствующие символы Android Bionic API 26: {msg}")

# Проверка скрипта airmon-ng
airmon_path = os.path.join(assets_dir, "airmon-ng")
with open(airmon_path, "r", encoding="utf-8", errors="replace") as f:
    first_line = f.readline().strip()
if first_line != "#!/system/bin/sh":
    raise SystemExit(f"airmon-ng должен иметь shebang #!/system/bin/sh, получено: {first_line}")

print("")
print("Wi-Fi Binary Preparation Report")
print("")
print("Architecture: arm64-v8a")
print("")
print("aireplay-ng: INSTALLED")
print("hostapd: INSTALLED")
print("airmon-ng: INSTALLED")
print("aircrack-ng: INSTALLED")
print("")
print("Shared libraries:")
for lib_name in all_shared_libs:
    sz = os.path.getsize(os.path.join(jni_dir, lib_name))
    print(f"- {lib_name} ({sz} bytes)")
print("")
print(f"Missing dependencies: {len(missing_deps)}")
print("")
print("ELF validation: PASSED")
print("Android compatibility checks: PASSED")
PY

# 6. Возврат бинарников reaver/wash/pixiewps, сохранённых на шаге 0
for name in reaver wash pixiewps; do
  if [[ ! -f "$ASSETS_BIN_DIR/$name" ]]; then
    [[ -f "$PRESERVED_DIR/assets/$name" ]] || fail "Не найден бинарник $name — положите его в app/src/main/assets/bin/$ABI/."
    cp -p "$PRESERVED_DIR/assets/$name" "$ASSETS_BIN_DIR/$name"
  fi
  chmod 0755 "$ASSETS_BIN_DIR/$name"
done
for name in libreaver.so libwash.so libpixiewps.so; do
  if [[ ! -f "$JNI_DIR/$name" ]]; then
    [[ -f "$PRESERVED_DIR/jni/$name" ]] || fail "Не найдена библиотека $name — положите её в app/src/main/jniLibs/$ABI/."
    cp -p "$PRESERVED_DIR/jni/$name" "$JNI_DIR/$name"
  fi
  chmod 0755 "$JNI_DIR/$name"
done

log "Подготовка Wi-Fi бинарников для arm64-v8a успешно завершена."
