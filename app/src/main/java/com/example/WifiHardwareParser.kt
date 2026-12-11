package com.example

data class SysfsNetEntry(
  val name: String,
  val hasWirelessDir: Boolean,
  val deviceLinkPath: String,
  val ueventContent: String,
  val driverLinkName: String,
  val operState: String,
)

data class IwDevInterface(
  val name: String,
  val phyName: String,
  val type: String?,
  val macAddress: String?,
  val channelInfo: String?,
)

enum class WifiInterfaceMode(
  val iwName: String,
  val displayLabel: String,
  val shortDescription: String,
) {
  MANAGED("managed", "managed", "Клиент (обычный Wi-Fi)"),
  MONITOR("monitor", "monitor", "Мониторинг и захват 802.11"),
  AP("AP", "AP", "Точка доступа (SoftAP)"),
  P2P_CLIENT("P2P-client", "P2P-client", "Wi-Fi Direct Клиент"),
  P2P_GO("P2P-GO", "P2P-GO", "Wi-Fi Direct Владелец группы"),
  IBSS("IBSS", "IBSS", "Ad-Hoc сеть"),
  ;

  companion object {
    fun fromIwType(rawType: String?): WifiInterfaceMode? {
      if (rawType.isNullOrBlank()) return null
      val norm = rawType.trim().lowercase()
      return when {
        norm == "managed" -> MANAGED
        norm.startsWith("monitor") -> MONITOR
        norm == "ap" || norm == "__ap" || norm == "ap/vlan" -> AP
        norm == "p2p-client" || norm == "p2p_client" || norm == "__p2pcl" -> P2P_CLIENT
        norm == "p2p-go" || norm == "p2p_go" || norm == "__p2pgo" -> P2P_GO
        norm == "ibss" || norm == "ad-hoc" -> IBSS
        else -> null
      }
    }
  }
}

enum class SelectedBandOption(val label: String) {
  AUTO("Все каналы / Авто"),
  BAND_24("2.4 GHz"),
  BAND_5("5 GHz"),
}

data class PhyChannelInfo(
  val channel: Int,
  val frequencyMhz: Int,
  val band: String,
  val maxPowerDbm: Double? = null,
  val isDisabled: Boolean = false,
  val isNoIr: Boolean = false,
  val isRadarDetection: Boolean = false,
) {
  val isUsableForActiveTx: Boolean get() = !isDisabled && !isNoIr && !isRadarDetection

  fun flagSummary(): String = buildList {
    if (isDisabled) add("disabled")
    if (isNoIr) add("no IR")
    if (isRadarDetection) add("radar detection")
  }.joinToString(" · ")
}

data class IwPhyCapabilities(
  val phyName: String,
  val supportedModes: List<String>,
  val supportedBands: List<String>,
  val supportedChannels24Ghz: List<Int> = emptyList(),
  val supportedChannels5Ghz: List<Int> = emptyList(),
  val channels: List<PhyChannelInfo> = emptyList(),
  val supportsHtIbss: Boolean = false,
  val supportsVhtIbss: Boolean = false,
  val apMaxClientsNote: String? = null,
  val interfaceCombinations: List<String> = emptyList(),
) {
  val supportsMonitorMode: Boolean
    get() = supportedModes.any { it.equals("monitor", ignoreCase = true) }

  val supportsApMode: Boolean
    get() = supportedModes.any { it.equals("AP", ignoreCase = true) }

  fun isModeSupportedInPhy(mode: WifiInterfaceMode): Boolean =
    supportedModes.any { it.equals(mode.iwName, ignoreCase = true) }

  fun isModeAvailable(mode: WifiInterfaceMode, hasConMode: Boolean): Boolean =
    isModeSupportedInPhy(mode) || (mode == WifiInterfaceMode.MONITOR && hasConMode)

  fun channelsForBand(band: SelectedBandOption): List<PhyChannelInfo> = when (band) {
    SelectedBandOption.AUTO -> channels
    SelectedBandOption.BAND_24 -> channels.filter { it.band == "2.4 GHz" }
    SelectedBandOption.BAND_5 -> channels.filter { it.band == "5 GHz" }
  }
}

data class EthtoolInfo(
  val driver: String?,
  val version: String?,
  val firmwareVersion: String?,
  val busInfo: String?,
)

