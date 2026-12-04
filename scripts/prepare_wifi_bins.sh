#!/usr/bin/env bash
set -euo pipefail

# Подготовка бинарников aireplay-ng и hostapd, а также ВСЕХ их разделяемых .so-зависимостей
# в app/src/main/jniLibs/<abi>/ с проверкой ELF-архитектуры и патчингом SONAME/DT_NEEDED.
#
# Скрипт безопасен для CI (GitHub Actions ubuntu-latest): при недоступности сети или апстрим-пакета
# выводит предупреждение и завершается с кодом 0 (если не задан STRICT_WIFI_BINS=1), чтобы не ломать сборку APK.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
JNI_DIR="$ROOT_DIR/app/src/main/jniLibs"
WORK_DIR="${TMPDIR:-/tmp}/wifi_bins_prep"
TERMUX_MIRROR="${TERMUX_MIRROR:-https://packages.termux.dev/apt/termux-main}"
STRICT_WIFI_BINS="${STRICT_WIFI_BINS:-0}"

mkdir -p "$JNI_DIR/arm64-v8a" "$WORK_DIR"

log() {
  echo "[prepare_wifi_bins] $*"
}

warn() {
  echo "[prepare_wifi_bins] WARNING: $*" >&2
}

is_bionic_system_lib() {
  case "$1" in
    libc.so|libc.so.*|libm.so|libm.so.*|libdl.so|libdl.so.*|liblog.so|liblog.so.*|libandroid.so|libz.so|libz.so.*|libvndksupport.so|libstdc++.so|libstdc++.so.*)
      return 0
      ;;
    *)
      return 1
      ;;
  esac
}

normalize_soname() {
  local name="$1"
  echo "$name" | sed -E 's/\.so(\.[0-9]+)+$/.so/'
}

extract_needed_libs() {
  local elf_file="$1"
  if command -v readelf >/dev/null 2>&1; then
    readelf -d "$elf_file" 2>/dev/null | sed -nE 's/.*\(NEEDED\).*\[([^]]+)\].*/\1/p' || true
  elif command -v objdump >/dev/null 2>&1; then
    objdump -p "$elf_file" 2>/dev/null | awk '/NEEDED/ {print $2}' || true
  fi
}

verify_elf_arch() {
  local elf_file="$1"
  local expected_arch_regex="$2"
  if ! command -v readelf >/dev/null 2>&1; then
    return 0
  fi
  local header
  header="$(readelf -h "$elf_file" 2>/dev/null || true)"
  if ! echo "$header" | grep -qiE "Machine:.*${expected_arch_regex}"; then
    warn "Файл $elf_file не прошёл проверку ELF-архитектуры ($expected_arch_regex)"
    return 1
  fi
  return 0
}

find_lib_in_search_dirs() {
  local lib_name="$1"
  shift
  local norm_name
  norm_name="$(normalize_soname "$lib_name")"
  for dir in "$@"; do
    [[ -d "$dir" ]] || continue
    if [[ -f "$dir/$lib_name" ]]; then
      echo "$dir/$lib_name"
      return 0
    fi
    if [[ -f "$dir/$norm_name" ]]; then
      echo "$dir/$norm_name"
      return 0
    fi
    local match
    match="$(find "$dir" -maxdepth 3 \( -name "$lib_name" -o -name "${norm_name}*" \) \( -type f -o -type l \) 2>/dev/null | head -n1 || true)"
    if [[ -n "$match" ]]; then
      echo "$match"
      return 0
    fi
  done
  return 1
}

