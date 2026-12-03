package com.example

import android.content.Context
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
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
  val ifIndex: Int? = null,
  val phyName: String? = null,
  val driverName: String? = null,
  val chipsetInfo: String? = null,
  val firmwareVersion: String? = null,
  val currentMode: String? = null,
  val macAddress: String? = null,
  val supportedBands: List<String> = emptyList(),
  val supportedModes: List<String> = emptyList(),
  val supportedChannels24Ghz: List<Int> = emptyList(),
  val supportedChannels5Ghz: List<Int> = emptyList(),
  val conModePath: String? = null,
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
  val isPreExecutionNote: Boolean = false,
)

data class MonitorTesterUiState(
  val hardware: WifiHardwareInfo = WifiHardwareInfo(),
  val tools: Map<String, ToolLocation> = emptyMap(),
  val compatibilityLevel: CompatibilityLevel? = null,
  val compatibilityWarningTitle: String? = null,
  val compatibilityWarningReason: String? = null,
  val steps: List<DiagnosticStep> = defaultSteps(),
  val scanner: ScannerUiState = ScannerUiState(),
  val commandLogs: List<CommandLogEntry> = emptyList(),
  val rawDriverOutput: String = "",
  val isRunningDiagnostics: Boolean = false,
  val isRestoringManagedMode: Boolean = false,
  val lastRestoredMessage: String? = null,
  val unfinishedRecoveryJournal: String? = null,
) {
  val scannedNetworks: List<ScannedWifiNetwork> get() = scanner.visibleNetworks
  val isScanningNetworks: Boolean get() = scanner.isScanning
  val activeScanChannel: Int? get() = scanner.activeChannel
  val activeScanBand: String? get() = scanner.activeBand
  val scanCapturedFramesCount: Int get() = scanner.capturedFramesCount
  val scanStatusMessage: String? get() = scanner.statusMessage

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
        title = "2. Совместимость ядра и iw phy",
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
        title = "5. Тест инъекции (aireplay-ng)",
      ),
    )
  }
}

