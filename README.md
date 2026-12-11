# Monitor Mode

Android-приложение (`minSdk 26+`, Kotlin + Jetpack Compose, Material 3) для root-диагностики (`uid=0`) встроенного Wi-Fi адаптера, безопасного переключения в Monitor Mode, живого сканирования сетей 802.11, проверки инъекции пакетов и безопасного каскадного возврата в Managed Mode без перезагрузки телефона.

## Возможности
- **Адаптивная проверка совместимости (`CompatibilityChecker`)**: определяет встроенный Wi-Fi интерфейс (исключая USB OTG / RNDIS), `ifindex`, драйвер/чипсет, версию ядра, режимы/каналы `iw phy` и динамически находит sysfs-параметры (например, `/sys/module/wlan/parameters/con_mode`).
- **Безопасный каскадный возврат (`MonitorModeController`)**: блокировка параллельных переключений (`Mutex` + `AtomicBoolean`), сброс журнала шагов на диск (`fsync`) перед опасными командами. Выход из Monitor Mode двухступенчатый:
  1. **Плавный выход (основной путь)**: остановка `tcpdump`/`aireplay-ng`/`hostapd`/`wash`/`reaver`/`aircrack-ng` (`SIGINT`, пауза 500 мс, `SIGKILL` остатков) → `DOWN` → `iw dev <iface> set type managed` → `UP` → проверка `managed` и флага `UP`, затем мягкое `svc wifi enable`. Драйвер не перезагружается: нет `svc wifi disable/enable` пары, нет `ip addr flush` и нет удаления `p2p0`/`wlan1` — именно эти шаги вызывали повторную инициализацию драйвера (icnss/qcacld) и панику ядра с выключением телефона.
  2. **Полный каскад (только если плавный выход не удался)**: 6 шагов с возвратом `con_mode`, `svc wifi disable → enable` и увеличенными паузами `1200–1500 мс`.
- **Живой 802.11 сканер (`WifiMonitorScanner`)**: парсинг BSSID, SSID (включая скрытые), канала/частоты (`2.4 / 5 GHz`), RSSI (`dBm`) и защиты, которую объявляет роутер: `Open`, `WEP`, `WPA-PSK`, `WPA2-PSK`, `WPA/WPA2`, `WPA3-SAE`, `WPA2/WPA3`, `OWE`, `WPA2-Enterprise (802.1X)`. Дополнительно показываются шифр (`CCMP`/`TKIP`/`GCMP`), способ ключа (`PSK`/`SAE`/`802.1X`) и метка `WPS включён` для сетей из WPS-скана. Для каждой сети считается число клиентов: сканер собирает MAC из полей `SA`/`DA` кадров (`BSSID`, unicast, кроме самого роутера) и показывает `Клиентов в эфире: N` и сумму в строке-сводке. Значение растёт по мере захвата: на одном канале без переключения видно больше клиентов. Цифра показывает только тех клиентов, чьи кадры пойманы в эфире; это не список из DHCP-таблицы роутера.
- **Раздел «О программе» (`AboutSection`)**: версия и пакет приложения, версия Android и модель, `ifindex`, драйвер, чипсет, прошивка, MAC, ядро, путь `con_mode`, диапазоны, режимы и каналы чипа, пути найденных инструментов и их состояние.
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
- **Панель WPS · Pixie Dust** (`WpsPixieSection`): два источника списка — «Android-скан» (`cmd wifi list-scan-results`: MAC роутера и реальная защита, без monitor mode) и «Monitor wash» (`wash -i <iface>`); нажатие на сеть открывает выбор действия — «Pixie Dust» (`reaver -i <iface> -b <BSSID> -c <CH> -K 1 -N -vvv`), «Pixie Dust Force» (после захвата рукопожатия `pixiewps ... --mode 3 --force`, полный перебор даты) или `aircrack-ng` (захват рукопожатия `tcpdump` + деаут `aireplay-ng -0`, затем словарь), или `wifite` (`wifite -i <iface> -b <BSSID> -c <CH> --wpa --no-wps --kill --nodeauths --dict <словарь>`; это внешний Python-скрипт — приложение находит его в Termux/NetHunter, в APK его нет, установка: `pkg install wifite`). Есть переключатель «lock+» (`reaver -L`), лог в реальном времени, результат PIN / WPA-PSK / SSID. Сеть можно выбрать и в главном сканере по кнопке «WPS».
- **Встроенное Linux-окружение (`LinuxEnvironment`)**: в APK лежит `assets/linux/kali-arm64.rootfs` — Kali Linux (arm64) с Python 3, wifite 3.0.0, aircrack-ng (`airodump-ng`, `aireplay-ng`, `aircrack-ng`), `reaver`, `pixiewps`, `iw` и `net-tools`. Файл весит около 66 МБ, после распаковки — около 220 МБ, на телефоне нужно около 700 МБ свободного места. Готовится один раз кнопкой «Подготовить окружение»: приложение распаковывает архив в `/data/local/tmp/wm_linux/root` и ставит маркер `.wm_ready`. Запуск идёт через `chroot` с bind-mount `/dev`, `/sys`, `/proc`; нужен root. Если окружение готово, wifite запускается из него, иначе из Termux. wifite внутри `chroot` стартует как `/usr/sbin/wifite`, и к аргументам добавляется `--crack`, чтобы после захвата рукопожатия шёл подбор по словарю. Пакет `tshark` убран из образа ради размера: wifite 3.0 работает через резервный путь на `scapy` и `aircrack-ng`.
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
