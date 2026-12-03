# Monitor Mode

Android-приложение (`minSdk 26+`, Kotlin + Jetpack Compose, Material 3) для root-диагностики (`uid=0`) встроенного Wi-Fi адаптера, безопасного переключения в Monitor Mode, живого сканирования сетей 802.11, проверки инъекции пакетов и безопасного каскадного возврата в Managed Mode без перезагрузки телефона.

## Возможности
- **Адаптивная проверка совместимости (`CompatibilityChecker`)**: определяет встроенный Wi-Fi интерфейс (исключая USB OTG / RNDIS), `ifindex`, драйвер/чипсет, версию ядра, режимы/каналы `iw phy` и динамически находит sysfs-параметры (например, `/sys/module/wlan/parameters/con_mode`).
- **Безопасный каскадный возврат (`MonitorModeController`)**: блокировка параллельных переключений (`Mutex` + `AtomicBoolean`), сброс журнала шагов на диск (`fsync`) перед опасными командами и 6-шаговый выход с паузами:
  1. Остановка сканеров и дочерних процессов (`tcpdump`, `aireplay-ng`) через `SIGINT`/`SIGKILL`.
  2. Перевод затронутых беспроводных интерфейсов в `DOWN` (`ip link set dev <iface> down`).
  3. Переключение `iw dev <iface> set type managed`.
  4. Сброс `con_mode` в `0` (при наличии параметра) + стабилизационная пауза `800–1000 мс` под смену `ifindex`.
  5. Подтверждение `managed` в `iw dev` и поднятие интерфейса (`ip link set dev <iface> up`).
  6. Включение системного стека Android (`svc wifi enable` / `cmd wifi set-wifi-enabled enabled`).
- **Живой 802.11 сканер (`WifiMonitorScanner`)**: парсинг BSSID, SSID (включая скрытые), канала/частоты (`2.4 / 5 GHz`), RSSI (`dBm`) и шифрования (`Open / WEP / WPA / WPA2 / WPA3`) с фильтрацией, сортировкой и фиксацией канала.
- **Интеграция `aireplay-ng` (`AireplayManager` + `PacketInjectionTester`)**: поиск по приоритету `nativeLibraryDir/libaireplay-ng.so` → `filesDir/bin/aireplay-ng` (из `assets/bin/<abi>/aireplay-ng` с `chmod 0755`) → системные пути (`Termux`, `NetHunter chroot`, `/system/bin`, `/system/xbin`).

## Встраивание бинарника `aireplay-ng` в APK
Чтобы `aireplay-ng` работал «из коробки» без Termux/NetHunter, поместите статически собранные бинарники перед сборкой APK одним из двух способов:

1. **Через `jniLibs` (рекомендуется, в манифесте включён `android:extractNativeLibs="true"`)**:
   - `app/src/main/jniLibs/arm64-v8a/libaireplay-ng.so`
   - `app/src/main/jniLibs/armeabi-v7a/libaireplay-ng.so`

2. **Через `assets`**:
   - `app/src/main/assets/bin/arm64-v8a/aireplay-ng`
   - `app/src/main/assets/bin/armeabi-v7a/aireplay-ng`

Скрипт `scripts/fetch_aireplay_ng.sh` позволяет загрузить готовые статические сборки (через `AIREPLAY_ARM64_URL` / `AIREPLAY_ARMV7_URL`) или кросс-компилировать `aircrack-ng` с помощью Android NDK. Для проверки наличия бинарников перед сборкой используйте:
```bash
./gradlew :app:checkAireplayBinaries assembleDebug
```