data class InterfaceLinkStatus(
  val hasUpFlag: Boolean,
  val operState: String,
  val isUpForMonitor: Boolean,
  val isOperStateDownWithUpFlag: Boolean,
)

data class TcpdumpParseResult(
  val capturedFrames: Int,
  val summaryLine: String,
)

data class AireplayTestResult(
  val injectionWorking: Boolean,
  val apDetectedCount: Int,
  val summary: String,
  val driverOrFirmwareBlocked: Boolean = false,
)

/** Тип защиты, который роутер объявляет в beacon/probe response. */
enum class WifiEncryptionType(
  val label: String,
  val securityLabel: String,
) {
  OPEN("Open", "Открытая сеть · без пароля"),
  WEP("WEP", "WEP · устарело, ломается за минуты"),
  WPA("WPA", "WPA-PSK · устарело"),
  WPA2("WPA2", "WPA2-PSK"),
  WPA_WPA2("WPA/WPA2", "WPA-PSK + WPA2-PSK"),
  WPA3("WPA3", "WPA3-SAE"),
  WPA2_WPA3("WPA2/WPA3", "WPA2-PSK + WPA3-SAE"),
  OWE("OWE", "OWE · без пароля, но с шифрованием"),
  ENTERPRISE("WPA2-EAP", "WPA2-Enterprise · вход по логину (802.1X)"),
  UNKNOWN("—", "Защита не определена"),
}

data class ScannedWifiNetwork(
  val bssid: String,
  val ssid: String,
  val isHiddenSsid: Boolean,
  val frequencyMhz: Int?,
  val channel: Int?,
  val band: String,
  val rssiDbm: Int?,
  val encryption: WifiEncryptionType,
  /** Шифр из кадра: CCMP, TKIP, GCMP или WEP; null — роутер его не показал. */
  val cipher: String? = null,
  /** Способ проверки ключа: PSK, SAE, 802.1X, OWE; null — не видно из кадра. */
  val akm: String? = null,
  val isEnterprise: Boolean = false,
  /** Роутер объявил WPS в возможностях сети. */
  val hasWps: Boolean = false,
  /** Сколько разных MAC клиентов поймано в эфире на этой сети (только monitor mode). */
  val clientCount: Int = 0,
  val frameCount: Int = 1,
  val lastSeenMs: Long = System.currentTimeMillis(),
)

/** Разбор защиты из текста beacon/probe response. */
data class WifiSecurityInfo(
  val type: WifiEncryptionType,
  val cipher: String?,
  val akm: String?,
  val isEnterprise: Boolean,
)

object WifiHardwareParser {

  private val USB_INDICATORS = listOf("/usb", "usb_interface", "usb_device", "rndis", "ehci", "xhci", "ohci")

  fun isInternalWirelessInterface(entry: SysfsNetEntry): Boolean {
    if (!entry.hasWirelessDir) return false
    val lowerName = entry.name.lowercase()
    if (lowerName == "lo" ||
      lowerName.startsWith("usb") ||
      lowerName.startsWith("rndis") ||
      lowerName.startsWith("rmnet") ||
      lowerName.startsWith("tun") ||
      lowerName.startsWith("dummy")
    ) {
      return false
    }

    val combinedMeta = (entry.deviceLinkPath + "\n" + entry.ueventContent).lowercase()
    if (USB_INDICATORS.any { combinedMeta.contains(it) }) {
      return false
    }
    return true
  }

  fun selectPrimaryInternalInterface(
    sysfsEntries: List<SysfsNetEntry>,
    iwInterfaces: List<IwDevInterface>,
  ): String? {
    val internalSysfs = sysfsEntries.filter(::isInternalWirelessInterface)
    val internalNames = internalSysfs.map { it.name }.toSet()

    if ("wlan0" in internalNames) return "wlan0"

    val wlanSysfs = internalSysfs
      .filter { it.name.startsWith("wlan") || it.name.startsWith("swlan") }
      .sortedBy { it.name }
    if (wlanSysfs.isNotEmpty()) return wlanSysfs.first().name

    val nonHelperSysfs = internalSysfs.filterNot {
      it.name.startsWith("p2p") || it.name.startsWith("ap")
    }
    if (nonHelperSysfs.isNotEmpty()) return nonHelperSysfs.first().name
    if (internalSysfs.isNotEmpty()) return internalSysfs.first().name

    val iwCandidates = iwInterfaces
      .map { it.name }
      .filterNot { name ->
        val lower = name.lowercase()
        lower.startsWith("usb") || lower.startsWith("rndis") || lower.startsWith("p2p")
      }
    if ("wlan0" in iwCandidates) return "wlan0"
    return iwCandidates.firstOrNull()
  }

