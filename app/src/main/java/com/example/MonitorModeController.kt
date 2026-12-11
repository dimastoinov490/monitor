package com.example

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class ModeSwitchResult(
  val success: Boolean,
  val isMonitorMode: Boolean,
  val reportedType: String?,
  val linkStatus: InterfaceLinkStatus,
  val previousIfIndex: Int?,
  val currentIfIndex: Int?,
  val reason: String,
  val failureJournal: String? = null,
)

data class RestoreManagedResult(
  val success: Boolean,
  val currentMode: String,
  val currentIfIndex: Int?,
  val summary: String,
  val failureJournal: String? = null,
)

/** Результат мягкого (плавного) выхода из Monitor Mode без сброса драйвера. */
private data class SoftExitOutcome(
  val success: Boolean,
  val mode: String,
  val ifIndex: Int?,
  val wifiEnabled: Boolean,
  val detail: String,
)

/**
 * Синхронный журнал опасных этапов с принудительным flush + fsync на диск,
 * чтобы при внезапной перезагрузке/kernel panic/сбое шага в приложении оставался точный след:
 * номер шага, выполненная команда, код exit и текст STDERR.
 */
interface CrashSafeLogSink {
  suspend fun recordPendingStep(stepDescription: String)
  suspend fun markCascadeFinished()
  suspend fun readUnfinishedJournal(): String?
  suspend fun clearJournal()
}

object NoOpCrashLogSink : CrashSafeLogSink {
  override suspend fun recordPendingStep(stepDescription: String) = Unit
  override suspend fun markCascadeFinished() = Unit
  override suspend fun readUnfinishedJournal(): String? = null
  override suspend fun clearJournal() = Unit
}

class FileCrashLogSink(context: Context) : CrashSafeLogSink {
  private val journalFile = File(context.filesDir, "monitor_cascade_recovery.log")
  private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

  override suspend fun recordPendingStep(stepDescription: String) {
    withContext(Dispatchers.IO) {
      runCatching {
        journalFile.parentFile?.mkdirs()
        val line = "[${timeFormat.format(Date())}] $stepDescription\n"
        FileOutputStream(journalFile, true).use { fos ->
          fos.write(line.toByteArray(Charsets.UTF_8))
          fos.flush()
          fos.fd.sync()
        }
      }
    }
  }

  override suspend fun markCascadeFinished() {
    withContext(Dispatchers.IO) {
      runCatching {
        if (journalFile.exists()) {
          journalFile.delete()
        }
      }
    }
  }

  override suspend fun readUnfinishedJournal(): String? = withContext(Dispatchers.IO) {
    runCatching {
      if (!journalFile.exists()) return@withContext null
      val text = journalFile.readText(Charsets.UTF_8).trim()
      text.takeIf { it.isNotEmpty() }
    }.getOrNull()
  }

  override suspend fun clearJournal() {
    markCascadeFinished()
  }
}

/**
 * Контроллер надёжного и поэтапного переключения между Managed и Monitor Mode.
 * - Блокирует повторные и параллельные переключения с помощью Mutex + AtomicBoolean.
 * - Сохраняет исходное значение `con_mode` до входа в Monitor Mode (по умолчанию `0`).
 * - Перед каждой потенциально опасной командой драйвера (con_mode / down / iw set) сбрасывает шаг и команду на диск (fsync).
 * - При любой ошибке команды фиксирует в журнале номер шага, команду, код exit и текст STDERR.
 * - Возврат в Managed Mode выполняется строго в 6 каскадных шагах с паузами стабилизации (900 мс после DOWN,
 *   900 мс после con_mode, 700 мс при перезапуске Android Wi-Fi стека) и финальной проверкой `managed` + `UP` + Wi-Fi стека.
 */
