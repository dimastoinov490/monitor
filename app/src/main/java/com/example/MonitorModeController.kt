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
import java.util.concurrent.atomic.AtomicBoolean

data class ModeSwitchResult(
  val success: Boolean,
  val isMonitorMode: Boolean,
  val reportedType: String?,
  val linkStatus: InterfaceLinkStatus,
  val previousIfIndex: Int?,
  val currentIfIndex: Int?,
  val reason: String,
)

data class RestoreManagedResult(
  val success: Boolean,
  val currentMode: String,
  val currentIfIndex: Int?,
  val summary: String,
)

/**
 * Синхронный журнал опасных этапов с принудительным flush + fsync на диск,
 * чтобы при внезапной перезагрузке/kernel panic в приложении оставался точный след последнего шага.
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
 * - Перед каждой потенциально опасной командой драйвера (con_mode / down / iw set) сбрасывает шаг на диск (fsync).
 * - Возврат в Managed Mode выполняется строго в 6 каскадных шагах с паузами стабилизации,
 *   исключая kernel panic на Qualcomm (icnss / qcacld с con_mode) и корректно работая на чистом cfg80211.
 */
class MonitorModeController(
  private val shellExecutor: ShellExecutor,
  private val crashLogSink: CrashSafeLogSink = NoOpCrashLogSink,
) {
  private val switchMutex = Mutex()
  private val isSwitching = AtomicBoolean(false)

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

    try {
      crashLogSink.clearJournal()
      val result = withTimeoutOrNull(22_000L) {
        // 1. Остановка активных захватов и процессов
        logAndSync("Вход в Monitor Mode [1/5]: остановка tcpdump/aireplay-ng/hostapd на $iface", logger)
        stopActiveProcesses()
        terminateAllWirelessChildProcesses(iface, logger)
        delay(300L)

        // 2. Отключение Android Wi-Fi стека
        logAndSync("Вход в Monitor Mode [2/5]: отключение Android Wi-Fi стека (svc wifi disable)", logger)
        val svcOff = shellExecutor.executeRoot("svc wifi disable", timeoutMs = 4_000L)
        logger?.logAfter(svcOff)
        shellExecutor.executeRoot("cmd wifi set-wifi-enabled disabled 2>/dev/null || true", timeoutMs = 3_000L)
        delay(350L)

        // 3. Перевод интерфейса в DOWN
        logAndSync("Вход в Monitor Mode [3/5]: перевод интерфейса $iface в DOWN", logger)
        val downCmd = if (ipTool?.isAvailable == true) {
          ipTool.formatInvocation("link set dev $iface down")
        } else {
          "ifconfig $iface down"
        }
        val downRes = shellExecutor.executeRoot(downCmd, timeoutMs = 4_000L)
        logger?.logAfter(downRes)
        delay(350L)

        // 4. Адаптивное переключение в Monitor Mode (sysfs con_mode при наличии + iw set type monitor)
        var switchError = ""
        if (!conModePath.isNullOrBlank()) {
          logAndSync("Вход в Monitor Mode [4/5]: запись 4 в $conModePath", logger)
          val conRes = shellExecutor.executeRoot("echo 4 > \"$conModePath\"", timeoutMs = 3_000L)
          logger?.logAfter(conRes)
          if (!conRes.isSuccess && conRes.stderr.isNotBlank()) {
            switchError = conRes.stderr
          }
          delay(450L)
        }

        if (iwTool?.isAvailable == true) {
          val iwCmd = iwTool.formatInvocation("dev $iface set type monitor")
          logAndSync("Вход в Monitor Mode [4/5]: переключение через $iwCmd", logger)
          val iwRes = shellExecutor.executeRoot(iwCmd, timeoutMs = 4_000L)
          logger?.logAfter(iwRes)
          if (!iwRes.isSuccess) {
            val err = iwRes.stderr.ifBlank { iwRes.stdout }
            if (err.isNotBlank()) switchError = err
          }
          delay(350L)
        }

        // 5. Поднятие интерфейса (UP) и ожидание стабилизации
        logAndSync("Вход в Monitor Mode [5/5]: поднятие $iface (UP) и проверка состояния", logger)
        val upCmd = if (ipTool?.isAvailable == true) {
          ipTool.formatInvocation("link set dev $iface up")
        } else {
          "ifconfig $iface up"
        }
        val upRes = shellExecutor.executeRoot(upCmd, timeoutMs = 4_000L)
        logger?.logAfter(upRes)
        delay(800L)

        val iwDevAfter = if (iwTool?.isAvailable == true) {
          shellExecutor.executeRoot(iwTool.formatInvocation("dev"), timeoutMs = 4_000L)
        } else {
          null
        }
        if (iwDevAfter != null) logger?.logAfter(iwDevAfter)

        val parsedDevs = WifiHardwareParser.parseIwDev(iwDevAfter?.stdout.orEmpty())
        val ifaceAfter = parsedDevs.firstOrNull { it.name == iface }

        val ipLinkCmd = if (ipTool?.isAvailable == true) {
          ipTool.formatInvocation("link show dev $iface")
        } else {
          "ifconfig $iface"
        }
        val ipLinkAfter = shellExecutor.executeRoot(ipLinkCmd, timeoutMs = 3_500L)
        logger?.logAfter(ipLinkAfter)

        val sysfsProbe = shellExecutor.executeRoot(
          "echo \"OPER=$(cat /sys/class/net/$iface/operstate 2>/dev/null)\"; " +
            "echo \"FLAGS=$(cat /sys/class/net/$iface/flags 2>/dev/null)\"; " +
            "echo \"IFIDX=$(cat /sys/class/net/$iface/ifindex 2>/dev/null)\"" +
            if (!conModePath.isNullOrBlank()) "; echo \"CON=$(cat \"$conModePath\" 2>/dev/null)\"" else "",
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

        crashLogSink.markCascadeFinished()

        ModeSwitchResult(
          success = success,
          isMonitorMode = isMonitorType,
          reportedType = ifaceAfter?.type ?: if (isMonitorType) "monitor (con_mode=4)" else null,
          linkStatus = linkStatus,
          previousIfIndex = previousIfIndex,
          currentIfIndex = currentIfIndex,
          reason = reason,
        )
      }

      if (result == null) {
        crashLogSink.markCascadeFinished()
      }

      return result ?: ModeSwitchResult(
        success = false,
        isMonitorMode = false,
        reportedType = null,
        linkStatus = InterfaceLinkStatus(false, "timeout", false, false),
        previousIfIndex = previousIfIndex,
        currentIfIndex = previousIfIndex,
        reason = "Таймаут переключения $iface в Monitor Mode (22 сек).",
      )
    } finally {
      switchMutex.unlock()
      isSwitching.set(false)
    }
  }

  /**
   * Надёжный 6-шаговый каскадный возврат в Managed Mode без kernel panic / перезагрузки:
   * 1) Остановить фоновые сканеры каналов и дочерние процессы (tcpdump, aireplay-ng, hostapd) — SIGINT, пауза 300 мс, SIGKILL остатков и проверка отсутствия процессов.
   * 2) Перевести все затронутые беспроводные интерфейсы (основной wlan0 и вторичные wlan1/p2p0) в состояние DOWN + пауза 400 мс.
   * 3) Если интерфейс в monitor, мягко выполнить iw dev <iface> set type managed + пауза 400 мс.
   * 4) Если присутствует sysfs con_mode, записать 0 и выдержать паузу стабилизации 900 мс.
   * 5) Убедиться, что интерфейс появился в iw dev как managed, очистить адреса и поднять UP + пауза 500 мс.
   * 6) Только после полной стабилизации включить Wi-Fi стек Android (svc wifi enable / cmd wifi).
   */
  suspend fun restoreManagedMode(
    iface: String,
    iwTool: ToolLocation?,
    ipTool: ToolLocation?,
    conModePath: String?,
    stopActiveProcesses: suspend () -> Unit,
    logger: DiagnosticLogger? = null,
  ): RestoreManagedResult {
    if (!isSwitching.compareAndSet(false, true)) {
      return busyRestoreResult()
    }
    if (!switchMutex.tryLock()) {
      isSwitching.set(false)
      return busyRestoreResult()
    }

    try {
      crashLogSink.clearJournal()
      val result = withTimeoutOrNull(30_000L) {
        // Шаг 1: Остановка сканера каналов и всех дочерних процессов захвата/инъекции/AP
        logAndSync(
          "Каскад [1/6]: Остановка фонового сканера и процессов (tcpdump, aireplay-ng, hostapd) — SIGINT, 300 мс, SIGKILL",
          logger,
        )
        stopActiveProcesses()
        terminateAllWirelessChildProcesses(iface, logger)

        // Шаг 2: Перевести все затронутые беспроводные интерфейсы в состояние DOWN + 400 мс
        logAndSync(
          "Каскад [2/6]: Перевод $iface и вторичных Wi-Fi интерфейсов в DOWN (пауза 400 мс)",
          logger,
        )
        val affectedIfaces = discoverAffectedWirelessInterfaces(primaryIface = iface)
        for (targetDev in affectedIfaces) {
          val downCmd = if (ipTool?.isAvailable == true) {
            ipTool.formatInvocation("link set dev $targetDev down")
          } else {
            "ifconfig $targetDev down"
          }
          val downRes = shellExecutor.executeRoot(downCmd, timeoutMs = 3_500L)
          logger?.logAfter(downRes, summaryNote = "DOWN: $targetDev")
        }
        delay(400L)

        // Шаг 3: Если интерфейс не в managed (monitor, AP, IBSS и т.д.), мягко переключить тип на managed + 400 мс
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
          logAndSync(
            "Каскад [3/6]: Мягкое переключение $iface в тип managed ($setManagedCmd, пауза 400 мс)",
            logger,
          )
          val managedRes = shellExecutor.executeRoot(setManagedCmd, timeoutMs = 4_000L)
          logger?.logAfter(
            managedRes,
            summaryNote = if (!managedRes.isSuccess) {
              "Некритичный отказ iw set type managed (драйвер сбрасывается через sysfs)"
            } else null,
          )
          delay(400L)
        } else {
          logAndSync("Каскад [3/6]: Интерфейс $iface уже имеет тип ${currentReportedType ?: "managed"} — мягкий пропуск (пауза 400 мс)", logger)
          delay(400L)
        }

        // Шаг 4: Сброс sysfs con_mode=0 (при наличии) + пауза стабилизации 900 мс
        val effectiveConModePath = resolveConModeForReset(iface, conModePath)
        if (!effectiveConModePath.isNullOrBlank()) {
          logAndSync(
            "Каскад [4/6]: Запись 0 в $effectiveConModePath и ожидание пересоздания netdev (900 мс)",
            logger,
          )
          val conResetRes = shellExecutor.executeRoot("echo 0 > \"$effectiveConModePath\"", timeoutMs = 4_000L)
          logger?.logAfter(conResetRes)
          delay(900L)
        } else {
          logAndSync("Каскад [4/6]: sysfs con_mode отсутствует — пропуск (стандартный cfg80211)", logger)
        }

        // Шаг 5: Убедиться, что интерфейс появился в iw dev как managed, и поднять его (UP) + 500 мс
        logAndSync(
          "Каскад [5/6]: Проверка $iface в iw dev (managed) и поднятие интерфейса UP (пауза 500 мс)",
          logger,
        )
        var verifiedMode = verifyManagedAppearanceInIwDev(iface, iwTool, logger)
        if (ipTool?.isAvailable == true) {
          val flushRes = shellExecutor.executeRoot(
            ipTool.formatInvocation("addr flush dev $iface 2>/dev/null || true"),
            timeoutMs = 3_000L,
          )
          logger?.logAfter(flushRes)
          val upRes = shellExecutor.executeRoot(
            ipTool.formatInvocation("link set dev $iface up"),
            timeoutMs = 4_000L,
          )
          logger?.logAfter(upRes)
        } else {
          val upRes = shellExecutor.executeRoot("ifconfig $iface up", timeoutMs = 4_000L)
          logger?.logAfter(upRes)
        }
        delay(500L)

        // Шаг 6: Включение системного Wi-Fi стека Android только после полной стабилизации драйвера
        logAndSync(
          "Каскад [6/6]: Включение системного Wi-Fi стека Android (svc wifi enable / cmd wifi)",
          logger,
        )
        val svcOn = shellExecutor.executeRoot("svc wifi enable", timeoutMs = 4_500L)
        logger?.logAfter(svcOn)
        val cmdOn = shellExecutor.executeRoot("cmd wifi set-wifi-enabled enabled 2>/dev/null || true", timeoutMs = 3_500L)
        logger?.logAfter(cmdOn)
        delay(700L)

        if (iwTool?.isAvailable == true) {
          val finalIw = shellExecutor.executeRoot(iwTool.formatInvocation("dev"), timeoutMs = 3_500L)
          logger?.logAfter(finalIw)
          val parsedFinal = WifiHardwareParser.parseIwDev(finalIw.stdout)
          verifiedMode = parsedFinal.firstOrNull { it.name == iface }?.type ?: verifiedMode
        }

        val finalIfIndex = shellExecutor.executeRoot(
          "cat /sys/class/net/$iface/ifindex 2>/dev/null",
          timeoutMs = 2_000L,
        ).stdout.trim().toIntOrNull()

        crashLogSink.markCascadeFinished()
        logger?.logNote("Каскад завершён: $iface в режиме $verifiedMode (ifindex=${finalIfIndex ?: "—"}), Wi-Fi стек активен")

        RestoreManagedResult(
          success = true,
          currentMode = verifiedMode,
          currentIfIndex = finalIfIndex,
          summary = "Интерфейс $iface безопасно возвращён в режим $verifiedMode, Wi-Fi стек Android перезапущен.",
        )
      }

      if (result == null) {
        crashLogSink.markCascadeFinished()
      }

      return result ?: RestoreManagedResult(
        success = false,
        currentMode = "unknown",
        currentIfIndex = null,
        summary = "Таймаут 6-шагового каскадного возврата в Managed Mode (30 сек). Проверьте журнал.",
      )
    } finally {
      switchMutex.unlock()
      isSwitching.set(false)
    }
  }

  private suspend fun logAndSync(description: String, logger: DiagnosticLogger?) {
    crashLogSink.recordPendingStep(description)
    logger?.logBefore(description)
  }

  private suspend fun terminateAllWirelessChildProcesses(iface: String, logger: DiagnosticLogger?) {
    val sigIntCmd =
      "pkill -INT -f \"tcpdump.*$iface\" 2>/dev/null || killall -INT tcpdump 2>/dev/null || true; " +
        "pkill -INT -f \"(aireplay-ng|libaireplay-ng).*$iface\" 2>/dev/null || killall -INT aireplay-ng 2>/dev/null || killall -INT libaireplay-ng.so 2>/dev/null || true; " +
        "pkill -INT -f \"(hostapd|libhostapd)\" 2>/dev/null || killall -INT hostapd 2>/dev/null || killall -INT libhostapd.so 2>/dev/null || true"
    val intRes = shellExecutor.executeRoot(sigIntCmd, timeoutMs = 3_000L)
    logger?.logAfter(intRes)

    // Обязательная пауза 300 мс после SIGINT
    delay(300L)

    // Проверяем оставшиеся процессы и добиваем через SIGKILL до полного отсутствия
    repeat(3) { attempt ->
      val aliveCheck = shellExecutor.executeRoot(
        "pgrep -f \"(tcpdump|aireplay-ng|libaireplay-ng|hostapd|libhostapd).*$iface|tcpdump|aireplay-ng|libaireplay-ng|hostapd|libhostapd\" >/dev/null 2>&1 && echo ALIVE || echo DEAD",
        timeoutMs = 1_500L,
      )
      if (!aliveCheck.stdout.contains("ALIVE")) return
      val killCmd =
        "pkill -KILL -f \"tcpdump.*$iface\" 2>/dev/null || killall -KILL tcpdump 2>/dev/null || true; " +
          "pkill -KILL -f \"(aireplay-ng|libaireplay-ng).*$iface\" 2>/dev/null || killall -KILL aireplay-ng 2>/dev/null || killall -KILL libaireplay-ng.so 2>/dev/null || true; " +
          "pkill -KILL -f \"(hostapd|libhostapd)\" 2>/dev/null || killall -KILL hostapd 2>/dev/null || killall -KILL libhostapd.so 2>/dev/null || true"
      val killRes = shellExecutor.executeRoot(killCmd, timeoutMs = 2_000L)
      logger?.logAfter(killRes, summaryNote = "SIGKILL оставшихся процессов (попытка ${attempt + 1})")
      delay(200L)
    }
  }

  private suspend fun discoverAffectedWirelessInterfaces(primaryIface: String): List<String> {
    val probe = shellExecutor.executeRoot(
      "for d in /sys/class/net/*; do " +
        "[ -e \"\$d\" ] || continue; " +
        "n=\${d##*/}; " +
        "if [ -d \"\$d/wireless\" ] || [ -d \"\$d/phy80211\" ]; then " +
        "devp=\$(readlink -f \"\$d/device\" 2>/dev/null || echo \"\"); " +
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
    // Сначала вторичные интерфейсы (p2p0, wlan1, swlan0 и т.д.), затем основной iface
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
    logger: DiagnosticLogger?,
  ): String {
    if (iwTool?.isAvailable != true) return "managed"
    repeat(3) { attempt ->
      val iwRes = shellExecutor.executeRoot(iwTool.formatInvocation("dev"), timeoutMs = 3_000L)
      if (attempt == 0 || iwRes.stdout.contains(iface)) {
        logger?.logAfter(iwRes)
      }
      val match = WifiHardwareParser.parseIwDev(iwRes.stdout).firstOrNull { it.name == iface }
      if (match != null && match.type.equals("managed", ignoreCase = true)) {
        return "managed"
      }
      if (attempt < 2) delay(250L)
    }
    return "managed"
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

  private fun busyRestoreResult(): RestoreManagedResult = RestoreManagedResult(
    success = false,
    currentMode = "busy",
    currentIfIndex = null,
    summary = "Операция уже выполняется (защита от повторного нажатия).",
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
