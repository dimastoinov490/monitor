package com.example

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

enum class InjectionStatus {
  WORKING,
  NOT_FOUND,
  LAUNCH_ERROR,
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
  val exitCode: Int? = null,
)

/**
 * Тестировщик инъекции пакетов (aireplay-ng --test <iface>):
 * - находит бинарник через AireplayManager (nativeLibraryDir -> filesDir/bin -> system/Termux/NetHunter);
 * - предварительно фиксирует канал (если указан iw);
 * - выполняет тест через `export LD_LIBRARY_PATH=... && timeout 8 "<path>" --test "<iface>"`;
 * - отличает ошибки запуска утилиты (exit=127, linker, No such file, Permission denied) от реальной блокировки инъекции чипом/прошивкой.
 */
class PacketInjectionTester(
  private val shellExecutor: ShellExecutor,
  private val aireplayResolver: BinaryExtractor,
) {

  companion object {
    private const val STEP_LABEL = "5. Тест инъекции (aireplay-ng)"
  }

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
      val linkerMsg = BinaryRunner.formatLinkerFailureMessage(
        binaryName = "aireplay-ng",
        output = "CANNOT LINK EXECUTABLE: library \"$missingLib\" not found",
      )
      val msg = "Ошибка запуска утилиты (библиотека не найдена): $linkerMsg"
      logger?.logNote(msg, isError = true)
      return InjectionTestResult(
        status = InjectionStatus.LAUNCH_ERROR,
        summary = msg,
        rawOutput = linkerMsg,
        binarySource = binary.sourceLabel,
        binaryPath = binary.path,
        exitCode = 127,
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
      logger?.logAfter(chRes, stepLabel = STEP_LABEL)
      delay(200L)
    }

    val cmd = binary.formatInvocation("--test \"$iface\"", timeoutSeconds = 8)
    logger?.logBefore("Запуск теста инъекции (${binary.sourceLabel}, таймаут 8-10 сек): $cmd")

    return try {
      val res = withTimeoutOrNull(10_000L) {
        shellExecutor.executeRoot(cmd, timeoutMs = 9_500L)
      }

      if (res == null || res.timedOut) {
        if (res != null) {
          logger?.logAfter(res, stepLabel = STEP_LABEL)
        }
        val stderrText = res?.stderr?.trim().orEmpty()
        val msg = buildString {
          append("Таймаут теста инъекции aireplay-ng (10 сек) на $iface (exit=${res?.exitCode ?: 124})")
          if (stderrText.isNotEmpty()) append(" · STDERR: $stderrText")
        }
        logger?.logNote(msg, isError = true)
        InjectionTestResult(
          status = InjectionStatus.TIMEOUT_OR_ERROR,
          summary = msg,
          rawOutput = listOfNotNull(
            res?.stdout?.takeIf { it.isNotBlank() },
            res?.stderr?.takeIf { it.isNotBlank() },
          ).joinToString("\n"),
          binarySource = binary.sourceLabel,
          binaryPath = binary.path,
          exitCode = res?.exitCode ?: 124,
        )
      } else {
        logger?.logAfter(res, stepLabel = STEP_LABEL)
        val combinedOutput = listOf(res.stdout, res.stderr)
          .filter { it.isNotBlank() }
          .joinToString("\n")

        if (isUtilityLaunchFailure(res, combinedOutput)) {
          val errSummary = formatLaunchFailureSummary(res, combinedOutput)
          logger?.logNote(errSummary, isError = true)
          InjectionTestResult(
            status = InjectionStatus.LAUNCH_ERROR,
            summary = errSummary,
            rawOutput = combinedOutput,
            binarySource = binary.sourceLabel,
            binaryPath = binary.path,
            exitCode = res.exitCode,
          )
        } else {
          val parsed = WifiHardwareParser.parseAireplayTest(combinedOutput)
          when {
            parsed.injectionWorking -> InjectionTestResult(
              status = InjectionStatus.WORKING,
              summary = parsed.summary,
              rawOutput = combinedOutput,
              binarySource = binary.sourceLabel,
              binaryPath = binary.path,
              exitCode = res.exitCode,
            )
            parsed.driverOrFirmwareBlocked -> InjectionTestResult(
              status = InjectionStatus.BLOCKED_BY_DRIVER,
              summary = parsed.summary,
              rawOutput = combinedOutput,
              binarySource = binary.sourceLabel,
              binaryPath = binary.path,
              exitCode = res.exitCode,
            )
            res.exitCode != 0 -> {
              val errSummary = formatLaunchFailureSummary(res, combinedOutput)
              logger?.logNote(errSummary, isError = true)
              InjectionTestResult(
                status = InjectionStatus.LAUNCH_ERROR,
                summary = errSummary,
                rawOutput = combinedOutput,
                binarySource = binary.sourceLabel,
                binaryPath = binary.path,
                exitCode = res.exitCode,
              )
            }
            else -> InjectionTestResult(
              status = InjectionStatus.TIMEOUT_OR_ERROR,
              summary = "Утилита aireplay-ng завершилась без подтверждения инъекции (exit=${res.exitCode}): ${parsed.summary}",
              rawOutput = combinedOutput,
              binarySource = binary.sourceLabel,
              binaryPath = binary.path,
              exitCode = res.exitCode,
            )
          }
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

  private fun isUtilityLaunchFailure(res: ShellResult, combinedOutput: String): Boolean {
    if (res.exitCode == 126 || res.exitCode == 127) return true
    if (BinaryRunner.hasLinkerFailure(combinedOutput)) return true

    val hasAireplayDiagnosticOutput =
      combinedOutput.contains("Trying broadcast probe", ignoreCase = true) ||
        combinedOutput.contains("Injection is working!", ignoreCase = true) ||
        combinedOutput.contains("ARP linktype", ignoreCase = true) ||
        combinedOutput.contains("SIOCSIWMODE", ignoreCase = true) ||
        Regex("""\b\d+/30\b""").containsMatchIn(combinedOutput)

    if (hasAireplayDiagnosticOutput) return false

    val errText = listOf(res.stderr, res.stdout).joinToString("\n")
    return errText.contains("No such file or directory", ignoreCase = true) ||
      errText.contains("Permission denied", ignoreCase = true) ||
      errText.contains("Exec format error", ignoreCase = true) ||
      errText.contains("can't execute", ignoreCase = true) ||
      errText.contains("not executable", ignoreCase = true) ||
      errText.contains("env: exec", ignoreCase = true) ||
      Regex("""(?:^|:)\s*not found\b""", RegexOption.IGNORE_CASE).containsMatchIn(errText)
  }

  private fun formatLaunchFailureSummary(res: ShellResult, combinedOutput: String): String {
    val linkerDetail = if (BinaryRunner.hasLinkerFailure(combinedOutput)) {
      BinaryRunner.formatLinkerFailureMessage("aireplay-ng", combinedOutput)
    } else {
      null
    }
    val stderrDetail = res.stderr.trim().ifBlank { res.stdout.trim() }
    return buildString {
      append("Ошибка запуска утилиты (exit=${res.exitCode})")
      if (!linkerDetail.isNullOrBlank()) {
        append(": $linkerDetail")
      }
      if (stderrDetail.isNotBlank()) {
        append(" · STDERR: $stderrDetail")
      } else if (linkerDetail.isNullOrBlank()) {
        append(": бинарник не запустился или не вернул вывод")
      }
    }
  }
}
