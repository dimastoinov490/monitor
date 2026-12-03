package com.example

import android.content.Context
import android.os.Build
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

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
  val supportedChannels24Ghz: List<Int> = emptyList(),
  val supportedChannels5Ghz: List<Int> = emptyList(),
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
  val steps: List<DiagnosticStep> = defaultSteps(),
  val scannedNetworks: List<ScannedWifiNetwork> = emptyList(),
  val isScanningNetworks: Boolean = false,
  val activeScanChannel: Int? = null,
  val activeScanBand: String? = null,
  val scanCapturedFramesCount: Int = 0,
  val scanStatusMessage: String? = null,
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
  private val binaryExtractor: BinaryExtractor = NoOpBinaryExtractor,
  private val autoLoadHardwareOnInit: Boolean = true,
) : ViewModel() {

  companion object {
    private val DEFAULT_CHANNELS_24 = listOf(1, 6, 11, 2, 7, 3, 8, 4, 9, 5, 10, 12, 13)
    private val DEFAULT_CHANNELS_5 = listOf(36, 40, 44, 48, 149, 153, 157, 161)

    fun factory(context: Context): ViewModelProvider.Factory {
      val appContext = context.applicationContext
      return object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
          return MonitorTesterViewModel(
            shellExecutor = RootShellExecutor(),
            binaryExtractor = EmbeddedBinaryExtractor(appContext),
            autoLoadHardwareOnInit = true,
          ) as T
        }
      }
    }
  }

  private val _uiState = MutableStateFlow(MonitorTesterUiState())
  val uiState: StateFlow<MonitorTesterUiState> = _uiState.asStateFlow()

  // Мьютекс защищает от параллельного или повторного запуска переключений режимов Wi-Fi
  private val modeSwitchMutex = Mutex()
  private val networkCache = ConcurrentHashMap<String, ScannedWifiNetwork>()

  private var diagnosticJob: Job? = null
  private var scanStreamHandle: StreamingProcessHandle? = null
  private var channelHopJob: Job? = null
  private var logSequence = 0L
  private val timeFormatter = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

  init {
    if (autoLoadHardwareOnInit) {
      refreshHardwareInfo()
    }
  }

  override fun onCleared() {
    super.onCleared()
    channelHopJob?.cancel()
    val handle = scanStreamHandle
    scanStreamHandle = null
    if (handle != null && handle.isActive) {
      // Аварийная очистка захвата при уничтожении ViewModel
      kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
        handle.stop()
      }
    }
  }

  fun refreshHardwareInfo() {
    if (!modeSwitchMutex.tryLock()) return
    viewModelScope.launch {
      try {
        _uiState.update {
          it.copy(hardware = it.hardware.copy(isDetecting = true, detectionError = null))
        }
        val tools = resolveAllToolsWithEmbedded()
        _uiState.update { it.copy(tools = tools) }
        probeHardwareInternal(tools)
      } finally {
        modeSwitchMutex.unlock()
      }
    }
  }

  fun runFullDiagnostics() {
    if (!modeSwitchMutex.tryLock()) return
    diagnosticJob?.cancel()
    diagnosticJob = viewModelScope.launch {
      try {
        stopLiveScanInternal(logReason = null)
        _uiState.update {
          it.copy(
            isRunningDiagnostics = true,
            lastRestoredMessage = null,
            steps = MonitorTesterUiState.defaultSteps(),
            commandLogs = emptyList(),
          )
        }

        val completedWithinLimit = withTimeoutOrNull(45_000L) {
          executeDiagnosticPipeline()
          true
        }
        if (completedWithinLimit == null) {
          logPreStep("Таймаут полного цикла диагностики (45 сек) — принудительное завершение")
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        logPreStep("Неожиданная ошибка диагностики: ${e.message ?: e::class.java.simpleName}")
      } finally {
        _uiState.update { it.copy(isRunningDiagnostics = false) }
        modeSwitchMutex.unlock()
      }
    }
  }

  private suspend fun executeDiagnosticPipeline() {
    // Шаг 1: Root & Tools
    updateStep(DiagnosticStepId.ROOT_AND_TOOLS, StepStatus.RUNNING, "Проверка uid=0 и поиск утилит…")
    logPreStep("Шаг 1: Проверка root-доступа (uid=0) и доступности iw/ip/tcpdump/aireplay-ng")
    val idResult = loggedExec("id")
    val hasRoot = idResult.isSuccess && idResult.stdout.contains("uid=0")
    val tools = resolveAllToolsWithEmbedded()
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
      return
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
      return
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
    logPreStep("Шаг 2: Определение встроенного интерфейса и возможностей драйвера (iw phy)")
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
      return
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
          supportedChannels24Ghz = phyCaps.supportedChannels24Ghz.ifEmpty { state.hardware.supportedChannels24Ghz },
          supportedChannels5Ghz = phyCaps.supportedChannels5Ghz.ifEmpty { state.hardware.supportedChannels5Ghz },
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

    // Шаг 3: Monitor Mode Switch (безопасный каскад без перезагрузки)
    updateStep(
      DiagnosticStepId.MONITOR_SWITCH,
      StepStatus.RUNNING,
      "Безопасный перевод $iface в Monitor Mode…",
    )
    val switchOutcome = enterMonitorModeCascade(iface, iwTool, ipTool, hasConMode)

    when {
      switchOutcome.isMonitorType && switchOutcome.linkStatus.isUpForMonitor -> {
        val modeDesc = switchOutcome.reportedType ?: "con_mode=4"
        val operNote = if (switchOutcome.linkStatus.isOperStateDownWithUpFlag) {
          " (operstate=${switchOutcome.linkStatus.operState} — норма для Monitor Mode при активном флаге UP)"
        } else {
          ""
        }
        updateStep(
          DiagnosticStepId.MONITOR_SWITCH,
          StepStatus.SUCCESS,
          "$iface переведён в type $modeDesc и поднят (флаг UP активен)$operNote.",
        )
      }
      switchOutcome.isMonitorType -> {
        updateStep(
          DiagnosticStepId.MONITOR_SWITCH,
          StepStatus.PARTIAL,
          "$iface переключён в monitor mode, но флаг UP не подтверждён (operstate=${switchOutcome.linkStatus.operState}).",
        )
      }
      else -> {
        val errSuffix = if (switchOutcome.errorNote.isNotBlank()) " Ошибка: ${switchOutcome.errorNote}" else ""
        updateStep(
          DiagnosticStepId.MONITOR_SWITCH,
          StepStatus.FAILED,
          "Не удалось закрепить $iface в monitor mode (текущий режим: ${switchOutcome.reportedType ?: "неизвестно"}).$errSuffix",
        )
      }
    }

    if (!switchOutcome.isMonitorType) {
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
          missingAireplayMessage()
        },
      )
      return
    }

    // Шаг 4: Live Frame Capture (+ извлечение обнаруженных сетей)
    updateStep(
      DiagnosticStepId.LIVE_CAPTURE,
      StepStatus.RUNNING,
      "Проверка реального приёма 802.11 кадров на $iface…",
    )
    logPreStep("Шаг 4: Захват 802.11 кадров и проверка прироста rx_packets")

    if (iwTool?.isAvailable == true) {
      loggedExec(iwTool.formatInvocation("dev $iface set channel 6"))
    }

    var captureSuccess = false
    var capturePartial = false
    var captureDetail = ""

    if (tcpdumpTool?.isAvailable == true) {
      val tcpCmd = "timeout 4 ${tcpdumpTool.formatInvocation("-l -n -e -v -i $iface -c 8")}"
      val tcpRes = loggedExec(tcpCmd, timeoutMs = 6_500L)
      val parsedTcp = WifiHardwareParser.parseTcpdumpCapture(tcpRes.stdout, tcpRes.stderr)
      ingestTcpdumpLines(tcpRes.stdout, fallbackChannel = 6)

      if (parsedTcp.capturedFrames > 0) {
        captureSuccess = true
        val operHint = if (switchOutcome.linkStatus.isOperStateDownWithUpFlag) {
          " при operstate=down и активном флаге UP"
        } else {
          ""
        }
        val netsFound = networkCache.size
        captureDetail = "${parsedTcp.summaryLine} на $iface$operHint (распознано сетей: $netsFound)."
      } else {
        captureDetail = parsedTcp.summaryLine
      }
    }

    if (!captureSuccess) {
      val beforeRx = readRxPackets(iface)
      val hopChannels = if (phyCaps.supportedBands.contains("5 GHz")) {
        listOf(1, 6, 11, 36)
      } else {
        listOf(1, 6, 11)
      }
      var hopOkCount = 0
      for (ch in hopChannels) {
        if (iwTool?.isAvailable == true) {
          val chRes = loggedExec(iwTool.formatInvocation("dev $iface set channel $ch"))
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
            append("rx_packets на $iface (каналы ${hopChannels.joinToString("/")}): +$delta кадров.")
          }
        }
        hopOkCount > 0 || (delta != null && delta == 0L) -> {
          capturePartial = true
          captureDetail = buildString {
            if (captureDetail.isNotBlank()) append("$captureDetail; ")
            append("переключение каналов (${hopChannels.joinToString("/")}: $hopOkCount/${hopChannels.size}) выполнено, прирост rx_packets = ${delta ?: "н/д"}.")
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

    // Шаг 5: Packet Injection Test (с поддержкой embedded бинарника из jniLibs/assets)
    if (aireplayTool?.isAvailable != true) {
      updateStep(
        DiagnosticStepId.PACKET_INJECTION,
        StepStatus.PARTIAL,
        missingAireplayMessage(),
      )
    } else {
      updateStep(
        DiagnosticStepId.PACKET_INJECTION,
        StepStatus.RUNNING,
        "Запуск ${aireplayTool.sourceLabel}: aireplay-ng --test $iface…",
      )
      logPreStep("Шаг 5: Проверка инъекции пакетов через ${aireplayTool.path}")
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
  }

  /**
   * Запускает или останавливает живой захват 802.11 сетей (Beacon / Probe Response) в Monitor Mode
   * с автоматическим переключением каналов по поддерживаемым диапазонам (2.4 GHz и 5 GHz).
   */
  fun toggleMonitorScan() {
    if (_uiState.value.isScanningNetworks) {
      stopMonitorScan()
    } else {
      startMonitorScan()
    }
  }

  fun startMonitorScan() {
    if (!modeSwitchMutex.tryLock()) return
    viewModelScope.launch {
      try {
        _uiState.update {
          it.copy(
            scanStatusMessage = "Подготовка Monitor Mode и запуск захвата 802.11…",
            lastRestoredMessage = null,
          )
        }
        val tools = _uiState.value.tools.ifEmpty { resolveAllToolsWithEmbedded() }
        _uiState.update { it.copy(tools = tools) }
        val iwTool = tools["iw"]
        val ipTool = tools["ip"]
        val tcpdumpTool = tools["tcpdump"]

        if (tcpdumpTool?.isAvailable != true) {
          _uiState.update {
            it.copy(
              isScanningNetworks = false,
              scanStatusMessage = "Утилита tcpdump не найдена — живой сканер сетей недоступен.",
            )
          }
          return@launch
        }

        val hw = if (_uiState.value.hardware.interfaceName.isNullOrBlank()) {
          probeHardwareInternal(tools)
        } else {
          _uiState.value.hardware
        }
        val iface = hw.interfaceName
        if (iface.isNullOrBlank()) {
          _uiState.update {
            it.copy(
              isScanningNetworks = false,
              scanStatusMessage = "Встроенный Wi-Fi интерфейс не обнаружен.",
            )
          }
          return@launch
        }

        val hasConMode = loggedExec("[ -e /sys/module/wlan/parameters/con_mode ] && echo YES || echo NO")
          .stdout.contains("YES")

        // Проверяем, активен ли уже Monitor Mode; если нет — переводим безопасно
        val alreadyMonitor = hw.currentMode?.startsWith("monitor", ignoreCase = true) == true
        if (!alreadyMonitor) {
          val switched = enterMonitorModeCascade(iface, iwTool, ipTool, hasConMode)
          if (!switched.isMonitorType) {
            _uiState.update {
              it.copy(
                isScanningNetworks = false,
                scanStatusMessage = "Не удалось активировать Monitor Mode на $iface: ${switched.errorNote.ifBlank { "ошибка драйвера" }}",
              )
            }
            return@launch
          }
        }

        stopLiveScanInternal(logReason = null)
        networkCache.clear()
        _uiState.update {
          it.copy(
            scannedNetworks = emptyList(),
            scanCapturedFramesCount = 0,
            isScanningNetworks = true,
            scanStatusMessage = "Сканирование эфира 802.11 на $iface…",
          )
        }

        val channels = buildScanChannelsList(hw)
        val cmd = tcpdumpTool.formatInvocation("-l -n -e -v -s 512 -i $iface")
        logPreStep("Живой сканер: запуск потокового захвата ($cmd)")

        val handle = shellExecutor.startStreamingRoot(
          scope = viewModelScope,
          command = cmd,
          onStdoutLine = { line ->
            val currentChannel = _uiState.value.activeScanChannel
            val parsed = WifiHardwareParser.parseTcpdump80211Line(
              line = line,
              nowMs = System.currentTimeMillis(),
              fallbackChannel = currentChannel,
            )
            if (parsed != null) {
              mergeScannedNetwork(parsed)
            }
          },
          onStderrLine = { errLine ->
            if (errLine.contains("Operation not permitted", ignoreCase = true) ||
              errLine.contains("No such device", ignoreCase = true)
            ) {
              _uiState.update { it.copy(scanStatusMessage = "Ошибка tcpdump: $errLine") }
            }
          },
          onExit = { code ->
            if (_uiState.value.isScanningNetworks) {
              _uiState.update {
                it.copy(
                  isScanningNetworks = false,
                  activeScanChannel = null,
                  activeScanBand = null,
                  scanStatusMessage = "Захват завершён (код выхода $code). Найдено сетей: ${networkCache.size}.",
                )
              }
            }
          },
        )
        scanStreamHandle = handle

        channelHopJob = viewModelScope.launch {
          var idx = 0
          while (isActive && _uiState.value.isScanningNetworks) {
            val ch = channels[idx % channels.size]
            val band = WifiHardwareParser.bandForFrequencyOrChannel(null, ch)
            _uiState.update {
              it.copy(activeScanChannel = ch, activeScanBand = band)
            }
            if (iwTool?.isAvailable == true) {
              shellExecutor.executeRoot(
                iwTool.formatInvocation("dev $iface set channel $ch"),
                timeoutMs = 1_500L,
              )
            }
            idx++
            delay(850L)
          }
        }
      } finally {
        modeSwitchMutex.unlock()
      }
    }
  }

  fun stopMonitorScan() {
    viewModelScope.launch {
      stopLiveScanInternal(logReason = "Остановка сканирования эфира пользователем")
    }
  }

  /**
   * Безопасный каскадный выход из Monitor Mode в Managed Mode без перезагрузки телефона.
   * Каждый шаг логируется ДО выполнения, разделён паузами 300–1000 мс и защищён Mutex + таймаутом.
   */
  fun restoreManagedMode() {
    if (!modeSwitchMutex.tryLock()) return
    viewModelScope.launch {
      _uiState.update { it.copy(isRestoringManagedMode = true, lastRestoredMessage = null) }
      try {
        val finishedInTime = withTimeoutOrNull(25_000L) {
          val tools = _uiState.value.tools.ifEmpty { resolveAllToolsWithEmbedded() }
          val iwTool = tools["iw"]
          val ipTool = tools["ip"]
          val iface = _uiState.value.hardware.interfaceName ?: "wlan0"

          // 1. Остановка активного захвата (tcpdump / сниффера)
          logPreStep("Каскад [1/5]: Остановка активного захвата (tcpdump / сниффер) на $iface")
          stopLiveScanInternal(logReason = null)
          loggedExec("pkill -INT -f \"tcpdump.*$iface\" 2>/dev/null || killall -INT tcpdump 2>/dev/null || true", 3_000L)
          delay(350L)

          // 2. Перевод интерфейса wlan0 в DOWN
          logPreStep("Каскад [2/5]: Перевод интерфейса $iface в состояние DOWN")
          if (ipTool?.isAvailable == true) {
            loggedExec(ipTool.formatInvocation("link set $iface down"), 4_000L)
          } else {
            loggedExec("ifconfig $iface down", 4_000L)
          }
          delay(350L)

          // 3. Возврат типа интерфейса в managed
          logPreStep("Каскад [3/5]: Возврат типа интерфейса $iface в managed")
          if (iwTool?.isAvailable == true) {
            loggedExec(iwTool.formatInvocation("dev $iface set type managed"), 4_000L)
          }
          delay(400L)

          // 4. Переключение con_mode в обычный режим (0) при наличии параметра ядра
          logPreStep("Каскад [4/5]: Проверка и сброс /sys/module/wlan/parameters/con_mode в 0")
          val conModeExists = loggedExec("[ -e /sys/module/wlan/parameters/con_mode ] && echo YES || echo NO", 3_000L)
            .stdout.contains("YES")
          if (conModeExists) {
            loggedExec("echo 0 > /sys/module/wlan/parameters/con_mode", 3_000L)
            delay(500L)
          } else {
            delay(300L)
          }

          // 5. Очистка и перезапуск сетевого стека Android без перезагрузки
          logPreStep("Каскад [5/5]: Очистка адресов $iface, поднятие интерфейса и перезапуск сетевого стека (svc wifi / cmd wifi)")
          if (ipTool?.isAvailable == true) {
            loggedExec(ipTool.formatInvocation("addr flush dev $iface 2>/dev/null || true"), 3_000L)
            loggedExec(ipTool.formatInvocation("link set $iface up"), 4_000L)
          } else {
            loggedExec("ifconfig $iface up", 4_000L)
          }
          delay(400L)

          loggedExec("svc wifi disable", 4_000L)
          delay(600L)
          loggedExec("svc wifi enable", 4_000L)
          loggedExec("cmd wifi set-wifi-enabled enabled 2>/dev/null || true", 4_000L)
          delay(800L)

          val iwDevAfter = if (iwTool?.isAvailable == true) {
            loggedExec(iwTool.formatInvocation("dev"), 4_000L)
          } else {
            null
          }
          val parsedAfter = WifiHardwareParser.parseIwDev(iwDevAfter?.stdout.orEmpty())
          val currentMode = parsedAfter.firstOrNull { it.name == iface }?.type ?: "managed"

          _uiState.update { state ->
            state.copy(
              hardware = state.hardware.copy(currentMode = currentMode),
              lastRestoredMessage = "Каскад завершён: $iface в режиме $currentMode, сетевой стек Wi-Fi перезапущен.",
            )
          }
          true
        }

        if (finishedInTime == null) {
          logPreStep("Таймаут каскадного восстановления Managed Mode (25 сек)")
          _uiState.update {
            it.copy(lastRestoredMessage = "Таймаут восстановления Managed Mode — проверьте журнал команд.")
          }
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        logPreStep("Ошибка при восстановлении Managed Mode: ${e.message ?: e::class.java.simpleName}")
      } finally {
        _uiState.update { it.copy(isRestoringManagedMode = false) }
        modeSwitchMutex.unlock()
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
      if (state.scannedNetworks.isNotEmpty()) {
        appendLine()
        appendLine("--- Найденные Wi-Fi сети (${state.scannedNetworks.size}) ---")
        for (net in state.scannedNetworks) {
          appendLine("${net.ssid} | ${net.bssid} | CH ${net.channel ?: "?"} (${net.band}) | ${net.rssiDbm ?: "?"} dBm | ${net.encryption.label}")
        }
      }
      appendLine()
      appendLine("--- Журнал команд (${state.commandLogs.size}) ---")
      for (entry in state.commandLogs) {
        if (entry.isPreExecutionNote) {
          appendLine("[${entry.timestamp}] [STEP] ${entry.command}")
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

  private data class MonitorSwitchOutcome(
    val isMonitorType: Boolean,
    val reportedType: String?,
    val linkStatus: InterfaceLinkStatus,
    val errorNote: String,
  )

  private suspend fun enterMonitorModeCascade(
    iface: String,
    iwTool: ToolLocation?,
    ipTool: ToolLocation?,
    hasConMode: Boolean,
  ): MonitorSwitchOutcome {
    logPreStep("Переключение [1/4]: Остановка активного захвата и отключение системного Wi-Fi (svc wifi disable)")
    stopLiveScanInternal(logReason = null)
    loggedExec("svc wifi disable", 4_000L)
    delay(350L)

    logPreStep("Переключение [2/4]: Перевод $iface в DOWN перед сменой режима")
    if (ipTool?.isAvailable == true) {
      loggedExec(ipTool.formatInvocation("link set $iface down"), 4_000L)
    } else {
      loggedExec("ifconfig $iface down", 4_000L)
    }
    delay(350L)

    var iwSwitchErr = ""
    if (hasConMode) {
      logPreStep("Переключение [3/4]: Запись con_mode=4 в /sys/module/wlan/parameters/con_mode")
      loggedExec("echo 4 > /sys/module/wlan/parameters/con_mode", 3_000L)
      delay(350L)
    }
    if (iwTool?.isAvailable == true) {
      logPreStep("Переключение [3/4]: Установка типа monitor через iw dev $iface set type monitor")
      val switchRes = loggedExec(iwTool.formatInvocation("dev $iface set type monitor"), 4_000L)
      if (!switchRes.isSuccess) {
        iwSwitchErr = switchRes.stderr.ifBlank { switchRes.stdout }
      }
      delay(350L)
    }

    logPreStep("Переключение [4/4]: Поднятие $iface (UP) и ожидание стабилизации драйвера")
    if (ipTool?.isAvailable == true) {
      loggedExec(ipTool.formatInvocation("link set $iface up"), 4_000L)
    } else {
      loggedExec("ifconfig $iface up", 4_000L)
    }
    delay(1_000L)

    val iwDevAfter = if (iwTool?.isAvailable == true) {
      loggedExec(iwTool.formatInvocation("dev"), 4_000L)
    } else {
      null
    }
    val parsedDevsAfter = WifiHardwareParser.parseIwDev(iwDevAfter?.stdout.orEmpty())
    val ifaceAfter = parsedDevsAfter.firstOrNull { it.name == iface }

    val ipLinkAfter = if (ipTool?.isAvailable == true) {
      loggedExec(ipTool.formatInvocation("link show $iface"), 4_000L)
    } else {
      loggedExec("ifconfig $iface", 4_000L)
    }
    val operStateAfter = loggedExec("cat /sys/class/net/$iface/operstate 2>/dev/null", 2_500L).stdout.trim()
    val flagsAfter = loggedExec("cat /sys/class/net/$iface/flags 2>/dev/null", 2_500L).stdout.trim()
    val conModeValueAfter = if (hasConMode) {
      loggedExec("cat /sys/module/wlan/parameters/con_mode 2>/dev/null", 2_500L).stdout.trim()
    } else {
      ""
    }

    val isMonitorType = ifaceAfter?.type.equals("monitor", ignoreCase = true) ||
      (hasConMode && conModeValueAfter == "4")
    val linkStatus = WifiHardwareParser.evaluateInterfaceLinkStatus(
      ipLinkOutput = ipLinkAfter.stdout,
      operState = operStateAfter,
      sysfsFlagsHex = flagsAfter,
    )

    _uiState.update { state ->
      state.copy(
        hardware = state.hardware.copy(
          currentMode = ifaceAfter?.type ?: if (isMonitorType) "monitor (con_mode=4)" else state.hardware.currentMode,
        ),
      )
    }

    return MonitorSwitchOutcome(
      isMonitorType = isMonitorType,
      reportedType = ifaceAfter?.type,
      linkStatus = linkStatus,
      errorNote = iwSwitchErr,
    )
  }

  private suspend fun stopLiveScanInternal(logReason: String?) {
    if (!logReason.isNullOrBlank()) {
      logPreStep(logReason)
    }
    channelHopJob?.cancel()
    channelHopJob = null

    val handle = scanStreamHandle
    scanStreamHandle = null
    if (handle != null) {
      handle.stop()
    }

    val iface = _uiState.value.hardware.interfaceName ?: "wlan0"
    if (handle != null || _uiState.value.isScanningNetworks) {
      shellExecutor.executeRoot(
        "pkill -INT -f \"tcpdump.*$iface\" 2>/dev/null || true",
        timeoutMs = 2_000L,
      )
    }

    _uiState.update {
      it.copy(
        isScanningNetworks = false,
        activeScanChannel = null,
        activeScanBand = null,
        scanStatusMessage = if (networkCache.isNotEmpty()) {
          "Сканирование остановлено. Найдено сетей: ${networkCache.size}."
        } else {
          it.scanStatusMessage
        },
      )
    }
  }

  private fun ingestTcpdumpLines(stdout: String, fallbackChannel: Int?) {
    if (stdout.isBlank()) return
    val now = System.currentTimeMillis()
    for (line in stdout.lineSequence()) {
      val parsed = WifiHardwareParser.parseTcpdump80211Line(line, now, fallbackChannel)
      if (parsed != null) {
        mergeScannedNetwork(parsed)
      }
    }
  }

  private fun mergeScannedNetwork(incoming: ScannedWifiNetwork) {
    val existing = networkCache[incoming.bssid]
    val merged = if (existing == null) {
      incoming
    } else {
      val resolvedSsid = if (!incoming.isHiddenSsid) incoming.ssid else existing.ssid
      val resolvedHidden = existing.isHiddenSsid && incoming.isHiddenSsid
      val resolvedEnc = if (incoming.encryption != WifiEncryptionType.UNKNOWN) {
        incoming.encryption
      } else {
        existing.encryption
      }
      existing.copy(
        ssid = resolvedSsid,
        isHiddenSsid = resolvedHidden,
        frequencyMhz = incoming.frequencyMhz ?: existing.frequencyMhz,
        channel = incoming.channel ?: existing.channel,
        band = if (incoming.band != "—") incoming.band else existing.band,
        rssiDbm = incoming.rssiDbm ?: existing.rssiDbm,
        encryption = resolvedEnc,
        frameCount = existing.frameCount + 1,
        lastSeenMs = incoming.lastSeenMs,
      )
    }
    networkCache[incoming.bssid] = merged

    val sortedList = networkCache.values.sortedWith(
      compareByDescending<ScannedWifiNetwork> { it.rssiDbm ?: Int.MIN_VALUE }
        .thenByDescending { it.frameCount },
    )
    _uiState.update { state ->
      state.copy(
        scannedNetworks = sortedList,
        scanCapturedFramesCount = state.scanCapturedFramesCount + 1,
      )
    }
  }

  private fun buildScanChannelsList(hw: WifiHardwareInfo): List<Int> {
    val ch24 = hw.supportedChannels24Ghz.ifEmpty { DEFAULT_CHANNELS_24 }
    val ch5 = when {
      hw.supportedChannels5Ghz.isNotEmpty() -> hw.supportedChannels5Ghz.take(10)
      hw.supportedBands.contains("5 GHz") -> DEFAULT_CHANNELS_5
      else -> emptyList()
    }
    return (ch24 + ch5).distinct().ifEmpty { DEFAULT_CHANNELS_24 }
  }

  private suspend fun resolveAllToolsWithEmbedded(): Map<String, ToolLocation> {
    val tools = shellExecutor.findDiagnosticTools().toMutableMap()
    val currentAireplay = tools["aireplay-ng"]
    if (currentAireplay == null || !currentAireplay.isAvailable) {
      val embedded = binaryExtractor.resolveOrExtractAireplay(shellExecutor)
      if (embedded.toolLocation != null) {
        tools["aireplay-ng"] = embedded.toolLocation
      }
    }
    return tools
  }

  private fun missingAireplayMessage(): String =
    "Утилита aireplay-ng не найдена (проверены системные пути, Termux, NetHunter, jniLibs и assets). " +
      "Добавьте libaireplay-ng.so в jniLibs/<abi>/ или используйте внешний USB Wi-Fi адаптер (OTG)."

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
        iwTool.formatInvocation("phy ${selectedIw.phyName} info")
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

    val ueventContent = selectedSysfs?.ueventContent.orEmpty()
    val ueventDriver = WifiHardwareParser.parseUeventValue(ueventContent, "DRIVER")
    val ueventCompatible = WifiHardwareParser.parseUeventValue(ueventContent, "OF_COMPATIBLE_0")
    val ueventModalias = WifiHardwareParser.parseUeventValue(ueventContent, "MODALIAS")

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
      supportedChannels24Ghz = phyCaps.supportedChannels24Ghz,
      supportedChannels5Ghz = phyCaps.supportedChannels5Ghz,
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

  private fun logPreStep(description: String) {
    val entry = CommandLogEntry(
      id = ++logSequence,
      timestamp = timeFormatter.format(Date()),
      command = description,
      exitCode = 0,
      durationMs = 0L,
      stdout = "",
      stderr = "",
      timedOut = false,
      isPreExecutionNote = true,
    )
    _uiState.update { state ->
      state.copy(commandLogs = state.commandLogs + entry)
    }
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
      isPreExecutionNote = false,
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
