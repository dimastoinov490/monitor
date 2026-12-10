package com.example

import android.os.Build

enum class CompatibilityLevel {
  COMPATIBLE,
  SYSFS_FALLBACK,
  INCOMPATIBLE,
}

data class CompatibilityReport(
  val hardware: WifiHardwareInfo,
  val tools: Map<String, ToolLocation>,
  val phyCapabilities: IwPhyCapabilities?,
  val conModePath: String?,
  val level: CompatibilityLevel,
  val warningTitle: String?,
  val warningReason: String?,
  val rawDriverOutput: String,
) {
  val isCompatible: Boolean get() = level != CompatibilityLevel.INCOMPATIBLE
}

/**
 * Детектор адаптера, возможностей ядра, режимов и частотных диапазонов (CapabilityAndBandDetector).
 * Динамически определяет встроенный Wi-Fi интерфейс (wlan0, wlan1 и др., исключая USB OTG),
 * phy, поддерживаемые режимы и каналы (включая флаги disabled, no IR, radar detection),
 * а также sysfs-параметры управления драйвером (например, con_mode).
 */
class CapabilityAndBandDetector(
  private val shellExecutor: ShellExecutor,
  private val binaryExtractor: BinaryExtractor,
) {

  suspend fun inspect(logger: DiagnosticLogger? = null): CompatibilityReport {
    logger?.logBefore("Проверка root-доступа (uid=0)")
    val idCheck = shellExecutor.executeRoot("id", timeoutMs = 4_000L)
    logger?.logAfter(idCheck)

    val hasRoot = idCheck.isSuccess && idCheck.stdout.contains("uid=0")
    if (!hasRoot) {
      val reason = idCheck.stderr.ifBlank { idCheck.stdout }
        .ifBlank { "суперпользователь su отклонил запрос или не установлен" }
      val hw = WifiHardwareInfo(
        deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
        kernelVersion = System.getProperty("os.version").orEmpty().ifBlank { "—" },
        rootGranted = false,
        isDetecting = false,
        detectionError = "Требуется root (uid=0): $reason",
      )
      return CompatibilityReport(
        hardware = hw,
        tools = emptyMap(),
        phyCapabilities = null,
        conModePath = null,
        level = CompatibilityLevel.INCOMPATIBLE,
        warningTitle = "Нет root-доступа (uid=0)",
        warningReason = "Невозможно проверить ядро, драйвер и управлять режимом Wi-Fi без прав root: $reason",
        rawDriverOutput = "",
      )
    }

    logger?.logBefore("Поиск утилит (iw, ip, tcpdump, ethtool, aireplay-ng, hostapd)")
    val tools = resolveTools()
    tools.values.forEach { tool ->
      val missing = tool.missingSharedLib
      if (!missing.isNullOrBlank()) {
        logger?.logNote(
          "Проблема линковки ${tool.name} (${tool.sourceLabel}): не найдена библиотека \"$missing\"",
          isError = true,
        )
      }
    }

    val modelRes = shellExecutor.executeRoot(
      "echo \"\$(getprop ro.product.manufacturer) \$(getprop ro.product.model)\" && uname -r",
      timeoutMs = 4_000L,
    )
    val modelLines = modelRes.stdout.lines()
    val deviceModel = modelLines.getOrNull(0)?.trim().takeIf { !it.isNullOrBlank() }
      ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()
    val kernelVersion = modelLines.getOrNull(1)?.trim().takeIf { !it.isNullOrBlank() }
      ?: System.getProperty("os.version").orEmpty().ifBlank { "—" }

    logger?.logBefore("Сканирование /sys/class/net для адаптивного определения встроенного Wi-Fi")
    val sysfsScript = """
      for d in /sys/class/net/*; do
        [ -e "${'$'}d" ] || continue
        name=${'$'}{d##*/}
        has_w=0
        if [ -d "${'$'}d/wireless" ] || [ -d "${'$'}d/phy80211" ]; then has_w=1; fi
        devpath=""
        drv=""
        uev=""
        if [ -e "${'$'}d/device" ]; then
          devpath=${'$'}(readlink -f "${'$'}d/device" 2>/dev/null || echo "")
          if [ -e "${'$'}d/device/driver" ]; then
            drv_path=${'$'}(readlink -f "${'$'}d/device/driver" 2>/dev/null || echo "")
            if [ -n "${'$'}drv_path" ]; then drv=${'$'}{drv_path##*/}; fi
          fi
          if [ -f "${'$'}d/device/uevent" ]; then
            uev=${'$'}(tr '\n' ';' < "${'$'}d/device/uevent" 2>/dev/null || echo "")
          fi
        fi
        oper=""
        if [ -r "${'$'}d/operstate" ]; then oper=${'$'}(cat "${'$'}d/operstate" 2>/dev/null || echo ""); fi
        idx=""
        if [ -r "${'$'}d/ifindex" ]; then idx=${'$'}(cat "${'$'}d/ifindex" 2>/dev/null || echo ""); fi
        echo "IFACE|${'$'}name|${'$'}has_w|${'$'}devpath|${'$'}drv|${'$'}oper|${'$'}idx|${'$'}uev"
      done
    """.trimIndent()
    val sysfsRes = shellExecutor.executeRoot(sysfsScript, timeoutMs = 5_000L)
    logger?.logAfter(sysfsRes, stepLabel = "2. Совместимость ядра и iw phy")

    val sysfsEntries = sysfsRes.stdout.lineSequence()
      .filter { it.startsWith("IFACE|") }
      .mapNotNull { line ->
        val parts = line.split("|", limit = 8)
        if (parts.size < 8) return@mapNotNull null
        val name = parts[1].trim()
        SysfsNetEntry(
          name = name,
          hasWirelessDir = parts[2].trim() == "1",
          deviceLinkPath = parts[3].trim(),
          driverLinkName = parts[4].trim(),
          operState = parts[5].trim(),
          ueventContent = parts[7].replace(';', '\n'),
        ) to parts[6].trim().toIntOrNull()
      }
      .toList()

    val iwTool = tools["iw"]
    val iwDevRes = if (iwTool?.isAvailable == true) {
      logger?.logBefore("Чтение активных интерфейсов через iw dev")
      shellExecutor.executeRoot(iwTool.formatInvocation("dev"), timeoutMs = 4_000L).also {
        logger?.logAfter(it)
      }
    } else {
      null
    }
    val iwInterfaces = WifiHardwareParser.parseIwDev(iwDevRes?.stdout.orEmpty())

    val selectedIface = WifiHardwareParser.selectPrimaryInternalInterface(
      sysfsEntries = sysfsEntries.map { it.first },
      iwInterfaces = iwInterfaces,
    )
    val selectedPair = sysfsEntries.firstOrNull { it.first.name == selectedIface }
    val selectedSysfs = selectedPair?.first
    val ifindexValue = selectedPair?.second
    val selectedIw = iwInterfaces.firstOrNull { it.name == selectedIface }

    val conModePath = discoverConModePath(selectedIface, logger)

    val ethtoolTool = tools["ethtool"]
    val ethtoolRes = if (selectedIface != null && ethtoolTool?.isAvailable == true) {
      shellExecutor.executeRoot(ethtoolTool.formatInvocation("-i $selectedIface"), timeoutMs = 4_000L)
    } else {
      null
    }
    val ethtoolInfo = WifiHardwareParser.parseEthtoolInfo(ethtoolRes?.stdout.orEmpty())

    val propChipRes = shellExecutor.executeRoot(
      "getprop ro.hardware.wlan.chip; getprop ro.vendor.wlan.chip; getprop wifi.interface",
      timeoutMs = 3_000L,
    )
    val propLines = propChipRes.stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }

    val iwPhyRes = if (iwTool?.isAvailable == true) {
      val cmd = if (!selectedIw?.phyName.isNullOrBlank()) {
        iwTool.formatInvocation("phy ${selectedIw.phyName} info")
      } else {
        iwTool.formatInvocation("phy")
      }
      logger?.logBefore("Анализ режимов, частот и ограничений через $cmd")
      shellExecutor.executeRoot(cmd, timeoutMs = 5_000L).also { logger?.logAfter(it) }
    } else {
      null
    }
    val phyCaps = if (iwPhyRes != null && iwPhyRes.stdout.isNotBlank()) {
      WifiHardwareParser.parseIwPhy(iwPhyRes.stdout, selectedIw?.phyName)
    } else {
      null
    }

    val ueventContent = selectedSysfs?.ueventContent.orEmpty()
    val driverName = listOfNotNull(
      ethtoolInfo.driver,
      WifiHardwareParser.parseUeventValue(ueventContent, "DRIVER"),
      selectedSysfs?.driverLinkName?.takeIf { it.isNotBlank() },
    ).firstOrNull()

    val chipsetInfo = listOfNotNull(
      propLines.firstOrNull(),
      WifiHardwareParser.parseUeventValue(ueventContent, "OF_COMPATIBLE_0"),
      WifiHardwareParser.parseUeventValue(ueventContent, "MODALIAS"),
      ethtoolInfo.busInfo,
    ).firstOrNull()

    val rawSection = buildString {
      if (iwDevRes != null && iwDevRes.stdout.isNotBlank()) {
        appendLine("### iw dev")
        appendLine(iwDevRes.stdout)
        appendLine()
      }
      if (ethtoolRes != null && ethtoolRes.stdout.isNotBlank()) {
        appendLine("### ethtool -i ${selectedIface.orEmpty()}")
        appendLine(ethtoolRes.stdout)
        appendLine()
      }
      if (ueventContent.isNotBlank()) {
        appendLine("### /sys/class/net/${selectedIface.orEmpty()}/device/uevent")
        appendLine(ueventContent.trimEnd())
        appendLine()
      }
      if (iwPhyRes != null && iwPhyRes.stdout.isNotBlank()) {
        appendLine("### iw phy")
        appendLine(iwPhyRes.stdout)
      }
    }.trimEnd()

    val (level, warnTitle, warnReason) = evaluateCompatibility(
      selectedIface = selectedIface,
      iwTool = iwTool,
      phyCaps = phyCaps,
      conModePath = conModePath,
      driverName = driverName,
      kernelVersion = kernelVersion,
    )

    val hwInfo = WifiHardwareInfo(
      deviceModel = deviceModel,
      kernelVersion = kernelVersion,
      interfaceName = selectedIface,
      ifIndex = ifindexValue,
      phyName = selectedIw?.phyName ?: phyCaps?.phyName,
      driverName = driverName,
      chipsetInfo = chipsetInfo,
      firmwareVersion = ethtoolInfo.firmwareVersion,
      currentMode = selectedIw?.type,
      macAddress = selectedIw?.macAddress,
      supportedBands = phyCaps?.supportedBands.orEmpty(),
      supportedModes = phyCaps?.supportedModes.orEmpty(),
      supportedChannels24Ghz = phyCaps?.supportedChannels24Ghz.orEmpty(),
      supportedChannels5Ghz = phyCaps?.supportedChannels5Ghz.orEmpty(),
      phyChannels = phyCaps?.channels.orEmpty(),
      supportsHtIbss = phyCaps?.supportsHtIbss ?: false,
      supportsVhtIbss = phyCaps?.supportsVhtIbss ?: false,
      apMaxClientsNote = phyCaps?.apMaxClientsNote,
      interfaceCombinations = phyCaps?.interfaceCombinations.orEmpty(),
      conModePath = conModePath,
      hasQcConMode = conModePath != null,
      rootGranted = true,
      isDetecting = false,
      detectionError = warnReason,
    )

    return CompatibilityReport(
      hardware = hwInfo,
      tools = tools,
      phyCapabilities = phyCaps,
      conModePath = conModePath,
      level = level,
      warningTitle = warnTitle,
      warningReason = warnReason,
      rawDriverOutput = rawSection,
    )
  }

  private suspend fun discoverConModePath(
    iface: String?,
    logger: DiagnosticLogger?,
  ): String? {
    val ifaceDriverParam = if (!iface.isNullOrBlank()) {
      "/sys/class/net/$iface/device/driver/module/parameters/con_mode"
    } else {
      ""
    }
    val script = buildString {
      append("for p in /sys/module/wlan/parameters/con_mode ")
      if (ifaceDriverParam.isNotEmpty()) append("$ifaceDriverParam ")
      append("/sys/module/qcacld*/parameters/con_mode /sys/module/*/parameters/con_mode; do ")
      append("if [ -e \"\$p\" ]; then echo \"\$p\"; exit 0; fi; ")
      append("done; exit 1")
    }
    logger?.logBefore("Поиск sysfs-параметра переключения режима (con_mode)")
    val res = shellExecutor.executeRoot(script, timeoutMs = 3_000L)
    val path = res.stdout.lineSequence().firstOrNull { it.trim().startsWith("/") }?.trim()
    logger?.logAfter(res, if (path != null) "Найден параметр: $path" else "Параметр con_mode отсутствует (обычно для cfg80211)")
    return path
  }

  private fun evaluateCompatibility(
    selectedIface: String?,
    iwTool: ToolLocation?,
    phyCaps: IwPhyCapabilities?,
    conModePath: String?,
    driverName: String?,
    kernelVersion: String,
  ): Triple<CompatibilityLevel, String?, String?> {
    if (selectedIface.isNullOrBlank()) {
      return Triple(
        CompatibilityLevel.INCOMPATIBLE,
        "Встроенный Wi-Fi интерфейс не найден",
        "В /sys/class/net и iw dev не обнаружен внутренний беспроводной интерфейс (USB/RNDIS исключены). Проверьте, включён ли драйвер Wi-Fi в ядре $kernelVersion.",
      )
    }

    if (iwTool?.isAvailable != true && conModePath == null) {
      return Triple(
        CompatibilityLevel.INCOMPATIBLE,
        "Отсутствуют инструменты переключения (iw / con_mode)",
        "Для интерфейса $selectedIface не найдена системная утилита iw и отсутствует параметр драйвера con_mode. Установите iw или кастомное ядро.",
      )
    }

    if (phyCaps?.supportsMonitorMode == true) {
      return Triple(CompatibilityLevel.COMPATIBLE, null, null)
    }

    if (conModePath != null) {
      return Triple(
        CompatibilityLevel.SYSFS_FALLBACK,
        "Monitor Mode не заявлен в iw phy, доступен sysfs con_mode",
        "Драйвер ${driverName ?: "wlan"} ($kernelVersion) не перечисляет * monitor в iw phy, но найден $conModePath — возможна работа через con_mode=4.",
      )
    }

    val modesText = phyCaps?.supportedModes?.joinToString(", ").orEmpty().ifBlank { "не определены" }
    return Triple(
      CompatibilityLevel.INCOMPATIBLE,
      "Ядро/драйвер не поддерживает Monitor Mode",
      "Драйвер ${driverName ?: "неизвестный"} ($kernelVersion) на интерфейсе $selectedIface не поддерживает режим monitor (iw phy: $modesText) и не экспортирует con_mode. Для прочих режимов выберите доступный чип выше.",
    )
  }

  suspend fun resolveTools(): Map<String, ToolLocation> {
    val tools = shellExecutor.findDiagnosticTools().toMutableMap()
    val aireplayResolution = binaryExtractor.resolveAireplay(shellExecutor)
    if (aireplayResolution.toolLocation != null) {
      tools["aireplay-ng"] = aireplayResolution.toolLocation
    }
    val hostapdResolution = binaryExtractor.resolveHostapd(shellExecutor)
    if (hostapdResolution.toolLocation != null) {
      tools["hostapd"] = hostapdResolution.toolLocation
    }
    val aircrackResolution = binaryExtractor.resolveAircrack(shellExecutor)
    if (aircrackResolution.toolLocation != null) {
      tools["aircrack-ng"] = aircrackResolution.toolLocation
    }
    val airmonResolution = binaryExtractor.resolveAirmon(shellExecutor)
    if (airmonResolution.toolLocation != null) {
      tools["airmon-ng"] = airmonResolution.toolLocation
    }
    val washResolution = binaryExtractor.resolveWash(shellExecutor)
    if (washResolution.toolLocation != null) {
      tools["wash"] = washResolution.toolLocation
    }
    val reaverResolution = binaryExtractor.resolveReaver(shellExecutor)
    if (reaverResolution.toolLocation != null) {
      tools["reaver"] = reaverResolution.toolLocation
    }
    val pixiewpsResolution = binaryExtractor.resolvePixiewps(shellExecutor)
    if (pixiewpsResolution.toolLocation != null) {
      tools["pixiewps"] = pixiewpsResolution.toolLocation
    }
    return tools
  }
}

typealias CompatibilityChecker = CapabilityAndBandDetector