bundle_deps_and_patch_elf() {
  local abi_dir="$1"
  local expected_arch_regex="$2"
  shift 2
  local search_dirs=("$@")

  local has_patchelf=0
  if command -v patchelf >/dev/null 2>&1; then
    has_patchelf=1
  else
    warn "Утилита patchelf не установлена — пропуск нормализации SONAME/DT_NEEDED."
  fi

  local changed=1
  while [[ "$changed" -eq 1 ]]; do
    changed=0
    for elf in "$abi_dir"/*.so; do
      [[ -f "$elf" ]] || continue
      local needed_list
      needed_list="$(extract_needed_libs "$elf")"
      for dep in $needed_list; do
        local norm_dep
        norm_dep="$(normalize_soname "$dep")"

        if is_bionic_system_lib "$dep"; then
          if [[ "$dep" != "$norm_dep" && "$has_patchelf" -eq 1 ]]; then
            patchelf --replace-needed "$dep" "$norm_dep" "$elf" 2>/dev/null || true
          fi
          continue
        fi

        local dest_lib="$abi_dir/$norm_dep"
        if [[ ! -f "$dest_lib" ]]; then
          local src_lib
          src_lib="$(find_lib_in_search_dirs "$dep" "${search_dirs[@]}" || true)"
          if [[ -n "$src_lib" ]]; then
            cp -L "$src_lib" "$dest_lib"
            chmod 0755 "$dest_lib"
            if verify_elf_arch "$dest_lib" "$expected_arch_regex"; then
              if [[ "$has_patchelf" -eq 1 ]]; then
                patchelf --set-soname "$norm_dep" "$dest_lib" 2>/dev/null || true
                patchelf --set-rpath '$ORIGIN' "$dest_lib" 2>/dev/null || true
              fi
              log "Добавлена разделяемая библиотека: $(basename "$dest_lib")"
              changed=1
            else
              rm -f "$dest_lib"
            fi
          else
            warn "Зависимость $dep (требуется для $(basename "$elf")) не найдена в sysroot."
          fi
        fi

        if [[ "$dep" != "$norm_dep" && "$has_patchelf" -eq 1 ]]; then
          patchelf --replace-needed "$dep" "$norm_dep" "$elf" 2>/dev/null || true
        fi
      done

      if [[ "$has_patchelf" -eq 1 ]]; then
        patchelf --set-rpath '$ORIGIN' "$elf" 2>/dev/null || true
      fi
    done
  done
}

fetch_termux_aarch64_packages() {
  local sysroot="$1"
  local pkg_index="$WORK_DIR/termux-aarch64-Packages"
  mkdir -p "$sysroot"

  if [[ ! -s "$pkg_index" ]]; then
    log "Загрузка индекса Termux aarch64..."
    if ! curl -fsSL --connect-timeout 15 --max-time 45 \
      "$TERMUX_MIRROR/dists/stable/main/binary-aarch64/Packages" -o "$pkg_index"; then
      warn "Не удалось скачать индекс пакетов Termux ($TERMUX_MIRROR)."
      return 1
    fi
  fi

  local resolved_pkgs
  resolved_pkgs="$(python3 - "$pkg_index" <<'PY'
import re, sys

index_path = sys.argv[1]
with open(index_path, "r", encoding="utf-8", errors="replace") as f:
    raw = f.read()

entries = {}
for block in raw.strip().split("\n\n"):
    pkg = None
    filename = None
    depends = []
    for line in block.splitlines():
        if line.startswith("Package: "):
            pkg = line[9:].strip()
        elif line.startswith("Filename: "):
            filename = line[10:].strip()
        elif line.startswith("Depends: "):
            deps_raw = line[9:].strip()
            for part in deps_raw.split(","):
                name = part.strip().split("|")[0].strip().split("(")[0].strip().split(":")[0].strip()
                if name:
                    depends.append(name)
    if pkg and filename:
        entries[pkg] = (filename, depends)

roots = ["aircrack-ng", "hostapd", "libnl", "libpcap", "openssl", "pcre2", "libgcrypt", "libgpg-error", "libc++"]
visited = set()
queue = [r for r in roots if r in entries]
while queue:
    cur = queue.pop(0)
    if cur in visited or cur not in entries:
        continue
    visited.add(cur)
    for d in entries[cur][1]:
        if d not in visited:
            queue.append(d)

for pkg in sorted(visited):
    print(f"{pkg}|{entries[pkg][0]}")
PY
)" || return 1

  while IFS="|" read -r pkg rel_path; do
    [[ -n "$pkg" && -n "$rel_path" ]] || continue
    local deb_file="$WORK_DIR/${pkg}.deb"
    if [[ ! -s "$deb_file" ]]; then
      if ! curl -fsSL --connect-timeout 15 --max-time 60 "$TERMUX_MIRROR/$rel_path" -o "$deb_file"; then
        warn "Пропущен пакет $pkg ($rel_path)"
        continue
      fi
    fi
    dpkg-deb -x "$deb_file" "$sysroot" 2>/dev/null || warn "Ошибка распаковки $deb_file"
  done <<< "$resolved_pkgs"
  return 0
}

prepare_arm64() {
  local abi_dir="$JNI_DIR/arm64-v8a"
  local sysroot="$WORK_DIR/sysroot-arm64"
  local termux_usr="$sysroot/data/data/com.termux/files/usr"

  # 1. Прямые URL, если переданы в окружении
  if [[ -n "${AIREPLAY_ARM64_URL:-}" ]]; then
    log "Загрузка aireplay-ng из AIREPLAY_ARM64_URL..."
    curl -fsSL "$AIREPLAY_ARM64_URL" -o "$abi_dir/libaireplay-ng.so" && chmod 0755 "$abi_dir/libaireplay-ng.so" || warn "Ошибка загрузки AIREPLAY_ARM64_URL"
  fi
  if [[ -n "${HOSTAPD_ARM64_URL:-}" ]]; then
    log "Загрузка hostapd из HOSTAPD_ARM64_URL..."
    curl -fsSL "$HOSTAPD_ARM64_URL" -o "$abi_dir/libhostapd.so" && chmod 0755 "$abi_dir/libhostapd.so" || warn "Ошибка загрузки HOSTAPD_ARM64_URL"
  fi

  # 2. Опциональная кросс-компиляция статических бинарников через Android NDK
  if [[ "${BUILD_STATIC_FROM_SOURCE:-0}" == "1" ]] && [[ -x "$ROOT_DIR/scripts/fetch_aireplay_ng.sh" ]]; then
    "$ROOT_DIR/scripts/fetch_aireplay_ng.sh" || warn "Сборка из исходников завершилась с предупреждением"
  fi

  # 3. Загрузка Android aarch64 бинарников и разделяемых .so из репозитория Termux
  if [[ ! -f "$abi_dir/libaireplay-ng.so" || ! -f "$abi_dir/libhostapd.so" ]]; then
    if fetch_termux_aarch64_packages "$sysroot"; then
      if [[ ! -f "$abi_dir/libaireplay-ng.so" ]]; then
        local aireplay_bin
        aireplay_bin="$(find "$sysroot" \( -name "aireplay-ng" \) -type f 2>/dev/null | head -n1 || true)"
        if [[ -n "$aireplay_bin" ]] && verify_elf_arch "$aireplay_bin" "AArch64"; then
          cp -L "$aireplay_bin" "$abi_dir/libaireplay-ng.so"
          chmod 0755 "$abi_dir/libaireplay-ng.so"
          log "Установлен libaireplay-ng.so для arm64-v8a"
        fi
      fi
      if [[ ! -f "$abi_dir/libhostapd.so" ]]; then
        local hostapd_bin
        hostapd_bin="$(find "$sysroot" \( -name "hostapd" \) -type f 2>/dev/null | head -n1 || true)"
        if [[ -n "$hostapd_bin" ]] && verify_elf_arch "$hostapd_bin" "AArch64"; then
          cp -L "$hostapd_bin" "$abi_dir/libhostapd.so"
          chmod 0755 "$abi_dir/libhostapd.so"
          log "Установлен libhostapd.so для arm64-v8a"
        fi
      fi
    fi
  fi

  # 4. Поиск NEEDED зависимостей, копирование .so и патчинг SONAME/DT_NEEDED через patchelf
  bundle_deps_and_patch_elf "$abi_dir" "AArch64" \
    "$termux_usr/lib" \
    "$sysroot/usr/lib" \
    "$sysroot/lib"

  # 5. Финальная проверка ELF-заголовков всех .so в arm64-v8a
  local count=0
  for elf in "$abi_dir"/*.so; do
    [[ -f "$elf" ]] || continue
    if verify_elf_arch "$elf" "AArch64"; then
      count=$((count + 1))
    else
      rm -f "$elf"
    fi
  done
  log "Готово для arm64-v8a: $count валидных ELF AArch64 бинарников/библиотек в $abi_dir"
  if [[ "$count" -eq 0 && "$STRICT_WIFI_BINS" == "1" ]]; then
    return 1
  fi
}

prepare_armv7_if_requested() {
  local abi_dir="$JNI_DIR/armeabi-v7a"
  if [[ -n "${AIREPLAY_ARMV7_URL:-}" ]]; then
    mkdir -p "$abi_dir"
    curl -fsSL "$AIREPLAY_ARMV7_URL" -o "$abi_dir/libaireplay-ng.so" && chmod 0755 "$abi_dir/libaireplay-ng.so" || true
  fi
  if [[ -n "${HOSTAPD_ARMV7_URL:-}" ]]; then
    mkdir -p "$abi_dir"
    curl -fsSL "$HOSTAPD_ARMV7_URL" -o "$abi_dir/libhostapd.so" && chmod 0755 "$abi_dir/libhostapd.so" || true
  fi
  if [[ -d "$abi_dir" ]]; then
    bundle_deps_and_patch_elf "$abi_dir" "ARM" "$abi_dir" || true
  fi
}

prepare_arm64
prepare_armv7_if_requested
log "Подготовка бинарников завершена."
