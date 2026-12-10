package com.example.wps

import com.example.AireplayResolution
import com.example.BinaryExtractor
import com.example.DiagnosticLogger
import com.example.ShellExecutor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Результат подбора WPA-пароля через aircrack-ng. */
data class AircrackResult(
  val success: Boolean,
  val key: String?,
  val message: String,
  val rawOutput: String,
  val elapsedMs: Long,
)

/**
 * Запуск `aircrack-ng -w <словарь> [-b <bssid>] <файл.cap>` по сохранённому рукопожатию WPA.
 * Файлы сначала копируются в /data/local/tmp, чтобы root-shell точно мог их прочитать.
 */
class AircrackCracker(
  private val shellExecutor: ShellExecutor,
  private val binaryExtractor: BinaryExtractor,
) {
  companion object {
    const val STAGE_DIR = "/data/local/tmp/wm_crack"

    private val KEY_FOUND_REGEX =
      Regex("""KEY\s+FOUND!\s*\[\s*(.+?)\s*]""", RegexOption.IGNORE_CASE)
    private val NOT_IN_DICTIONARY = listOf("passphrase not in dictionary", "not in dictionary")
    private val NO_HANDSHAKE = listOf(
      "no valid wpa handshakes",
      "no valid wpa handshake",
      "no handshake",
      "no valid handshakes",
    )

    /** Достаёт пароль из вывода aircrack-ng (`KEY FOUND! [ pass ]`). */
    fun parseKey(output: String): String? =
      KEY_FOUND_REGEX.find(output)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }

    /** Собирает командную строку aircrack-ng. */
    fun buildArgs(
      capturePath: String,
      wordlistPath: String,
      bssid: String? = null,
      essid: String? = null,
    ): String = buildString {
      append("-w \"")
      append(wordlistPath)
      append("\" ")
      bssid?.takeIf { it.isNotBlank() }?.let {
        append("-b \"")
        append(it)
        append("\" ")
      }
      essid?.takeIf { it.isNotBlank() }?.let {
        append("-e \"")
        append(it)
        append("\" ")
      }
      append("\"")
      append(capturePath)
      append("\"")
    }
  }

  suspend fun resolve(): AireplayResolution = binaryExtractor.resolveAircrack(shellExecutor)

  /**
   * Подбор пароля. [timeoutSeconds] ограничивает работу aircrack-ng.
   */
  suspend fun crack(
    capturePath: String,
    wordlistPath: String,
    bssid: String? = null,
    essid: String? = null,
    timeoutSeconds: Int = 900,
    logger: DiagnosticLogger? = null,
    onLine: (String) -> Unit = {},
    isCancelled: () -> Boolean = { false },
  ): AircrackResult = withContext(Dispatchers.IO) {
    val started = System.currentTimeMillis()

    fun fail(message: String, raw: String = ""): AircrackResult = AircrackResult(
      success = false,
      key = null,
      message = message,
      rawOutput = raw,
      elapsedMs = System.currentTimeMillis() - started,
    )

    if (!File(capturePath).isFile) return@withContext fail("Файл рукопожатия не найден: $capturePath")
    if (!File(wordlistPath).isFile) return@withContext fail("Словарь не найден: $wordlistPath")

    val resolution = resolve()
    val aircrack = resolution.toolLocation
    if (aircrack == null) {
      return@withContext fail("aircrack-ng не найден. ${resolution.detailMessage}")
    }

    val (capFile, wlFile) = stageFiles(capturePath, wordlistPath)
    onLine("[aircrack] файл: $capFile")
    onLine("[aircrack] словарь: $wlFile")

    val args = buildArgs(capFile, wlFile, bssid, essid)
    val cmd = aircrack.formatInvocation(args, timeoutSeconds = timeoutSeconds)
    logger?.logBefore("aircrack-ng: $cmd")
    onLine("$ $cmd")

    val res = try {
      shellExecutor.executeRoot(cmd, timeoutMs = timeoutSeconds * 1000L + 10_000L)
    } finally {
      shellExecutor.executeRoot(
        "pkill -INT -f aircrack-ng 2>/dev/null || true",
        timeoutMs = 2_000L,
      )
    }
    logger?.logAfter(res, stepLabel = "aircrack-ng")
    val raw = listOf(res.stdout, res.stderr).filter { it.isNotBlank() }.joinToString("\n")
    raw.lineSequence().filter { it.isNotBlank() }.forEach(onLine)

    if (isCancelled() && parseKey(raw) == null) {
      return@withContext fail("Подбор остановлен.", raw)
    }

    val key = parseKey(raw)
    if (key != null) {
      return@withContext AircrackResult(
        success = true,
        key = key,
        message = "Пароль найден за ${(System.currentTimeMillis() - started) / 1000} с.",
        rawOutput = raw,
        elapsedMs = System.currentTimeMillis() - started,
      )
    }

    val lower = raw.lowercase()
    val message = when {
      NO_HANDSHAKE.any { lower.contains(it) } ->
        "В файле нет полного WPA-рукопожатия. Запишите его заново (клиент должен подключиться к точке)."
      NOT_IN_DICTIONARY.any { lower.contains(it) } ->
        "Пароля нет в словаре. Попробуйте другой словарь."
      lower.contains("permission denied") || lower.contains("no such file") ->
        "Не удалось прочитать файл или словарь (exit=${res.exitCode})."
      res.timedOut ->
        "Таймаут: словарь слишком большой для отведённого времени."
      else ->
        "aircrack-ng завершился без ключа (exit=${res.exitCode}). Смотрите вывод ниже."
    }
    fail(message, raw)
  }

  /** Копирует файлы в /data/local/tmp, чтобы root-shell их прочитал. */
  private suspend fun stageFiles(capturePath: String, wordlistPath: String): Pair<String, String> {
    val cap = "$STAGE_DIR/handshake.cap"
    val wl = "$STAGE_DIR/wordlist.txt"
    val res = shellExecutor.executeRoot(
      "mkdir -p \"$STAGE_DIR\" && cp \"$capturePath\" \"$cap\" && " +
        "cp \"$wordlistPath\" \"$wl\" && chmod 0644 \"$cap\" \"$wl\"",
      timeoutMs = 10_000L,
    )
    return if (res.isSuccess) cap to wl else capturePath to wordlistPath
  }
}
