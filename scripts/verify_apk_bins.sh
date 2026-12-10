#!/usr/bin/env bash
set -euo pipefail

# Проверка готового APK на фактическое наличие всех обязательных Wi-Fi бинарников (arm64-v8a),
# их разделяемых .so-библиотек, ELF64 AArch64 заголовков, /system/bin/linker64 и замкнутости DT_NEEDED.

APK_PATH="${1:-}"
if [[ -z "$APK_PATH" ]]; then
  APK_PATH="$(find app/build/outputs/apk/debug -maxdepth 2 -name "*.apk" -type f | head -n1 || true)"
fi

if [[ -z "$APK_PATH" || ! -f "$APK_PATH" ]]; then
  echo "[verify_apk_bins] ERROR: APK-файл не найден (${APK_PATH:-пусто})." >&2
  exit 1
fi

echo "[verify_apk_bins] Проверка содержимого APK: $APK_PATH"

python3 - "$APK_PATH" <<'PY'
import os
import struct
import sys
import tempfile
import zipfile

apk_path = sys.argv[1]

REQUIRED_JNI = {
    "lib/arm64-v8a/libreaver.so",
    "lib/arm64-v8a/libwash.so",
    "lib/arm64-v8a/libpixiewps.so",
    "lib/arm64-v8a/libaireplay-ng.so",
    "lib/arm64-v8a/libaircrack-ng.so",
    "lib/arm64-v8a/libhostapd.so",
}

REQUIRED_ASSETS = {
    "assets/bin/arm64-v8a/aireplay-ng",
    "assets/bin/arm64-v8a/aircrack-ng",
    "assets/bin/arm64-v8a/airmon-ng",
    "assets/bin/arm64-v8a/hostapd",
    "assets/bin/arm64-v8a/reaver",
    "assets/bin/arm64-v8a/wash",
    "assets/bin/arm64-v8a/pixiewps",
    "assets/wordlists/common.txt",
}

BIONIC_PUBLIC_LIBS = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so"}

def parse_elf(data: bytes, label: str) -> dict:
    if len(data) < 64 or data[:4] != b"\x7fELF":
        raise RuntimeError(f"{label}: не является ELF")
    if data[4] != 2 or data[5] != 1:
        raise RuntimeError(f"{label}: не является ELF64 little-endian")
    e_type, e_machine, _, _, e_phoff, e_shoff, _, _, e_phentsize, e_phnum, e_shentsize, e_shnum, _ = struct.unpack_from(
        "<HHIQQQIHHHHHH", data, 16
    )
    if e_machine != 183:
        raise RuntimeError(f"{label}: неверная архитектура e_machine={e_machine}, ожидалась AArch64 (183)")
    if e_type != 3:
        raise RuntimeError(f"{label}: ожидался ET_DYN (PIE/SO), получено e_type={e_type}")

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
    return {"interp": interp, "needed": needed, "soname": soname}

with zipfile.ZipFile(apk_path, "r") as zf:
    names = set(zf.namelist())

    missing_entries = sorted((REQUIRED_JNI | REQUIRED_ASSETS) - names)
    if missing_entries:
        raise SystemExit(f"В APK отсутствуют обязательные файлы: {', '.join(missing_entries)}")

    jni_entries = sorted(n for n in names if n.startswith("lib/arm64-v8a/") and n.endswith(".so"))
    jni_basenames = {os.path.basename(n) for n in jni_entries}
    shared_libs = [os.path.basename(n) for n in jni_entries if n not in REQUIRED_JNI]

    if not shared_libs:
        raise SystemExit("В APK отсутствуют разделяемые .so-библиотеки в lib/arm64-v8a/.")

    missing_deps = []
    for entry in jni_entries:
        raw = zf.read(entry)
        if len(raw) == 0:
            raise SystemExit(f"Пустой файл в APK: {entry}")
        info = parse_elf(raw, entry)
        if entry in REQUIRED_JNI and info["interp"] != "/system/bin/linker64":
            raise SystemExit(f"{entry}: неверный PT_INTERP={info['interp']}")
        for dep in info["needed"]:
            if dep in BIONIC_PUBLIC_LIBS:
                continue
            if dep not in jni_basenames:
                missing_deps.append((entry, dep))

    for entry in sorted(REQUIRED_ASSETS):
        raw = zf.read(entry)
        if len(raw) == 0:
            raise SystemExit(f"Пустой файл в APK: {entry}")
        if entry.endswith(".txt"):
            continue
        if entry.endswith("/airmon-ng"):
            first = raw.splitlines()[0].decode("utf-8", errors="replace")
            if first != "#!/system/bin/sh":
                raise SystemExit(f"{entry}: неверный shebang '{first}'")
        else:
            info = parse_elf(raw, entry)
            if info["interp"] != "/system/bin/linker64":
                raise SystemExit(f"{entry}: неверный PT_INTERP={info['interp']}")
            for dep in info["needed"]:
                if dep in BIONIC_PUBLIC_LIBS:
                    continue
                if dep not in jni_basenames:
                    missing_deps.append((entry, dep))

    if missing_deps:
        raise SystemExit("В APK отсутствуют зависимости: " + ", ".join(f"{a} -> {b}" for a, b in missing_deps))

print("APK Binary Verification:")
print(f"  APK: {apk_path}")
print(f"  lib/arm64-v8a entries: {len(jni_entries)}")
for n in jni_entries:
    print(f"    - {os.path.basename(n)}")
print(f"  assets/bin/arm64-v8a entries: {len(REQUIRED_ASSETS)}")
for n in sorted(REQUIRED_ASSETS):
    print(f"    - {os.path.basename(n)}")
print("  Missing dependencies inside APK: 0")
print("APK integration: PASSED")
PY
