package com.example

import android.content.Context
import android.net.Uri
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.example.wps.AircrackCracker
import com.example.wps.AircrackResult
import com.example.wps.PixieAttackMode
import com.example.wps.PixieAttackResult
import com.example.wps.WpsAccessPoint
import com.example.linux.LinuxEnvironment
import com.example.wps.WifiteResult
import com.example.wps.WifiteRunner
import com.example.wps.WpsAttackManager
import com.example.wps.WpsToolSet
import com.example.wps.toWpsAccessPoint
import java.io.File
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
  val statusLabel: String? = null,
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
  val phyChannels: List<PhyChannelInfo> = emptyList(),
  val supportsHtIbss: Boolean = false,
  val supportsVhtIbss: Boolean = false,
  val apMaxClientsNote: String? = null,
  val interfaceCombinations: List<String> = emptyList(),
  val conModePath: String? = null,
  val hasQcConMode: Boolean = false,
  val rootGranted: Boolean? = null,
  val isDetecting: Boolean = false,
  val detectionError: String? = null,
) {
  fun isModeSupportedInPhy(mode: WifiInterfaceMode): Boolean =
    supportedModes.any { it.equals(mode.iwName, ignoreCase = true) }

  fun isModeAvailable(mode: WifiInterfaceMode): Boolean =
    isModeSupportedInPhy(mode) || (mode == WifiInterfaceMode.MONITOR && hasQcConMode)

  fun channelsForBand(band: SelectedBandOption): List<PhyChannelInfo> = when (band) {
    SelectedBandOption.AUTO -> phyChannels
    SelectedBandOption.BAND_24 -> phyChannels.filter { it.band == "2.4 GHz" }
    SelectedBandOption.BAND_5 -> phyChannels.filter { it.band == "5 GHz" }
  }
}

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
  val stepLabel: String? = null,
)

/** Источник списка сетей для WPS: системный скан Android или wash в monitor mode. */
enum class WpsScanSource(val label: String) {
  ANDROID("Android-скан"),
  MONITOR("Monitor wash"),
}

data class WpsUiState(
  val isScanning: Boolean = false,
  val isAttacking: Boolean = false,
  val scanSource: WpsScanSource = WpsScanSource.ANDROID,
  /** Текущий список для показа (из выбранного источника). */
  val accessPoints: List<WpsAccessPoint> = emptyList(),
  val androidAccessPoints: List<WpsAccessPoint> = emptyList(),
  val monitorAccessPoints: List<WpsAccessPoint> = emptyList(),
  val selectedBssid: String? = null,
  val tools: WpsToolSet = WpsToolSet(),
  val status: String? = null,
  val log: List<String> = emptyList(),
  val result: PixieAttackResult? = null,
  val scanRawOutput: String = "",
  val capturePath: String? = null,
  val captureLabel: String? = null,
  val wordlistPath: String? = null,
  val wordlistLabel: String? = null,
  val isCracking: Boolean = false,
  val crackResult: AircrackResult? = null,
  val crackLog: List<String> = emptyList(),
  val isWifiteRunning: Boolean = false,
  val wifiteResult: WifiteResult? = null,
  val linuxReady: Boolean = false,
  val isLinuxPreparing: Boolean = false,
  val linuxStatus: String? = null,
) {
  val selectedAccessPoint: WpsAccessPoint?
    get() = accessPoints.firstOrNull { it.bssid == selectedBssid }
}

