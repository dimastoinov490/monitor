package com.example

import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class StepStatus {
  PENDING,
  RUNNING,
  SUCCESS,
  PARTIAL,
  FAILED,
}

enum class DiagnosticStepId {
  ROOT_AND_TOOLS,
  DRIVER_CAPABILITIES,
  MONITOR_SWITCH,
  LIVE_CAPTURE,
  PACKET_INJECTION,
}

data class DiagnosticStep(
  val id: DiagnosticStepId,
  val number: Int,
  val title: String,
  val status: StepStatus = StepStatus.PENDING,
  val detail: String = "Ожидает запуска",
)

data class WifiHardwareInfo(
  val deviceModel: String = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
  val kernelVersion: String = System.getProperty("os.version").orEmpty().ifBlank { "—" },
  val interfaceName: String? = null,
  val phyName: String? = null,
  val driverName: String? = null,
  val chipsetInfo: String? = null,
  val firmwareVersion: String? = null,
  val currentMode: String? = null,
  val macAddress: String? = null,
  val supportedBands: List<String> = emptyList(),
  val supportedModes: List<String> = emptyList(),
  val hasQcConMode: Boolean = false,
  val rootGranted: Boolean? = null,
  val isDetecting: Boolean = false,
  val detectionError: String? = null,
)

data class CommandLogEntry(
  val id: Long,
  val timestamp: String,
  val command: String,
  val exitCode: Int,
  val durationMs: Long,
  val stdout: String,
  val stderr: String,
  val timedOut: Boolean,
)

data class MonitorTesterUiState(
  val hardware: WifiHardwareInfo = WifiHardwareInfo(),
  val tools: Map<String, ToolLocation> = emptyMap(),
  val steps: List<DiagnosticStep> = defaultSteps(),
  val commandLogs: List<CommandLogEntry> = emptyList(),
  val rawDriverOutput: String = "",
  val isRunningDiagnostics: Boolean = false,
  val isRestoringManagedMode: Boolean = false,
  val lastRestoredMessage: String? = null,
) {
  companion object {
    fun defaultSteps(): List<DiagnosticStep> = listOf(
      DiagnosticStep(
        id = DiagnosticStepId.ROOT_AND_TOOLS,
        number = 1,
        title = "1. Root и системные утилиты",
      ),
      DiagnosticStep(
        id = DiagnosticStepId.DRIVER_CAPABILITIES,
        number = 2,
        title = "2. Драйвер, режимы и диапазоны",
      ),
      DiagnosticStep(
        id = DiagnosticStepId.MONITOR_SWITCH,
        number = 3,
        title = "3. Переключение в Monitor Mode",
      ),
      DiagnosticStep(
        id = DiagnosticStepId.LIVE_CAPTURE,
        number = 4,
        title = "4. Захват 802.11 кадров",
      ),
      DiagnosticStep(
        id = DiagnosticStepId.PACKET_INJECTION,
        number = 5,
        title = "5. Тест инъекции пакетов",
      ),
    )
  }
}