class MonitorTesterViewModel(
  private val shellExecutor: ShellExecutor = RootExecutor(),
  private val binaryExtractor: BinaryExtractor = NoOpBinaryExtractor,
  private val crashLogSink: CrashSafeLogSink = NoOpCrashLogSink,
  private val autoLoadHardwareOnInit: Boolean = true,
) : ViewModel() {

  companion object {
    fun factory(context: Context): ViewModelProvider.Factory {
      val appContext = context.applicationContext
      return object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
          return MonitorTesterViewModel(
            shellExecutor = RootExecutor(),
            binaryExtractor = AireplayManager(appContext),
            crashLogSink = FileCrashLogSink(appContext),
            autoLoadHardwareOnInit = true,
          ) as T
        }
      }
    }
  }

  private val compatibilityChecker = CompatibilityChecker(shellExecutor, binaryExtractor)
  private val modeController = MonitorModeController(shellExecutor, crashLogSink)
  private val monitorScanner = WifiMonitorScanner(shellExecutor)
  private val injectionTester = PacketInjectionTester(shellExecutor, binaryExtractor)

  private val _uiState = MutableStateFlow(MonitorTesterUiState())
  val uiState: StateFlow<MonitorTesterUiState> = _uiState.asStateFlow()

  private var diagnosticJob: Job? = null
  private var logSequence = 0L
  private val timeFormatter = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

  private val logger = object : DiagnosticLogger {
    override fun logBefore(actionDescription: String) {
      appendLog(
        command = "▶ $actionDescription",
        exitCode = 0,
        durationMs = 0L,
        stdout = "",
        stderr = "",
        timedOut = false,
        isPreExecutionNote = true,
      )
    }

    override fun logAfter(result: ShellResult, summaryNote: String?) {
      val stdoutCombined = listOfNotNull(summaryNote, result.stdout.takeIf { it.isNotBlank() })
        .joinToString("\n")
      appendLog(
        command = result.command,
        exitCode = result.exitCode,
        durationMs = result.durationMs,
        stdout = stdoutCombined,
        stderr = result.stderr,
        timedOut = result.timedOut,
        isPreExecutionNote = false,
      )
    }

    override fun logNote(message: String, isError: Boolean) {
      appendLog(
        command = message,
        exitCode = if (isError) 1 else 0,
        durationMs = 0L,
        stdout = "",
        stderr = "",
        timedOut = false,
        isPreExecutionNote = true,
      )
    }
  }

  init {
    viewModelScope.launch {
      monitorScanner.state.collect { scannerState ->
        _uiState.update { it.copy(scanner = scannerState) }
      }
    }
    viewModelScope.launch {
      val unfinished = crashLogSink.readUnfinishedJournal()
      if (!unfinished.isNullOrBlank()) {
        _uiState.update { it.copy(unfinishedRecoveryJournal = unfinished) }
        logger.logNote(
          "Обнаружен незавершённый журнал переключения перед прошлым сбоем:\n$unfinished",
          isError = true,
        )
      }
    }
    if (autoLoadHardwareOnInit) {
      refreshHardwareInfo()
    }
  }

  override fun onCleared() {
    super.onCleared()
    CoroutineScope(Dispatchers.IO).launch {
      monitorScanner.stop(logger = null)
    }
  }

  fun refreshHardwareInfo() {
    if (modeController.isSwitchInProgress || _uiState.value.isRunningDiagnostics) return
    viewModelScope.launch {
      _uiState.update {
        it.copy(hardware = it.hardware.copy(isDetecting = true, detectionError = null))
      }
      val report = compatibilityChecker.inspect(logger = null)
      applyCompatibilityReport(report)
    }
  }

  fun runFullDiagnostics() {
    if (modeController.isSwitchInProgress || _uiState.value.isRunningDiagnostics) return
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
        val completedWithinLimit = withTimeoutOrNull(45_000L) {
          executeDiagnosticPipeline()
          true
        }
        if (completedWithinLimit == null) {
          logger.logNote("Таймаут полного цикла диагностики (45 сек)", isError = true)
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        logger.logNote("Ошибка диагностики: ${e.message ?: e::class.java.simpleName}", isError = true)
      } finally {
        _uiState.update { it.copy(isRunningDiagnostics = false) }
      }
    }
  }

  private suspend fun executeDiagnosticPipeline() {
    // Шаг 1 & 2: Проверка root, утилит и совместимости ядра/драйвера/iw phy
    updateStep(DiagnosticStepId.ROOT_AND_TOOLS, StepStatus.RUNNING, "Проверка root (uid=0) и поиск утилит…")
    val report = compatibilityChecker.inspect(logger = logger)
    applyCompatibilityReport(report)

    val hw = report.hardware
    if (hw.rootGranted != true) {
      updateStep(
        DiagnosticStepId.ROOT_AND_TOOLS,
        StepStatus.FAILED,
        report.warningReason ?: "Root-доступ (uid=0) не получен.",
      )
      markRemainingFailed(DiagnosticStepId.ROOT_AND_TOOLS, "Пропущено: отсутствует root-доступ (uid=0)")
      return
    }

    val tools = report.tools
    val iwTool = tools["iw"]
    val ipTool = tools["ip"]
    val tcpdumpTool = tools["tcpdump"]

    val foundList = tools.values.filter { it.isAvailable }.joinToString(", ") {
      "${it.name} (${it.sourceLabel})"
    }
    val missingList = tools.values.filterNot { it.isAvailable }.joinToString(", ") { it.name }

    if (iwTool?.isAvailable != true && report.conModePath == null) {
      updateStep(
        DiagnosticStepId.ROOT_AND_TOOLS,
        StepStatus.FAILED,
        "uid=0 подтверждён, но не найдена iw и отсутствует sysfs con_mode.",
      )
      markRemainingFailed(DiagnosticStepId.ROOT_AND_TOOLS, "Пропущено: нет iw и sysfs con_mode")
      return
    }

    updateStep(
      DiagnosticStepId.ROOT_AND_TOOLS,
      if (iwTool?.isAvailable == true && ipTool?.isAvailable == true) StepStatus.SUCCESS else StepStatus.PARTIAL,
      buildString {
        append("uid=0 (root) подтверждён. ")
        if (foundList.isNotEmpty()) append("Найдены: $foundList. ")
        if (missingList.isNotEmpty()) append("Отсутствуют: $missingList.")
      }.trim(),
    )

    updateStep(
      DiagnosticStepId.DRIVER_CAPABILITIES,
      StepStatus.RUNNING,
      "Анализ совместимости ядра, драйвера и iw phy…",
    )

    val iface = hw.interfaceName
    if (iface.isNullOrBlank() || report.level == CompatibilityLevel.INCOMPATIBLE) {
      updateStep(
        DiagnosticStepId.DRIVER_CAPABILITIES,
        StepStatus.FAILED,
        report.warningReason ?: "Ядро/драйвер не поддерживают Monitor Mode.",
      )
      markRemainingFailed(
        DiagnosticStepId.DRIVER_CAPABILITIES,
        "Пропущено: ${report.warningTitle ?: "несовместимое ядро или драйвер"}",
      )
      return
    }

    val bandsText = hw.supportedBands.joinToString(" / ").ifBlank { "не определены" }
    val modesText = hw.supportedModes.joinToString(", ").ifBlank { "не определены" }
    when (report.level) {
      CompatibilityLevel.COMPATIBLE -> updateStep(
        DiagnosticStepId.DRIVER_CAPABILITIES,
        StepStatus.SUCCESS,
        "Интерфейс $iface (${hw.driverName ?: "wlan"}, ядро ${hw.kernelVersion}): monitor поддерживается. Диапазоны: $bandsText. Режимы: $modesText.",
      )
      CompatibilityLevel.SYSFS_FALLBACK -> updateStep(
        DiagnosticStepId.DRIVER_CAPABILITIES,
        StepStatus.PARTIAL,
        report.warningReason ?: "Доступен fallback через ${report.conModePath}.",
      )
      CompatibilityLevel.INCOMPATIBLE -> Unit
    }

    // Шаг 3: Безопасный перевод в Monitor Mode
    updateStep(DiagnosticStepId.MONITOR_SWITCH, StepStatus.RUNNING, "Переключение $iface в Monitor Mode…")
    val switchResult = modeController.enterMonitorMode(
      iface = iface,
      iwTool = iwTool,
      ipTool = ipTool,
      conModePath = report.conModePath,
      previousIfIndex = hw.ifIndex,
      stopActiveProcesses = { monitorScanner.stop(logger) },
      logger = logger,
    )

    _uiState.update { state ->
      state.copy(
        hardware = state.hardware.copy(
          currentMode = switchResult.reportedType ?: state.hardware.currentMode,
          ifIndex = switchResult.currentIfIndex ?: state.hardware.ifIndex,
        ),
      )
    }

    when {
      switchResult.success -> updateStep(
        DiagnosticStepId.MONITOR_SWITCH,
        StepStatus.SUCCESS,
        switchResult.reason,
      )
      switchResult.isMonitorMode -> updateStep(
        DiagnosticStepId.MONITOR_SWITCH,
        StepStatus.PARTIAL,
        switchResult.reason,
      )
      else -> {
        updateStep(DiagnosticStepId.MONITOR_SWITCH, StepStatus.FAILED, switchResult.reason)
        _uiState.update {
          it.copy(
            compatibilityLevel = CompatibilityLevel.INCOMPATIBLE,
            compatibilityWarningTitle = "Прошивка/ядро отклонили переход в Monitor Mode",
            compatibilityWarningReason = switchResult.reason,
          )
        }
        updateStep(
          DiagnosticStepId.LIVE_CAPTURE,
          StepStatus.FAILED,
          "Пропущено: интерфейс $iface не перешёл в Monitor Mode.",
        )
        val injCheck = injectionTester.runInjectionTest(
          iface = iface,
          isMonitorMode = false,
          iwTool = iwTool,
          logger = logger,
        )
        updateStep(
          DiagnosticStepId.PACKET_INJECTION,
          mapInjectionStatus(injCheck.status),
          injCheck.summary,
        )
        return
      }
    }

    // Шаг 4: Живой захват 802.11 кадров (+ учёт operstate=down при активном флаге UP)
    updateStep(DiagnosticStepId.LIVE_CAPTURE, StepStatus.RUNNING, "Захват 802.11 кадров на $iface…")
    if (iwTool?.isAvailable == true) {
      val chRes = shellExecutor.executeRoot(iwTool.formatInvocation("dev $iface set channel 6"), timeoutMs = 2_000L)
      logger.logAfter(chRes)
    }

    var captureSuccess = false
    var capturePartial = false
    var captureDetail = ""

    if (tcpdumpTool?.isAvailable == true) {
      val tcpCmd = "timeout 4 ${tcpdumpTool.formatInvocation("-l -n -e -v -i $iface -c 8")}"
      logger.logBefore("Запуск тестового захвата tcpdump на $iface (до 4 сек / 8 кадров)")
      val tcpRes = shellExecutor.executeRoot(tcpCmd, timeoutMs = 6_500L)
      logger.logAfter(tcpRes)

      val parsedTcp = WifiHardwareParser.parseTcpdumpCapture(tcpRes.stdout, tcpRes.stderr)
      monitorScanner.ingestBatchOutput(tcpRes.stdout, fallbackChannel = 6)

      if (parsedTcp.capturedFrames > 0) {
        captureSuccess = true
        val operHint = if (switchResult.linkStatus.isOperStateDownWithUpFlag) {
          " (operstate=down при активном UP — норма для данного драйвера)"
        } else {
          ""
        }
        captureDetail = "${parsedTcp.summaryLine} на $iface$operHint. Найдено сетей: ${monitorScanner.state.value.allNetworks.size}."
      } else {
        captureDetail = parsedTcp.summaryLine
      }
    }

    if (!captureSuccess) {
      val beforeRx = readRxPackets(iface)
      val hopChannels = if (hw.supportedBands.contains("5 GHz")) listOf(1, 6, 11, 36) else listOf(1, 6, 11)
      var hopOkCount = 0
      for (ch in hopChannels) {
        if (iwTool?.isAvailable == true) {
          val chRes = shellExecutor.executeRoot(iwTool.formatInvocation("dev $iface set channel $ch"), timeoutMs = 2_000L)
          if (chRes.isSuccess) hopOkCount++
        }
        delay(800L)
      }
      val afterRx = readRxPackets(iface)
      val delta = if (beforeRx != null && afterRx != null) (afterRx - beforeRx).coerceAtLeast(0L) else null

      when {
        delta != null && delta > 0 -> {
          captureSuccess = true
          captureDetail = buildString {
            if (captureDetail.isNotBlank()) append("$captureDetail; ")
            append("прирост rx_packets на $iface (каналы ${hopChannels.joinToString("/")}): +$delta.")
          }
        }
        hopOkCount > 0 || (delta != null && delta == 0L) -> {
          capturePartial = true
          captureDetail = buildString {
            if (captureDetail.isNotBlank()) append("$captureDetail; ")
            append("каналы (${hopChannels.joinToString("/")}: $hopOkCount/${hopChannels.size}) переключены, rx_packets delta=${delta ?: "н/д"}.")
          }
        }
        else -> {
          if (captureDetail.isBlank()) {
            captureDetail = "Захват не выполнен: tcpdump отсутствует и rx_packets недоступен."
          }
        }
      }
    }

    updateStep(
      DiagnosticStepId.LIVE_CAPTURE,
      when {
        captureSuccess -> StepStatus.SUCCESS
        capturePartial -> StepStatus.PARTIAL
        else -> StepStatus.FAILED
      },
      captureDetail,
    )

    // Шаг 5: Тест инъекции (aireplay-ng из jniLibs / assets / системных путей)
    updateStep(DiagnosticStepId.PACKET_INJECTION, StepStatus.RUNNING, "Проверка aireplay-ng --test $iface…")
    val injResult = injectionTester.runInjectionTest(
      iface = iface,
      isMonitorMode = switchResult.isMonitorMode,
      iwTool = iwTool,
      targetChannel = 6,
      logger = logger,
    )
    updateStep(DiagnosticStepId.PACKET_INJECTION, mapInjectionStatus(injResult.status), injResult.summary)
  }

  private fun mapInjectionStatus(status: InjectionStatus): StepStatus = when (status) {
    InjectionStatus.WORKING -> StepStatus.SUCCESS
    InjectionStatus.BLOCKED_BY_DRIVER,
    InjectionStatus.NOT_FOUND -> StepStatus.PARTIAL
    InjectionStatus.NOT_IN_MONITOR,
    InjectionStatus.TIMEOUT_OR_ERROR -> StepStatus.FAILED
  }

  fun toggleMonitorScan() {
    if (_uiState.value.isScanningNetworks) {
      stopMonitorScan()
    } else {
      startMonitorScan()
    }
  }

  fun startMonitorScan() {
    if (modeController.isSwitchInProgress || _uiState.value.isRunningDiagnostics) return
    viewModelScope.launch {
      val report = if (_uiState.value.hardware.interfaceName.isNullOrBlank()) {
        compatibilityChecker.inspect(logger).also(::applyCompatibilityReport)
      } else {
        null
      }
      val hw = report?.hardware ?: _uiState.value.hardware
      val tools = report?.tools ?: _uiState.value.tools.ifEmpty { compatibilityChecker.resolveTools() }
      val iface = hw.interfaceName
      val tcpdumpTool = tools["tcpdump"]

      if (iface.isNullOrBlank()) {
        logger.logNote("Встроенный Wi-Fi интерфейс не найден — сканирование невозможно", isError = true)
        return@launch
      }
      if (tcpdumpTool?.isAvailable != true) {
        logger.logNote("Утилита tcpdump не найдена — сканирование 802.11 недоступно", isError = true)
        return@launch
      }

      val alreadyMonitor = hw.currentMode?.startsWith("monitor", ignoreCase = true) == true
      if (!alreadyMonitor) {
        val switchRes = modeController.enterMonitorMode(
          iface = iface,
          iwTool = tools["iw"],
          ipTool = tools["ip"],
          conModePath = hw.conModePath,
          previousIfIndex = hw.ifIndex,
          stopActiveProcesses = { monitorScanner.stop(logger) },
          logger = logger,
        )
        _uiState.update {
          it.copy(
            hardware = it.hardware.copy(
              currentMode = switchRes.reportedType ?: it.hardware.currentMode,
              ifIndex = switchRes.currentIfIndex ?: it.hardware.ifIndex,
            ),
          )
        }
        if (!switchRes.isMonitorMode) {
          _uiState.update {
            it.copy(
              compatibilityLevel = CompatibilityLevel.INCOMPATIBLE,
              compatibilityWarningTitle = "Ядро/драйвер не перешли в Monitor Mode",
              compatibilityWarningReason = switchRes.reason,
            )
          }
          return@launch
        }
      }

      monitorScanner.start(
        scope = viewModelScope,
        iface = iface,
        hardware = hw,
        iwTool = tools["iw"],
        tcpdumpTool = tcpdumpTool,
        logger = logger,
      )
    }
  }

  fun stopMonitorScan() {
    viewModelScope.launch {
      monitorScanner.stop(logger)
    }
  }

  fun setBandFilter(filter: BandFilter) = monitorScanner.setBandFilter(filter)

  fun setSortOrder(order: NetworkSortOrder) = monitorScanner.setSortOrder(order)

  fun toggleHoppingPaused() = monitorScanner.toggleHoppingPaused()

  fun toggleChannelLock(channel: Int? = null) =
    monitorScanner.toggleLockCurrentOrChannel(channel, viewModelScope)

  fun restoreManagedMode() {
    if (modeController.isSwitchInProgress || _uiState.value.isRunningDiagnostics) return
    viewModelScope.launch {
      _uiState.update { it.copy(isRestoringManagedMode = true, lastRestoredMessage = null) }
      try {
        val tools = _uiState.value.tools.ifEmpty { compatibilityChecker.resolveTools() }
        val hw = _uiState.value.hardware
        val iface = hw.interfaceName ?: "wlan0"
        val res = modeController.restoreManagedMode(
          iface = iface,
          iwTool = tools["iw"],
          ipTool = tools["ip"],
          conModePath = hw.conModePath,
          stopActiveProcesses = { monitorScanner.stop(logger) },
          logger = logger,
        )
        _uiState.update { state ->
          state.copy(
            hardware = state.hardware.copy(
              currentMode = res.currentMode,
              ifIndex = res.currentIfIndex ?: state.hardware.ifIndex,
            ),
            lastRestoredMessage = res.summary,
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

  fun dismissCrashRecoveryJournal() {
    viewModelScope.launch {
      crashLogSink.clearJournal()
      _uiState.update { it.copy(unfinishedRecoveryJournal = null) }
    }
  }

  fun buildClipboardReport(): String {
    val state = _uiState.value
    val hw = state.hardware
    return buildString {
      appendLine("=== Monitor Mode · Диагностический отчёт ===")
      appendLine("Устройство: ${hw.deviceModel}")
      appendLine("Ядро Linux: ${hw.kernelVersion}")
      appendLine("Интерфейс: ${hw.interfaceName ?: "не определён"} (ifindex=${hw.ifIndex ?: "—"}, ${hw.phyName ?: "—"})")
      appendLine("Текущий режим: ${hw.currentMode ?: "—"}")
      appendLine("Драйвер / Чипсет: ${hw.driverName ?: "—"} / ${hw.chipsetInfo ?: "—"}")
      appendLine("sysfs con_mode: ${hw.conModePath ?: "не обнаружен"}")
      appendLine("Диапазоны: ${hw.supportedBands.joinToString(", ").ifBlank { "—" }}")
      appendLine("Режимы: ${hw.supportedModes.joinToString(", ").ifBlank { "—" }}")
      if (!state.compatibilityWarningReason.isNullOrBlank()) {
        appendLine("Совместимость [${state.compatibilityLevel}]: ${state.compatibilityWarningReason}")
      }
      appendLine()
      appendLine("--- Этапы диагностики ---")
      for (step in state.steps) {
        appendLine("[${step.status.name}] ${step.title}: ${step.detail}")
      }
      if (state.scanner.allNetworks.isNotEmpty()) {
        appendLine()
        appendLine("--- Найденные Wi-Fi сети (${state.scanner.allNetworks.size}) ---")
        for (net in state.scanner.allNetworks) {
          appendLine("${net.ssid} | ${net.bssid} | CH ${net.channel ?: "?"} (${net.band}) | ${net.rssiDbm ?: "?"} dBm | ${net.encryption.label}")
        }
      }
      appendLine()
      appendLine("--- Журнал команд (${state.commandLogs.size}) ---")
      for (entry in state.commandLogs) {
        if (entry.isPreExecutionNote) {
          appendLine("[${entry.timestamp}] ${entry.command}")
        } else {
          appendLine("[${entry.timestamp}] $ ${entry.command} (exit=${entry.exitCode}, ${entry.durationMs}ms)")
          if (entry.stdout.isNotBlank()) appendLine(entry.stdout)
          if (entry.stderr.isNotBlank()) appendLine("STDERR: ${entry.stderr}")
        }
      }
      if (state.rawDriverOutput.isNotBlank()) {
        appendLine()
        appendLine("--- Сырой вывод драйвера ---")
        appendLine(state.rawDriverOutput)
      }
    }.trimEnd()
  }

  private fun applyCompatibilityReport(report: CompatibilityReport) {
    _uiState.update { state ->
      state.copy(
        hardware = report.hardware,
        tools = report.tools,
        compatibilityLevel = report.level,
        compatibilityWarningTitle = report.warningTitle,
        compatibilityWarningReason = report.warningReason,
        rawDriverOutput = report.rawDriverOutput.ifBlank { state.rawDriverOutput },
      )
    }
  }

  private suspend fun readRxPackets(iface: String): Long? {
    val res = shellExecutor.executeRoot("cat /sys/class/net/$iface/statistics/rx_packets 2>/dev/null", 2_000L)
    logger.logAfter(res)
    return res.stdout.trim().toLongOrNull()
  }

  private fun appendLog(
    command: String,
    exitCode: Int,
    durationMs: Long,
    stdout: String,
    stderr: String,
    timedOut: Boolean,
    isPreExecutionNote: Boolean,
  ) {
    val entry = CommandLogEntry(
      id = ++logSequence,
      timestamp = timeFormatter.format(Date()),
      command = command,
      exitCode = exitCode,
      durationMs = durationMs,
      stdout = stdout,
      stderr = stderr,
      timedOut = timedOut,
      isPreExecutionNote = isPreExecutionNote,
    )
    _uiState.update { state ->
      state.copy(commandLogs = state.commandLogs + entry)
    }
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