  fun parseIwDev(output: String): List<IwDevInterface> {
    if (output.isBlank()) return emptyList()
    val result = mutableListOf<IwDevInterface>()
    var currentPhy = "phy0"
    var currentIface: String? = null
    var currentType: String? = null
    var currentMac: String? = null
    var currentChannel: String? = null

    fun flushCurrent() {
      currentIface?.let { iface ->
        result += IwDevInterface(
          name = iface,
          phyName = currentPhy,
          type = currentType,
          macAddress = currentMac,
          channelInfo = currentChannel,
        )
      }
      currentIface = null
      currentType = null
      currentMac = null
      currentChannel = null
    }

    for (rawLine in output.lineSequence()) {
      val line = rawLine.trim()
      when {
        line.startsWith("phy#") -> {
          flushCurrent()
          val phyIdx = line.removePrefix("phy#").trim().takeWhile { it.isDigit() }
          currentPhy = if (phyIdx.isNotEmpty()) "phy$phyIdx" else "phy0"
        }
        line.startsWith("Interface ") -> {
          flushCurrent()
          currentIface = line.removePrefix("Interface ").trim()
        }
        line.startsWith("type ") -> {
          currentType = line.removePrefix("type ").trim()
        }
        line.startsWith("addr ") -> {
          currentMac = line.removePrefix("addr ").trim()
        }
        line.startsWith("channel ") -> {
          currentChannel = line.removePrefix("channel ").trim()
        }
      }
    }
    flushCurrent()
    return result
  }

  fun parseIwPhy(output: String, targetPhyName: String? = null): IwPhyCapabilities {
    if (output.isBlank()) {
      return IwPhyCapabilities(
        phyName = targetPhyName ?: "phy0",
        supportedModes = emptyList(),
        supportedBands = emptyList(),
      )
    }

    val sections = splitPhySections(output)
    val selectedSection = if (!targetPhyName.isNullOrBlank()) {
      sections.firstOrNull { it.first.equals(targetPhyName, ignoreCase = true) } ?: sections.first()
    } else {
      sections.first()
    }

    val phyName = selectedSection.first
    val lines = selectedSection.second
    val modes = linkedSetOf<String>()
    val bands = linkedSetOf<String>()
    val channels24 = linkedSetOf<Int>()
    val channels5 = linkedSetOf<Int>()
    val channelInfos = mutableListOf<PhyChannelInfo>()
    val combos = mutableListOf<String>()

    var supportsHtIbss = false
    var supportsVhtIbss = false
    var apMaxClientsNote: String? = null

    var inModesBlock = false
    var modesIndent = -1
    var inCombosBlock = false
    var combosIndent = -1

    for (rawLine in lines) {
      val trimmed = rawLine.trim()
      if (trimmed.isEmpty()) continue
      val indent = rawLine.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) 0 else it }

      val upper = trimmed.uppercase()
      if (upper.contains("HT-IBSS") || upper.contains("HT IBSS")) supportsHtIbss = true
      if (upper.contains("VHT-IBSS") || upper.contains("VHT IBSS")) supportsVhtIbss = true
      if (trimmed.contains("max # scan SSIDs", ignoreCase = true) ||
        trimmed.contains("max # AP", ignoreCase = true) ||
        trimmed.contains("max total", ignoreCase = true)
      ) {
        if (apMaxClientsNote == null) apMaxClientsNote = trimmed
      }

      if (trimmed.startsWith("Supported interface modes:")) {
        inModesBlock = true
        modesIndent = indent
        inCombosBlock = false
        continue
      }

      if (trimmed.startsWith("valid interface combinations:")) {
        inCombosBlock = true
        combosIndent = indent
        inModesBlock = false
        continue
      }

