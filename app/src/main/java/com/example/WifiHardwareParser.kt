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

data class IwPhyCapabilities(
  val phyName: String,
  val supportedModes: List<String>,
  val supportedBands: List<String>,
  val supportedChannels24Ghz: List<Int> = emptyList(),
  val supportedChannels5Ghz: List<Int> = emptyList(),
) {
  val supportsMonitorMode: Boolean
    get() = supportedModes.any { it.equals("monitor", ignoreCase = true) }

  val supportsApMode: Boolean
    get() = supportedModes.any { it.equals("AP", ignoreCase = true) }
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

enum class WifiEncryptionType(val label: String) {
  OPEN("Open"),
  WEP("WEP"),
  WPA("WPA"),
  WPA2("WPA2"),
  WPA_WPA2("WPA/WPA2"),
  WPA3("WPA3"),
  UNKNOWN("—"),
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
  val frameCount: Int = 1,
  val lastSeenMs: Long = System.currentTimeMillis(),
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

    var inModesBlock = false
    var modesIndent = -1

    for (rawLine in lines) {
      val trimmed = rawLine.trim()
      if (trimmed.isEmpty()) continue
      val indent = rawLine.indexOfFirst { !it.isWhitespace() }.let { if (it < 0) 0 else it }

      if (trimmed.startsWith("Supported interface modes:")) {
        inModesBlock = true
        modesIndent = indent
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

      val freqMatch = Regex("""\*\s+(\d+(?:\.\d+)?)\s+MHz(?:\s+\[(\d+)\])?""").find(trimmed)
      if (freqMatch != null) {
        val mhz = freqMatch.groupValues[1].toDoubleOrNull() ?: continue
        val disabled = trimmed.contains("(disabled)", ignoreCase = true)
        val chNum = freqMatch.groupValues.getOrNull(2)?.toIntOrNull() ?: frequencyToChannel(mhz.toInt())
        when {
          mhz in 2400.0..2499.0 -> {
            bands.add("2.4 GHz")
            if (!disabled && chNum != null) channels24.add(chNum)
          }
          mhz in 4900.0..5899.0 -> {
            bands.add("5 GHz")
            if (!disabled && chNum != null) channels5.add(chNum)
          }
          mhz >= 5925.0 -> bands.add("6 GHz")
        }
      }
    }

    return IwPhyCapabilities(
      phyName = phyName,
      supportedModes = modes.toList(),
      supportedBands = bands.toList(),
      supportedChannels24Ghz = channels24.toList(),
      supportedChannels5Ghz = channels5.toList(),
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

    val encryption = detectEncryption(trimmed)

    return ScannedWifiNetwork(
      bssid = bssid,
      ssid = ssid,
      isHiddenSsid = isHidden,
      frequencyMhz = freqMhz,
      channel = parsedChannel,
      band = band,
      rssiDbm = rssiDbm,
      encryption = encryption,
      frameCount = 1,
      lastSeenMs = nowMs,
    )
  }

  private fun detectEncryption(frameText: String): WifiEncryptionType {
    val upper = frameText.uppercase()
    val hasWpa3 = upper.contains("WPA3") || Regex("""\bSAE\b""").containsMatchIn(upper)
    val hasWpa2 = upper.contains("WPA2") || Regex("""\bRSN\b""").containsMatchIn(upper)
    val hasWpa1 = Regex("""\bWPA\b(?!2|3)""").containsMatchIn(upper)
    val hasWep = Regex("""\bWEP\b""").containsMatchIn(upper)
    val hasPrivacy = upper.contains("PRIVACY")

    return when {
      hasWpa3 -> WifiEncryptionType.WPA3
      hasWpa2 && hasWpa1 -> WifiEncryptionType.WPA_WPA2
      hasWpa2 -> WifiEncryptionType.WPA2
      hasWpa1 -> WifiEncryptionType.WPA
      hasWep || hasPrivacy -> WifiEncryptionType.WEP
      else -> WifiEncryptionType.OPEN
    }
  }

  fun parseAireplayTest(output: String): AireplayTestResult {
    val working = output.contains("Injection is working!", ignoreCase = true)
    val apCount = Regex("""Found\s+(\d+)\s+AP""").find(output)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val pctMatch = Regex("""(\d+)/(\d+)\s*:\s*(\d+)%""").find(output)

    val driverBlocked = !working && (
      output.contains("No answer", ignoreCase = true) ||
        output.contains("0/30", ignoreCase = true) ||
        output.contains("Operation not supported", ignoreCase = true) ||
        output.contains("EOPNOTSUPP", ignoreCase = true) ||
        output.contains("ARP linktype is set to 1", ignoreCase = true) ||
        output.contains("not supported", ignoreCase = true)
      )

    val summary = when {
      working && pctMatch != null ->
        "Injection is working! Успешно ${pctMatch.groupValues[1]}/${pctMatch.groupValues[2]} (${pctMatch.groupValues[3]}%)"
      working ->
        "Injection is working! (обнаружено AP: $apCount)"
      output.contains("ARP linktype is set to 1", ignoreCase = true) ->
        "Отказ драйвера: интерфейс не в IEEE80211_RADIOTAP. Для инъекции пакетов рекомендуется внешний USB Wi-Fi адаптер (OTG)."
      output.contains("Operation not supported", ignoreCase = true) ||
        output.contains("EOPNOTSUPP", ignoreCase = true) ->
        "Ограничение драйвера/прошивки встроенного чипа (Operation not supported). Для инъекции используйте внешний USB Wi-Fi адаптер через OTG."
      output.contains("No answer", ignoreCase = true) || output.contains("0/30", ignoreCase = true) ->
        "Инъекция не подтверждена (0/30, No answer): прошивка встроенного модуля блокирует отправку raw-кадров. Рекомендуется внешний USB Wi-Fi адаптер через OTG."
      output.isBlank() ->
        "aireplay-ng не вернул вывод"
      else -> {
        val lastMeaningful = output.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }
          ?: "Инъекция не подтверждена"
        "Инъекция не подтверждена: $lastMeaningful"
      }
    }

    return AireplayTestResult(
      injectionWorking = working,
      apDetectedCount = apCount,
      summary = summary,
      driverOrFirmwareBlocked = driverBlocked,
    )
  }
}