class MonitorTesterViewModel(
  private val shellExecutor: ShellExecutor = RootShellExecutor(),
  private val autoLoadHardwareOnInit: Boolean = true,
) : ViewModel() {

  private val _uiState = MutableStateFlow(MonitorTesterUiState())
  val uiState: StateFlow<MonitorTesterUiState> = _uiState.asStateFlow()

  private var diagnosticJob: Job? = null
  private var logSequence = 0L
  private val timeFormatter = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

  init {
    if (autoLoadHardwareOnInit) {
      refreshHardwareInfo()
    }
  }

  fun refreshHardwareInfo() {
    if (_uiState.value.isRunningDiagnostics || _uiState.value.isRestoringManagedMode) return
    viewModelScope.launch {
      _uiState.update {
        it.copy(hardware = it.hardware.copy(isDetecting = true, detectionError = null))
      }
      val tools = shellExecutor.findDiagnosticTools()
      _uiState.update { it.copy(tools = tools) }
      probeHardwareInternal(tools)
    }
  }

  fun runFullDiagnostics() {
    if (_uiState.value.isRunningDiagnostics || _uiState.value.isRestoringManagedMode) return
    diagnosticJob?.cancel()
    diagnosticJob = viewModelScope.launch {
      _uiState.update {
        it.copy(
          isRunningDiagnostics = true,
          lastRestoredMessage = null,
          steps = MonitorTesterUiState.defaultSteps(),
          commandLogs = emptyList(),
        )
      }

      try {
        // Шаг 1: Root & Tools
        updateStep(DiagnosticStepId.ROOT_AND_TOOLS, StepStatus.RUNNING, "Проверка uid=0 и поиск утилит…")
        val idResult = loggedExec("id")
        val hasRoot = idResult.isSuccess && idResult.stdout.contains("uid=0")
        val tools = shellExecutor.findDiagnosticTools()
        _uiState.update {
          it.copy(
            tools = tools,
            hardware = it.hardware.copy(rootGranted = hasRoot),
          )
        }

        if (!hasRoot) {
          val reason = idResult.stderr.ifBlank { idResult.stdout }.ifBlank { "отказано в доступе su" }
          updateStep(
            DiagnosticStepId.ROOT_AND_TOOLS,
            StepStatus.FAILED,
            "Root-доступ не получен: $reason",
          )
          markRemainingFailed(
            after = DiagnosticStepId.ROOT_AND_TOOLS,
            reason = "Пропущено: отсутствует root-доступ (uid=0)",
          )
          return@launch
        }

        val iwTool = tools["iw"]
        val ipTool = tools["ip"]
        val tcpdumpTool = tools["tcpdump"]
        val aireplayTool = tools["aireplay-ng"]

        val foundList = tools.values.filter { it.isAvailable }.joinToString(", ") {
          "${it.name} (${it.sourceLabel})"
        }
        val missingList = tools.values.filterNot { it.isAvailable }.joinToString(", ") { it.name }

        val conModeCheck = loggedExec("[ -e /sys/module/wlan/parameters/con_mode ] && echo YES || echo NO")
        val hasConMode = conModeCheck.stdout.contains("YES")

        if (iwTool?.isAvailable != true && !hasConMode) {
          updateStep(
            DiagnosticStepId.ROOT_AND_TOOLS,
            StepStatus.FAILED,
            "uid=0 подтверждён, но утилита iw не найдена. Найдено: ${foundList.ifBlank { "ничего" }}",
          )
          markRemainingFailed(
            after = DiagnosticStepId.ROOT_AND_TOOLS,
            reason = "Пропущено: отсутствует утилита iw",
          )
          return@launch
        }

        val step1Status = if (iwTool?.isAvailable == true && ipTool?.isAvailable == true) {
          StepStatus.SUCCESS
        } else {
          StepStatus.PARTIAL
        }
        val step1Detail = buildString {
          append("uid=0 (root) подтверждён. ")
          if (foundList.isNotEmpty()) append("Найдены: $foundList. ")
          if (missingList.isNotEmpty()) append("Не найдены: $missingList.")
        }.trim()
        updateStep(DiagnosticStepId.ROOT_AND_TOOLS, step1Status, step1Detail)

        // Шаг 2: Driver Capabilities & Bands
        updateStep(
          DiagnosticStepId.DRIVER_CAPABILITIES,
          StepStatus.RUNNING,
          "Определение встроенного интерфейса и разбор iw phy…",
        )
        val hardware = probeHardwareInternal(tools)
        val iface = hardware.interfaceName
        if (iface.isNullOrBlank()) {
          updateStep(
            DiagnosticStepId.DRIVER_CAPABILITIES,
            StepStatus.FAILED,
            hardware.detectionError ?: "Встроенный Wi-Fi интерфейс не обнаружен (USB OTG исключён).",
          )
          markRemainingFailed(
            after = DiagnosticStepId.DRIVER_CAPABILITIES,
            reason = "Пропущено: встроенный Wi-Fi интерфейс не обнаружен",
          )
          return@launch
        }

        val iwBin = iwTool?.path
        val phyInfoCmd = when {
          iwBin != null && !hardware.phyName.isNullOrBlank() ->
            iwTool.formatInvocation("phy ${hardware.phyName} info")
          iwBin != null ->
            iwTool.formatInvocation("phy")
          else -> null
        }

        val phyOutput = if (phyInfoCmd != null) loggedExec(phyInfoCmd).stdout else ""
        val phyCaps = WifiHardwareParser.parseIwPhy(phyOutput, hardware.phyName)

        val bandsText = phyCaps.supportedBands.ifEmpty { hardware.supportedBands }
          .joinToString(" / ").ifBlank { "не определены" }
        val modesText = phyCaps.supportedModes.ifEmpty { hardware.supportedModes }
          .joinToString(", ").ifBlank { "не определены" }

        _uiState.update { state ->
          state.copy(
            hardware = state.hardware.copy(
              supportedBands = phyCaps.supportedBands.ifEmpty { state.hardware.supportedBands },
              supportedModes = phyCaps.supportedModes.ifEmpty { state.hardware.supportedModes },
              hasQcConMode = hasConMode,
            ),
          )
        }

        val step2Status: StepStatus
        val step2Detail: String
        when {
          phyCaps.supportsMonitorMode -> {
            step2Status = StepStatus.SUCCESS
            step2Detail = buildString {
              append("Интерфейс $iface: monitor поддерживается")
              append(if (phyCaps.supportsApMode) ", AP поддерживается" else ", AP не заявлен")
              append(". Диапазоны: $bandsText. Режимы: $modesText.")
            }
          }
          hasConMode -> {
            step2Status = StepStatus.PARTIAL
            step2Detail = "iw phy не заявляет monitor напрямую ($modesText), но найден параметр ядра con_mode для $iface. Диапазоны: $bandsText."
          }
          else -> {
            step2Status = StepStatus.FAILED
            step2Detail = "Драйвер $iface не заявляет поддержку monitor mode. Диапазоны: $bandsText. Режимы: $modesText."
          }
        }
        updateStep(DiagnosticStepId.DRIVER_CAPABILITIES, step2Status, step2Detail)

        // Шаг 3: Monitor Mode Switch
        updateStep(
          DiagnosticStepId.MONITOR_SWITCH,
          StepStatus.RUNNING,
          "Отключение системного Wi-Fi и перевод $iface в monitor mode…",
        )
        loggedExec("svc wifi disable")
        if (ipTool?.isAvailable == true) {
          loggedExec(ipTool.formatInvocation("link set $iface down"))
        } else {
          loggedExec("ifconfig $iface down")
        }

        if (hasConMode) {
          loggedExec("echo 4 > /sys/module/wlan/parameters/con_mode")
        }
        var iwSwitchErr = ""
        if (iwTool?.isAvailable == true) {
          val switchRes = loggedExec(iwTool.formatInvocation("dev $iface set type monitor"))
          if (!switchRes.isSuccess) {
            iwSwitchErr = switchRes.stderr.ifBlank { switchRes.stdout }
          }
        }

        if (ipTool?.isAvailable == true) {
          loggedExec(ipTool.formatInvocation("link set $iface up"))
        } else {
          loggedExec("ifconfig $iface up")
        }

        delay(1_500L)

        val iwDevAfter = if (iwTool?.isAvailable == true) {
          loggedExec(iwTool.formatInvocation("dev"))
        } else {
          null
        }
        val parsedDevsAfter = WifiHardwareParser.parseIwDev(iwDevAfter?.stdout.orEmpty())
        val ifaceAfter = parsedDevsAfter.firstOrNull { it.name == iface }
        val ipLinkAfter = if (ipTool?.isAvailable == true) {
          loggedExec(ipTool.formatInvocation("link show $iface"))
        } else {
          loggedExec("ifconfig $iface")
        }
        val operStateAfter = loggedExec("cat /sys/class/net/$iface/operstate 2>/dev/null").stdout.trim()
        val conModeValueAfter = if (hasConMode) {
          loggedExec("cat /sys/module/wlan/parameters/con_mode 2>/dev/null").stdout.trim()
        } else {
          ""
        }

        val isMonitorType = ifaceAfter?.type.equals("monitor", ignoreCase = true) ||
          (hasConMode && conModeValueAfter == "4")
        val isLinkUp = WifiHardwareParser.isInterfaceUpFromIpLink(
          ipLinkOutput = ipLinkAfter.stdout,
          operState = operStateAfter,
        )

        _uiState.update { state ->
          state.copy(
            hardware = state.hardware.copy(
              currentMode = ifaceAfter?.type ?: if (isMonitorType) "monitor (con_mode=4)" else state.hardware.currentMode,
            ),
          )
        }

        val monitorConfirmed = isMonitorType && isLinkUp
        when {
          monitorConfirmed -> {
            val modeDesc = ifaceAfter?.type ?: "con_mode=4"
            updateStep(
              DiagnosticStepId.MONITOR_SWITCH,
              StepStatus.SUCCESS,
              "$iface переведён в type $modeDesc и поднят (UP) после паузы 1.5 сек.",
            )
          }
          isMonitorType && !isLinkUp -> {
            updateStep(
              DiagnosticStepId.MONITOR_SWITCH,
              StepStatus.PARTIAL,
              "$iface переключён в monitor mode, но интерфейс не в состоянии UP (operstate=${operStateAfter.ifBlank { "unknown" }}).",
            )
          }
          else -> {
            val errSuffix = if (iwSwitchErr.isNotBlank()) " Ошибка: $iwSwitchErr" else ""
            updateStep(
              DiagnosticStepId.MONITOR_SWITCH,
              StepStatus.FAILED,
              "Не удалось закрепить $iface в monitor mode (текущий режим: ${ifaceAfter?.type ?: "неизвестно"}).$errSuffix",
            )
          }
        }

        if (!isMonitorType) {
          updateStep(
            DiagnosticStepId.LIVE_CAPTURE,
            StepStatus.FAILED,
            "Пропущено: интерфейс $iface не перешёл в Monitor Mode.",
          )
          updateStep(
            DiagnosticStepId.PACKET_INJECTION,
            if (aireplayTool?.isAvailable == true) StepStatus.FAILED else StepStatus.PARTIAL,
            if (aireplayTool?.isAvailable == true) {
              "Пропущено: интерфейс $iface не перешёл в Monitor Mode."
            } else {
              "Утилита aireplay-ng не найдена (пропущено)"
            },
          )
          return@launch
        }

        // Шаг 4: Live Frame Capture
        updateStep(
          DiagnosticStepId.LIVE_CAPTURE,
          StepStatus.RUNNING,
          "Проверка реального приёма 802.11 кадров…",
        )

        if (iwTool?.isAvailable == true) {
          loggedExec(iwTool.formatInvocation("dev $iface set channel 1"))
        }

        var captureSuccess = false
        var capturePartial = false
        var captureDetail = ""

        if (tcpdumpTool?.isAvailable == true) {
          val tcpCmd = "timeout 4 ${tcpdumpTool.formatInvocation("-i $iface -c 5 -e")}"
          val tcpRes = loggedExec(tcpCmd, timeoutMs = 6_500L)
          val parsedTcp = WifiHardwareParser.parseTcpdumpCapture(tcpRes.stdout, tcpRes.stderr)
          if (parsedTcp.capturedFrames > 0) {
            captureSuccess = true
            captureDetail = "${parsedTcp.summaryLine} (tcpdump на $iface)."
          } else {
            captureDetail = parsedTcp.summaryLine
          }
        }

        if (!captureSuccess) {
          val beforeRx = readRxPackets(iface)
          val hopChannels = listOf(1, 6, 11)
          var hopOkCount = 0
          for (ch in hopChannels) {
            if (iwTool?.isAvailable == true) {
              val chRes = loggedExec(iwTool.formatInvocation("dev $iface set channel $ch"))
              if (chRes.isSuccess) hopOkCount++
            }
            delay(1_000L)
          }
          val afterRx = readRxPackets(iface)
          val delta = if (beforeRx != null && afterRx != null) (afterRx - beforeRx).coerceAtLeast(0L) else null

          when {
            delta != null && delta > 0 -> {
              captureSuccess = true
              captureDetail = buildString {
                if (captureDetail.isNotBlank()) append("$captureDetail; ")
                append("rx_packets на $iface за 3 сек (каналы 1, 6, 11): +$delta кадров.")
              }
            }
            hopOkCount > 0 || (delta != null && delta == 0L) -> {
              capturePartial = true
              captureDetail = buildString {
                if (captureDetail.isNotBlank()) append("$captureDetail; ")
                append("переключение каналов (1, 6, 11: $hopOkCount/3) выполнено, прирост rx_packets = ${delta ?: "н/д"} за 3 сек.")
              }
            }
            else -> {
              if (captureDetail.isBlank()) {
                captureDetail = "Не удалось зафиксировать приём кадров: tcpdump отсутствует и rx_packets недоступен."
              }
            }
          }
        }

        val step4Status = when {
          captureSuccess -> StepStatus.SUCCESS
          capturePartial -> StepStatus.PARTIAL
          else -> StepStatus.FAILED
        }
        updateStep(DiagnosticStepId.LIVE_CAPTURE, step4Status, captureDetail)

        // Шаг 5: Packet Injection Test
        if (aireplayTool?.isAvailable != true) {
          updateStep(
            DiagnosticStepId.PACKET_INJECTION,
            StepStatus.PARTIAL,
            "Утилита aireplay-ng не найдена (пропущено)",
          )
        } else {
          updateStep(
            DiagnosticStepId.PACKET_INJECTION,
            StepStatus.RUNNING,
            "Запуск aireplay-ng --test $iface…",
          )
          val aireplayCmd = "timeout 6 ${aireplayTool.formatInvocation("--test $iface")}"
          val aireplayRes = loggedExec(aireplayCmd, timeoutMs = 8_500L)
          val parsedInjection = WifiHardwareParser.parseAireplayTest(
            listOf(aireplayRes.stdout, aireplayRes.stderr)
              .filter { it.isNotBlank() }
              .joinToString("\n"),
          )
          updateStep(
            DiagnosticStepId.PACKET_INJECTION,
            if (parsedInjection.injectionWorking) StepStatus.SUCCESS else StepStatus.FAILED,
            parsedInjection.summary,
          )
        }
      } finally {
        _uiState.update { it.copy(isRunningDiagnostics = false) }
      }
    }
  }

  fun restoreManagedMode() {
    if (_uiState.value.isRunningDiagnostics || _uiState.value.isRestoringManagedMode) return
    viewModelScope.launch {
      _uiState.update { it.copy(isRestoringManagedMode = true, lastRestoredMessage = null) }
      try {
        val tools = _uiState.value.tools.ifEmpty { shellExecutor.findDiagnosticTools() }
        val iwTool = tools["iw"]
        val ipTool = tools["ip"]
        val iface = _uiState.value.hardware.interfaceName ?: "wlan0"

        if (ipTool?.isAvailable == true) {
          loggedExec(ipTool.formatInvocation("link set $iface down"))
        } else {
          loggedExec("ifconfig $iface down")
        }

        val conModeExists = loggedExec("[ -e /sys/module/wlan/parameters/con_mode ] && echo YES || echo NO")
          .stdout.contains("YES")
        if (conModeExists) {
          loggedExec("echo 0 > /sys/module/wlan/parameters/con_mode")
        }

        if (iwTool?.isAvailable == true) {
          loggedExec(iwTool.formatInvocation("dev $iface set type managed"))
        }

        if (ipTool?.isAvailable == true) {
          loggedExec(ipTool.formatInvocation("link set $iface up"))
        } else {
          loggedExec("ifconfig $iface up")
        }

        loggedExec("svc wifi enable")
        delay(800L)

        val iwDevAfter = if (iwTool?.isAvailable == true) {
          loggedExec(iwTool.formatInvocation("dev"))
        } else {
          null
        }
        val parsedAfter = WifiHardwareParser.parseIwDev(iwDevAfter?.stdout.orEmpty())
        val currentMode = parsedAfter.firstOrNull { it.name == iface }?.type ?: "managed"

        _uiState.update { state ->
          state.copy(
            hardware = state.hardware.copy(currentMode = currentMode),
            lastRestoredMessage = "Интерфейс $iface возвращён в режим $currentMode, системный Wi-Fi включён.",
          )
        }
      } finally {
        _uiState.update { it.copy(isRestoringManagedMode = false) }
      }
    }
  }

  fun clearRestoredMessage() {
    _uiState.update { it.copy(lastRestoredMessage = null) }
  }

  fun buildClipboardReport(): String {
    val state = _uiState.value
    val hw = state.hardware
    return buildString {
      appendLine("=== WiFi Monitor · Диагностический отчёт ===")
      appendLine("Устройство: ${hw.deviceModel}")
      appendLine("Ядро Linux: ${hw.kernelVersion}")
      appendLine("Встроенный интерфейс: ${hw.interfaceName ?: "не определён"} (${hw.phyName ?: "—"})")
      appendLine("Текущий режим: ${hw.currentMode ?: "—"}")
      appendLine("Драйвер / Чипсет: ${hw.driverName ?: "—"} / ${hw.chipsetInfo ?: "—"}")
      if (!hw.firmwareVersion.isNullOrBlank()) {
        appendLine("Firmware: ${hw.firmwareVersion}")
      }
      appendLine("Диапазоны: ${hw.supportedBands.joinToString(", ").ifBlank { "—" }}")
      appendLine("Режимы: ${hw.supportedModes.joinToString(", ").ifBlank { "—" }}")
      appendLine()
      appendLine("--- Этапы диагностики ---")
      for (step in state.steps) {
        appendLine("[${step.status.name}] ${step.title}: ${step.detail}")
      }
      appendLine()
      appendLine("--- Журнал команд (${state.commandLogs.size}) ---")
      for (entry in state.commandLogs) {
        appendLine("[${entry.timestamp}] $ ${entry.command} (exit=${entry.exitCode}, ${entry.durationMs}ms)")
        if (entry.stdout.isNotBlank()) appendLine(entry.stdout)
        if (entry.stderr.isNotBlank()) appendLine("STDERR: ${entry.stderr}")
      }
      if (state.rawDriverOutput.isNotBlank()) {
        appendLine()
        appendLine("--- Сырой вывод драйвера ---")
        appendLine(state.rawDriverOutput)
      }
    }.trimEnd()
  }

  private suspend fun probeHardwareInternal(tools: Map<String, ToolLocation>): WifiHardwareInfo {
    val idCheck = shellExecutor.executeRoot("id", timeoutMs = 4_000L)
    val hasRoot = idCheck.isSuccess && idCheck.stdout.contains("uid=0")

    if (!hasRoot) {
      val info = WifiHardwareInfo(
        deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
        kernelVersion = System.getProperty("os.version").orEmpty().ifBlank { "—" },
        rootGranted = false,
        isDetecting = false,
        detectionError = "Root-доступ (su) не предоставлен. Разрешите права суперпользователя и повторите попытку.",
      )
      _uiState.update { it.copy(hardware = info) }
      return info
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

    val sysfsScript = """
      for d in /sys/class/net/*; do
        [ -e "${'$'}d" ] || continue
        name=${'$'}{d##*/}
        has_w=0
        if [ -d "${'$'}d/wireless" ] || [ -d "${'$'}d/phy80211" ]; then has_w=1; fi
        devpath=${'$'}(readlink -f "${'$'}d/device" 2>/dev/null || echo "")
        drv=${'$'}(basename "${'$'}(readlink -f "${'$'}d/device/driver" 2>/dev/null)" 2>/dev/null || echo "")
        oper=${'$'}(cat "${'$'}d/operstate" 2>/dev/null || echo "")
        uev=${'$'}(tr '\n' ';' < "${'$'}d/device/uevent" 2>/dev/null || echo "")
        echo "IFACE|${'$'}name|${'$'}has_w|${'$'}devpath|${'$'}drv|${'$'}oper|${'$'}uev"
      done
    """.trimIndent()
    val sysfsRes = shellExecutor.executeRoot(sysfsScript, timeoutMs = 5_000L)
    val sysfsEntries = sysfsRes.stdout.lineSequence()
      .filter { it.startsWith("IFACE|") }
      .mapNotNull { line ->
        val parts = line.split("|", limit = 7)
        if (parts.size < 7) return@mapNotNull null
        SysfsNetEntry(
          name = parts[1].trim(),
          hasWirelessDir = parts[2].trim() == "1",
          deviceLinkPath = parts[3].trim(),
          driverLinkName = parts[4].trim(),
          operState = parts[5].trim(),
          ueventContent = parts[6].replace(';', '\n'),
        )
      }
      .toList()

    val iwTool = tools["iw"]
    val iwDevRes = if (iwTool?.isAvailable == true) {
      shellExecutor.executeRoot(iwTool.formatInvocation("dev"), timeoutMs = 4_000L)
    } else {
      null
    }
    val iwInterfaces = WifiHardwareParser.parseIwDev(iwDevRes?.stdout.orEmpty())

    val selectedIface = WifiHardwareParser.selectPrimaryInternalInterface(sysfsEntries, iwInterfaces)
    val selectedSysfs = sysfsEntries.firstOrNull { it.name == selectedIface }
    val selectedIw = iwInterfaces.firstOrNull { it.name == selectedIface }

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
        iwTool.formatInvocation("phy ${selectedIw?.phyName} info")
      } else {
        iwTool.formatInvocation("phy")
      }
      shellExecutor.executeRoot(cmd, timeoutMs = 5_000L)
    } else {
      null
    }
    val phyCaps = WifiHardwareParser.parseIwPhy(iwPhyRes?.stdout.orEmpty(), selectedIw?.phyName)

    val conModeRes = shellExecutor.executeRoot(
      "[ -e /sys/module/wlan/parameters/con_mode ] && cat /sys/module/wlan/parameters/con_mode || echo ABSENT",
      timeoutMs = 3_000L,
    )
    val hasQcConMode = !conModeRes.stdout.contains("ABSENT")

    val ueventDriver = WifiHardwareParser.parseUeventValue(selectedSysfs?.ueventContent.orEmpty(), "DRIVER")
    val ueventCompatible = WifiHardwareParser.parseUeventValue(selectedSysfs?.ueventContent.orEmpty(), "OF_COMPATIBLE_0")
    val ueventModalias = WifiHardwareParser.parseUeventValue(selectedSysfs?.ueventContent.orEmpty(), "MODALIAS")

    val driverName = listOfNotNull(
      ethtoolInfo.driver,
      ueventDriver,
      selectedSysfs?.driverLinkName?.takeIf { it.isNotBlank() },
    ).firstOrNull()

    val chipsetInfo = listOfNotNull(
      propLines.firstOrNull(),
      ueventCompatible,
      ueventModalias,
      ethtoolInfo.busInfo,
    ).firstOrNull()

    val rawSection = buildString {
      if (!iwDevRes?.stdout.isNullOrBlank()) {
        appendLine("### iw dev")
        appendLine(iwDevRes?.stdout)
        appendLine()
      }
      if (!ethtoolRes?.stdout.isNullOrBlank()) {
        appendLine("### ethtool -i ${selectedIface.orEmpty()}")
        appendLine(ethtoolRes?.stdout)
        appendLine()
      }
      if (!selectedSysfs?.ueventContent.isNullOrBlank()) {
        appendLine("### /sys/class/net/${selectedIface.orEmpty()}/device/uevent")
        appendLine(selectedSysfs?.ueventContent?.trimEnd())
        appendLine()
      }
      if (!iwPhyRes?.stdout.isNullOrBlank()) {
        appendLine("### iw phy")
        appendLine(iwPhyRes?.stdout)
      }
    }.trimEnd()

    val hwInfo = WifiHardwareInfo(
      deviceModel = deviceModel,
      kernelVersion = kernelVersion,
      interfaceName = selectedIface,
      phyName = selectedIw?.phyName ?: phyCaps.phyName,
      driverName = driverName,
      chipsetInfo = chipsetInfo,
      firmwareVersion = ethtoolInfo.firmwareVersion,
      currentMode = selectedIw?.type,
      macAddress = selectedIw?.macAddress,
      supportedBands = phyCaps.supportedBands,
      supportedModes = phyCaps.supportedModes,
      hasQcConMode = hasQcConMode,
      rootGranted = true,
      isDetecting = false,
      detectionError = if (selectedIface == null) {
        "Встроенный 802.11 интерфейс не найден (внешние USB/RNDIS адаптеры игнорируются)."
      } else {
        null
      },
    )

    _uiState.update {
      it.copy(
        hardware = hwInfo,
        rawDriverOutput = rawSection.ifBlank { it.rawDriverOutput },
      )
    }
    return hwInfo
  }

  private suspend fun readRxPackets(iface: String): Long? {
    val res = loggedExec("cat /sys/class/net/$iface/statistics/rx_packets 2>/dev/null")
    return res.stdout.trim().toLongOrNull()
  }

  private suspend fun loggedExec(
    command: String,
    timeoutMs: Long = ShellExecutor.DEFAULT_TIMEOUT_MS,
  ): ShellResult {
    val res = shellExecutor.executeRoot(command, timeoutMs)
    val entry = CommandLogEntry(
      id = ++logSequence,
      timestamp = timeFormatter.format(Date()),
      command = command,
      exitCode = res.exitCode,
      durationMs = res.durationMs,
      stdout = res.stdout,
      stderr = res.stderr,
      timedOut = res.timedOut,
    )
    _uiState.update { state ->
      state.copy(commandLogs = state.commandLogs + entry)
    }
    return res
  }

  private fun updateStep(id: DiagnosticStepId, status: StepStatus, detail: String) {
    _uiState.update { state ->
      state.copy(
        steps = state.steps.map { step ->
          if (step.id == id) step.copy(status = status, detail = detail) else step
        },
      )
    }
  }

  private fun markRemainingFailed(after: DiagnosticStepId, reason: String) {
    _uiState.update { state ->
      var passedAnchor = false
      state.copy(
        steps = state.steps.map { step ->
          if (step.id == after) {
            passedAnchor = true
            step
          } else if (passedAnchor) {
            step.copy(status = StepStatus.FAILED, detail = reason)
          } else {
            step
          }
        },
      )
    }
  }
}