      if (inModesBlock) {
        if (trimmed.startsWith("* ")) {
          val mode = trimmed.removePrefix("* ").trim()
          if (mode.isNotEmpty()) modes.add(mode)
          continue
        } else if (indent <= modesIndent) {
          inModesBlock = false
        }
      }

      if (inCombosBlock) {
        if (trimmed.startsWith("* ") || trimmed.startsWith("#")) {
          combos.add(trimmed)
          if (trimmed.contains("AP", ignoreCase = true) && apMaxClientsNote == null) {
            apMaxClientsNote = trimmed
          }
          continue
        } else if (indent <= combosIndent) {
          inCombosBlock = false
        }
      }

      val freqMatch = Regex("""\*\s+(\d+(?:\.\d+)?)\s+MHz(?:\s+\[(\d+)\])?""").find(trimmed)
      if (freqMatch != null) {
        val mhzDouble = freqMatch.groupValues[1].toDoubleOrNull() ?: continue
        val mhz = mhzDouble.toInt()
        val disabled = trimmed.contains("(disabled)", ignoreCase = true)
        val noIr = trimmed.contains("no IR", ignoreCase = true) ||
          trimmed.contains("no-IR", ignoreCase = true) ||
          trimmed.contains("passive scan", ignoreCase = true)
        val radar = trimmed.contains("radar detection", ignoreCase = true) ||
          trimmed.contains("(DFS)", ignoreCase = true)
        val powerDbm = Regex("""\((-?\d+(?:\.\d+)?)\s*dBm\)""").find(trimmed)?.groupValues?.get(1)?.toDoubleOrNull()
        val chNum = freqMatch.groupValues.getOrNull(2)?.toIntOrNull() ?: frequencyToChannel(mhz)

        val bandLabel = when {
          mhzDouble in 2400.0..2499.0 -> {
            bands.add("2.4 GHz")
            if (!disabled && chNum != null) channels24.add(chNum)
            "2.4 GHz"
          }
          mhzDouble in 4900.0..5899.0 -> {
            bands.add("5 GHz")
            if (!disabled && chNum != null) channels5.add(chNum)
            "5 GHz"
          }
          mhzDouble >= 5925.0 -> {
            bands.add("6 GHz")
            "6 GHz"
          }
          else -> "—"
        }

        if (chNum != null) {
          channelInfos += PhyChannelInfo(
            channel = chNum,
            frequencyMhz = mhz,
            band = bandLabel,
            maxPowerDbm = powerDbm,
            isDisabled = disabled,
            isNoIr = noIr,
            isRadarDetection = radar,
          )
        }
      }
    }

    return IwPhyCapabilities(
      phyName = phyName,
      supportedModes = modes.toList(),
      supportedBands = bands.toList(),
      supportedChannels24Ghz = channels24.toList(),
      supportedChannels5Ghz = channels5.toList(),
      channels = channelInfos.distinctBy { it.frequencyMhz },
      supportsHtIbss = supportsHtIbss,
      supportsVhtIbss = supportsVhtIbss,
      apMaxClientsNote = apMaxClientsNote,
      interfaceCombinations = combos,
    )
  }

  private fun splitPhySections(output: String): List<Pair<String, List<String>>> {
    val sections = mutableListOf<Pair<String, MutableList<String>>>()
    var currentName = "phy0"
    var currentLines = mutableListOf<String>()

    for (line in output.lines()) {
      val trimmed = line.trim()
      if (trimmed.startsWith("Wiphy ")) {
        if (currentLines.isNotEmpty()) {
          sections += currentName to currentLines
        }
        currentName = trimmed.removePrefix("Wiphy ").trim()
        currentLines = mutableListOf(line)
      } else {
        currentLines.add(line)
      }
    }
    if (currentLines.isNotEmpty()) {
      sections += currentName to currentLines
    }
    return if (sections.isEmpty()) listOf("phy0" to emptyList()) else sections
  }

  fun parseEthtoolInfo(output: String): EthtoolInfo {
    var driver: String? = null
    var version: String? = null
    var firmware: String? = null
    var busInfo: String? = null

    for (line in output.lineSequence()) {
      val idx = line.indexOf(':')
      if (idx <= 0) continue
      val key = line.substring(0, idx).trim().lowercase()
      val value = line.substring(idx + 1).trim().takeIf { it.isNotEmpty() && it != "N/A" }
      when (key) {
        "driver" -> driver = value
        "version" -> version = value
        "firmware-version" -> firmware = value
        "bus-info" -> busInfo = value
      }
    }
    return EthtoolInfo(driver = driver, version = version, firmwareVersion = firmware, busInfo = busInfo)
  }

  fun parseUeventValue(uevent: String, key: String): String? {
    for (line in uevent.lineSequence()) {
      val prefix = "$key="
      if (line.startsWith(prefix)) {
        return line.removePrefix(prefix).trim().takeIf { it.isNotEmpty() }
      }
    }
    return null
  }

  /**
   * В Monitor Mode (особенно на драйверах Qualcomm icnss / qcacld с con_mode=4)
   * ядро часто выставляет operstate=down / state DOWN из-за отсутствия carrier/ассоциации.
   * Критерием работоспособности интерфейса является административный флаг UP (IFF_UP = 0x1).
   */
  fun evaluateInterfaceLinkStatus(
    ipLinkOutput: String,
    operState: String?,
    sysfsFlagsHex: String? = null,
  ): InterfaceLinkStatus {
    val hasIpUpFlag = Regex("""<[^>]*\bUP\b[^>]*>""").containsMatchIn(ipLinkOutput) ||
      Regex("""\bUP\b\s+RUNNING|flags=\d+<[^>]*\bUP\b""").containsMatchIn(ipLinkOutput)

    val parsedFlags = sysfsFlagsHex
      ?.trim()
      ?.removePrefix("0x")
      ?.removePrefix("0X")
      ?.toLongOrNull(16)
    val hasSysfsIffUp = parsedFlags != null && (parsedFlags and 0x1L) != 0L

    val hasUpFlag = hasIpUpFlag || hasSysfsIffUp
    val normalizedOper = operState?.trim()?.ifBlank { null }
      ?: Regex("""state\s+(\S+)""", RegexOption.IGNORE_CASE)
        .find(ipLinkOutput)?.groupValues?.get(1)?.lowercase()
      ?: "unknown"

    val isOperDown = normalizedOper.equals("down", ignoreCase = true)
    return InterfaceLinkStatus(
      hasUpFlag = hasUpFlag,
      operState = normalizedOper,
      isUpForMonitor = hasUpFlag,
      isOperStateDownWithUpFlag = hasUpFlag && isOperDown,
    )
  }

  fun isInterfaceUpFromIpLink(
    ipLinkOutput: String,
    operState: String?,
    sysfsFlagsHex: String? = null,
  ): Boolean = evaluateInterfaceLinkStatus(ipLinkOutput, operState, sysfsFlagsHex).isUpForMonitor

  fun parseTcpdumpCapture(stdout: String, stderr: String): TcpdumpParseResult {
    val combined = "$stdout\n$stderr"
    val capturedMatch = Regex("""(\d+)\s+packets?\s+captured""").find(combined)
    val receivedMatch = Regex("""(\d+)\s+packets?\s+received by filter""").find(combined)

    val frameLinesCount = stdout
      .lineSequence()
      .map { it.trim() }
      .count { line ->
        line.isNotEmpty() &&
          !line.startsWith("tcpdump:") &&
          !line.startsWith("listening on") &&
          !line.contains("packets captured") &&
          !line.contains("packets received") &&
          !line.contains("packets dropped")
      }

    val count = capturedMatch?.groupValues?.get(1)?.toIntOrNull()
      ?: receivedMatch?.groupValues?.get(1)?.toIntOrNull()
      ?: frameLinesCount

    val summary = when {
      count > 0 -> "Захвачено 802.11 кадров: $count"
      combined.contains("Operation not permitted", ignoreCase = true) ->
        "tcpdump: недостаточно прав (Operation not permitted)"
      combined.contains("No such device", ignoreCase = true) ->
        "tcpdump: интерфейс недоступен"
      else -> "tcpdump завершён, кадров не получено (0)"
    }
    return TcpdumpParseResult(capturedFrames = count, summaryLine = summary)
  }

  fun frequencyToChannel(mhz: Int): Int? = when {
    mhz in 2412..2472 -> ((mhz - 2412) / 5) + 1
    mhz == 2484 -> 14
    mhz in 5160..5885 -> (mhz - 5000) / 5
    mhz in 5955..7115 -> (mhz - 5950) / 5
    else -> null
  }

  fun bandForFrequencyOrChannel(frequencyMhz: Int?, channel: Int?): String = when {
    frequencyMhz != null && frequencyMhz in 2400..2499 -> "2.4 GHz"
    frequencyMhz != null && frequencyMhz in 4900..5899 -> "5 GHz"
    frequencyMhz != null && frequencyMhz >= 5925 -> "6 GHz"
    channel != null && channel in 1..14 -> "2.4 GHz"
    channel != null && channel >= 32 -> "5 GHz"
    else -> "—"
  }

  /** Флаг WPS из строки возможностей Android: `[WPA2-PSK-CCMP][ESS][WPS]`. */
  fun androidFlagsHaveWps(flags: String): Boolean =
    Regex("""\[WPS\]""", RegexOption.IGNORE_CASE).containsMatchIn(flags)

  private val CMD_WIFI_SCAN_ROW = Regex(
    """(?m)^([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){5})\s+(\d{4,5})\s+(-?\d{1,3})\s+([0-9.]+)\s+(.*?)\s*(\[[^\]]*\](?:\[[^\]]*\])*)\s*$""",
  )

  /**
   * Парсит `cmd wifi list-scan-results`: BSSID, Frequency, RSSI, Age, SSID, Flags.
   * Даёт настоящий MAC роутера и защиту из системного кеша Android.
   */
  fun parseCmdWifiScanResults(
    output: String,
    nowMs: Long = System.currentTimeMillis(),
  ): List<ScannedWifiNetwork> {
    if (output.isBlank()) return emptyList()
    val rows = mutableListOf<ScannedWifiNetwork>()
    for (line in output.lineSequence()) {
      val match = CMD_WIFI_SCAN_ROW.find(line.trim()) ?: continue
      val bssid = match.groupValues[1].uppercase()
      val frequency = match.groupValues[2].toIntOrNull() ?: continue
      val rssi = match.groupValues[3].toIntOrNull()?.takeIf { it in -110..0 }
      val rawSsid = match.groupValues[4].trim()
      val flags = match.groupValues[5]
      val hidden = rawSsid.isBlank() ||
        rawSsid.equals("<unknown ssid>", ignoreCase = true) ||
        rawSsid.equals("<hidden>", ignoreCase = true)
      val security = detectSecurity(flags)
      val channel = frequencyToChannel(frequency)
      rows += ScannedWifiNetwork(
        bssid = bssid,
        ssid = if (hidden) "<скрытая сеть>" else rawSsid,
        isHiddenSsid = hidden,
        frequencyMhz = frequency,
        channel = channel,
        band = bandForFrequencyOrChannel(frequency, channel),
        rssiDbm = rssi,
        encryption = security.type,
        cipher = security.cipher,
        akm = security.akm,
        isEnterprise = security.isEnterprise,
        hasWps = androidFlagsHaveWps(flags),
        frameCount = 1,
        lastSeenMs = nowMs,
      )
    }
    return rows.distinctBy { it.bssid }
  }

  /**
   * Парсит строку вывода `tcpdump -l -n -e -v -i <iface>` (radiotap + 802.11 Beacon / Probe Response).
   * Извлекает BSSID, SSID, частоту/канал, RSSI (dBm) и тип шифрования (Open/WEP/WPA/WPA2/WPA3).
   */
  fun parseTcpdump80211Line(
    line: String,
    nowMs: Long = System.currentTimeMillis(),
    fallbackChannel: Int? = null,
  ): ScannedWifiNetwork? {
    val trimmed = line.trim()
    if (trimmed.isEmpty()) return null

    // Интересуют кадры Beacon / Probe Response (или 802.11 кадры с явным BSSID)
    val beaconOrProbeMatch = Regex("""\b(Beacon|Probe Response)\s*\(([^)]*)\)""").find(trimmed)
    val bssidMatch = Regex("""\bBSSID:([0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5})""").find(trimmed)
      ?: Regex("""\bSA:([0-9a-fA-F]{2}(?::[0-9a-fA-F]{2}){5})""").find(trimmed)
        ?.takeIf { beaconOrProbeMatch != null }
      ?: return null

    val bssid = bssidMatch.groupValues[1].uppercase()
    if (bssid == "FF:FF:FF:FF:FF:FF" || bssid == "00:00:00:00:00:00") return null
    if (beaconOrProbeMatch == null) return null

    val rawSsid = beaconOrProbeMatch.groupValues[2].trim()
    val isHidden = rawSsid.isEmpty()
    val ssid = if (isHidden) "<скрытая сеть>" else rawSsid

    val freqMhz = Regex("""\b(\d{4})\s*MHz\b""").find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
    val parsedChannel = Regex("""\bCH:\s*(\d+)\b""").find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
      ?: freqMhz?.let(::frequencyToChannel)
      ?: fallbackChannel
    val band = bandForFrequencyOrChannel(freqMhz, parsedChannel)

    val rssiDbm = Regex("""(-\d{1,3})\s*dBm(?:\s+signal)?""").find(trimmed)?.groupValues?.get(1)?.toIntOrNull()
      ?.takeIf { it in -110..-5 }

    val security = detectSecurity(trimmed)

    return ScannedWifiNetwork(
      bssid = bssid,
      ssid = ssid,
      isHiddenSsid = isHidden,
      frequencyMhz = freqMhz,
      channel = parsedChannel,
      band = band,
      rssiDbm = rssiDbm,
      encryption = security.type,
      cipher = security.cipher,
      akm = security.akm,
      isEnterprise = security.isEnterprise,
      hasWps = Regex("""\bWPS\b""").containsMatchIn(trimmed.uppercase()),
      frameCount = 1,
      lastSeenMs = nowMs,
    )
  }

  fun detectSecurity(frameText: String): WifiSecurityInfo {
    val upper = frameText.uppercase()
    val hasSae = upper.contains("WPA3") || Regex("""\bSAE\b""").containsMatchIn(upper)
    val hasOwe = Regex("""\bOWE\b""").containsMatchIn(upper) || upper.contains("ENHANCED OPEN")
    val hasEnterprise = Regex("""\b802\.1X\b""").containsMatchIn(upper) ||
      Regex("""\bRSN-MGT\b|\bEAP\b""").containsMatchIn(upper)
    val hasWpa2 = upper.contains("WPA2") || Regex("""\bRSN\b""").containsMatchIn(upper)
    val hasWpa1 = Regex("""\bWPA\b(?!2|3)""").containsMatchIn(upper)
    val hasWep = Regex("""\bWEP\b""").containsMatchIn(upper)
    val hasPrivacy = upper.contains("PRIVACY")

    val type = when {
      hasOwe -> WifiEncryptionType.OWE
      hasEnterprise -> WifiEncryptionType.ENTERPRISE
      hasSae && (hasWpa2 || hasWpa1) -> WifiEncryptionType.WPA2_WPA3
      hasSae -> WifiEncryptionType.WPA3
      hasWpa2 && hasWpa1 -> WifiEncryptionType.WPA_WPA2
      hasWpa2 -> WifiEncryptionType.WPA2
      hasWpa1 -> WifiEncryptionType.WPA
      hasWep -> WifiEncryptionType.WEP
      // PRIVACY без текста RSN/WPA: шифрование есть, деталей IE нет.
      // Почти всегда это WPA2, поэтому не показываем ложный WEP.
      hasPrivacy -> WifiEncryptionType.WPA2
      else -> WifiEncryptionType.OPEN
    }

    val cipher = when {
      Regex("""\bGCMP\b""").containsMatchIn(upper) -> "GCMP"
      Regex("""\bCCMP\b""").containsMatchIn(upper) -> "CCMP"
      Regex("""\bTKIP\b""").containsMatchIn(upper) -> "TKIP"
      type == WifiEncryptionType.WEP -> "WEP"
      else -> null
    }

    val akm = when {
      type == WifiEncryptionType.OWE -> "OWE"
      hasEnterprise -> "802.1X"
      hasSae && Regex("""\bPSK\b""").containsMatchIn(upper) -> "SAE + PSK"
      hasSae -> "SAE"
      Regex("""\bPSK\b""").containsMatchIn(upper) -> "PSK"
      else -> null
    }

    return WifiSecurityInfo(
      type = type,
      cipher = cipher,
      akm = akm,
      isEnterprise = hasEnterprise || type == WifiEncryptionType.ENTERPRISE,
    )
  }

  fun parseAireplayTest(output: String): AireplayTestResult {
    val working = output.contains("Injection is working!", ignoreCase = true)
    val apCount = Regex("""Found\s+(\d+)\s+AP""").find(output)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val pctMatch = Regex("""(\d+)/(\d+)\s*:\s*(\d+)%""").find(output)

    val hasIoctl = output.contains("ioctl", ignoreCase = true)
    val hasNotSupported = output.contains("Operation not supported", ignoreCase = true) ||
      output.contains("EOPNOTSUPP", ignoreCase = true) ||
      output.contains("not supported", ignoreCase = true)
    val hasNoAnswer = output.contains("No answer", ignoreCase = true) ||
      output.contains("0/30", ignoreCase = true)
    val hasArpLinktype = output.contains("ARP linktype is set to 1", ignoreCase = true)

    val driverBlocked = !working && (hasIoctl || hasNotSupported || hasNoAnswer || hasArpLinktype)

    val blockBaseMessage =
      "Захват работает, но инъекция пакетов заблокирована прошивкой/драйвером встроенного Wi-Fi модуля " +
        "(для инъекции подключите внешний USB OTG адаптер)"

    val summary = when {
      working && pctMatch != null ->
        "Injection is working! Успешно ${pctMatch.groupValues[1]}/${pctMatch.groupValues[2]} (${pctMatch.groupValues[3]}%)"
      working ->
        "Injection is working! (обнаружено AP: $apCount)"
      hasArpLinktype ->
        "$blockBaseMessage [ARP linktype=1, не IEEE80211_RADIOTAP]"
      hasIoctl ->
        "$blockBaseMessage [ошибка ioctl драйвера]"
      hasNotSupported ->
        "$blockBaseMessage [Operation not supported]"
      hasNoAnswer ->
        "$blockBaseMessage [0/30, No answer]"
      output.isBlank() ->
        "aireplay-ng не вернул вывод"
      else -> {
        val lastMeaningful = output.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }
          ?: "Инъекция не подтверждена"
        "aireplay-ng завершился без подтверждения инъекции [$lastMeaningful]"
      }
    }

    return AireplayTestResult(
      injectionWorking = working,
      apDetectedCount = apCount,
      summary = summary,
      driverOrFirmwareBlocked = driverBlocked,
    )
  }

  fun parseIwScanBssCount(output: String, bandFilter: SelectedBandOption): Int {
    if (output.isBlank()) return 0
    val bssBlocks = output.split(Regex("""(?m)^BSS\s+""")).drop(1)
    if (bssBlocks.isEmpty()) {
      return Regex("""(?m)^BSS\s+[0-9a-fA-F:]{17}""").findAll(output).count()
    }
    return bssBlocks.count { block ->
      if (bandFilter == SelectedBandOption.AUTO) return@count true
      val freq = Regex("""freq:\s*(\d+)""").find(block)?.groupValues?.get(1)?.toIntOrNull()
        ?: return@count true
      when (bandFilter) {
        SelectedBandOption.BAND_24 -> freq in 2400..2499
        SelectedBandOption.BAND_5 -> freq in 4900..5899
        SelectedBandOption.AUTO -> true
      }
    }
  }

  fun parseIwLinkSummary(output: String): String {
    val trimmed = output.trim()
    if (trimmed.isBlank()) return "статус link недоступен"
    if (trimmed.contains("Not connected", ignoreCase = true)) return "не подключено к AP"
    val ssid = Regex("""SSID:\s*(.+)""").find(trimmed)?.groupValues?.get(1)?.trim()
    val freq = Regex("""freq:\s*(\d+)""").find(trimmed)?.groupValues?.get(1)?.trim()
    val sig = Regex("""signal:\s*(-\d+\s*dBm)""").find(trimmed)?.groupValues?.get(1)?.trim()
    return buildString {
      append("подключено")
      if (!ssid.isNullOrBlank()) append(" к «$ssid»")
      if (!freq.isNullOrBlank()) append(" · $freq MHz")
      if (!sig.isNullOrBlank()) append(" · $sig")
    }
  }
}