class MonitorModeController(
  private val shellExecutor: ShellExecutor,
  private val crashLogSink: CrashSafeLogSink = NoOpCrashLogSink,
) {
  private val switchMutex = Mutex()
  private val isSwitching = AtomicBoolean(false)
  private val savedConModeValues = ConcurrentHashMap<String, String>()

  val isSwitchInProgress: Boolean
    get() = isSwitching.get() || switchMutex.isLocked

  suspend fun enterMonitorMode(
    iface: String,
    iwTool: ToolLocation?,
    ipTool: ToolLocation?,
    conModePath: String?,
    previousIfIndex: Int?,
    stopActiveProcesses: suspend () -> Unit,
    logger: DiagnosticLogger? = null,
  ): ModeSwitchResult {
    if (!isSwitching.compareAndSet(false, true)) {
      return busyMonitorResult(previousIfIndex)
    }
    if (!switchMutex.tryLock()) {
      isSwitching.set(false)
      return busyMonitorResult(previousIfIndex)
    }

    var lastStepLabel = "Вход в Monitor Mode [1/5]"
    var lastCommand = "—"
    var lastErrorResult: ShellResult? = null

    try {
      crashLogSink.clearJournal()
      val result = withTimeoutOrNull(25_000L) {
        // 1. Остановка активных захватов и процессов
        lastStepLabel = "Вход в Monitor Mode [1/5]"
        logAndSync("$lastStepLabel: остановка tcpdump/aireplay-ng/hostapd на $iface", logger)
        stopActiveProcesses()
        terminateAllWirelessChildProcesses(iface, lastStepLabel, logger)
        delay(300L)

        // 2. Отключение Android Wi-Fi стека
        lastStepLabel = "Вход в Monitor Mode [2/5]"
        lastCommand = "svc wifi disable"
        logAndSync("$lastStepLabel: отключение Android Wi-Fi стека ($lastCommand)", logger)
        val svcOff = shellExecutor.executeRoot(lastCommand, timeoutMs = 4_000L)
        logger?.logAfter(svcOff, stepLabel = lastStepLabel)
        if (!svcOff.isSuccess) {
          lastErrorResult = svcOff
          recordCommandError(lastStepLabel, svcOff)
        }
        shellExecutor.executeRoot("cmd wifi set-wifi-enabled disabled 2>/dev/null || true", timeoutMs = 3_000L)
        delay(350L)

        // 3. Перевод интерфейса в DOWN
        lastStepLabel = "Вход в Monitor Mode [3/5]"
        val downCmd = if (ipTool?.isAvailable == true) {
          ipTool.formatInvocation("link set dev $iface down")
        } else {
          "ifconfig $iface down"
        }
        lastCommand = downCmd
        logAndSync("$lastStepLabel: перевод интерфейса $iface в DOWN ($downCmd)", logger)
        val downRes = shellExecutor.executeRoot(downCmd, timeoutMs = 4_000L)
        logger?.logAfter(downRes, stepLabel = lastStepLabel)
        if (!downRes.isSuccess) {
          lastErrorResult = downRes
          recordCommandError(lastStepLabel, downRes)
        }
        delay(350L)

        // 4. Сохранение исходного con_mode и адаптивное переключение в Monitor Mode
        lastStepLabel = "Вход в Monitor Mode [4/5]"
        var switchError = ""
        if (!conModePath.isNullOrBlank()) {
          val readInitialRes = shellExecutor.executeRoot("cat \"$conModePath\" 2>/dev/null", timeoutMs = 2_000L)
          val initialVal = readInitialRes.stdout.trim()
          if (initialVal.isNotEmpty() && initialVal != "4" && initialVal.all { it.isDigit() }) {
            savedConModeValues[conModePath] = initialVal
          } else {
            savedConModeValues.putIfAbsent(conModePath, "0")
          }

          val conCmd = "echo 4 > \"$conModePath\""
          lastCommand = conCmd
          logAndSync("$lastStepLabel: запись 4 в $conModePath ($conCmd)", logger)
          val conRes = shellExecutor.executeRoot(conCmd, timeoutMs = 3_000L)
          logger?.logAfter(conRes, stepLabel = lastStepLabel)
          if (!conRes.isSuccess) {
            lastErrorResult = conRes
            recordCommandError(lastStepLabel, conRes)
            if (conRes.stderr.isNotBlank()) switchError = conRes.stderr
          }
          delay(450L)
        }

        if (iwTool?.isAvailable == true) {
          val iwCmd = iwTool.formatInvocation("dev $iface set type monitor")
          lastCommand = iwCmd
          logAndSync("$lastStepLabel: переключение через $iwCmd", logger)
          val iwRes = shellExecutor.executeRoot(iwCmd, timeoutMs = 4_000L)
          logger?.logAfter(iwRes, stepLabel = lastStepLabel)
          if (!iwRes.isSuccess) {
            lastErrorResult = iwRes
            recordCommandError(lastStepLabel, iwRes)
            val err = iwRes.stderr.ifBlank { iwRes.stdout }
            if (err.isNotBlank()) switchError = err
          }
          delay(350L)
        }

        // 5. Поднятие интерфейса (UP) и ожидание стабилизации
        lastStepLabel = "Вход в Monitor Mode [5/5]"
        val upCmd = if (ipTool?.isAvailable == true) {
          ipTool.formatInvocation("link set dev $iface up")
        } else {
          "ifconfig $iface up"
        }
        lastCommand = upCmd
        logAndSync("$lastStepLabel: поднятие $iface (UP) и проверка состояния ($upCmd)", logger)
        val upRes = shellExecutor.executeRoot(upCmd, timeoutMs = 4_000L)
        logger?.logAfter(upRes, stepLabel = lastStepLabel)
        if (!upRes.isSuccess) {
          lastErrorResult = upRes
          recordCommandError(lastStepLabel, upRes)
        }
        delay(800L)

        val iwDevAfter = if (iwTool?.isAvailable == true) {
          shellExecutor.executeRoot(iwTool.formatInvocation("dev"), timeoutMs = 4_000L)
        } else {
          null
        }
        if (iwDevAfter != null) logger?.logAfter(iwDevAfter, stepLabel = lastStepLabel)

        val parsedDevs = WifiHardwareParser.parseIwDev(iwDevAfter?.stdout.orEmpty())
        val ifaceAfter = parsedDevs.firstOrNull { it.name == iface }

        val ipLinkCmd = if (ipTool?.isAvailable == true) {
          ipTool.formatInvocation("link show dev $iface")
        } else {
          "ifconfig $iface"
        }
        val ipLinkAfter = shellExecutor.executeRoot(ipLinkCmd, timeoutMs = 3_500L)
        logger?.logAfter(ipLinkAfter, stepLabel = lastStepLabel)

        val sysfsProbe = shellExecutor.executeRoot(
          "echo \"OPER=$([ -r /sys/class/net/$iface/operstate ] && cat /sys/class/net/$iface/operstate 2>/dev/null)\"; " +
            "echo \"FLAGS=$([ -r /sys/class/net/$iface/flags ] && cat /sys/class/net/$iface/flags 2>/dev/null)\"; " +
            "echo \"IFIDX=$([ -r /sys/class/net/$iface/ifindex ] && cat /sys/class/net/$iface/ifindex 2>/dev/null)\"" +
            if (!conModePath.isNullOrBlank()) "; echo \"CON=$([ -r \"$conModePath\" ] && cat \"$conModePath\" 2>/dev/null)\"" else "",
          timeoutMs = 3_000L,
        )
        val operState = extractTagValue(sysfsProbe.stdout, "OPER")
        val flagsHex = extractTagValue(sysfsProbe.stdout, "FLAGS")
        val currentIfIndex = extractTagValue(sysfsProbe.stdout, "IFIDX")?.toIntOrNull()
        val conModeValue = extractTagValue(sysfsProbe.stdout, "CON")

        if (previousIfIndex != null && currentIfIndex != null && previousIfIndex != currentIfIndex) {
          logger?.logNote("Обнаружено изменение ifindex для $iface: $previousIfIndex -> $currentIfIndex (адаптация выполнена)")
        }

        val isMonitorType = ifaceAfter?.type.equals("monitor", ignoreCase = true) ||
          (!conModePath.isNullOrBlank() && conModeValue == "4")
        val linkStatus = WifiHardwareParser.evaluateInterfaceLinkStatus(
          ipLinkOutput = ipLinkAfter.stdout,
          operState = operState,
          sysfsFlagsHex = flagsHex,
        )

        val success = isMonitorType && linkStatus.isUpForMonitor
        val reason = when {
          success && linkStatus.isOperStateDownWithUpFlag ->
            "$iface переведён в monitor mode (флаг UP активен, operstate=${linkStatus.operState} — норма для Monitor Mode)"
          success ->
            "$iface переведён в monitor mode и поднят (UP)"
          isMonitorType ->
            "$iface переключён в monitor mode, но не поднят флаг UP (operstate=${linkStatus.operState})"
          switchError.isNotBlank() ->
            "Драйвер/ядро отклонили Monitor Mode: $switchError"
          else ->
            "Не удалось закрепить $iface в monitor mode (текущий режим: ${ifaceAfter?.type ?: "неизвестно"})"
        }

        val failureJournal = if (success) {
          crashLogSink.markCascadeFinished()
          null
        } else {
          val errRes = lastErrorResult
          crashLogSink.recordPendingStep(
            buildFailureJournalLine(
              stepLabel = lastStepLabel,
              command = errRes?.command ?: lastCommand,
              exitCode = errRes?.exitCode ?: 1,
              stderr = errRes?.stderr?.ifBlank { reason } ?: reason,
            ),
          )
          crashLogSink.readUnfinishedJournal()
        }

        ModeSwitchResult(
          success = success,
          isMonitorMode = isMonitorType,
          reportedType = ifaceAfter?.type ?: if (isMonitorType) "monitor (con_mode=4)" else null,
          linkStatus = linkStatus,
          previousIfIndex = previousIfIndex,
          currentIfIndex = currentIfIndex,
          reason = reason,
          failureJournal = failureJournal,
        )
      }

      if (result != null) return result

      val timeoutMsg = "Таймаут переключения $iface в Monitor Mode (25 сек)."
      crashLogSink.recordPendingStep(
        buildFailureJournalLine(
          stepLabel = lastStepLabel,
          command = lastCommand,
          exitCode = 124,
          stderr = timeoutMsg,
        ),
      )
      val journal = crashLogSink.readUnfinishedJournal()
      return ModeSwitchResult(
        success = false,
        isMonitorMode = false,
        reportedType = null,
        linkStatus = InterfaceLinkStatus(false, "timeout", false, false),
        previousIfIndex = previousIfIndex,
        currentIfIndex = previousIfIndex,
        reason = timeoutMsg,
        failureJournal = journal,
      )
    } finally {
      switchMutex.unlock()
      isSwitching.set(false)
    }
  }

  /**
   * Надёжный 6-шаговый каскадный возврат в Managed Mode без kernel panic / перезагрузки:
   * 1) Остановить фоновые сканеры каналов и дочерние процессы (tcpdump, aireplay-ng, hostapd) — SIGINT, пауза 300 мс, SIGKILL остатков.
   * 2) Перевести все затронутые беспроводные интерфейсы (wlan1, p2p0, wlan0 и др.) в состояние DOWN + пауза 900 мс (для icnss на ядре 4.4).
   * 3) Если интерфейс не в managed, переключить iw dev <iface> set type managed + пауза 400 мс.
   * 4) Вернуть sysfs con_mode в исходное значение (сохранённое до входа в monitor, по умолчанию 0) + пауза стабилизации 900 мс.
   * 5) Убедиться, что интерфейс появился в iw dev как managed, очистить адреса и поднять UP + пауза 500 мс.
   * 6) Перезапустить Android Wi-Fi стек (svc wifi disable -> пауза 700 мс -> svc wifi enable -> пауза 700 мс) и проверить
   *    финальные условия: type=managed, флаг UP, Android Wi-Fi стек включён.
   */
  suspend fun restoreManagedMode(
    iface: String,
    iwTool: ToolLocation?,
    ipTool: ToolLocation?,
    conModePath: String?,
    stopActiveProcesses: suspend () -> Unit,
    logger: DiagnosticLogger? = null,
    preSwitchCleanup: (suspend () -> Unit)? = null,
  ): RestoreManagedResult {
    if (!isSwitching.compareAndSet(false, true)) {
      return busyRestoreResult()
    }
    if (!switchMutex.tryLock()) {
      isSwitching.set(false)
      return busyRestoreResult()
    }

    var lastStepLabel = "Каскад [1/6]"
    var lastCommand = "—"
    var lastErrorResult: ShellResult? = null

    try {
      crashLogSink.clearJournal()
      val result = withTimeoutOrNull(70_000L) {
        // Шаг 1: Остановка сканера каналов и всех дочерних процессов захвата/инъекции/AP
        lastStepLabel = "Каскад [1/6]"
        logAndSync(
          "$lastStepLabel: Остановка фонового сканера и процессов (tcpdump, aireplay-ng, hostapd) — SIGINT, 300 мс, SIGKILL",
          logger,
        )
        stopActiveProcesses()
        preSwitchCleanup?.invoke()
        terminateAllWirelessChildProcesses(iface, lastStepLabel, logger)
        // Пауза стабилизации: даём драйверу освободить очереди после SIGINT/SIGKILL
        delay(500L)

        // Мягкий (плавный) выход первым шагом: только DOWN -> managed -> UP.
        // Без svc wifi disable/enable, без ip addr flush и без удаления виртуальных интерфейсов —
        // именно эти шаги вызывают повторную инициализацию драйвера (icnss/qcacld) и панику ядра.
        lastStepLabel = "Мягкий выход [1/3]"
        logAndSync("$lastStepLabel: плавный возврат $iface в managed без перезагрузки драйвера и Wi-Fi стека", logger)
        val softExit = softRestoreToManaged(
          iface = iface,
          iwTool = iwTool,
          ipTool = ipTool,
          logger = logger,
          stepLabel = lastStepLabel,
          onCommand = { cmd -> lastCommand = cmd },
        )
        if (softExit.success) {
          crashLogSink.markCascadeFinished()
          logger?.logNote(
            "Плавный выход выполнен: $iface в режиме ${softExit.mode} (UP, ifindex=${softExit.ifIndex ?: "—"}), драйвер и Wi-Fi стек не перезагружались",
          )
          return@withTimeoutOrNull RestoreManagedResult(
            success = true,
            currentMode = softExit.mode,
            currentIfIndex = softExit.ifIndex,
            summary = "Интерфейс $iface плавно возвращён в режим ${softExit.mode} (UP) без перезагрузки Wi-Fi стека. ${softExit.detail}".trim(),
            failureJournal = null,
          )
        }
        logger?.logNote(
          "Мягкий выход не удался (${softExit.detail}) — переход к полному каскадному сбросу",
          isError = true,
        )
        lastStepLabel = "Каскад [1/6]"

        // Шаг 2: Перевод wlan0 и вспомогательных интерфейсов (wlan1, p2p0) в DOWN + пауза 1200 мс для icnss
        lastStepLabel = "Каскад [2/6]"
        val affectedIfaces = discoverAffectedWirelessInterfaces(primaryIface = iface)
        logAndSync(
          "$lastStepLabel: Перевод ${affectedIfaces.joinToString(", ")} в DOWN (пауза 900 мс для освобождения драйвера icnss)",
          logger,
        )
        for (targetDev in affectedIfaces) {
          val downCmd = if (ipTool?.isAvailable == true) {
            ipTool.formatInvocation("link set dev $targetDev down")
          } else {
            "ifconfig $targetDev down"
          }
          lastCommand = downCmd
          val downRes = shellExecutor.executeRoot(downCmd, timeoutMs = 3_500L)
          logger?.logAfter(downRes, summaryNote = "DOWN: $targetDev", stepLabel = lastStepLabel)
          if (!downRes.isSuccess) {
            lastErrorResult = downRes
            recordCommandError(lastStepLabel, downRes)
          }
        }
        delay(1200L)

        // Шаг 3: Если интерфейс не в managed, мягкое переключение типа на managed через iw + 700 мс
        lastStepLabel = "Каскад [3/6]"
        val iwBeforeRes = if (iwTool?.isAvailable == true) {
          shellExecutor.executeRoot(iwTool.formatInvocation("dev"), timeoutMs = 3_500L)
        } else {
          null
        }
        val currentReportedType = WifiHardwareParser.parseIwDev(iwBeforeRes?.stdout.orEmpty())
          .firstOrNull { it.name == iface }?.type
        val needsManagedSwitch = !currentReportedType.equals("managed", ignoreCase = true)

        if (iwTool?.isAvailable == true && needsManagedSwitch) {
          val setManagedCmd = iwTool.formatInvocation("dev $iface set type managed")
          lastCommand = setManagedCmd
          logAndSync(
            "$lastStepLabel: Переключение $iface в тип managed ($setManagedCmd, пауза 400 мс)",
            logger,
          )
          val managedRes = shellExecutor.executeRoot(setManagedCmd, timeoutMs = 4_000L)
          logger?.logAfter(
            managedRes,
            summaryNote = if (!managedRes.isSuccess) {
              "Некритичный отказ iw set type managed перед сбросом con_mode"
            } else null,
            stepLabel = lastStepLabel,
          )
          if (!managedRes.isSuccess) {
            lastErrorResult = managedRes
            recordCommandError(lastStepLabel, managedRes)
          }
          delay(700L)
        } else {
          logAndSync("$lastStepLabel: Интерфейс $iface уже имеет тип ${currentReportedType ?: "managed"} — пропуск (пауза 700 мс)", logger)
          delay(700L)
        }

        // Шаг 4: Возврат sysfs con_mode в исходное значение (сохранённое до monitor, по умолчанию 0) + пауза 900 мс
        lastStepLabel = "Каскад [4/6]"
        val effectiveConModePath = resolveConModeForReset(iface, conModePath)
        if (!effectiveConModePath.isNullOrBlank()) {
          val targetConValue = savedConModeValues[effectiveConModePath]?.takeIf { it != "4" } ?: "0"
          val conCmd = "echo $targetConValue > \"$effectiveConModePath\""
          lastCommand = conCmd
          logAndSync(
            "$lastStepLabel: Возврат $effectiveConModePath=$targetConValue в состоянии DOWN ($conCmd) и стабилизация netdev (1200 мс)",
            logger,
          )
          val conResetRes = shellExecutor.executeRoot(conCmd, timeoutMs = 4_000L)
          logger?.logAfter(conResetRes, stepLabel = lastStepLabel)
          if (!conResetRes.isSuccess) {
            lastErrorResult = conResetRes
            recordCommandError(lastStepLabel, conResetRes)
          }
          delay(1200L)
        } else {
          logAndSync("$lastStepLabel: sysfs con_mode отсутствует — пропуск (стандартный cfg80211)", logger)
        }

        // Шаг 5: Повторная проверка managed через iw dev (и при необходимости переключение) + поднятие UP + 500 мс
        lastStepLabel = "Каскад [5/6]"
        logAndSync(
          "$lastStepLabel: Проверка $iface в iw dev (managed) и поднятие интерфейса UP (пауза 500 мс)",
          logger,
        )
        var verifiedMode = verifyManagedAppearanceInIwDev(iface, iwTool, lastStepLabel, logger)
        if (iwTool?.isAvailable == true && !verifiedMode.equals("managed", ignoreCase = true)) {
          val retryManagedCmd = iwTool.formatInvocation("dev $iface set type managed")
          lastCommand = retryManagedCmd
          val retryRes = shellExecutor.executeRoot(retryManagedCmd, timeoutMs = 3_500L)
          logger?.logAfter(retryRes, summaryNote = "Повторный iw set type managed после con_mode", stepLabel = lastStepLabel)
          if (!retryRes.isSuccess) {
            lastErrorResult = retryRes
            recordCommandError(lastStepLabel, retryRes)
          }
          delay(300L)
          verifiedMode = verifyManagedAppearanceInIwDev(iface, iwTool, lastStepLabel, logger)
        }

        if (ipTool?.isAvailable == true) {
          val flushRes = shellExecutor.executeRoot(
            ipTool.formatInvocation("addr flush dev $iface 2>/dev/null || true"),
            timeoutMs = 3_000L,
          )
          logger?.logAfter(flushRes, stepLabel = lastStepLabel)
          val upCmd = ipTool.formatInvocation("link set dev $iface up")
          lastCommand = upCmd
          val upRes = shellExecutor.executeRoot(upCmd, timeoutMs = 4_000L)
          logger?.logAfter(upRes, stepLabel = lastStepLabel)
          if (!upRes.isSuccess) {
            lastErrorResult = upRes
            recordCommandError(lastStepLabel, upRes)
          }
        } else {
          val upCmd = "ifconfig $iface up"
          lastCommand = upCmd
          val upRes = shellExecutor.executeRoot(upCmd, timeoutMs = 4_000L)
          logger?.logAfter(upRes, stepLabel = lastStepLabel)
          if (!upRes.isSuccess) {
            lastErrorResult = upRes
            recordCommandError(lastStepLabel, upRes)
          }
        }
        delay(500L)

        // Шаг 6: Перезапуск Android Wi-Fi стека (svc wifi disable -> пауза 700 мс -> svc wifi enable) + финальная проверка
        lastStepLabel = "Каскад [6/6]"
        lastCommand = "svc wifi disable && sleep 1.2 && svc wifi enable"
        logAndSync(
          "$lastStepLabel: Перезапуск Android Wi-Fi стека (svc wifi disable, пауза 1200 мс, svc wifi enable)",
          logger,
        )
        val svcOff = shellExecutor.executeRoot("svc wifi disable", timeoutMs = 4_000L)
        logger?.logAfter(svcOff, stepLabel = lastStepLabel)
        shellExecutor.executeRoot("cmd wifi set-wifi-enabled disabled 2>/dev/null || true", timeoutMs = 2_500L)
        delay(1200L)

        lastCommand = "svc wifi enable"
        val svcOn = shellExecutor.executeRoot("svc wifi enable", timeoutMs = 4_500L)
        logger?.logAfter(svcOn, stepLabel = lastStepLabel)
        if (!svcOn.isSuccess) {
          lastErrorResult = svcOn
          recordCommandError(lastStepLabel, svcOn)
        }
        val cmdOn = shellExecutor.executeRoot("cmd wifi set-wifi-enabled enabled 2>/dev/null || true", timeoutMs = 3_500L)
        logger?.logAfter(cmdOn, stepLabel = lastStepLabel)
        delay(1500L)

        // Финальная верификация: type == managed, флаг UP, Android Wi-Fi стек включён
        var isManagedConfirmed = iwTool?.isAvailable != true
        var isUpConfirmed = false
        var isWifiStackEnabled = false
        var finalIfIndex: Int? = null

        for (verifyAttempt in 0..2) {
          if (iwTool?.isAvailable == true) {
            val finalIw = shellExecutor.executeRoot(iwTool.formatInvocation("dev"), timeoutMs = 3_500L)
            if (verifyAttempt == 0) logger?.logAfter(finalIw, stepLabel = lastStepLabel)
            val parsedFinal = WifiHardwareParser.parseIwDev(finalIw.stdout)
            val matchedType = parsedFinal.firstOrNull { it.name == iface }?.type
            if (!matchedType.isNullOrBlank()) {
              verifiedMode = matchedType
            }
            isManagedConfirmed = verifiedMode.equals("managed", ignoreCase = true)
          }

          val ipLinkCheckCmd = if (ipTool?.isAvailable == true) {
            ipTool.formatInvocation("link show dev $iface")
          } else {
            "ifconfig $iface"
          }
          val ipLinkAfter = shellExecutor.executeRoot(ipLinkCheckCmd, timeoutMs = 3_000L)
          if (verifyAttempt == 0) logger?.logAfter(ipLinkAfter, stepLabel = lastStepLabel)

          val sysfsCheck = shellExecutor.executeRoot(
            "echo \"OPER=$([ -r /sys/class/net/$iface/operstate ] && cat /sys/class/net/$iface/operstate 2>/dev/null)\"; " +
              "echo \"FLAGS=$([ -r /sys/class/net/$iface/flags ] && cat /sys/class/net/$iface/flags 2>/dev/null)\"; " +
              "echo \"IFIDX=$([ -r /sys/class/net/$iface/ifindex ] && cat /sys/class/net/$iface/ifindex 2>/dev/null)\"",
            timeoutMs = 2_000L,
          )
          val operState = extractTagValue(sysfsCheck.stdout, "OPER")
          val flagsHex = extractTagValue(sysfsCheck.stdout, "FLAGS")
          finalIfIndex = extractTagValue(sysfsCheck.stdout, "IFIDX")?.toIntOrNull() ?: finalIfIndex

          isUpConfirmed = WifiHardwareParser.evaluateInterfaceLinkStatus(
            ipLinkOutput = ipLinkAfter.stdout,
            operState = operState,
            sysfsFlagsHex = flagsHex,
          ).hasUpFlag

          val wifiProbe = shellExecutor.executeRoot(
            "echo \"WIFI_ON=$(settings get global wifi_on 2>/dev/null)\"; " +
              "cmd wifi status 2>/dev/null | head -n 3 || true",
            timeoutMs = 2_500L,
          )
          if (verifyAttempt == 0) logger?.logAfter(wifiProbe, stepLabel = lastStepLabel)
          isWifiStackEnabled = evaluateWifiStackEnabled(
            wifiProbeStdout = wifiProbe.stdout,
            svcWifiEnableSucceeded = svcOn.isSuccess || cmdOn.isSuccess,
          )

          if (isManagedConfirmed && isUpConfirmed && isWifiStackEnabled) {
            break
          }
          if (verifyAttempt < 2) {
            delay(450L)
          }
        }

        val allVerified = isManagedConfirmed && isUpConfirmed && isWifiStackEnabled
        val summary = if (allVerified) {
          "Интерфейс $iface безопасно возвращён в режим $verifiedMode (UP), Wi-Fi стек Android включён."
        } else {
          val missingChecks = buildList {
            if (!isManagedConfirmed) add("тип=$verifiedMode (ожидался managed)")
            if (!isUpConfirmed) add("интерфейс $iface не в UP")
            if (!isWifiStackEnabled) add("Wi-Fi стек Android не подтверждён включённым")
          }.joinToString("; ")
          "Возврат $iface в managed выполнен не полностью: $missingChecks."
        }

        val failureJournal = if (allVerified) {
          crashLogSink.markCascadeFinished()
          logger?.logNote("Каскад завершён: $iface в режиме $verifiedMode (UP, ifindex=${finalIfIndex ?: "—"}), Wi-Fi стек включён")
          null
        } else {
          val errRes = lastErrorResult
          val errCmd = errRes?.command ?: lastCommand
          val errExit = errRes?.exitCode ?: 1
          val errText = errRes?.stderr?.ifBlank { summary } ?: summary
          crashLogSink.recordPendingStep(
            buildFailureJournalLine(
              stepLabel = lastStepLabel,
              command = errCmd,
              exitCode = errExit,
              stderr = errText,
            ),
          )
          logger?.logNote("$lastStepLabel завершён с ошибкой: $summary", isError = true)
          crashLogSink.readUnfinishedJournal()
        }

        RestoreManagedResult(
          success = allVerified,
          currentMode = verifiedMode,
          currentIfIndex = finalIfIndex,
          summary = summary,
          failureJournal = failureJournal,
        )
      }

      if (result != null) return result

      val timeoutMsg = "Таймаут 6-шагового каскадного возврата в Managed Mode (35 сек). Проверьте журнал."
      crashLogSink.recordPendingStep(
        buildFailureJournalLine(
          stepLabel = lastStepLabel,
          command = lastCommand,
          exitCode = 124,
          stderr = timeoutMsg,
        ),
      )
      val journal = crashLogSink.readUnfinishedJournal()
      return RestoreManagedResult(
        success = false,
        currentMode = "unknown",
        currentIfIndex = null,
        summary = timeoutMsg,
        failureJournal = journal,
      )
    } finally {
      switchMutex.unlock()
      isSwitching.set(false)
    }
  }

  fun busyRestoreResult(): RestoreManagedResult = RestoreManagedResult(
    success = false,
    currentMode = "busy",
    currentIfIndex = null,
    summary = "Операция уже выполняется (защита от повторного параллельного запуска каскада).",
  )

  /**
   * Плавный выход из Monitor Mode без сброса драйвера:
   * 1) DOWN интерфейса и пауза 400 мс;
   * 2) `iw dev <iface> set type managed` и пауза 700 мс;
   * 3) UP с паузой 800 мс и двукратной проверкой состояния;
   * 4) мягкое включение Wi-Fi стека (`svc wifi enable` без предварительного disable).
   * Никаких `svc wifi disable`, `ip addr flush` и удаления виртуальных интерфейсов —
   * они вызывают повторную инициализацию драйвера и панику ядра (icnss/qcacld).
   */
  private suspend fun softRestoreToManaged(
    iface: String,
    iwTool: ToolLocation?,
    ipTool: ToolLocation?,
    logger: DiagnosticLogger?,
    stepLabel: String,
    onCommand: (String) -> Unit,
  ): SoftExitOutcome {
    if (iwTool?.isAvailable != true) {
      return SoftExitOutcome(false, "unknown", null, false, "iw недоступен — мягкий выход невозможен")
    }

    // 1. DOWN
    val downCmd = if (ipTool?.isAvailable == true) {
      ipTool.formatInvocation("link set dev $iface down")
    } else {
      "ifconfig $iface down"
    }
    onCommand(downCmd)
    logAndSync("Мягкий выход [2/3]: DOWN $iface ($downCmd), пауза 400 мс", logger)
    val downRes = shellExecutor.executeRoot(downCmd, timeoutMs = 4_000L)
    logger?.logAfter(downRes, stepLabel = stepLabel)
    delay(400L)

    // 2. Тип managed без перезагрузки драйвера
    val setManagedCmd = iwTool.formatInvocation("dev $iface set type managed")
    onCommand(setManagedCmd)
    logAndSync("Мягкий выход [2/3]: $setManagedCmd (драйвер не перезагружается), пауза 700 мс", logger)
    val managedRes = shellExecutor.executeRoot(setManagedCmd, timeoutMs = 4_000L)
    logger?.logAfter(managedRes, stepLabel = stepLabel)
    delay(700L)

    // 3. UP
    val upCmd = if (ipTool?.isAvailable == true) {
      ipTool.formatInvocation("link set dev $iface up")
    } else {
      "ifconfig $iface up"
    }
    onCommand(upCmd)
    logAndSync("Мягкий выход [3/3]: UP $iface ($upCmd), пауза 800 мс", logger)
    val upRes = shellExecutor.executeRoot(upCmd, timeoutMs = 4_000L)
    logger?.logAfter(upRes, stepLabel = stepLabel)
    delay(800L)

    // 4. Проверка типа и флага UP (до двух попыток с паузой 400 мс)
    var verifiedMode = "unknown"
    var isUp = false
    var ifIndex: Int? = null
    repeat(2) { attempt ->
      verifiedMode = verifyManagedAppearanceInIwDev(iface, iwTool, stepLabel, logger)
      val ipLinkCmd = if (ipTool?.isAvailable == true) {
        ipTool.formatInvocation("link show dev $iface")
      } else {
        "ifconfig $iface"
      }
      val ipLinkRes = shellExecutor.executeRoot(ipLinkCmd, timeoutMs = 3_000L)
      if (attempt == 0) logger?.logAfter(ipLinkRes, stepLabel = stepLabel)
      val sysfsProbe = shellExecutor.executeRoot(
        "echo \"OPER=$([ -r /sys/class/net/$iface/operstate ] && cat /sys/class/net/$iface/operstate 2>/dev/null)\"; " +
          "echo \"FLAGS=$([ -r /sys/class/net/$iface/flags ] && cat /sys/class/net/$iface/flags 2>/dev/null)\"; " +
          "echo \"IFIDX=$([ -r /sys/class/net/$iface/ifindex ] && cat /sys/class/net/$iface/ifindex 2>/dev/null)\"",
        timeoutMs = 2_000L,
      )
      isUp = WifiHardwareParser.evaluateInterfaceLinkStatus(
        ipLinkOutput = ipLinkRes.stdout,
        operState = extractTagValue(sysfsProbe.stdout, "OPER"),
        sysfsFlagsHex = extractTagValue(sysfsProbe.stdout, "FLAGS"),
      ).hasUpFlag
      ifIndex = extractTagValue(sysfsProbe.stdout, "IFIDX")?.toIntOrNull() ?: ifIndex
      if (verifiedMode.equals("managed", ignoreCase = true) && isUp) return@repeat
      if (attempt == 0) delay(400L)
    }

    // 5. Мягкое включение Wi-Fi стека (без disable — драйвер не перезагружается)
    val svcOn = shellExecutor.executeRoot("svc wifi enable", timeoutMs = 4_000L)
    logger?.logAfter(svcOn, summaryNote = "мягкое включение Wi-Fi стека (без disable)", stepLabel = stepLabel)
    val wifiProbe = shellExecutor.executeRoot(
      "echo \"WIFI_ON=$(settings get global wifi_on 2>/dev/null)\"; cmd wifi status 2>/dev/null | head -n 3 || true",
      timeoutMs = 2_500L,
    )
    logger?.logAfter(wifiProbe, stepLabel = stepLabel)
    val wifiEnabled = evaluateWifiStackEnabled(
      wifiProbeStdout = wifiProbe.stdout,
      svcWifiEnableSucceeded = svcOn.isSuccess,
    )

    val success = verifiedMode.equals("managed", ignoreCase = true) && isUp
    val detail = if (success) {
      "con_mode не изменялся, виртуальные интерфейсы не удалялись, адреса не сбрасывались."
    } else {
      "тип=${verifiedMode}, UP=${if (isUp) "да" else "нет"}, Wi-Fi стек=${if (wifiEnabled) "включён" else "не подтверждён"}"
    }
    return SoftExitOutcome(success, verifiedMode, ifIndex, wifiEnabled, detail)
  }

  private fun evaluateWifiStackEnabled(
    wifiProbeStdout: String,
    svcWifiEnableSucceeded: Boolean,
  ): Boolean {
    val wifiOn = extractTagValue(wifiProbeStdout, "WIFI_ON")
    val hasExplicitDisabledText = wifiProbeStdout.contains("Wi-Fi is disabled", ignoreCase = true) ||
      wifiProbeStdout.contains("Wifi is disabled", ignoreCase = true)
    if (hasExplicitDisabledText || wifiOn == "0") {
      return false
    }
    val hasExplicitEnabledText = wifiProbeStdout.contains("Wi-Fi is enabled", ignoreCase = true) ||
      wifiProbeStdout.contains("Wifi is enabled", ignoreCase = true) ||
      wifiOn == "1" || wifiOn == "2" || wifiOn == "3"
    if (hasExplicitEnabledText) {
      return true
    }
    return svcWifiEnableSucceeded && wifiProbeStdout.isBlank()
  }

  private suspend fun logAndSync(description: String, logger: DiagnosticLogger?) {
    crashLogSink.recordPendingStep(description)
    logger?.logBefore(description)
  }

  private suspend fun recordCommandError(stepLabel: String, res: ShellResult) {
    val errDetail = res.stderr.trim().ifBlank { res.stdout.trim().ifBlank { "без вывода в STDERR" } }
    crashLogSink.recordPendingStep(
      buildFailureJournalLine(
        stepLabel = stepLabel,
        command = res.command,
        exitCode = res.exitCode,
        stderr = errDetail,
      ),
    )
  }

  private fun buildFailureJournalLine(
    stepLabel: String,
    command: String,
    exitCode: Int,
    stderr: String,
  ): String = "ОШИБКА $stepLabel | Команда: $command | exit=$exitCode | STDERR: $stderr"

  private suspend fun terminateAllWirelessChildProcesses(
    iface: String,
    stepLabel: String,
    logger: DiagnosticLogger?,
  ) {
    val sigIntCmd =
      "pkill -INT -f \"tcpdump.*$iface\" 2>/dev/null || killall -INT tcpdump 2>/dev/null || true; " +
        "pkill -INT -f \"(aireplay-ng|libaireplay-ng).*$iface\" 2>/dev/null || killall -INT aireplay-ng 2>/dev/null || killall -INT libaireplay-ng.so 2>/dev/null || true; " +
        "pkill -INT -f \"(hostapd|libhostapd)\" 2>/dev/null || killall -INT hostapd 2>/dev/null || killall -INT libhostapd.so 2>/dev/null || true; " +
        "pkill -INT -f \"(wash|reaver|pixiewps|aircrack-ng|wifite)\" 2>/dev/null || true"
    val intRes = shellExecutor.executeRoot(sigIntCmd, timeoutMs = 3_000L)
    logger?.logAfter(intRes, stepLabel = stepLabel)

    // Обязательная пауза 300 мс после SIGINT
    delay(300L)

    // Проверяем оставшиеся процессы и добиваем через SIGKILL до полного отсутствия
    repeat(3) { attempt ->
      val aliveCheck = shellExecutor.executeRoot(
        "pgrep -f \"(tcpdump|aireplay-ng|libaireplay-ng|hostapd|libhostapd|wash|reaver|pixiewps|aircrack-ng|wifite).*$iface|tcpdump|aireplay-ng|libaireplay-ng|hostapd|libhostapd|wash|reaver|pixiewps|aircrack-ng|wifite\" >/dev/null 2>&1 && echo ALIVE || echo DEAD",
        timeoutMs = 1_500L,
      )
      if (!aliveCheck.stdout.contains("ALIVE")) return
      val killCmd =
        "pkill -KILL -f \"tcpdump.*$iface\" 2>/dev/null || killall -KILL tcpdump 2>/dev/null || true; " +
          "pkill -KILL -f \"(aireplay-ng|libaireplay-ng).*$iface\" 2>/dev/null || killall -KILL aireplay-ng 2>/dev/null || killall -KILL libaireplay-ng.so 2>/dev/null || true; " +
          "pkill -KILL -f \"(hostapd|libhostapd)\" 2>/dev/null || killall -KILL hostapd 2>/dev/null || killall -KILL libhostapd.so 2>/dev/null || true; " +
          "pkill -KILL -f \"(wash|reaver|pixiewps|aircrack-ng|wifite)\" 2>/dev/null || true"
      val killRes = shellExecutor.executeRoot(killCmd, timeoutMs = 2_000L)
      logger?.logAfter(killRes, summaryNote = "SIGKILL оставшихся процессов (попытка ${attempt + 1})", stepLabel = stepLabel)
      delay(200L)
    }
  }

  private suspend fun discoverAffectedWirelessInterfaces(primaryIface: String): List<String> {
    val probe = shellExecutor.executeRoot(
      "for d in /sys/class/net/*; do " +
        "[ -e \"\$d\" ] || continue; " +
        "n=\${d##*/}; " +
        "if [ -d \"\$d/wireless\" ] || [ -d \"\$d/phy80211\" ] || [ \"\$n\" = \"wlan1\" ] || [ \"\$n\" = \"p2p0\" ]; then " +
        "devp=\"\"; if [ -e \"\$d/device\" ]; then devp=\$(readlink -f \"\$d/device\" 2>/dev/null || echo \"\"); fi; " +
        "echo \"\$n|\$devp\"; fi; done",
      timeoutMs = 2_500L,
    )
    val discovered = probe.stdout.lineSequence()
      .mapNotNull { line ->
        val parts = line.split("|", limit = 2)
        val name = parts.getOrNull(0)?.trim().orEmpty()
        val devPath = parts.getOrNull(1)?.lowercase().orEmpty()
        if (name.isEmpty()) return@mapNotNull null
        if (name.startsWith("usb") || name.startsWith("rndis") || devPath.contains("/usb")) {
          return@mapNotNull null
        }
        name
      }
      .toList()

    val ordered = linkedSetOf<String>()
    // Сначала вспомогательные интерфейсы (wlan1, p2p0, swlan0 и т.д.), затем основной iface
    discovered.filter { it != primaryIface }.forEach { ordered.add(it) }
    ordered.add(primaryIface)
    return ordered.toList()
  }

  private suspend fun resolveConModeForReset(iface: String, knownPath: String?): String? {
    if (!knownPath.isNullOrBlank()) return knownPath
    val probe = shellExecutor.executeRoot(
      "for p in /sys/module/wlan/parameters/con_mode " +
        "/sys/class/net/$iface/device/driver/module/parameters/con_mode " +
        "/sys/module/qcacld*/parameters/con_mode; do " +
        "if [ -e \"\$p\" ]; then echo \"\$p\"; exit 0; fi; done",
      timeoutMs = 2_500L,
    )
    return probe.stdout.lineSequence().firstOrNull { it.trim().startsWith("/") }?.trim()
  }

  private suspend fun verifyManagedAppearanceInIwDev(
    iface: String,
    iwTool: ToolLocation?,
    stepLabel: String,
    logger: DiagnosticLogger?,
  ): String {
    if (iwTool?.isAvailable != true) return "managed"
    var lastSeenType: String? = null
    repeat(3) { attempt ->
      val iwRes = shellExecutor.executeRoot(iwTool.formatInvocation("dev"), timeoutMs = 3_000L)
      if (attempt == 0 || iwRes.stdout.contains(iface)) {
        logger?.logAfter(iwRes, stepLabel = stepLabel)
      }
      val match = WifiHardwareParser.parseIwDev(iwRes.stdout).firstOrNull { it.name == iface }
      if (match != null && !match.type.isNullOrBlank()) {
        lastSeenType = match.type
      }
      if (match != null && match.type.equals("managed", ignoreCase = true)) {
        return "managed"
      }
      if (attempt < 2) delay(250L)
    }
    return lastSeenType ?: "unknown"
  }

  private fun busyMonitorResult(previousIfIndex: Int?): ModeSwitchResult = ModeSwitchResult(
    success = false,
    isMonitorMode = false,
    reportedType = null,
    linkStatus = InterfaceLinkStatus(false, "busy", false, false),
    previousIfIndex = previousIfIndex,
    currentIfIndex = previousIfIndex,
    reason = "Переключение уже выполняется (защита от параллельного запуска).",
  )

  private fun extractTagValue(output: String, key: String): String? {
    val prefix = "$key="
    return output.lineSequence()
      .firstOrNull { it.startsWith(prefix) }
      ?.removePrefix(prefix)
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
  }
}
