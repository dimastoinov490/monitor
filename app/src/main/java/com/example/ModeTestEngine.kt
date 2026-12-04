package com.example

import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class ModeTestOutcome(val label: String) {
  WORKS("Работает"),
  PARTIAL("Частично / ограничения"),
  UNSUPPORTED("Не поддерживается"),
  ERROR("Ошибка"),
}

data class ModeTestResult(
  val mode: WifiInterfaceMode,
  val bandLabel: String,
  val channelLabel: String?,
  val outcome: ModeTestOutcome,
  val summary: String,
  val details: String,
  val timestamp: String,
  val updatedMode: String? = null,
  val updatedIfIndex: Int? = null,
  val injectionSummary: String? = null,
  val injectionStatus: InjectionStatus? = null,
  val capturedFramesCount: Int? = null,
)

/**
 * Движок реального тестирования каждого режима Wi-Fi адаптера (`monitor`, `AP`, `managed`,
 * `P2P-client`, `P2P-GO`, `IBSS`) с учётом выбранного частотного диапазона и канала из `iw phy`.
 * После тестовых режимов гарантированно восстанавливает `managed` через [SafeManagedRestorer].
 */
class ModeTestEngine(
  private val shellExecutor: ShellExecutor,
  private val modeController: MonitorModeController,
  private val safeManagedRestorer: SafeManagedRestorer,
  private val monitorScanner: WifiMonitorScanner,
  private val packetInjectionTester: PacketInjectionTester,
  private val binaryExtractor: BinaryExtractor = NoOpBinaryExtractor,
) {
  private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

  suspend fun testMode(
    mode: WifiInterfaceMode,
    hardware: WifiHardwareInfo,
    tools: Map<String, ToolLocation>,
    selectedBand: SelectedBandOption,
    selectedChannel: PhyChannelInfo?,
    logger: DiagnosticLogger? = null,
  ): ModeTestResult {
    val iface = hardware.interfaceName
    if (iface.isNullOrBlank()) {
      return makeResult(
        mode = mode,
        band = selectedBand,
        channel = selectedChannel,
        outcome = ModeTestOutcome.ERROR,
        summary = "Встроенный Wi-Fi интерфейс не определён",
        details = "Сначала выполните поиск адаптера (исключая внешние USB OTG устройства).",
      )
    }

    val channelChoice = resolveTargetChannel(
      hardware = hardware,
      band = selectedBand,
      explicitChannel = selectedChannel,
      allowNoIr = (mode == WifiInterfaceMode.MONITOR || mode == WifiInterfaceMode.MANAGED),
    )

    if (selectedBand == SelectedBandOption.BAND_5 &&
      !hardware.supportedBands.contains("5 GHz") &&
      hardware.channelsForBand(SelectedBandOption.BAND_5).isEmpty()
    ) {
      return makeResult(
        mode = mode,
        band = selectedBand,
        channel = selectedChannel,
        outcome = ModeTestOutcome.UNSUPPORTED,
        summary = "Диапазон 5 GHz не поддерживается адаптером",
        details = "В таблице частот iw phy для ${hardware.phyName ?: "phy0"} отсутствуют каналы 5 GHz.",
      )
    }

    logger?.logBefore("Запуск теста режима ${mode.iwName} (${selectedBand.label}${channelChoice?.let { ", CH ${it.channel}" }.orEmpty()}) на $iface")

    return when (mode) {
      WifiInterfaceMode.MONITOR -> testMonitorMode(iface, hardware, tools, selectedBand, channelChoice, logger)
      WifiInterfaceMode.AP -> testApMode(iface, hardware, tools, selectedBand, channelChoice, logger)
      WifiInterfaceMode.MANAGED -> testManagedMode(iface, hardware, tools, selectedBand, channelChoice, logger)
      WifiInterfaceMode.P2P_CLIENT -> testP2pMode(WifiInterfaceMode.P2P_CLIENT, iface, hardware, tools, selectedBand, channelChoice, logger)
      WifiInterfaceMode.P2P_GO -> testP2pMode(WifiInterfaceMode.P2P_GO, iface, hardware, tools, selectedBand, channelChoice, logger)
      WifiInterfaceMode.IBSS -> testIbssMode(iface, hardware, tools, selectedBand, channelChoice, logger)
    }
  }

  private suspend fun testMonitorMode(
    iface: String,
    hardware: WifiHardwareInfo,
    tools: Map<String, ToolLocation>,
    band: SelectedBandOption,
    channel: PhyChannelInfo?,
    logger: DiagnosticLogger?,
  ): ModeTestResult {
    if (!hardware.isModeAvailable(WifiInterfaceMode.MONITOR)) {
      return makeResult(
        mode = WifiInterfaceMode.MONITOR,
        band = band,
        channel = channel,
        outcome = ModeTestOutcome.UNSUPPORTED,
        summary = "Режим monitor не поддерживается ядром/драйвером",
        details = "Ни iw phy (${hardware.supportedModes.joinToString()}), ни sysfs con_mode не поддерживают monitor mode.",
      )
    }

    val iwTool = tools["iw"]
    val ipTool = tools["ip"]
    val tcpdumpTool = tools["tcpdump"]

    val switchRes = modeController.enterMonitorMode(
      iface = iface,
      iwTool = iwTool,
      ipTool = ipTool,
      conModePath = hardware.conModePath,
      previousIfIndex = hardware.ifIndex,
      stopActiveProcesses = { monitorScanner.stop(logger) },
      logger = logger,
    )

    if (!switchRes.isMonitorMode || !switchRes.success) {
      safeManagedRestorer.restoreManaged(
        iface = iface,
        iwTool = iwTool,
        ipTool = ipTool,
        conModePath = hardware.conModePath,
        stopActiveProcesses = { monitorScanner.stop(logger) },
        logger = logger,
      )
      return makeResult(
        mode = WifiInterfaceMode.MONITOR,
        band = band,
        channel = channel,
        outcome = ModeTestOutcome.ERROR,
        summary = "Не удалось перевести $iface в monitor mode",
        details = switchRes.reason,
        updatedMode = "managed",
        updatedIfIndex = switchRes.currentIfIndex,
      )
    }

    val targetCh = channel?.channel ?: if (band == SelectedBandOption.BAND_5) 36 else 6
    if (iwTool?.isAvailable == true) {
      val chRes = shellExecutor.executeRoot(iwTool.formatInvocation("dev $iface set channel $targetCh"), timeoutMs = 2_500L)
      logger?.logAfter(chRes)
    }

    var capturedFrames = 0
    var captureNote: String
    if (tcpdumpTool?.isAvailable == true) {
      val tcpCmd = tcpdumpTool.formatInvocation("-l -n -e -v -i $iface -c 10", timeoutSeconds = 4)
      logger?.logBefore("Запуск захвата 802.11 кадров на $iface (CH $targetCh, до 4 сек)")
      val tcpRes = shellExecutor.executeRoot(tcpCmd, timeoutMs = 6_500L)
      logger?.logAfter(tcpRes)
      val parsed = WifiHardwareParser.parseTcpdumpCapture(tcpRes.stdout, tcpRes.stderr)
      capturedFrames = parsed.capturedFrames
      monitorScanner.ingestBatchOutput(tcpRes.stdout, fallbackChannel = targetCh)
      captureNote = parsed.summaryLine
    } else {
      captureNote = "tcpdump не найден — проверка по счётчику rx_packets"
    }

    if (capturedFrames == 0) {
      val rxBefore = readRxPackets(iface)
      delay(900L)
      val rxAfter = readRxPackets(iface)
      val delta = if (rxBefore != null && rxAfter != null) (rxAfter - rxBefore).coerceAtLeast(0L) else 0L
      if (delta > 0L) {
        capturedFrames = delta.toInt()
        captureNote = "Прирост rx_packets на CH $targetCh: +$delta"
      }
    }

    val injRes = packetInjectionTester.runInjectionTest(
      iface = iface,
      isMonitorMode = true,
      iwTool = iwTool,
      targetChannel = targetCh,
      logger = logger,
    )

    val operNote = if (switchRes.linkStatus.isOperStateDownWithUpFlag) {
      " (operstate=down при UP — норма для драйвера)"
    } else ""

    val outcome = when {
      capturedFrames > 0 && injRes.status == InjectionStatus.WORKING -> ModeTestOutcome.WORKS
      capturedFrames > 0 -> ModeTestOutcome.WORKS
      injRes.status == InjectionStatus.WORKING -> ModeTestOutcome.WORKS
      else -> ModeTestOutcome.PARTIAL
    }

    val summary = buildString {
      append("Мониторинг активен на CH $targetCh$operNote; ")
      append(captureNote)
      append("; инъекция: ")
      append(
        when (injRes.status) {
          InjectionStatus.WORKING -> "подтверждена"
          InjectionStatus.BLOCKED_BY_DRIVER -> "заблокирована чипом (нужен USB OTG)"
          InjectionStatus.NOT_FOUND -> "бинарник aireplay-ng отсутствует"
          InjectionStatus.LAUNCH_ERROR -> "ошибка запуска утилиты (exit=${injRes.exitCode ?: "?"})"
          else -> "ошибка/таймаут"
        },
      )
    }

    // Пользователь остаётся в рабочем режиме monitor для сканирования сетей (есть кнопка безопасного возврата)
    return makeResult(
      mode = WifiInterfaceMode.MONITOR,
      band = band,
      channel = channel ?: PhyChannelInfo(targetCh, 0, band.label),
      outcome = outcome,
      summary = summary,
      details = "Режим: ${switchRes.reportedType ?: "monitor"}, ifindex=${switchRes.currentIfIndex ?: "—"}. ${injRes.summary}",
      updatedMode = switchRes.reportedType ?: "monitor",
      updatedIfIndex = switchRes.currentIfIndex,
      injectionSummary = injRes.summary,
      injectionStatus = injRes.status,
      capturedFramesCount = capturedFrames,
    )
  }

  private suspend fun testApMode(
    iface: String,
    hardware: WifiHardwareInfo,
    tools: Map<String, ToolLocation>,
    band: SelectedBandOption,
    channel: PhyChannelInfo?,
    logger: DiagnosticLogger?,
  ): ModeTestResult {
    if (!hardware.isModeSupportedInPhy(WifiInterfaceMode.AP)) {
      return makeResult(
        mode = WifiInterfaceMode.AP,
        band = band,
        channel = channel,
        outcome = ModeTestOutcome.UNSUPPORTED,
        summary = "Режим AP не заявлен в iw phy",
        details = "Поддерживаемые режимы ${hardware.phyName ?: "phy0"}: ${hardware.supportedModes.joinToString().ifBlank { "не определены" }}.",
      )
    }

    if (channel?.isDisabled == true) {
      return makeResult(
        mode = WifiInterfaceMode.AP,
        band = band,
        channel = channel,
        outcome = ModeTestOutcome.UNSUPPORTED,
        summary = "Выбранный канал ${channel.channel} отключён (disabled)",
        details = "Регуляторные ограничения запрещают запуск AP на канале ${channel.channel} (${channel.frequencyMhz} MHz).",
      )
    }

    val iwTool = tools["iw"]
    val ipTool = tools["ip"]
    val targetCh = channel?.channel ?: if (band == SelectedBandOption.BAND_5) 36 else 6
    val regWarning = buildString {
      if (channel?.isNoIr == true) append("Канал $targetCh помечен (no IR) — пассивное ограничение для AP. ")
      if (channel?.isRadarDetection == true) append("Канал $targetCh требует проверки радаров (DFS / radar detection). ")
      if (!hardware.apMaxClientsNote.isNullOrBlank()) append("Лимит iw phy: ${hardware.apMaxClientsNote}.")
    }.trim()

    val tempConfPath = "/data/local/tmp/wm_hostapd_probe.conf"
    var apModeSet = false
    var apInterfaceUp = false
    var hostapdConfirmed = false
    var hostapdNote = ""
    var driverError = ""

    return try {
      monitorScanner.stop(logger)
      shellExecutor.executeRoot("svc wifi disable", timeoutMs = 3_500L).also { logger?.logAfter(it) }
      delay(300L)

      val downCmd = if (ipTool?.isAvailable == true) ipTool.formatInvocation("link set dev $iface down") else "ifconfig $iface down"
      shellExecutor.executeRoot(downCmd, timeoutMs = 3_000L).also { logger?.logAfter(it) }
      delay(350L)

      if (iwTool?.isAvailable == true) {
        val apCmd1 = iwTool.formatInvocation("dev $iface set type __ap")
        logger?.logBefore("Переключение $iface в режим AP ($apCmd1)")
        var apRes = shellExecutor.executeRoot(apCmd1, timeoutMs = 3_500L)
        logger?.logAfter(apRes)

        if (!apRes.isSuccess) {
          val apCmd2 = iwTool.formatInvocation("dev $iface set type ap")
          apRes = shellExecutor.executeRoot(apCmd2, timeoutMs = 3_500L)
          logger?.logAfter(apRes)
        }

        if (!apRes.isSuccess) {
          driverError = apRes.stderr.ifBlank { apRes.stdout }
        }
        delay(350L)
      }

      val upCmd = if (ipTool?.isAvailable == true) ipTool.formatInvocation("link set dev $iface up") else "ifconfig $iface up"
      val upRes = shellExecutor.executeRoot(upCmd, timeoutMs = 3_500L)
      logger?.logAfter(upRes)
      delay(350L)

      val iwAfter = if (iwTool?.isAvailable == true) {
        shellExecutor.executeRoot(iwTool.formatInvocation("dev"), timeoutMs = 3_000L)
      } else null
      val parsedAfter = WifiHardwareParser.parseIwDev(iwAfter?.stdout.orEmpty()).firstOrNull { it.name == iface }
      apModeSet = parsedAfter?.type.equals("AP", ignoreCase = true) ||
        parsedAfter?.type.equals("__ap", ignoreCase = true)

      val ipAfter = shellExecutor.executeRoot(
        if (ipTool?.isAvailable == true) ipTool.formatInvocation("link show dev $iface") else "ifconfig $iface",
        timeoutMs = 2_500L,
      )
      apInterfaceUp = WifiHardwareParser.evaluateInterfaceLinkStatus(ipAfter.stdout, null).hasUpFlag

      // Пробуем реальный запуск hostapd (из nativeLibraryDir/filesDir/bin с LD_LIBRARY_PATH или из системы/chroot)
      val hostapdTool = tools["hostapd"]?.takeIf { it.isAvailable }
        ?: binaryExtractor.resolveHostapd(shellExecutor).toolLocation
      if (hostapdTool != null && hostapdTool.isAvailable) {
        val missingLib = hostapdTool.missingSharedLib
        if (!missingLib.isNullOrBlank()) {
          hostapdNote = BinaryRunner.formatLinkerFailureMessage(
            binaryName = "hostapd",
            output = "CANNOT LINK EXECUTABLE: library \"$missingLib\" not found",
          )
        } else {
          val hwMode = if (targetCh >= 32) "a" else "g"
          val confContent = "interface=$iface\ndriver=nl80211\nssid=MonitorDiagAP\nhw_mode=$hwMode\nchannel=$targetCh\n"
          shellExecutor.executeRoot("printf %s '$confContent' > $tempConfPath", timeoutMs = 2_000L)
          val probeCmd = hostapdTool.formatInvocation("-dd $tempConfPath", timeoutSeconds = 3)
          logger?.logBefore("Пробный запуск hostapd (${hostapdTool.sourceLabel}) на CH $targetCh ($hwMode)")
          val hRes = shellExecutor.executeRoot(probeCmd, timeoutMs = 5_000L)
          logger?.logAfter(hRes)
          val combined = "${hRes.stdout}\n${hRes.stderr}"
          hostapdConfirmed = combined.contains("AP-ENABLED", ignoreCase = true) ||
            combined.contains("Setup of interface done", ignoreCase = true)
          hostapdNote = when {
            hostapdConfirmed ->
              "hostapd (${hostapdTool.sourceLabel}) успешно инициализировал SoftAP (AP-ENABLED на CH $targetCh)"
            BinaryRunner.hasLinkerFailure(combined) ->
              BinaryRunner.formatLinkerFailureMessage("hostapd", combined)
            combined.contains("no IR", ignoreCase = true) || combined.contains("not allowed", ignoreCase = true) ->
              "hostapd отклонён регулятором для канала $targetCh (no IR / DFS)"
            else ->
              "hostapd завершился с ошибкой: ${hRes.stderr.ifBlank { hRes.stdout }.lineSequence().lastOrNull().orEmpty()}"
          }
        }
      } else {
        hostapdNote = "Бинарник hostapd не найден (jniLibs / assets / система) — проверено переключение nl80211 в type AP"
      }

      val outcome = when {
        hostapdConfirmed && regWarning.isEmpty() -> ModeTestOutcome.WORKS
        apModeSet && apInterfaceUp && channel?.isNoIr != true && channel?.isRadarDetection != true -> ModeTestOutcome.WORKS
        apModeSet || hardware.isModeSupportedInPhy(WifiInterfaceMode.AP) -> ModeTestOutcome.PARTIAL
        else -> ModeTestOutcome.ERROR
      }

      val summary = when (outcome) {
        ModeTestOutcome.WORKS ->
          "Режим AP работает на $iface (${band.label}, CH $targetCh)"
        ModeTestOutcome.PARTIAL ->
          "Режим AP поддерживается с ограничениями (${if (regWarning.isNotBlank()) regWarning else driverError.ifBlank { hostapdNote }})"
        else ->
          "Ошибка включения AP на $iface: $driverError"
      }

      makeResult(
        mode = WifiInterfaceMode.AP,
        band = band,
        channel = channel ?: PhyChannelInfo(targetCh, 0, band.label),
        outcome = outcome,
        summary = summary,
        details = listOfNotNull(hostapdNote.takeIf { it.isNotBlank() }, regWarning.takeIf { it.isNotBlank() }, driverError.takeIf { it.isNotBlank() })
          .joinToString("\n"),
        updatedMode = "managed",
      )
    } finally {
      shellExecutor.executeRoot(
        "pkill -INT -f \"(hostapd|libhostapd)\" 2>/dev/null || killall -INT hostapd 2>/dev/null || killall -INT libhostapd.so 2>/dev/null || true; " +
          "sleep 0.2; " +
          "pkill -KILL -f \"(hostapd|libhostapd)\" 2>/dev/null || killall -KILL hostapd 2>/dev/null || true; " +
          "rm -f $tempConfPath",
        timeoutMs = 2_500L,
      )
      val restored = safeManagedRestorer.restoreManaged(
        iface = iface,
        iwTool = iwTool,
        ipTool = ipTool,
        conModePath = hardware.conModePath,
        stopActiveProcesses = { monitorScanner.stop(logger) },
        logger = logger,
      )
      logger?.logNote("После теста AP выполнен возврат: ${restored.currentMode}")
    }
  }

  private suspend fun testManagedMode(
    iface: String,
    hardware: WifiHardwareInfo,
    tools: Map<String, ToolLocation>,
    band: SelectedBandOption,
    channel: PhyChannelInfo?,
    logger: DiagnosticLogger?,
  ): ModeTestResult {
    val iwTool = tools["iw"]
    val ipTool = tools["ip"]

    val needRestore = hardware.currentMode?.equals("managed", ignoreCase = true) != true
    val restored = if (needRestore) {
      safeManagedRestorer.restoreManaged(
        iface = iface,
        iwTool = iwTool,
        ipTool = ipTool,
        conModePath = hardware.conModePath,
        stopActiveProcesses = { monitorScanner.stop(logger) },
        logger = logger,
      )
    } else {
      shellExecutor.executeRoot("svc wifi enable", timeoutMs = 3_500L)
      RestoreManagedResult(true, "managed", hardware.ifIndex, "Уже в managed")
    }

    delay(500L)

    val linkOut = if (iwTool?.isAvailable == true) {
      shellExecutor.executeRoot(iwTool.formatInvocation("dev $iface link"), timeoutMs = 3_000L).also {
        logger?.logAfter(it)
      }.stdout
    } else ""
    val linkSummary = WifiHardwareParser.parseIwLinkSummary(linkOut)

    var scannedCount = 0
    var scanMethodNote = ""
    if (iwTool?.isAvailable == true) {
      val freqsArg = buildScanFreqsArg(hardware, band, channel)
      val scanCmd = iwTool.formatInvocation("dev $iface scan $freqsArg".trim(), timeoutSeconds = 7)
      logger?.logBefore("Сканирование сетей в managed mode ($scanCmd)")
      val scanRes = shellExecutor.executeRoot(scanCmd, timeoutMs = 8_500L)
      logger?.logAfter(scanRes)
      if (scanRes.isSuccess) {
        scannedCount = WifiHardwareParser.parseIwScanBssCount(scanRes.stdout, band)
        scanMethodNote = "iw scan: найдено $scannedCount BSS"
      } else {
        // Если интерфейс занят системным wpa_supplicant (-EBUSY), читаем системный кэш сканирования Android
        val cmdScan = shellExecutor.executeRoot("cmd wifi list-scan-results 2>/dev/null | head -n 40", timeoutMs = 3_000L)
        logger?.logAfter(cmdScan)
        val linesCount = cmdScan.stdout.lineSequence().drop(1).count { it.trim().isNotEmpty() }
        scannedCount = linesCount
        scanMethodNote = if (linesCount > 0) {
          "системный скан Android (cmd wifi): $linesCount сетей"
        } else {
          "iw scan занят/ограничен (${scanRes.stderr.lineSequence().firstOrNull().orEmpty()})"
        }
      }
    }

    val outcome = when {
      restored.success && (scannedCount > 0 || linkOut.contains("SSID:", ignoreCase = true)) -> ModeTestOutcome.WORKS
      restored.success -> ModeTestOutcome.PARTIAL
      else -> ModeTestOutcome.ERROR
    }

    return makeResult(
      mode = WifiInterfaceMode.MANAGED,
      band = band,
      channel = channel,
      outcome = outcome,
      summary = "Managed mode активен ($linkSummary · $scanMethodNote)",
      details = "Интерфейс $iface: режим=${restored.currentMode}, ifindex=${restored.currentIfIndex ?: "—"}.",
      updatedMode = restored.currentMode,
      updatedIfIndex = restored.currentIfIndex,
    )
  }

  private suspend fun testP2pMode(
    mode: WifiInterfaceMode,
    iface: String,
    hardware: WifiHardwareInfo,
    tools: Map<String, ToolLocation>,
    band: SelectedBandOption,
    channel: PhyChannelInfo?,
    logger: DiagnosticLogger?,
  ): ModeTestResult {
    if (!hardware.isModeSupportedInPhy(mode)) {
      return makeResult(
        mode = mode,
        band = band,
        channel = channel,
        outcome = ModeTestOutcome.UNSUPPORTED,
        summary = "Режим ${mode.iwName} не поддерживается в iw phy",
        details = "Драйвер не перечисляет ${mode.iwName} в Supported interface modes.",
      )
    }

    val iwTool = tools["iw"]
    val ipTool = tools["ip"]
    val phy = hardware.phyName ?: "phy0"
    val tempIfaceName = if (mode == WifiInterfaceMode.P2P_CLIENT) "__p2pcl" else "__p2pgo"
    val createdTemps = mutableListOf<String>()

    return try {
      val existingDevsRes = if (iwTool?.isAvailable == true) {
        shellExecutor.executeRoot(iwTool.formatInvocation("dev"), timeoutMs = 3_000L)
      } else null
      val existingP2p = WifiHardwareParser.parseIwDev(existingDevsRes?.stdout.orEmpty())
        .firstOrNull { it.name.startsWith("p2p") }?.name

      var virtualCreated = false
      var targetP2pIface = existingP2p
      var vifError = ""

      if (iwTool?.isAvailable == true) {
        val addCmd = iwTool.formatInvocation("phy $phy interface add $tempIfaceName type ${mode.iwName}")
        logger?.logBefore("Создание временного интерфейса $tempIfaceName ($addCmd)")
        val addRes = shellExecutor.executeRoot(addCmd, timeoutMs = 3_500L)
        logger?.logAfter(addRes)
        if (addRes.isSuccess) {
          createdTemps += tempIfaceName
          virtualCreated = true
          targetP2pIface = tempIfaceName
          val upCmd = if (ipTool?.isAvailable == true) {
            ipTool.formatInvocation("link set dev $tempIfaceName up")
          } else {
            "ifconfig $tempIfaceName up"
          }
          shellExecutor.executeRoot(upCmd, timeoutMs = 3_000L).also { logger?.logAfter(it) }
        } else {
          vifError = addRes.stderr.ifBlank { addRes.stdout }
        }
      }

      val wpaCli = shellExecutor.findTool("wpa_cli")
      var wpaP2pOk = false
      var wpaNote = ""
      if (wpaCli.isAvailable && targetP2pIface != null) {
        val wpaRes = shellExecutor.executeRoot(
          wpaCli.formatInvocation("-i $targetP2pIface status"),
          timeoutMs = 3_000L,
        )
        logger?.logAfter(wpaRes)
        wpaP2pOk = wpaRes.isSuccess && wpaRes.stdout.isNotBlank()
        wpaNote = if (wpaP2pOk) "wpa_cli статус $targetP2pIface получен" else ""
      }

      val regWarning = if (mode == WifiInterfaceMode.P2P_GO && (channel?.isNoIr == true || channel?.isRadarDetection == true)) {
        "Канал ${channel.channel} помечен (${channel.flagSummary()}) — может ограничивать запуск P2P-GO."
      } else ""

      val outcome = when {
        (virtualCreated || existingP2p != null) && regWarning.isEmpty() -> ModeTestOutcome.WORKS
        virtualCreated || existingP2p != null -> ModeTestOutcome.PARTIAL
        else -> ModeTestOutcome.PARTIAL
      }

      val summary = when {
        virtualCreated -> "${mode.iwName}: временный интерфейс $tempIfaceName создан, поднят и очищен"
        existingP2p != null -> "${mode.iwName} поддерживается (активный интерфейс $existingP2p)"
        else -> "${mode.iwName} заявлен в iw phy, но создание vif ограничено ($vifError)"
      }

      makeResult(
        mode = mode,
        band = band,
        channel = channel,
        outcome = outcome,
        summary = summary,
        details = listOfNotNull(wpaNote.takeIf { it.isNotBlank() }, regWarning.takeIf { it.isNotBlank() }, vifError.takeIf { it.isNotBlank() })
          .joinToString("\n").ifBlank { "Проверка ${mode.iwName} выполнена через $phy." },
        updatedMode = "managed",
      )
    } finally {
      safeManagedRestorer.restoreManaged(
        iface = iface,
        iwTool = iwTool,
        ipTool = ipTool,
        conModePath = hardware.conModePath,
        tempInterfacesToRemove = createdTemps,
        stopActiveProcesses = { monitorScanner.stop(logger) },
        logger = logger,
      )
    }
  }

  private suspend fun testIbssMode(
    iface: String,
    hardware: WifiHardwareInfo,
    tools: Map<String, ToolLocation>,
    band: SelectedBandOption,
    channel: PhyChannelInfo?,
    logger: DiagnosticLogger?,
  ): ModeTestResult {
    if (!hardware.isModeSupportedInPhy(WifiInterfaceMode.IBSS)) {
      return makeResult(
        mode = WifiInterfaceMode.IBSS,
        band = band,
        channel = channel,
        outcome = ModeTestOutcome.UNSUPPORTED,
        summary = "Режим IBSS (Ad-Hoc) не поддерживается в iw phy",
        details = "Поддерживаемые режимы ${hardware.phyName ?: "phy0"}: ${hardware.supportedModes.joinToString().ifBlank { "не определены" }}.",
      )
    }

    if (channel?.isDisabled == true) {
      return makeResult(
        mode = WifiInterfaceMode.IBSS,
        band = band,
        channel = channel,
        outcome = ModeTestOutcome.UNSUPPORTED,
        summary = "Канал ${channel.channel} отключён (disabled)",
        details = "Ad-Hoc (IBSS) не может работать на отключённом канале.",
      )
    }

    val iwTool = tools["iw"]
    val ipTool = tools["ip"]
    val targetCh = channel ?: PhyChannelInfo(
      channel = if (band == SelectedBandOption.BAND_5) 36 else 6,
      frequencyMhz = if (band == SelectedBandOption.BAND_5) 5180 else 2437,
      band = band.label,
    )
    val htFlags = buildString {
      if (hardware.supportsHtIbss) append("HT-IBSS ")
      if (hardware.supportsVhtIbss) append("VHT-IBSS")
    }.trim().ifBlank { "legacy IBSS" }

    return try {
      monitorScanner.stop(logger)
      shellExecutor.executeRoot("svc wifi disable", timeoutMs = 3_500L)
      delay(300L)

      val downCmd = if (ipTool?.isAvailable == true) ipTool.formatInvocation("link set dev $iface down") else "ifconfig $iface down"
      shellExecutor.executeRoot(downCmd, timeoutMs = 3_000L).also { logger?.logAfter(it) }
      delay(300L)

      val setIbssCmd = iwTool?.formatInvocation("dev $iface set type ibss") ?: "iw dev $iface set type ibss"
      logger?.logBefore("Переключение $iface в IBSS ($setIbssCmd)")
      val setRes = shellExecutor.executeRoot(setIbssCmd, timeoutMs = 3_500L)
      logger?.logAfter(setRes)
      if (!setRes.isSuccess) {
        return makeResult(
          mode = WifiInterfaceMode.IBSS,
          band = band,
          channel = targetCh,
          outcome = ModeTestOutcome.ERROR,
          summary = "Драйвер отклонил set type ibss",
          details = setRes.stderr.ifBlank { setRes.stdout },
        )
      }
      delay(300L)

      val upCmd = if (ipTool?.isAvailable == true) ipTool.formatInvocation("link set dev $iface up") else "ifconfig $iface up"
      shellExecutor.executeRoot(upCmd, timeoutMs = 3_000L).also { logger?.logAfter(it) }
      delay(300L)

      val htSuffix = if (hardware.supportsHtIbss) " HT20" else ""
      val joinCmd = iwTool?.formatInvocation("dev $iface ibss join TestIBSS ${targetCh.frequencyMhz}$htSuffix")
        ?: "iw dev $iface ibss join TestIBSS ${targetCh.frequencyMhz}$htSuffix"
      logger?.logBefore("Тестовый вход в Ad-Hoc ($joinCmd)")
      val joinRes = shellExecutor.executeRoot(joinCmd, timeoutMs = 4_000L)
      logger?.logAfter(joinRes)
      delay(400L)

      val infoRes = if (iwTool?.isAvailable == true) {
        shellExecutor.executeRoot(iwTool.formatInvocation("dev $iface info"), timeoutMs = 2_500L)
      } else null
      val isIbssActive = infoRes?.stdout?.contains("type IBSS", ignoreCase = true) == true

      val outcome = when {
        joinRes.isSuccess && isIbssActive -> ModeTestOutcome.WORKS
        isIbssActive -> ModeTestOutcome.PARTIAL
        else -> ModeTestOutcome.ERROR
      }

      makeResult(
        mode = WifiInterfaceMode.IBSS,
        band = band,
        channel = targetCh,
        outcome = outcome,
        summary = if (outcome == ModeTestOutcome.WORKS) {
          "IBSS (Ad-Hoc) работает на ${targetCh.frequencyMhz} MHz ($htFlags)"
        } else {
          "IBSS ($htFlags) с ограничениями: ${joinRes.stderr.ifBlank { joinRes.stdout }}"
        },
        details = "Поддержка $htFlags; ibss join/leave протестирован и очищен.",
        updatedMode = "managed",
      )
    } finally {
      safeManagedRestorer.restoreManaged(
        iface = iface,
        iwTool = iwTool,
        ipTool = ipTool,
        conModePath = hardware.conModePath,
        leaveIbssOnIface = true,
        stopActiveProcesses = { monitorScanner.stop(logger) },
        logger = logger,
      )
    }
  }

  private fun resolveTargetChannel(
    hardware: WifiHardwareInfo,
    band: SelectedBandOption,
    explicitChannel: PhyChannelInfo?,
    allowNoIr: Boolean,
  ): PhyChannelInfo? {
    if (explicitChannel != null) return explicitChannel
    val pool = hardware.channelsForBand(band)
    if (pool.isEmpty()) {
      return when (band) {
        SelectedBandOption.BAND_5 -> PhyChannelInfo(36, 5180, "5 GHz")
        SelectedBandOption.BAND_24,
        SelectedBandOption.AUTO -> PhyChannelInfo(6, 2437, "2.4 GHz")
      }
    }
    return if (allowNoIr) {
      pool.firstOrNull { !it.isDisabled && (it.channel == 6 || it.channel == 36) }
        ?: pool.firstOrNull { !it.isDisabled }
        ?: pool.firstOrNull()
    } else {
      pool.firstOrNull { it.isUsableForActiveTx && (it.channel == 6 || it.channel == 36) }
        ?: pool.firstOrNull { it.isUsableForActiveTx }
        ?: pool.firstOrNull { !it.isDisabled }
        ?: pool.firstOrNull()
    }
  }

  private fun buildScanFreqsArg(
    hardware: WifiHardwareInfo,
    band: SelectedBandOption,
    channel: PhyChannelInfo?,
  ): String {
    if (channel != null && !channel.isDisabled) {
      return "freq ${channel.frequencyMhz}"
    }
    if (band == SelectedBandOption.AUTO) return ""
    val freqs = hardware.channelsForBand(band)
      .filter { !it.isDisabled }
      .map { it.frequencyMhz }
      .take(12)
    return if (freqs.isNotEmpty()) {
      "freq ${freqs.joinToString(" ")}"
    } else {
      when (band) {
        SelectedBandOption.BAND_24 -> "freq 2412 2437 2462"
        SelectedBandOption.BAND_5 -> "freq 5180 5200 5745"
        SelectedBandOption.AUTO -> ""
      }
    }
  }

  private suspend fun readRxPackets(iface: String): Long? {
    val res = shellExecutor.executeRoot("cat /sys/class/net/$iface/statistics/rx_packets 2>/dev/null", 2_000L)
    return res.stdout.trim().toLongOrNull()
  }

  private fun makeResult(
    mode: WifiInterfaceMode,
    band: SelectedBandOption,
    channel: PhyChannelInfo?,
    outcome: ModeTestOutcome,
    summary: String,
    details: String,
    updatedMode: String? = null,
    updatedIfIndex: Int? = null,
    injectionSummary: String? = null,
    injectionStatus: InjectionStatus? = null,
    capturedFramesCount: Int? = null,
  ): ModeTestResult = ModeTestResult(
    mode = mode,
    bandLabel = band.label,
    channelLabel = channel?.let {
      if (it.frequencyMhz > 0) "CH ${it.channel} (${it.frequencyMhz} MHz)" else "CH ${it.channel}"
    },
    outcome = outcome,
    summary = summary,
    details = details,
    timestamp = timeFormat.format(Date()),
    updatedMode = updatedMode,
    updatedIfIndex = updatedIfIndex,
    injectionSummary = injectionSummary,
    injectionStatus = injectionStatus,
    capturedFramesCount = capturedFramesCount,
  )
}
