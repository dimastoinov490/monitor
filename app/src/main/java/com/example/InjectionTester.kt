package com.example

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
)

/**
 * Модуль проверки пакетной инъекции через aireplay-ng:
 * - поддерживает системный бинарник (system/Termux/NetHunter) или встроенный (assets/jniLibs с правами 0755);
 * - выполняет тест с жёстким таймаутом;
 * - чётко различает отсутствие бинарника, блокировку прошивкой/драйвером и успешную инъекцию.
 */
class InjectionTester(
  private val shellExecutor: ShellExecutor,
  private val binaryExtractor: BinaryExtractor,
) {

  suspend fun resolveBinary(existingTools: Map<String, ToolLocation>): ToolLocation? {
    val fromMap = existingTools["aireplay-ng"]
    if (fromMap != null && fromMap.isAvailable) return fromMap

    val fromSystem = shellExecutor.findTool("aireplay-ng")
    if (fromSystem.isAvailable) return fromSystem

    val fromEmbedded = binaryExtractor.resolveOrExtractAireplay(shellExecutor)
    return fromEmbedded.toolLocation
  }

  suspend fun runInjectionTest(
    iface: String,
    isMonitorMode: Boolean,
    existingTools: Map<String, ToolLocation>,
    logger: DiagnosticLogger? = null,
  ): InjectionTestResult {
    val binary = resolveBinary(existingTools)
    if (binary == null || !binary.isAvailable) {
      val msg =
        "Утилита aireplay-ng не найдена (проверены системные пути, Termux, NetHunter, jniLibs и assets). " +
          "Добавьте libaireplay-ng.so под нужный ABI в jniLibs/ (или в assets/) либо используйте внешний USB OTG адаптер."
      logger?.logNote(msg)
      return InjectionTestResult(
        status = InjectionStatus.NOT_FOUND,
        summary = msg,
        rawOutput = "",
        binarySource = null,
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
      )
    }

    val cmd = "timeout 6 ${binary.formatInvocation("--test $iface")}"
    logger?.logBefore("Запуск теста инъекции (${binary.sourceLabel}): $cmd")

    val res = withTimeoutOrNull(9_000L) {
      shellExecutor.executeRoot(cmd, timeoutMs = 8_500L)
    }
    if (res == null || res.timedOut) {
      val msg = "Таймаут теста инъекции aireplay-ng (8.5 сек) на $iface."
      logger?.logNote(msg, isError = true)
      return InjectionTestResult(
        status = InjectionStatus.TIMEOUT_OR_ERROR,
        summary = msg,
        rawOutput = res?.stderr.orEmpty(),
        binarySource = binary.sourceLabel,
      )
    }

    logger?.logAfter(res)
    val combinedOutput = listOf(res.stdout, res.stderr)
      .filter { it.isNotBlank() }
      .joinToString("\n")

    val parsed = WifiHardwareParser.parseAireplayTest(combinedOutput)
    val status = when {
      parsed.injectionWorking -> InjectionStatus.WORKING
      parsed.driverOrFirmwareBlocked -> InjectionStatus.BLOCKED_BY_DRIVER
      else -> InjectionStatus.TIMEOUT_OR_ERROR
    }

    return InjectionTestResult(
      status = status,
      summary = parsed.summary,
      rawOutput = combinedOutput,
      binarySource = binary.sourceLabel,
    )
  }
}