data class MonitorTesterUiState(
  val hardware: WifiHardwareInfo = WifiHardwareInfo(),
  val tools: Map<String, ToolLocation> = emptyMap(),
  val compatibilityLevel: CompatibilityLevel? = null,
  val compatibilityWarningTitle: String? = null,
  val compatibilityWarningReason: String? = null,
  val selectedMode: WifiInterfaceMode = WifiInterfaceMode.MONITOR,
  val selectedBand: SelectedBandOption = SelectedBandOption.AUTO,
  val selectedChannel: PhyChannelInfo? = null,
  val modeTestResults: List<ModeTestResult> = emptyList(),
  val steps: List<DiagnosticStep> = defaultSteps(),
  val scanner: ScannerUiState = ScannerUiState(),
  val wps: WpsUiState = WpsUiState(),
  val commandLogs: List<CommandLogEntry> = emptyList(),
  val rawDriverOutput: String = "",
  val isRunningDiagnostics: Boolean = false,
  val isTestingAllModes: Boolean = false,
  val isRestoringManagedMode: Boolean = false,
  val lastRestoredMessage: String? = null,
  val unfinishedRecoveryJournal: String? = null,
) {
  val activeInterfaceMode: WifiInterfaceMode?
    get() = WifiInterfaceMode.fromIwType(hardware.currentMode)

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
  private val appContext: Context? = null,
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
            appContext = appContext,
          ) as T
        }
      }
    }
  }

  private val capabilityDetector = CapabilityAndBandDetector(shellExecutor, binaryExtractor)
  private val modeController = MonitorModeController(shellExecutor, crashLogSink)
  private val monitorScanner = WifiMonitorScanner(shellExecutor)
  private val injectionTester = PacketInjectionTester(shellExecutor, binaryExtractor)
  private val safeManagedRestorer = SafeManagedRestorer(shellExecutor, modeController)
  private val wpsManager = WpsAttackManager(shellExecutor, binaryExtractor)
  private val aircrackCracker = AircrackCracker(shellExecutor, binaryExtractor)
  private val linuxEnvironment = LinuxEnvironment(shellExecutor)
  private val wifiteRunner = WifiteRunner(shellExecutor, linuxEnvironment)
  private var wpsJob: Job? = null
  private var crackJob: Job? = null
  private val modeTestEngine = ModeTestEngine(
    shellExecutor = shellExecutor,
    modeController = modeController,
    safeManagedRestorer = safeManagedRestorer,
    monitorScanner = monitorScanner,
    packetInjectionTester = injectionTester,
    binaryExtractor = binaryExtractor,
  )

  private val _uiState = MutableStateFlow(MonitorTesterUiState())
  val uiState: StateFlow<MonitorTesterUiState> = _uiState.asStateFlow()

  private var diagnosticJob: Job? = null
  private var logSequence = 0L
  @Volatile
  private var activeStepContext: String? = null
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
        stepLabel = activeStepContext,
      )
    }

    override fun logAfter(result: ShellResult, summaryNote: String?, stepLabel: String?) {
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
        stepLabel = stepLabel ?: activeStepContext,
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
        stepLabel = activeStepContext,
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
    refreshWpsTools()
  }

  override fun onCleared() {
    super.onCleared()
    wpsJob?.cancel()
    CoroutineScope(Dispatchers.IO).launch {
      monitorScanner.stop(logger = null)
    }
  }

  // ------------------------------------------------------------- WPS / Pixie Dust

  fun refreshWpsTools() {
    viewModelScope.launch {
      val tools = wpsManager.resolveTools()
      val linuxReady = linuxEnvironment.isPrepared()
      _uiState.update {
        it.copy(
          wps = it.wps.copy(
            tools = tools.copy(linuxReady = linuxReady),
            linuxReady = linuxReady,
          ),
        )
      }
    }
  }

  /** Один раз распаковывает встроенное Kali-окружение (Python, wifite, aircrack-ng, reaver, pixiewps). */
  fun prepareLinuxEnvironment() {
    val ctx = appContext ?: run {
      appendWpsCrackLog(listOf("Нет доступа к файлам приложения: окружение не распаковать."))
      return
    }
    if (_uiState.value.wps.isLinuxPreparing) return
    viewModelScope.launch {
      _uiState.update {
        it.copy(wps = it.wps.copy(isLinuxPreparing = true, linuxStatus = "Распаковка Kali…"))
      }
      try {
        val result = linuxEnvironment.prepare(
          context = ctx,
          logger = logger,
          onLine = { line -> appendWpsCrackLog(listOf(line)) },
        )
        val ready = result.success
        val check = if (ready) linuxEnvironment.selfCheck() else null
        val checkNote = check?.let { res ->
          val text = listOf(res.stdout, res.stderr).filter { it.isNotBlank() }.joinToString("\n").trim()
          if (text.isBlank()) "самопроверка без вывода" else text.lineSequence().firstOrNull() ?: ""
        }
        _uiState.update {
          it.copy(
            wps = it.wps.copy(
              isLinuxPreparing = false,
              linuxReady = ready,
              linuxStatus = if (ready) {
                "Окружение готово · ${result.message}${checkNote?.let { note -> " · $note" } ?: ""}"
              } else {
                result.message
              },
            ),
          )
        }
        appendWpsCrackLog(
          listOf(
            if (ready) "[linux] Готово за ${result.elapsedMs / 1000} с" else "[linux] Ошибка: ${result.message}",
          ) + listOfNotNull(checkNote),
        )
        if (ready) refreshWpsTools()
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        _uiState.update {
          it.copy(
            wps = it.wps.copy(
              isLinuxPreparing = false,
              linuxStatus = "Ошибка окружения: ${e.message ?: e::class.java.simpleName}",
            ),
          )
        }
      }
    }
  }

  fun selectWpsAccessPoint(bssid: String) {
    _uiState.update { state ->
      state.copy(wps = state.wps.copy(selectedBssid = bssid.ifBlank { null }))
    }
  }

  fun scanWpsNetworks() {
    if (_uiState.value.wps.isScanning || _uiState.value.wps.isAttacking) return
    if (modeController.isSwitchInProgress || _uiState.value.isRunningDiagnostics) return
    wpsJob?.cancel()
    wpsJob = viewModelScope.launch {
      _uiState.update {
        it.copy(
          wps = it.wps.copy(
            isScanning = true,
            status = "Сканирование сетей…",
            log = emptyList(),
            result = null,
            scanRawOutput = "",
          ),
        )
      }
      try {
        val source = _uiState.value.wps.scanSource
        if (source == WpsScanSource.ANDROID) {
          val networks = runSystemWifiScan()
          if (networks.isNotEmpty()) monitorScanner.mergeSystemScan(networks)
          val points = networks.map { it.toWpsAccessPoint() }
          _uiState.update { state ->
            state.copy(
              wps = state.wps.copy(
                isScanning = false,
                androidAccessPoints = points,
                accessPoints = points,
                selectedBssid = state.wps.selectedBssid
                  ?.takeIf { bssid -> points.any { it.bssid == bssid } },
                status = if (points.isEmpty()) {
                  "Android-скан пуст: включите Wi-Fi и нажмите снова."
                } else {
                  "Android-скан: ${points.size} сетей · MAC и защита из WiFi-сервиса"
                },
              ),
            )
          }
          return@launch
        }

        val target = ensureMonitorForWps("WPS-скан")
        val points = if (target == null) {
          emptyList()
        } else {
          monitorScanner.stop(logger)
          val iface = target.first.interfaceName
          if (iface.isNullOrBlank()) {
            emptyList()
          } else {
            wpsManager.scanAccessPoints(
              iface = iface,
              logger = logger,
              onLine = { line -> appendWpsLog(listOf(line)) },
            ).also { appendWpsLog(listOf(it.message)) }.accessPoints
          }
        }
        _uiState.update { state ->
          state.copy(
            wps = state.wps.copy(
              isScanning = false,
              monitorAccessPoints = points,
              accessPoints = points,
              selectedBssid = state.wps.selectedBssid
                ?.takeIf { bssid -> points.any { it.bssid == bssid } },
              status = when {
                target == null -> "Monitor Mode не включён: ${state.wps.status ?: "нет причины"}"
                points.isEmpty() -> "wash не нашёл WPS-точек на этом канале и драйвере."
                else -> "Monitor wash: ${points.size} WPS-точек"
              },
            ),
          )
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        appendWpsLog(listOf("Ошибка WPS-скана: ${e.message ?: e::class.java.simpleName}"))
        _uiState.update { it.copy(wps = it.wps.copy(isScanning = false, status = "Ошибка WPS-скана")) }
      } finally {
        _uiState.update { it.copy(wps = it.wps.copy(isScanning = false)) }
      }
    }
  }

  /** Системный скан Android через root-shell: MAC (BSSID) и защита из WiFi-сервиса. */
  private suspend fun runSystemWifiScan(): List<ScannedWifiNetwork> = withContext(Dispatchers.IO) {
    shellExecutor.executeRoot("cmd wifi start-scan 2>/dev/null", timeoutMs = 5_000L)
      .also { logger.logAfter(it, stepLabel = "Скан Android") }
    delay(2_500L)
    val result = shellExecutor.executeRoot("cmd wifi list-scan-results 2>/dev/null", timeoutMs = 8_000L)
    logger.logAfter(result, stepLabel = "Скан Android")
    WifiHardwareParser.parseCmdWifiScanResults(result.stdout)
  }

  fun setWpsScanSource(source: WpsScanSource) {
    _uiState.update { state ->
      val next = when (source) {
        WpsScanSource.ANDROID -> state.wps.androidAccessPoints
        WpsScanSource.MONITOR -> state.wps.monitorAccessPoints
      }
      state.copy(
        wps = state.wps.copy(
          scanSource = source,
          accessPoints = next,
          selectedBssid = state.wps.selectedBssid?.takeIf { bssid -> next.any { it.bssid == bssid } },
          status = if (next.isEmpty()) {
            "Источник: ${source.label}. Нажмите «Сканировать WPS»."
          } else {
            "${source.label}: ${next.size} сетей"
          },
        ),
      )
    }
  }

  /** Выбор сети из главного сканера: точка попадает в список WPS и сразу выделяется. */
  fun prepareWpsFromNetwork(network: ScannedWifiNetwork) {
    val point = network.toWpsAccessPoint()
    _uiState.update { state ->
      val android = (state.wps.androidAccessPoints.filterNot { it.bssid == point.bssid } + point)
        .sortedByDescending { it.rssiDbm ?: Int.MIN_VALUE }
      state.copy(
        wps = state.wps.copy(
          scanSource = WpsScanSource.ANDROID,
          androidAccessPoints = android,
          accessPoints = android,
          selectedBssid = point.bssid,
          status = "Выбрана сеть ${point.displayName} (${point.bssid}). Выберите действие в панели WPS.",
        ),
      )
    }
  }

  /** aircrack-ng по выбранной сети: захват рукопожатия tcpdump + деаут, затем словарь. */
  fun startNetworkCrack() {
    val snapshot = _uiState.value
    if (snapshot.wps.isAttacking || snapshot.wps.isCracking || snapshot.wps.isScanning) return
    if (modeController.isSwitchInProgress || snapshot.isRunningDiagnostics) return
    val ap = snapshot.wps.selectedAccessPoint
    if (ap == null) {
      appendWpsLog(listOf("Выберите сеть для aircrack-ng."))
      return
    }
    crackJob?.cancel()
    crackJob = viewModelScope.launch {
      val job = coroutineContext[Job]
      _uiState.update {
        it.copy(
          wps = it.wps.copy(
            isCracking = true,
            crackResult = null,
            crackLog = emptyList(),
            status = "aircrack-ng: захват рукопожатия ${ap.displayName}…",
          ),
        )
      }
      try {
        val wordlist = ensureWordlistPath()
        if (wordlist == null) {
          appendWpsCrackLog(listOf("Словарь недоступен: не удалось подготовить common.txt"))
          return@launch
        }
        val target = ensureMonitorForWps("aircrack-ng") ?: return@launch
        monitorScanner.stop(logger)
        val iface = target.first.interfaceName
        if (iface.isNullOrBlank()) return@launch
        val capture = wpsManager.captureHandshake(
          scope = this,
          iface = iface,
          bssid = ap.bssid,
          channel = ap.channel,
          logger = logger,
          onLine = { line -> appendWpsCrackLog(listOf(line)) },
        )
        if (capture == null) {
          val fail = AircrackResult(
            success = false,
            key = null,
            message = "Рукопожатие не захвачено. Подойдите ближе к роутеру и повторите.",
            rawOutput = "",
            elapsedMs = 0L,
          )
          _uiState.update { it.copy(wps = it.wps.copy(crackResult = fail, status = fail.message)) }
          return@launch
        }
        _uiState.update { it.copy(wps = it.wps.copy(status = "aircrack-ng: подбор пароля по словарю…")) }
        val result = aircrackCracker.crack(
          capturePath = capture,
          wordlistPath = wordlist,
          bssid = ap.bssid,
          essid = ap.ssid.takeIf { it.isNotBlank() },
          timeoutSeconds = 600,
          logger = logger,
          onLine = { line -> appendWpsCrackLog(listOf(line)) },
          isCancelled = { job?.isActive != true },
        )
        _uiState.update { it.copy(wps = it.wps.copy(crackResult = result, status = result.message)) }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        appendWpsCrackLog(listOf("Ошибка aircrack-ng: ${e.message ?: e::class.java.simpleName}"))
        _uiState.update { it.copy(wps = it.wps.copy(status = "Ошибка aircrack-ng")) }
      } finally {
        _uiState.update { it.copy(wps = it.wps.copy(isCracking = false)) }
      }
    }
  }

  /**
   * wifite по выбранной сети: внешний Python-скрипт из Termux/NetHunter.
   * Запускает WPA-атаку с рукопожатием и словарём, вывод идёт в лог aircrack/wifite.
   */
  fun startWifiteNetwork() {
    val snapshot = _uiState.value
    if (snapshot.wps.isAttacking || snapshot.wps.isCracking || snapshot.wps.isWifiteRunning || snapshot.wps.isScanning) return
    if (modeController.isSwitchInProgress || snapshot.isRunningDiagnostics) return
    val ap = snapshot.wps.selectedAccessPoint
    if (ap == null) {
      appendWpsCrackLog(listOf("Выберите сеть для wifite."))
      return
    }
    crackJob?.cancel()
    crackJob = viewModelScope.launch {
      val job = coroutineContext[Job]
      _uiState.update {
        it.copy(
          wps = it.wps.copy(
            isWifiteRunning = true,
            wifiteResult = null,
            crackLog = emptyList(),
            status = "wifite: подготовка ${ap.displayName}…",
          ),
        )
      }
      try {
        val wordlist = ensureWordlistPath()
        if (wordlist == null) {
          appendWpsCrackLog(listOf("Словарь недоступен: не удалось подготовить common.txt"))
          return@launch
        }
        val target = ensureMonitorForWps("wifite") ?: return@launch
        monitorScanner.stop(logger)
        val iface = target.first.interfaceName
        if (iface.isNullOrBlank()) return@launch
        _uiState.update { it.copy(wps = it.wps.copy(status = "wifite: атака ${ap.displayName}…")) }
        val result = wifiteRunner.run(
          scope = this,
          iface = iface,
          bssid = ap.bssid,
          channel = ap.channel,
          wordlistPath = wordlist,
          logger = logger,
          onLine = { line -> appendWpsCrackLog(listOf(line)) },
          isCancelled = { job?.isActive != true },
        )
        _uiState.update { it.copy(wps = it.wps.copy(wifiteResult = result, status = result.message)) }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        appendWpsCrackLog(listOf("Ошибка wifite: ${e.message ?: e::class.java.simpleName}"))
        _uiState.update { it.copy(wps = it.wps.copy(status = "Ошибка wifite")) }
      } finally {
        _uiState.update { it.copy(wps = it.wps.copy(isWifiteRunning = false)) }
      }
    }
  }

  fun cancelWifite() {
    crackJob?.cancel()
    crackJob = null
    _uiState.update {
      it.copy(wps = it.wps.copy(isWifiteRunning = false, status = "wifite остановлен"))
    }
    viewModelScope.launch {
      shellExecutor.executeRoot(
        "pkill -INT -f wifite 2>/dev/null || true",
        timeoutMs = 2_000L,
      )
    }
  }

  /** Путь к словарю: выбранный пользователем или встроенный common.txt. */
  private suspend fun ensureWordlistPath(): String? {
    _uiState.value.wps.wordlistPath?.let { if (File(it).isFile) return it }
    val ctx = appContext ?: return null
    val dest = withContext(Dispatchers.IO) {
      runCatching {
        val dir = File(ctx.filesDir, "wordlists").apply { mkdirs() }
        val file = File(dir, "common.txt")
        if (!file.isFile || file.length() == 0L) {
          ctx.assets.open("wordlists/common.txt").use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
          }
        }
        file
      }.getOrNull()
    } ?: return null
    _uiState.update {
      it.copy(wps = it.wps.copy(wordlistPath = dest.absolutePath, wordlistLabel = "common.txt (встроенный)"))
    }
    return dest.absolutePath
  }

  fun startPixieDustAttack(
    mode: PixieAttackMode = PixieAttackMode.DUST,
    ignoreLocks: Boolean = false,
  ) {
    val snapshot = _uiState.value
    if (snapshot.wps.isAttacking || snapshot.wps.isScanning) return
    if (modeController.isSwitchInProgress || snapshot.isRunningDiagnostics) return
    val ap = snapshot.wps.selectedAccessPoint
    if (ap == null) {
      appendWpsLog(listOf("Выберите WPS-точку в списке."))
      return
    }
    wpsJob?.cancel()
    wpsJob = viewModelScope.launch {
      val target = ensureMonitorForWps(mode.label) ?: return@launch
      monitorScanner.stop(logger)
      val iface = target.first.interfaceName ?: return@launch
      target.second["iw"]?.takeIf { it.isAvailable }?.let { iw ->
        if (ap.channel != null) {
          val chRes = shellExecutor.executeRoot(
            iw.formatInvocation("dev $iface set channel ${ap.channel}"),
            timeoutMs = 2_000L,
          )
          logger.logAfter(chRes, stepLabel = "WPS: Pixie Dust")
        }
      }
      _uiState.update {
        it.copy(
          wps = it.wps.copy(
            isAttacking = true,
            result = null,
            log = emptyList(),
            status = "${mode.label}: ${ap.displayName} (${ap.bssid})…",
          ),
        )
      }
      try {
        val result = wpsManager.runPixieDust(
          iface = iface,
          bssid = ap.bssid,
          channel = ap.channel,
          mode = mode,
          ignoreLocks = ignoreLocks,
          logger = logger,
          onLine = { line -> appendWpsLog(listOf(line)) },
        )
        _uiState.update { state ->
          state.copy(
            wps = state.wps.copy(
              isAttacking = false,
              result = result,
              status = result.message,
            ),
          )
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        appendWpsLog(listOf("Ошибка Pixie Dust: ${e.message ?: e::class.java.simpleName}"))
        _uiState.update { it.copy(wps = it.wps.copy(isAttacking = false, status = "Ошибка Pixie Dust")) }
      } finally {
        _uiState.update { it.copy(wps = it.wps.copy(isAttacking = false)) }
      }
    }
  }

  fun cancelWps() {
    wpsJob?.cancel()
    wpsJob = null
    _uiState.update {
      it.copy(
        wps = it.wps.copy(isScanning = false, isAttacking = false, status = "WPS-операция остановлена"),
      )
    }
    viewModelScope.launch {
      shellExecutor.executeRoot(
        "pkill -INT -f reaver 2>/dev/null || true; pkill -INT -f wash 2>/dev/null || true",
        timeoutMs = 2_000L,
      )
    }
  }

  private suspend fun ensureMonitorForWps(reason: String): Pair<WifiHardwareInfo, Map<String, ToolLocation>>? {
    var hw = _uiState.value.hardware
    var tools = _uiState.value.tools
    if (hw.interfaceName.isNullOrBlank() || !tools.containsKey("iw")) {
      val report = capabilityDetector.inspect(logger)
      applyCompatibilityReport(report)
      hw = report.hardware
      tools = report.tools
    }
    val iface = hw.interfaceName
    if (iface.isNullOrBlank()) {
      appendWpsLog(listOf("Встроенный Wi-Fi интерфейс не найден — $reason невозможен."))
      return null
    }
    val alreadyMonitor = hw.currentMode?.startsWith("monitor", ignoreCase = true) == true
    if (!alreadyMonitor) {
      logger.logNote("$reason: переключение $iface в Monitor Mode")
      val switchRes = modeController.enterMonitorMode(
        iface = iface,
        iwTool = tools["iw"],
        ipTool = tools["ip"],
        conModePath = hw.conModePath,
        previousIfIndex = hw.ifIndex,
        stopActiveProcesses = { monitorScanner.stop(logger) },
        logger = logger,
      )
      _uiState.update { state ->
        state.copy(
          hardware = state.hardware.copy(
            currentMode = switchRes.reportedType ?: state.hardware.currentMode,
            ifIndex = switchRes.currentIfIndex ?: state.hardware.ifIndex,
          ),
        )
      }
      if (!switchRes.isMonitorMode) {
        appendWpsLog(listOf("Monitor Mode не включён: ${switchRes.reason}"))
        return null
      }
      hw = _uiState.value.hardware
    }
    return hw to tools
  }

  fun pickAircrackCapture(uri: Uri) {
    val ctx = appContext ?: run {
      appendWpsLog(listOf("Нет доступа к файлам: приложение не передало контекст."))
      return
    }
    viewModelScope.launch {
      val label = queryDisplayName(ctx, uri) ?: "handshake.cap"
      val dest = withContext(Dispatchers.IO) {
        runCatching {
          val dir = File(ctx.filesDir, "captures").apply { mkdirs() }
          val file = File(dir, "handshake_${System.currentTimeMillis()}.cap")
          ctx.contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
          } ?: error("не удалось открыть файл")
          file
        }.getOrNull()
      }
      if (dest != null) {
        _uiState.update {
          it.copy(wps = it.wps.copy(capturePath = dest.absolutePath, captureLabel = label, crackResult = null))
        }
        appendWpsLog(listOf("Выбран файл рукопожатия: $label (${dest.length()} байт)"))
      } else {
        appendWpsLog(listOf("Не удалось прочитать файл $label"))
      }
    }
  }

  fun pickAircrackWordlist(uri: Uri) {
    val ctx = appContext ?: run {
      appendWpsLog(listOf("Нет доступа к файлам: приложение не передало контекст."))
      return
    }
    viewModelScope.launch {
      val label = queryDisplayName(ctx, uri) ?: "wordlist.txt"
      val dest = withContext(Dispatchers.IO) {
        runCatching {
          val dir = File(ctx.filesDir, "wordlists").apply { mkdirs() }
          val file = File(dir, "wordlist_${System.currentTimeMillis()}.txt")
          ctx.contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
          } ?: error("не удалось открыть файл")
          file
        }.getOrNull()
      }
      if (dest != null) {
        _uiState.update {
          it.copy(wps = it.wps.copy(wordlistPath = dest.absolutePath, wordlistLabel = label, crackResult = null))
        }
        appendWpsLog(listOf("Выбран словарь: $label (${dest.length()} байт)"))
      } else {
        appendWpsLog(listOf("Не удалось прочитать словарь $label"))
      }
    }
  }

  fun useBuiltinWordlist() {
    val ctx = appContext ?: run {
      appendWpsLog(listOf("Встроенный словарь недоступен: нет доступа к файлам."))
      return
    }
    viewModelScope.launch {
      val dest = withContext(Dispatchers.IO) {
        runCatching {
          val dir = File(ctx.filesDir, "wordlists").apply { mkdirs() }
          val file = File(dir, "common.txt")
          ctx.assets.open("wordlists/common.txt").use { input ->
            file.outputStream().use { output -> input.copyTo(output) }
          }
          file
        }.getOrNull()
      }
      if (dest != null) {
        _uiState.update {
          it.copy(wps = it.wps.copy(wordlistPath = dest.absolutePath, wordlistLabel = "common.txt (встроенный)"))
        }
        appendWpsLog(listOf("Выбран встроенный словарь common.txt"))
      } else {
        appendWpsLog(listOf("Не удалось распаковать встроенный словарь"))
      }
    }
  }

  fun startAircrackCrack() {
    val snapshot = _uiState.value
    if (snapshot.wps.isCracking) return
    val capturePath = snapshot.wps.capturePath
    val wordlistPath = snapshot.wps.wordlistPath
    if (capturePath == null || wordlistPath == null) {
      appendWpsLog(listOf("Выберите файл .cap с рукопожатием и словарь."))
      return
    }
    crackJob?.cancel()
    crackJob = viewModelScope.launch {
      _uiState.update {
        it.copy(wps = it.wps.copy(isCracking = true, crackResult = null, crackLog = emptyList(), status = "aircrack-ng: подбор пароля…"))
      }
      try {
        val ap = _uiState.value.wps.selectedAccessPoint
        val result = aircrackCracker.crack(
          capturePath = capturePath,
          wordlistPath = wordlistPath,
          bssid = ap?.bssid,
          essid = ap?.ssid?.takeIf { it.isNotBlank() },
          logger = logger,
          onLine = { line -> appendWpsCrackLog(listOf(line)) },
        )
        _uiState.update { state ->
          state.copy(wps = state.wps.copy(isCracking = false, crackResult = result, status = result.message))
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        appendWpsCrackLog(listOf("Ошибка aircrack-ng: ${e.message ?: e::class.java.simpleName}"))
        _uiState.update { it.copy(wps = it.wps.copy(isCracking = false, status = "Ошибка aircrack-ng")) }
      } finally {
        _uiState.update { it.copy(wps = it.wps.copy(isCracking = false)) }
      }
    }
  }

  fun cancelAircrack() {
    crackJob?.cancel()
    crackJob = null
    _uiState.update {
      it.copy(wps = it.wps.copy(isCracking = false, status = "Подбор пароля остановлен"))
    }
    viewModelScope.launch {
      shellExecutor.executeRoot(
        "pkill -INT -f aircrack-ng 2>/dev/null || true",
        timeoutMs = 2_000L,
      )
    }
  }

  private fun queryDisplayName(ctx: Context, uri: Uri): String? = runCatching {
    ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
      ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
  }.getOrNull()

  private fun appendWpsCrackLog(lines: List<String>) {
    val filtered = lines.map { it.trimEnd() }.filter { it.isNotBlank() }
    if (filtered.isEmpty()) return
    _uiState.update { state ->
      state.copy(wps = state.wps.copy(crackLog = (state.wps.crackLog + filtered).takeLast(250)))
    }
  }

  private fun appendWpsLog(lines: List<String>) {
    val filtered = lines.map { it.trimEnd() }.filter { it.isNotBlank() }
    if (filtered.isEmpty()) return
    _uiState.update { state ->
      val combined = (state.wps.log + filtered).takeLast(250)
      state.copy(wps = state.wps.copy(log = combined))
    }
  }

  fun selectMode(mode: WifiInterfaceMode) {
    _uiState.update { it.copy(selectedMode = mode) }
  }

  fun selectBand(band: SelectedBandOption) {
    _uiState.update { state ->
      val keepChannel = state.selectedChannel?.takeIf { ch ->
        when (band) {
          SelectedBandOption.AUTO -> true
          SelectedBandOption.BAND_24 -> ch.band == "2.4 GHz"
          SelectedBandOption.BAND_5 -> ch.band == "5 GHz"
        }
      }
      state.copy(selectedBand = band, selectedChannel = keepChannel)
    }
    val filter = when (band) {
      SelectedBandOption.AUTO -> BandFilter.ALL
      SelectedBandOption.BAND_24 -> BandFilter.BAND_24
      SelectedBandOption.BAND_5 -> BandFilter.BAND_5
    }
    monitorScanner.setBandFilter(filter)
  }

  fun selectChannel(channel: PhyChannelInfo?) {
    _uiState.update { state ->
      val next = if (channel != null && state.selectedChannel?.frequencyMhz == channel.frequencyMhz) {
        null
      } else {
        channel
      }
      state.copy(selectedChannel = next)
    }
  }

  fun clearModeResults() {
    _uiState.update { it.copy(modeTestResults = emptyList()) }
  }

  fun refreshHardwareInfo() {
    if (modeController.isSwitchInProgress || _uiState.value.isRunningDiagnostics) return
    viewModelScope.launch {
      _uiState.update {
        it.copy(hardware = it.hardware.copy(isDetecting = true, detectionError = null))
      }
      val report = capabilityDetector.inspect(logger = null)
      applyCompatibilityReport(report)
    }
  }

  fun runSelectedModeTest() {
    if (_uiState.value.selectedMode == WifiInterfaceMode.MONITOR) {
      runFullDiagnostics()
      return
    }
    if (modeController.isSwitchInProgress || _uiState.value.isRunningDiagnostics) return
    diagnosticJob?.cancel()
    diagnosticJob = viewModelScope.launch {
      val snapshot = _uiState.value
      val targetMode = snapshot.selectedMode
      _uiState.update {
        it.copy(
          isRunningDiagnostics = true,
          isTestingAllModes = false,
          lastRestoredMessage = null,
          commandLogs = emptyList(),
        )
      }
      try {
        val completed = withTimeoutOrNull(45_000L) {
          val report = capabilityDetector.inspect(logger = logger)
          applyCompatibilityReport(report)
          if (report.hardware.rootGranted != true) {
            upsertModeResult(
              ModeTestResult(
                mode = targetMode,
                bandLabel = snapshot.selectedBand.label,
                channelLabel = snapshot.selectedChannel?.let { "CH ${it.channel}" },
                outcome = ModeTestOutcome.ERROR,
                summary = "Требуется root (uid=0)",
                details = report.warningReason ?: "Root-доступ не предоставлен.",
                timestamp = timeFormatter.format(Date()),
              ),
            )
            return@withTimeoutOrNull true
          }

          val result = modeTestEngine.testMode(
            mode = targetMode,
            hardware = report.hardware,
            tools = report.tools,
            selectedBand = snapshot.selectedBand,
            selectedChannel = snapshot.selectedChannel,
            logger = logger,
          )
          applyModeTestResult(result)
          true
        }
        if (completed == null) {
          logger.logNote("Таймаут проверки режима ${targetMode.iwName} (45 сек)", isError = true)
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        logger.logNote("Ошибка проверки режима: ${e.message ?: e::class.java.simpleName}", isError = true)
      } finally {
        _uiState.update { it.copy(isRunningDiagnostics = false) }
      }
    }
  }

  fun runAllModeTests() {
    if (modeController.isSwitchInProgress || _uiState.value.isRunningDiagnostics) return
    diagnosticJob?.cancel()
    diagnosticJob = viewModelScope.launch {
      val snapshot = _uiState.value
      _uiState.update {
        it.copy(
          isRunningDiagnostics = true,
          isTestingAllModes = true,
          lastRestoredMessage = null,
          commandLogs = emptyList(),
          modeTestResults = emptyList(),
        )
      }
      try {
        val completed = withTimeoutOrNull(95_000L) {
          val report = capabilityDetector.inspect(logger = logger)
          applyCompatibilityReport(report)
          if (report.hardware.rootGranted != true) {
            logger.logNote("Проверка матрицы прервана: нет root (uid=0)", isError = true)
            return@withTimeoutOrNull true
          }

          val order = listOf(
            WifiInterfaceMode.MANAGED,
            WifiInterfaceMode.MONITOR,
            WifiInterfaceMode.AP,
            WifiInterfaceMode.P2P_CLIENT,
            WifiInterfaceMode.P2P_GO,
            WifiInterfaceMode.IBSS,
          )
          for (mode in order) {
            val res = modeTestEngine.testMode(
              mode = mode,
              hardware = _uiState.value.hardware,
              tools = report.tools,
              selectedBand = snapshot.selectedBand,
              selectedChannel = snapshot.selectedChannel,
              logger = logger,
            )
            applyModeTestResult(res)
          }

          // После прогона всей матрицы всегда возвращаем телефон в безопасный Managed Mode
          val hwNow = _uiState.value.hardware
          val iface = hwNow.interfaceName
          if (!iface.isNullOrBlank()) {
            val restored = safeManagedRestorer.restoreManaged(
              iface = iface,
              iwTool = report.tools["iw"],
              ipTool = report.tools["ip"],
              conModePath = hwNow.conModePath,
              stopActiveProcesses = { monitorScanner.stop(logger) },
              logger = logger,
            )
            _uiState.update { st ->
              st.copy(
                hardware = st.hardware.copy(
                  currentMode = restored.currentMode,
                  ifIndex = restored.currentIfIndex ?: st.hardware.ifIndex,
                ),
                lastRestoredMessage = if (restored.success) {
                  "Матрица из ${order.size} режимов проверена. Интерфейс в ${restored.currentMode}."
                } else {
                  restored.summary
                },
                unfinishedRecoveryJournal = if (restored.success) null else restored.failureJournal ?: st.unfinishedRecoveryJournal,
              )
            }
          }
          true
        }
        if (completed == null) {
          logger.logNote("Таймаут проверки матрицы режимов (95 сек)", isError = true)
        }
      } catch (ce: CancellationException) {
        throw ce
      } catch (e: Exception) {
        logger.logNote("Ошибка проверки матрицы: ${e.message ?: e::class.java.simpleName}", isError = true)
      } finally {
        _uiState.update { it.copy(isRunningDiagnostics = false, isTestingAllModes = false) }
      }
    }
  }

  fun runFullDiagnostics() {
    if (modeController.isSwitchInProgress || _uiState.value.isRunningDiagnostics) return
    diagnosticJob?.cancel()
    diagnosticJob = viewModelScope.launch {
      _uiState.update {
        it.copy(
          isRunningDiagnostics = true,
          isTestingAllModes = false,
          selectedMode = WifiInterfaceMode.MONITOR,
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
    val selectedBand = _uiState.value.selectedBand
    val explicitChannel = _uiState.value.selectedChannel

    // Шаг 1 & 2: Проверка root, утилит и совместимости ядра/драйвера/iw phy
    updateStep(DiagnosticStepId.ROOT_AND_TOOLS, StepStatus.RUNNING, "Проверка root (uid=0) и поиск утилит…")
    val report = capabilityDetector.inspect(logger = logger)
    applyCompatibilityReport(report)

    val hw = report.hardware
    if (hw.rootGranted != true) {
      val msg = report.warningReason ?: "Root-доступ (uid=0) не получен."
      updateStep(DiagnosticStepId.ROOT_AND_TOOLS, StepStatus.FAILED, msg)
      markRemainingFailed(DiagnosticStepId.ROOT_AND_TOOLS, "Пропущено: отсутствует root-доступ (uid=0)")
      upsertModeResult(
        ModeTestResult(
          mode = WifiInterfaceMode.MONITOR,
          bandLabel = selectedBand.label,
          channelLabel = explicitChannel?.let { "CH ${it.channel}" },
          outcome = ModeTestOutcome.ERROR,
          summary = "Требуется root (uid=0)",
          details = msg,
          timestamp = timeFormatter.format(Date()),
        ),
      )
      return
    }

    val tools = report.tools
    val iwTool = tools["iw"]
    val ipTool = tools["ip"]
    val tcpdumpTool = tools["tcpdump"]

    val foundList = tools.values.filter { it.isAvailable && it.missingSharedLib.isNullOrBlank() }
      .joinToString(", ") { "${it.name} (${it.sourceLabel})" }
    val brokenLinkerList = tools.values.filter { !it.missingSharedLib.isNullOrBlank() }
      .joinToString("; ") { "${it.name}: не хватает ${it.missingSharedLib}" }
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

    val step1Status = if (iwTool?.isAvailable == true && ipTool?.isAvailable == true && brokenLinkerList.isBlank()) {
      StepStatus.SUCCESS
    } else {
      StepStatus.PARTIAL
    }
    updateStep(
      DiagnosticStepId.ROOT_AND_TOOLS,
      step1Status,
      buildString {
        append("uid=0 (root) подтверждён. ")
        if (foundList.isNotEmpty()) append("Найдены: $foundList. ")
        if (brokenLinkerList.isNotEmpty()) append("Ошибки линковки: $brokenLinkerList. ")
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
      val reason = report.warningReason ?: "Ядро/драйвер не поддерживают Monitor Mode."
      updateStep(DiagnosticStepId.DRIVER_CAPABILITIES, StepStatus.FAILED, reason)
      markRemainingFailed(
        DiagnosticStepId.DRIVER_CAPABILITIES,
        "Пропущено: ${report.warningTitle ?: "несовместимое ядро или драйвер"}",
      )
      upsertModeResult(
        ModeTestResult(
          mode = WifiInterfaceMode.MONITOR,
          bandLabel = selectedBand.label,
          channelLabel = explicitChannel?.let { "CH ${it.channel}" },
          outcome = ModeTestOutcome.UNSUPPORTED,
          summary = report.warningTitle ?: "Monitor Mode не поддерживается",
          details = reason,
          timestamp = timeFormatter.format(Date()),
        ),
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
      switchResult.success -> updateStep(DiagnosticStepId.MONITOR_SWITCH, StepStatus.SUCCESS, switchResult.reason)
      switchResult.isMonitorMode -> updateStep(DiagnosticStepId.MONITOR_SWITCH, StepStatus.PARTIAL, switchResult.reason)
      else -> {
        updateStep(DiagnosticStepId.MONITOR_SWITCH, StepStatus.FAILED, switchResult.reason)
        _uiState.update {
          it.copy(
            compatibilityLevel = CompatibilityLevel.INCOMPATIBLE,
            compatibilityWarningTitle = "Прошивка/ядро отклонили переход в Monitor Mode",
            compatibilityWarningReason = switchResult.reason,
            unfinishedRecoveryJournal = switchResult.failureJournal ?: it.unfinishedRecoveryJournal,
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
          statusLabel = if (injCheck.status == InjectionStatus.LAUNCH_ERROR) "Ошибка запуска утилиты" else null,
        )
        val rollback = safeManagedRestorer.restoreManaged(
          iface = iface,
          iwTool = iwTool,
          ipTool = ipTool,
          conModePath = report.conModePath,
          stopActiveProcesses = { monitorScanner.stop(logger) },
          logger = logger,
        )
        if (!rollback.success && !rollback.failureJournal.isNullOrBlank()) {
          _uiState.update { it.copy(unfinishedRecoveryJournal = rollback.failureJournal) }
        }
        upsertModeResult(
          ModeTestResult(
            mode = WifiInterfaceMode.MONITOR,
            bandLabel = selectedBand.label,
            channelLabel = explicitChannel?.let { "CH ${it.channel}" },
            outcome = ModeTestOutcome.ERROR,
            summary = "Отказ перехода в Monitor Mode",
            details = switchResult.reason,
            timestamp = timeFormatter.format(Date()),
          ),
        )
        return
      }
    }

    // Определяем целевой канал на основе выбранного диапазона и канала iw phy
    val targetChannel = explicitChannel?.takeIf { !it.isDisabled }?.channel
      ?: when (selectedBand) {
        SelectedBandOption.BAND_5 -> hw.supportedChannels5Ghz.firstOrNull() ?: 36
        SelectedBandOption.BAND_24,
        SelectedBandOption.AUTO -> hw.supportedChannels24Ghz.firstOrNull { it == 6 }
          ?: hw.supportedChannels24Ghz.firstOrNull()
          ?: 6
      }

    // Шаг 4: Живой захват 802.11 кадров (+ учёт operstate=down при активном флаге UP)
    updateStep(DiagnosticStepId.LIVE_CAPTURE, StepStatus.RUNNING, "Захват 802.11 кадров на $iface (CH $targetChannel)…")
    if (iwTool?.isAvailable == true) {
      val chRes = shellExecutor.executeRoot(iwTool.formatInvocation("dev $iface set channel $targetChannel"), timeoutMs = 2_000L)
      logger.logAfter(chRes)
    }

    var captureSuccess = false
    var capturePartial = false
    var captureDetail = ""
    var totalCapturedFrames = 0

    if (tcpdumpTool?.isAvailable == true) {
      val tcpCmd = tcpdumpTool.formatInvocation("-l -n -e -v -i $iface -c 8", timeoutSeconds = 4)
      logger.logBefore("Запуск тестового захвата tcpdump на $iface (CH $targetChannel, до 4 сек / 8 кадров)")
      val tcpRes = shellExecutor.executeRoot(tcpCmd, timeoutMs = 6_500L)
      logger.logAfter(tcpRes, stepLabel = "4. Захват 802.11 кадров")

      val parsedTcp = WifiHardwareParser.parseTcpdumpCapture(tcpRes.stdout, tcpRes.stderr)
      totalCapturedFrames = parsedTcp.capturedFrames
      monitorScanner.ingestBatchOutput(tcpRes.stdout, fallbackChannel = targetChannel)

      if (parsedTcp.capturedFrames > 0) {
        captureSuccess = true
        val operHint = if (switchResult.linkStatus.isOperStateDownWithUpFlag) {
          " (operstate=down при активном UP — норма для данного драйвера)"
        } else {
          ""
        }
        captureDetail = "${parsedTcp.summaryLine} на $iface (CH $targetChannel)$operHint. Найдено сетей: ${monitorScanner.state.value.allNetworks.size}."
      } else {
        captureDetail = parsedTcp.summaryLine
      }
    }

    if (!captureSuccess) {
      val beforeRx = readRxPackets(iface)
      val hopChannels = when (selectedBand) {
        SelectedBandOption.BAND_5 -> hw.supportedChannels5Ghz.take(4).ifEmpty { listOf(36, 40, 44, 48) }
        SelectedBandOption.BAND_24 -> listOf(1, 6, 11)
        SelectedBandOption.AUTO -> if (hw.supportedBands.contains("5 GHz")) listOf(1, 6, 11, 36) else listOf(1, 6, 11)
      }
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
          totalCapturedFrames = delta.toInt()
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
      targetChannel = targetChannel,
      logger = logger,
    )
    updateStep(
      DiagnosticStepId.PACKET_INJECTION,
      mapInjectionStatus(injResult.status),
      injResult.summary,
      statusLabel = if (injResult.status == InjectionStatus.LAUNCH_ERROR) "Ошибка запуска утилиты" else null,
    )

    val monitorOutcome = when {
      captureSuccess -> ModeTestOutcome.WORKS
      switchResult.isMonitorMode -> ModeTestOutcome.PARTIAL
      else -> ModeTestOutcome.ERROR
    }
    upsertModeResult(
      ModeTestResult(
        mode = WifiInterfaceMode.MONITOR,
        bandLabel = selectedBand.label,
        channelLabel = "CH $targetChannel",
        outcome = monitorOutcome,
        summary = buildString {
          append(captureDetail)
          append(" · Инъекция: ")
          append(
            when (injResult.status) {
              InjectionStatus.WORKING -> "работает"
              InjectionStatus.BLOCKED_BY_DRIVER -> "заблокирована чипом (нужен USB OTG)"
              InjectionStatus.LAUNCH_ERROR -> "ошибка запуска утилиты (exit=${injResult.exitCode ?: "?"})"
              InjectionStatus.NOT_FOUND -> "aireplay-ng отсутствует"
              else -> "ошибка/таймаут"
            },
          )
        },
        details = "ifindex=${switchResult.currentIfIndex ?: "—"}. ${injResult.summary}",
        timestamp = timeFormatter.format(Date()),
        updatedMode = switchResult.reportedType,
        updatedIfIndex = switchResult.currentIfIndex,
        injectionSummary = injResult.summary,
        injectionStatus = injResult.status,
        capturedFramesCount = totalCapturedFrames,
      ),
    )
    activeStepContext = null
  }

  private fun mapInjectionStatus(status: InjectionStatus): StepStatus = when (status) {
    InjectionStatus.WORKING -> StepStatus.SUCCESS
    InjectionStatus.BLOCKED_BY_DRIVER,
    InjectionStatus.NOT_FOUND -> StepStatus.PARTIAL
    InjectionStatus.LAUNCH_ERROR,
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
        capabilityDetector.inspect(logger).also(::applyCompatibilityReport)
      } else {
        null
      }
      val hw = report?.hardware ?: _uiState.value.hardware
      val tools = report?.tools ?: _uiState.value.tools.ifEmpty { capabilityDetector.resolveTools() }
      val iface = hw.interfaceName
      val tcpdumpTool = tools["tcpdump"]

      if (iface.isNullOrBlank() || tcpdumpTool?.isAvailable != true) {
        val reason = if (iface.isNullOrBlank()) {
          "Встроенный Wi-Fi интерфейс не найден."
        } else {
          "Утилита tcpdump не найдена."
        }
        logger.logNote(reason, isError = true)
        // Без tcpdump показываем хотя бы системный скан Android.
        val networks = runSystemWifiScan()
        if (networks.isNotEmpty()) {
          monitorScanner.mergeSystemScan(networks)
          monitorScanner.setStatusMessage("$reason Показаны сети из системного скана Android: ${networks.size}.")
        } else {
          monitorScanner.setStatusMessage("$reason Системный скан тоже пуст.")
        }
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
              unfinishedRecoveryJournal = switchRes.failureJournal ?: it.unfinishedRecoveryJournal,
            )
          }
          return@launch
        }
      }

      _uiState.value.selectedChannel?.let { ch ->
        if (!ch.isDisabled) {
          monitorScanner.toggleLockCurrentOrChannel(ch.channel, viewModelScope)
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
      launchSystemScanEnrichment()
    }
  }

  /** Дополняет список сетей системным сканом: точный MAC роутера и тип защиты. */
  private fun launchSystemScanEnrichment() {
    viewModelScope.launch {
      val networks = runSystemWifiScan()
      if (networks.isNotEmpty()) {
        monitorScanner.mergeSystemScan(networks)
        logger.logNote("Системный скан Android: ${networks.size} сетей (MAC и защита)")
      }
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
    if (modeController.isSwitchInProgress ||
      _uiState.value.isRunningDiagnostics ||
      _uiState.value.isRestoringManagedMode
    ) return
    viewModelScope.launch {
      _uiState.update { it.copy(isRestoringManagedMode = true, lastRestoredMessage = null) }
      // Останавливаем WPS/aircrack-сканеры и атаки, чтобы никакой процесс не держал интерфейс
      // и не отправлял кадры в драйвер во время выхода из Monitor Mode.
      wpsJob?.cancel()
      wpsJob = null
      crackJob?.cancel()
      crackJob = null
      _uiState.update { state ->
        state.copy(wps = state.wps.copy(isScanning = false, isAttacking = false, isCracking = false))
      }
      shellExecutor.executeRoot(
        "pkill -INT -f \"(wash|reaver|pixiewps|aircrack-ng|wifite)\" 2>/dev/null || true",
        timeoutMs = 2_000L,
      )
      try {
        val tools = _uiState.value.tools.ifEmpty { capabilityDetector.resolveTools() }
        val hw = _uiState.value.hardware
        val iface = hw.interfaceName ?: "wlan0"
        val res = safeManagedRestorer.restoreManaged(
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
            unfinishedRecoveryJournal = if (res.success) {
              null
            } else {
              res.failureJournal ?: state.unfinishedRecoveryJournal
            },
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
      appendLine("Выбранный режим/диапазон: ${state.selectedMode.iwName} / ${state.selectedBand.label}${state.selectedChannel?.let { " / CH ${it.channel}" }.orEmpty()}")
      appendLine("Драйвер / Чипсет: ${hw.driverName ?: "—"} / ${hw.chipsetInfo ?: "—"}")
      appendLine("sysfs con_mode: ${hw.conModePath ?: "не обнаружен"}")
      appendLine("Диапазоны: ${hw.supportedBands.joinToString(", ").ifBlank { "—" }}")
      appendLine("Режимы: ${hw.supportedModes.joinToString(", ").ifBlank { "—" }}")
      if (!state.compatibilityWarningReason.isNullOrBlank()) {
        appendLine("Совместимость [${state.compatibilityLevel}]: ${state.compatibilityWarningReason}")
      }
      if (state.modeTestResults.isNotEmpty()) {
        appendLine()
        appendLine("--- Итоги проверки режимов (${state.modeTestResults.size}) ---")
        for (res in state.modeTestResults) {
          val chNote = res.channelLabel?.let { " · $it" }.orEmpty()
          appendLine("[${res.outcome.label}] ${res.mode.iwName} (${res.bandLabel}$chNote): ${res.summary}")
          if (res.details.isNotBlank()) appendLine("  ${res.details}")
        }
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
      if (state.wps.accessPoints.isNotEmpty()) {
        appendLine()
        appendLine("--- WPS-точки (${state.wps.accessPoints.size}) ---")
        for (ap in state.wps.accessPoints) {
          appendLine("${ap.displayName} | ${ap.bssid} | CH ${ap.channel ?: "?"} | ${ap.rssiDbm ?: "?"} dBm | WPS ${ap.wpsVersion}${if (ap.locked) " | LOCKED" else ""}")
        }
      }
      state.wps.result?.let { result ->
        appendLine()
        appendLine("--- Pixie Dust ---")
        if (result.pin != null) appendLine("WPS PIN: ${result.pin}")
        if (result.psk != null) appendLine("WPA-PSK: ${result.psk}")
        appendLine("${result.message} (${result.engine})")
      }
      appendLine()
      appendLine("--- Журнал команд (${state.commandLogs.size}) ---")
      for (entry in state.commandLogs) {
        val stepPrefix = entry.stepLabel?.let { "[$it] " }.orEmpty()
        if (entry.isPreExecutionNote) {
          appendLine("[${entry.timestamp}] $stepPrefix${entry.command}")
        } else {
          appendLine("[${entry.timestamp}] $stepPrefix$ ${entry.command} (exit=${entry.exitCode}, ${entry.durationMs}ms)")
          if (entry.stdout.isNotBlank()) appendLine(entry.stdout)
          if (entry.stderr.isNotBlank()) {
            appendLine("STDERR: ${entry.stderr}")
          } else if (entry.exitCode != 0 || entry.timedOut) {
            appendLine("STDERR: (пусто)")
          }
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

  private fun applyModeTestResult(result: ModeTestResult) {
    _uiState.update { state ->
      state.copy(
        hardware = state.hardware.copy(
          currentMode = result.updatedMode ?: state.hardware.currentMode,
          ifIndex = result.updatedIfIndex ?: state.hardware.ifIndex,
        ),
        modeTestResults = upsertResultList(state.modeTestResults, result),
      )
    }
  }

  private fun upsertModeResult(result: ModeTestResult) {
    _uiState.update { state ->
      state.copy(modeTestResults = upsertResultList(state.modeTestResults, result))
    }
  }

  private fun upsertResultList(existing: List<ModeTestResult>, incoming: ModeTestResult): List<ModeTestResult> {
    val filtered = existing.filterNot { it.mode == incoming.mode }
    return filtered + incoming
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
    stepLabel: String? = null,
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
      stepLabel = stepLabel,
    )
    _uiState.update { state ->
      state.copy(commandLogs = state.commandLogs + entry)
    }
  }

  private fun updateStep(
    id: DiagnosticStepId,
    status: StepStatus,
    detail: String,
    statusLabel: String? = null,
  ) {
    val matchingTitle = _uiState.value.steps.firstOrNull { it.id == id }?.title
    if (status == StepStatus.RUNNING && matchingTitle != null) {
      activeStepContext = matchingTitle
    }
    _uiState.update { state ->
      state.copy(
        steps = state.steps.map { step ->
          if (step.id == id) step.copy(status = status, detail = detail, statusLabel = statusLabel) else step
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
            step.copy(status = StepStatus.FAILED, detail = reason, statusLabel = null)
          } else {
            step
          }
        },
      )
    }
  }
}
