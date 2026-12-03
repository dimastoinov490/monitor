package com.example

import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull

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
 * Контроллер безопасного переключения между Managed и Monitor Mode.
 * Защищён Mutex от повторных/параллельных вызовов, использует таймауты на каждом шаге
 * и выполняет подробное логирование ДО и ПОСЛЕ каждого действия.
 */
class ModeController(
  private val shellExecutor: ShellExecutor,
) {
  private val switchMutex = Mutex()

  val isSwitchInProgress: Boolean
    get() = switchMutex.isLocked

  suspend fun enterMonitorMode(
    iface: String,
    iwTool: ToolLocation?,
    ipTool: ToolLocation?,
    conModePath: String?,
    previousIfIndex: Int?,
    stopActiveProcesses: suspend () -> Unit,
    logger: DiagnosticLogger? = null,
  ): ModeSwitchResult {
    if (!switchMutex.tryLock()) {
      return ModeSwitchResult(
        success = false,
        isMonitorMode = false,
        reportedType = null,
        linkStatus = InterfaceLinkStatus(false, "busy", false, false),
        previousIfIndex = previousIfIndex,
        currentIfIndex = previousIfIndex,
        reason = "Переключение уже выполняется (защита от параллельного запуска).",
      )
    }

    try {
      val result = withTimeoutOrNull(22_000L) {
        // 1. Останавливаем активные захваты/тесты и ждём их завершения
        logger?.logBefore("Остановка активных процессов захвата/инъекции (tcpdump, aireplay-ng) на $iface")
        stopActiveProcesses()
        killCaptureAndInjectionProcesses(iface, logger)
        delay(300L)

        // 2. Отключаем системный Wi-Fi стек Android
        logger?.logBefore("Отключение системного Wi-Fi стека (svc wifi disable / cmd wifi)")
        val svcOff = shellExecutor.executeRoot("svc wifi disable", timeoutMs = 4_000L)
        logger?.logAfter(svcOff)
        shellExecutor.executeRoot("cmd wifi set-wifi-enabled disabled 2>/dev/null || true", timeoutMs = 3_000L)
        delay(350L)

        // 3. Опускаем интерфейс (DOWN) по имени (ifindex может измениться при смене режима)
        logger?.logBefore("Перевод интерфейса $iface в состояние DOWN")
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
          logger?.logBefore("Запись режима 4 в sysfs-параметр $conModePath")
          val conRes = shellExecutor.executeRoot("echo 4 > \"$conModePath\"", timeoutMs = 3_000L)
          logger?.logAfter(conRes)
          if (!conRes.isSuccess && conRes.stderr.isNotBlank()) {
            switchError = conRes.stderr
          }
          delay(350L)
        }

        if (iwTool?.isAvailable == true) {
          val iwCmd = iwTool.formatInvocation("dev $iface set type monitor")
          logger?.logBefore("Переключение типа интерфейса через $iwCmd")
          val iwRes = shellExecutor.executeRoot(iwCmd, timeoutMs = 4_000L)
          logger?.logAfter(iwRes)
          if (!iwRes.isSuccess) {
            val err = iwRes.stderr.ifBlank { iwRes.stdout }
            if (err.isNotBlank()) switchError = err
          }
          delay(350L)
        }

        // 5. Поднимаем интерфейс (UP) и даём драйверу стабилизироваться
        logger?.logBefore("Поднятие интерфейса $iface (UP) и ожидание стабилизации")
        val upCmd = if (ipTool?.isAvailable == true) {
          ipTool.formatInvocation("link set dev $iface up")
        } else {
          "ifconfig $iface up"
        }
        val upRes = shellExecutor.executeRoot(upCmd, timeoutMs = 4_000L)
        logger?.logAfter(upRes)
        delay(800L)

        // 6. Повторное чтение состояния строго по имени интерфейса (учитываем смену ifindex на icnss/whyred)
        logger?.logBefore("Проверка фактического типа, флага UP, ifindex и operstate для $iface")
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
    }
  }

  /**
   * Безопасный каскадный возврат в Managed Mode без выключения/перезагрузки телефона:
   * 1) Остановка активного захвата/тестов (tcpdump, aireplay-ng) и ожидание завершения.
   * 2) Перевод интерфейса в DOWN.
   * 3) Возврат типа в managed и сброс sysfs-параметра драйвера (например, con_mode=0).
   * 4) Пауза, сброс адресов и перезапуск Wi-Fi стека Android (svc wifi enable / cmd wifi).
   */
  suspend fun restoreManagedMode(
    iface: String,
    iwTool: ToolLocation?,
    ipTool: ToolLocation?,
    conModePath: String?,
    stopActiveProcesses: suspend () -> Unit,
    logger: DiagnosticLogger? = null,
  ): RestoreManagedResult {
    if (!switchMutex.tryLock()) {
      return RestoreManagedResult(
        success = false,
        currentMode = "busy",
        currentIfIndex = null,
        summary = "Операция уже выполняется (защита от параллельного запуска).",
      )
    }

    try {
      val result = withTimeoutOrNull(25_000L) {
        // Шаг 1: Остановка активного захвата/тестов и ожидание завершения
        logger?.logBefore("Каскад [1/4]: Остановка активных процессов захвата и тестов (tcpdump, aireplay-ng) на $iface")
        stopActiveProcesses()
        killCaptureAndInjectionProcesses(iface, logger)
        delay(400L)

        // Шаг 2: Опустить интерфейс
        logger?.logBefore("Каскад [2/4]: Перевод интерфейса $iface в состояние DOWN")
        val downCmd = if (ipTool?.isAvailable == true) {
          ipTool.formatInvocation("link set dev $iface down")
        } else {
          "ifconfig $iface down"
        }
        val downRes = shellExecutor.executeRoot(downCmd, timeoutMs = 4_000L)
        logger?.logAfter(downRes)
        delay(400L)

        // Шаг 3: Перевести тип в managed и вернуть параметр драйвера в обычный режим (0)
        logger?.logBefore("Каскад [3/4]: Перевод $iface в тип managed и сброс параметра драйвера (${conModePath ?: "не используется"})")
        if (iwTool?.isAvailable == true) {
          val managedRes = shellExecutor.executeRoot(
            iwTool.formatInvocation("dev $iface set type managed"),
            timeoutMs = 4_000L,
          )
          logger?.logAfter(managedRes)
          delay(350L)
        }
        if (!conModePath.isNullOrBlank()) {
          val conResetRes = shellExecutor.executeRoot("echo 0 > \"$conModePath\"", timeoutMs = 3_000L)
          logger?.logAfter(conResetRes)
          delay(450L)
        } else {
          // Если конкретный путь не передан, проверяем стандартный путь адаптивно
          val probeCon = shellExecutor.executeRoot(
            "[ -e /sys/module/wlan/parameters/con_mode ] && echo 0 > /sys/module/wlan/parameters/con_mode && echo RESET || echo SKIP",
            timeoutMs = 3_000L,
          )
          logger?.logAfter(probeCon)
          delay(350L)
        }

        // Шаг 4: Очистка, поднятие интерфейса и перезапуск сетевого/Wi-Fi стека Android
        logger?.logBefore("Каскад [4/4]: Сброс адресов $iface, поднятие интерфейса и перезапуск Wi-Fi стека (svc wifi / cmd wifi)")
        if (ipTool?.isAvailable == true) {
          val flushRes = shellExecutor.executeRoot(
            ipTool.formatInvocation("addr flush dev $iface 2>/dev/null || true"),
            timeoutMs = 3_000L,
          )
          logger?.logAfter(flushRes)
          val upRes = shellExecutor.executeRoot(ipTool.formatInvocation("link set dev $iface up"), timeoutMs = 4_000L)
          logger?.logAfter(upRes)
        } else {
          val upRes = shellExecutor.executeRoot("ifconfig $iface up", timeoutMs = 4_000L)
          logger?.logAfter(upRes)
        }
        delay(450L)

        val svcOff = shellExecutor.executeRoot("svc wifi disable", timeoutMs = 4_000L)
        logger?.logAfter(svcOff)
        delay(600L)
        val svcOn = shellExecutor.executeRoot("svc wifi enable", timeoutMs = 4_000L)
        logger?.logAfter(svcOn)
        shellExecutor.executeRoot("cmd wifi set-wifi-enabled enabled 2>/dev/null || true", timeoutMs = 3_500L)
        delay(750L)

        // Финальная проверка режима и актуального ifindex
        val iwDevAfter = if (iwTool?.isAvailable == true) {
          shellExecutor.executeRoot(iwTool.formatInvocation("dev"), timeoutMs = 4_000L)
        } else {
          null
        }
        val parsedAfter = WifiHardwareParser.parseIwDev(iwDevAfter?.stdout.orEmpty())
        val currentMode = parsedAfter.firstOrNull { it.name == iface }?.type ?: "managed"
        val ifIndexAfter = shellExecutor.executeRoot(
          "cat /sys/class/net/$iface/ifindex 2>/dev/null",
          timeoutMs = 2_000L,
        ).stdout.trim().toIntOrNull()

        logger?.logNote("Возврат завершён: $iface в режиме $currentMode (ifindex=${ifIndexAfter ?: "—"})")

        RestoreManagedResult(
          success = true,
          currentMode = currentMode,
          currentIfIndex = ifIndexAfter,
          summary = "Интерфейс $iface возвращён в режим $currentMode, Wi-Fi стек Android перезапущен.",
        )
      }

      return result ?: RestoreManagedResult(
        success = false,
        currentMode = "unknown",
        currentIfIndex = null,
        summary = "Таймаут каскадного возврата в Managed Mode (25 сек). Проверьте журнал команд.",
      )
    } finally {
      switchMutex.unlock()
    }
  }

  private suspend fun killCaptureAndInjectionProcesses(iface: String, logger: DiagnosticLogger?) {
    val killCmd =
      "pkill -INT -f \"tcpdump.*$iface\" 2>/dev/null || killall -INT tcpdump 2>/dev/null || true; " +
        "pkill -INT -f \"aireplay-ng.*$iface\" 2>/dev/null || killall -INT aireplay-ng 2>/dev/null || true"
    val res = shellExecutor.executeRoot(killCmd, timeoutMs = 3_000L)
    logger?.logAfter(res)

    // Ожидаем мягкого завершения процессов до 900 мс, затем принудительный SIGKILL при необходимости
    repeat(3) {
      val aliveCheck = shellExecutor.executeRoot(
        "pgrep -f \"(tcpdump|aireplay-ng).*$iface\" >/dev/null 2>&1 && echo ALIVE || echo DEAD",
        timeoutMs = 1_500L,
      )
      if (!aliveCheck.stdout.contains("ALIVE")) return
      delay(300L)
    }

    shellExecutor.executeRoot(
      "pkill -KILL -f \"(tcpdump|aireplay-ng).*$iface\" 2>/dev/null || true",
      timeoutMs = 2_000L,
    )
  }

  private fun extractTagValue(output: String, key: String): String? {
    val prefix = "$key="
    return output.lineSequence()
      .firstOrNull { it.startsWith(prefix) }
      ?.removePrefix(prefix)
      ?.trim()
      ?.takeIf { it.isNotEmpty() }
  }
}
