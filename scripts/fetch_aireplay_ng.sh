#!/usr/bin/env bash
set -euo pipefail

# Делегирует подготовку arm64-v8a бинарников (aireplay-ng, aircrack-ng, airmon-ng, hostapd и .so-зависимости)
# в основной гибридный скрипт scripts/prepare_wifi_bins.sh.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
exec "$ROOT_DIR/scripts/prepare_wifi_bins.sh" "$@"
