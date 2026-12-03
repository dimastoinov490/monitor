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

data class TcpdumpParseResult(
  val capturedFrames: Int,
  val summaryLine: String,
)

data class AireplayTestResult(
  val injectionWorking: Boolean,
  val apDetectedCount: Int,
  val summary: String,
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

    // Prefer wlan0 if it is an internal wireless interface
    if ("wlan0" in internalNames) return "wlan0"

    // Next prefer any wlan* internal interface from sysfs
    val wlanSysfs = internalSysfs
      .filter { it.name.startsWith("wlan") || it.name.startsWith("swlan") }
      .sortedBy { it.name }
    if (wlanSysfs.isNotEmpty()) return wlanSysfs.first().name

    // Next check any other internal wireless interface (excluding p2p/ap helper if primary exists)
    val nonHelperSysfs = internalSysfs.filterNot {
      it.name.startsWith("p2p") || it.name.startsWith("ap")
    }
    if (nonHelperSysfs.isNotEmpty()) return nonHelperSysfs.first().name
    if (internalSysfs.isNotEmpty()) return internalSysfs.first().name

    // Fallback to iw dev interfaces if sysfs did not expose /wireless (rare drivers),
    // still strictly rejecting USB/rndis names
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

      val freqMatch = Regex("""\*\s+(\d+(?:\.\d+)?)\s+MHz""").find(trimmed)
      if (freqMatch != null) {
        val mhz = freqMatch.groupValues[1].toDoubleOrNull() ?: continue
        when {
          mhz in 2400.0..2499.0 -> bands.add("2.4 GHz")
          mhz in 4900.0..5899.0 -> bands.add("5 GHz")
          mhz >= 5925.0 -> bands.add("6 GHz")
        }
      }
    }

    return IwPhyCapabilities(
      phyName = phyName,
      supportedModes = modes.toList(),
      supportedBands = bands.toList(),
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

  fun isInterfaceUpFromIpLink(ipLinkOutput: String, operState: String?): Boolean {
    val hasUpFlag = Regex("""<[^>]*\bUP\b[^>]*>""").containsMatchIn(ipLinkOutput)
    val stateUp = ipLinkOutput.contains("state UP", ignoreCase = true) ||
      ipLinkOutput.contains("state UNKNOWN", ignoreCase = true) ||
      operState.equals("up", ignoreCase = true) ||
      operState.equals("unknown", ignoreCase = true)
    return hasUpFlag && stateUp
  }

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

  fun parseAireplayTest(output: String): AireplayTestResult {
    val working = output.contains("Injection is working!", ignoreCase = true)
    val apCount = Regex("""Found\s+(\d+)\s+AP""").find(output)?.groupValues?.get(1)?.toIntOrNull() ?: 0
    val pctMatch = Regex("""(\d+)/(\d+)\s*:\s*(\d+)%""").find(output)

    val summary = when {
      working && pctMatch != null ->
        "Injection is working! Успешно ${pctMatch.groupValues[1]}/${pctMatch.groupValues[2]} (${pctMatch.groupValues[3]}%)"
      working ->
        "Injection is working! (обнаружено AP: $apCount)"
      output.contains("No answer", ignoreCase = true) ->
        "Инъекция не подтверждена: нет ответа от AP (No answer)"
      output.contains("ARP linktype is set to 1", ignoreCase = true) ->
        "Интерфейс не в Monitor Mode (ARPHRD_ETHER вместо IEEE80211_RADIOTAP)"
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
    )
  }
}
