package com.example.wps

import com.example.DiagnosticLogger
import com.example.ShellExecutor
import com.example.linux.LinuxEnvironment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Результат запуска wifite по одной сети. */
data class WifiteResult(
  val success: Boolean,
  val key: String?,
  val wpsPin: String?,
  val message: String,
  val rawOutput: String,
  val elapsedMs: Long,
)

/**
 * Запуск wifite по выбранной сети:
 * `wifite -i <iface> -b <BSSID> [-c CH] --wpa --no-wps --kill --nodeauths --dict <словарь>`.
 *
 * Сначала пробует встроенное Linux-окружение (Kali + Python + wifite), затем wifite из Termux.
 */
class WifiteRunner(
  private val shellExecutor: ShellExecutor,
  private val linuxEnvironment: LinuxEnvironment? = null,
) {
  companion object {
    const val WORK_DIR = "/data/local/tmp/wm_wifite"

    private val BSSID_REGEX = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")

    private val KEY_REGEXES = listOf(
      Regex("""KEY\s+FOUND!\s*\[\s*(.+?)\s*]""", RegexOption.IGNORE_CASE),
      Regex("""Cracked\s+WPA\s+PSK:\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE),
      Regex("""(?:WPA\s+)?PSK:\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE),
    )
    private val PIN_REGEX = Regex("""WPS\s+PIN:\s*['"]([0-9]{8})['"]""", RegexOption.IGNORE_CASE)

    fun parseKey(output: String): String? = KEY_REGEXES.firstNotNullOfOrNull { regex ->
      regex.find(output)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
    }

    fun parsePin(output: String): String? =
      PIN_REGEX.find(output)?.groupValues?.getOrNull(1)?.takeIf { it.length == 8 }

    /** Собирает аргументы wifite для одной точки. */
    fun buildArgs(
      iface: String,
      bssid: String,
      channel: Int?,
      wordlistPath: String,
      crackAfterCapture: Boolean = false,
    ): String = buildString {
      append("-i \"")
      append(iface)
      append("\" -b \"")
      append(bssid)
      append("\" ")
      if (channel != null && channel > 0) {
        append("-c ")
        append(channel)
        append(" ")
        if (channel >= 32) append("-5 ")
      }
      append("--wpa --no-wps --kill --nodeauths")
      if (crackAfterCapture) append(" --crack")
      append(" --dict \"")
      append(wordlistPath)
      append("\"")
    }
  }

  suspend fun run(
    scope: CoroutineScope,
    iface: String,
    bssid: String,
    channel: Int?,
    wordlistPath: String,
    timeoutSeconds: Int = 900,
    logger: DiagnosticLogger? = null,
    onLine: (String) -> Unit = {},
    isCancelled: () -> Boolean = { false },
  ): WifiteResult = withContext(Dispatchers.IO) {
    val started = System.currentTimeMillis()

    fun fail(message: String, raw: String = ""): WifiteResult = WifiteResult(
      success = false,
      key = null,
      wpsPin = null,
      message = message,
      rawOutput = raw,
      elapsedMs = System.currentTimeMillis() - started,
    )

    if (!BSSID_REGEX.matches(bssid)) return@withContext fail("Некорректный BSSID: $bssid")
    if (!File(wordlistPath).isFile) return@withContext fail("Словарь не найден: $wordlistPath")

    val linuxReady = linuxEnvironment?.isPrepared() == true
    val termuxWifite = if (linuxReady) null else shellExecutor.findTool("wifite")
    if (!linuxReady && termuxWifite?.isAvailable != true) {
      return@withContext fail(
        "wifite не найден. Подготовьте встроенное Linux-окружение в панели WPS " +
          "или установите wifite в Termux: pkg install wifite.",
      )
    }

    val dictPath = if (linuxReady) {
      onLine("[linux] Словарь копируется во встроенное окружение…")
      linuxEnvironment?.copyInto(wordlistPath, "wordlist.txt")
        ?: return@withContext fail("Не удалось скопировать словарь в Linux-окружение.")
    } else {
      wordlistPath
    }

    val args = buildArgs(iface, bssid, channel, dictPath)
    val cmd = if (linuxReady) {
      val chrootArgs = buildArgs(iface, bssid, channel, dictPath, crackAfterCapture = true)
      onLine("[linux] Запуск wifite во встроенном Kali (chroot).")
      linuxEnvironment?.wrap("cd /root && /usr/sbin/wifite $chrootArgs")
        ?: return@withContext fail("Linux-окружение недоступно.")
    } else {
      val base = termuxWifite?.formatInvocation(args) ?: return@withContext fail("wifite не найден.")
      if (termuxWifite.chrootRoot == null) {
        "mkdir -p \"$WORK_DIR\" 2>/dev/null; cd \"$WORK_DIR\" 2>/dev/null; $base"
      } else {
        base
      }
    }

    val displayCmd = if (linuxReady) "chroot ${LinuxEnvironment.ROOT_DIR} wifite $args" else cmd
    logger?.logBefore("wifite: $displayCmd")
    onLine("$ $args")

    val collected = StringBuilder()
    val handle = shellExecutor.startStreamingRoot(
      scope = scope,
      command = cmd,
      onStdoutLine = { line ->
        synchronized(collected) { collected.append(line).append('\n') }
        onLine(line)
      },
      onStderrLine = { line ->
        if (line.isNotBlank()) {
          synchronized(collected) { collected.append(line).append('\n') }
          onLine("[stderr] $line")
        }
      },
    )

    val finished = withTimeoutOrNull(timeoutSeconds * 1000L) {
      while (handle.isActive && !isCancelled()) {
        delay(500L)
      }
      true
    }
    if (finished == null) onLine("[wifite] Таймаут ${timeoutSeconds} с — останавливаю.")
    handle.stop()
    shellExecutor.executeRoot("pkill -INT -f wifite 2>/dev/null || true", timeoutMs = 2_000L)

    val raw = synchronized(collected) { collected.toString() }
    val key = parseKey(raw)
    val pin = parsePin(raw)
    if (key != null || pin != null) {
      return@withContext WifiteResult(
        success = true,
        key = key,
        wpsPin = pin,
        message = "wifite нашёл " + (if (key != null) "пароль" else "WPS PIN") +
          " за ${(System.currentTimeMillis() - started) / 1000} с.",
        rawOutput = raw,
        elapsedMs = System.currentTimeMillis() - started,
      )
    }

    if (isCancelled()) return@withContext fail("wifite остановлен.", raw)

    val lower = raw.lowercase()
    val message = when {
      lower.isBlank() -> "wifite не вернул вывод. Проверьте Linux-окружение или Termux."
      lower.contains("no such file") || lower.contains("not found") ->
        "wifite не смог запуститься: проверьте python и airodump-ng."
      lower.contains("no handshake") ->
        "wifite не поймал рукопожатие. Подойдите ближе к роутеру и повторите."
      else -> "wifite завершился без ключа. Смотрите вывод ниже."
    }
    fail(message, raw)
  }
}
