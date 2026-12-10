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

## WPS / Pixie Dust
- **Панель WPS · Pixie Dust** (`WpsPixieSection`): скан WPS-точек (`wash -i <iface>`), выбор цели, запуск `reaver -i <iface> -b <BSSID> -c <CH> -K -N -vvv`, режим «lock+» (`reaver -L` — игнорировать блокировки WPS), лог в реальном времени, результат PIN / WPA-PSK / SSID.
- **Подбор пароля aircrack-ng** (`AircrackCracker`): выбор файла `.cap/.pcap` с WPA-рукопожатием и словаря (или встроенный `assets/wordlists/common.txt`), запуск `aircrack-ng -w <словарь> [-b <BSSID>] [-e <SSID>] <cap>`, разбор `KEY FOUND! [ ... ]`, кнопка «Стоп». Файлы копируются в `/data/local/tmp/wm_crack`, чтобы root-shell их прочитал.
- **Встроенный движок pixiewps** (`PixieDustEngine`): полная Kotlin-реализация офлайн-алгоритма — режимы `RT/MT/CL (Ralink)` (LFSR из E-Nonce), `eCos simple`, `RTL819x` (glibc random, seed по времени ±1 день, DH с ключом `0x55`), экспериментальные `eCos simplest` / `eCos Knuth`; перебор 4+3 цифр PIN по `E-Hash1/E-Hash2` (HMAC-SHA-256), расшифровка `M5/M7` (AES-128-CBC + KDF) для получения `E-S1/E-S2`, SSID и WPA-PSK.
- **Резервный путь без бинарника `pixiewps`**: если reaver напечатал аргументы `pixiewps` в `-vvv`, PIN считается встроенным движком (`engine = native`). Без `reaver` захват M1–M3 невозможен — панель покажет точную причину.
- **Разрешение бинарников**: `nativeLibraryDir/lib{reaver,wash,pixiewps}.so` → `filesDir/bin` (из `assets/bin/<abi>/`) → системные пути (Termux/NetHunter). `LD_LIBRARY_PATH` выставляется автоматически.

### WPS-бинарники в APK (arm64-v8a)
В проект уже положены готовые файлы:
- `app/src/main/jniLibs/arm64-v8a/libreaver.so`, `libwash.so`, `libpixiewps.so`
- `app/src/main/assets/bin/arm64-v8a/reaver`, `wash`, `pixiewps`

Версии: reaver/wash `1.6.6` (t6x, статически с libpcap, shim `ualarm` для Bionic), pixiewps `1.4.2` (Termux). Все три — ELF64 AArch64 PIE, `PT_INTERP=/system/bin/linker64`, зависят только от `libc/libm/libdl`.

Пересборка: `./scripts/fetch_wps_tools.sh` (нужен Android NDK r26+ и `patchelf`). Проверка наличия: `./gradlew :app:checkWpsBinaries`.

Лицензии: reaver/wash — GPL-2.0 (<https://github.com/t6x/reaver-wps-fork-t6x>), pixiewps — GPL-3.0+ (<https://github.com/wiire-a/pixiewps>). При распространении APK соблюдайте требования GPL (доступность исходников).


Скрипт `scripts/fetch_aireplay_ng.sh` позволяет загрузить готовые статические сборки (через `AIREPLAY_ARM64_URL` / `AIREPLAY_ARMV7_URL`) или кросс-компилировать `aircrack-ng` с помощью Android NDK. Для проверки наличия бинарников перед сборкой используйте:
```bash
./gradlew :app:checkAireplayBinaries assembleDebug
```
