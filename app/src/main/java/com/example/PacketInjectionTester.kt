package com.example

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

enum class InjectionStatus {
  WORKING,
  NOT_FOUND,
  BLOCKED_BY_DRIVER,
  NOT_IN_MONITOR,
  TIMEOUT_OR_ERROR,
}

data class InjectionTestResult(
  val status: InjectionStatus,
  val summary: String,
  val rawOutput: String,
  val binarySource: String?,
  val binaryPath: String?,
)

/**
 * Тестировщик инъекции пакетов (aireplay-ng --test <iface>):
 * - находит бинарник через AireplayManager (nativeLibraryDir -> filesDir/bin -> system/Termux/NetHunter);
 * - предварительно фиксирует канал (если указан iw);
 * - выполняет тест с жёстким таймаутом 8–10 секунд и обязательным завершением процесса;
 * - различает рабочую инъекцию [SUCCESS], блокировку драйвером/прошивкой [PARTIAL] и отсутствие бинарника [PARTIAL].
 */
class PacketInjectionTester(
  private val shellExecutor: ShellExecutor,
  private val aireplayResolver: BinaryExtractor,
) {

  suspend fun resolveBinary(): AireplayResolution =
    aireplayResolver.resolveAireplay(shellExecutor)

  suspend fun runInjectionTest(
    iface: String,
    isMonitorMode: Boolean,
    iwTool: ToolLocation?,
    targetChannel: Int = 6,
    logger: DiagnosticLogger? = null,
  ): InjectionTestResult {
    logger?.logBefore("Поиск бинарника aireplay-ng (nativeLibraryDir -> filesDir/bin -> система)")
    val resolution = resolveBinary()
    val binary = resolution.toolLocation
    if (binary == null || !binary.isAvailable) {
      logger?.logNote(resolution.detailMessage)
      return InjectionTestResult(
        status = InjectionStatus.NOT_FOUND,
        summary = resolution.detailMessage,
        rawOutput = "",
        binarySource = null,
        binaryPath = null,
      )
    }

    logger?.logNote("Найден aireplay-ng (${binary.sourceLabel}): ${binary.path}")

    val missingLib = binary.missingSharedLib
    if (!missingLib.isNullOrBlank()) {
      val msg = BinaryRunner.formatLinkerFailureMessage(
        binaryName = "aireplay-ng",
        output = "CANNOT LINK EXECUTABLE: library \"$missingLib\" not found",
      )
      logger?.logNote(msg, isError = true)
      return InjectionTestResult(
        status = InjectionStatus.TIMEOUT_OR_ERROR,
        summary = msg,
        rawOutput = msg,
        binarySource = binary.sourceLabel,
        binaryPath = binary.path,
      )
    }

    if (!isMonitorMode) {
      val msg = "Невозможно проверить инъекцию: интерфейс $iface не находится в Monitor Mode."
      logger?.logNote(msg, isError = true)
      return InjectionTestResult(
        status = InjectionStatus.NOT_IN_MONITOR,
        summary = msg,
        rawOutput = "",
        binarySource = binary.sourceLabel,
        binaryPath = binary.path,
      )
    }

    // Предварительно фиксируем канал, если доступен iw
    if (iwTool?.isAvailable == true) {
      val chCmd = iwTool.formatInvocation("dev $iface set channel $targetChannel")
      logger?.logBefore("Фиксация канала $targetChannel перед тестом инъекции ($chCmd)")
      val chRes = shellExecutor.executeRoot(chCmd, timeoutMs = 2_000L)
      logger?.logAfter(chRes)
      delay(200L)
    }

    val cmd = "timeout 8 ${binary.formatInvocation("--test $iface")}"
    logger?.logBefore("Запуск теста инъекции (${binary.sourceLabel}, таймаут 8-10 сек): $cmd")

    return try {
      val res = withTimeoutOrNull(10_000L) {
        shellExecutor.executeRoot(cmd, timeoutMs = 9_500L)
      }

      if (res == null || res.timedOut) {
        val msg = "Таймаут теста инъекции aireplay-ng (10 сек) на $iface — процесс принудительно завершён."
        logger?.logNote(msg, isError = true)
        InjectionTestResult(
          status = InjectionStatus.TIMEOUT_OR_ERROR,
          summary = msg,
          rawOutput = res?.stderr.orEmpty(),
          binarySource = binary.sourceLabel,
          binaryPath = binary.path,
        )
      } else {
        logger?.logAfter(res)
        val combinedOutput = listOf(res.stdout, res.stderr)
          .filter { it.isNotBlank() }
          .joinToString("\n")

        if (BinaryRunner.hasLinkerFailure(combinedOutput)) {
          val linkerMsg = BinaryRunner.formatLinkerFailureMessage("aireplay-ng", combinedOutput)
          logger?.logNote(linkerMsg, isError = true)
          InjectionTestResult(
            status = InjectionStatus.TIMEOUT_OR_ERROR,
            summary = linkerMsg,
            rawOutput = combinedOutput,
            binarySource = binary.sourceLabel,
            binaryPath = binary.path,
          )
        } else {
          val parsed = WifiHardwareParser.parseAireplayTest(combinedOutput)
          val status = when {
            parsed.injectionWorking -> InjectionStatus.WORKING
            parsed.driverOrFirmwareBlocked -> InjectionStatus.BLOCKED_BY_DRIVER
            else -> InjectionStatus.BLOCKED_BY_DRIVER
          }
          InjectionTestResult(
            status = status,
            summary = parsed.summary,
            rawOutput = combinedOutput,
            binarySource = binary.sourceLabel,
            binaryPath = binary.path,
          )
        }
      }
    } finally {
      // Обязательная очистка процесса aireplay-ng / libaireplay-ng.so после теста
      shellExecutor.executeRoot(
        "pkill -INT -f \"(aireplay-ng|libaireplay-ng).*$iface\" 2>/dev/null || " +
          "killall -INT aireplay-ng 2>/dev/null || killall -INT libaireplay-ng.so 2>/dev/null || true; " +
          "pkill -KILL -f \"(aireplay-ng|libaireplay-ng).*$iface\" 2>/dev/null || true",
        timeoutMs = 2_000L,
      )
    }
  }
}
