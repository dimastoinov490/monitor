package com.example

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class ShellResult(
  val command: String,
  val stdout: String,
  val stderr: String,
  val exitCode: Int,
  val timedOut: Boolean = false,
  val durationMs: Long = 0L,
) {
  val isSuccess: Boolean get() = !timedOut && exitCode == 0
}

data class ToolLocation(
  val name: String,
  val path: String?,
  val sourceLabel: String,
  val chrootRoot: String? = null,
  val ldLibraryPath: String? = null,
  val missingSharedLib: String? = null,
) {
  val isAvailable: Boolean get() = !path.isNullOrBlank()

  fun formatInvocation(args: String = "", timeoutSeconds: Int? = null): String {
    val resolvedPath = path ?: name
    val suffix = if (args.isNotBlank()) " $args" else ""
    val timeoutPrefix = if (timeoutSeconds != null && timeoutSeconds > 0) "timeout $timeoutSeconds " else ""
    return when {
      chrootRoot != null -> {
        val relativeBinary = resolvedPath.removePrefix(chrootRoot)
        "${timeoutPrefix}chroot \"$chrootRoot\" /usr/bin/env PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \"$relativeBinary\"$suffix"
      }
      !ldLibraryPath.isNullOrBlank() ->
        "export LD_LIBRARY_PATH=\"$ldLibraryPath:\$LD_LIBRARY_PATH\" && ${timeoutPrefix}\"$resolvedPath\"$suffix"
      else ->
        "${timeoutPrefix}\"$resolvedPath\"$suffix"
    }
  }
}

interface StreamingProcessHandle {
  val isActive: Boolean
  suspend fun stop()
}

interface ShellExecutor {
  suspend fun executeRoot(command: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ShellResult

  fun startStreamingRoot(
    scope: CoroutineScope,
    command: String,
    onStdoutLine: suspend (String) -> Unit,
    onStderrLine: suspend (String) -> Unit = {},
    onExit: suspend (Int) -> Unit = {},
  ): StreamingProcessHandle

  suspend fun findTool(toolName: String): ToolLocation

  suspend fun findDiagnosticTools(): Map<String, ToolLocation>

  companion object {
    const val DEFAULT_TIMEOUT_MS = 10_000L
  }
}

interface DiagnosticLogger {
  fun logBefore(actionDescription: String)
  fun logAfter(result: ShellResult, summaryNote: String? = null, stepLabel: String? = null)
  fun logNote(message: String, isError: Boolean = false)
}

/**
 * Исполнитель root-команд (uid=0) через ProcessBuilder("su") на Dispatchers.IO.
 * Поддерживает одиночные команды с жёстким таймаутом и потоковый захват stdout/stderr (для tcpdump).
 */
class RootExecutor(
  private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ShellExecutor {

  companion object {
    private val HOST_SEARCH_PATHS = listOf(
      "/system/bin",
      "/system/xbin",
      "/vendor/bin",
      "/sbin",
      "/su/bin",
      "/su/xbin",
      "/magisk/.core/bin",
      "/data/adb/ksu/bin",
      "/data/adb/ap/bin",
      "/data/data/com.termux/files/usr/bin",
    )

    private val NET_HUNTER_CHROOT_ROOTS = listOf(
      "/data/local/nhsystem/kali-arm64",
      "/data/local/nhsystem/kali-armhf",
      "/data/local/nhsystem/kalifs",
      "/data/local/nhsystem/kali-amd64",
    )

    private val CHROOT_RELATIVE_BIN_DIRS = listOf(
      "/usr/local/sbin",
      "/usr/local/bin",
      "/usr/sbin",
      "/usr/bin",
      "/sbin",
      "/bin",
    )

    val TARGET_TOOLS = listOf("iw", "ip", "tcpdump", "aireplay-ng", "hostapd", "ethtool")
  }

  override suspend fun executeRoot(command: String, timeoutMs: Long): ShellResult =
    withContext(ioDispatcher) {
      val startedAt = System.currentTimeMillis()
      var process: Process? = null
      try {
        process = ProcessBuilder("su")
          .redirectErrorStream(false)
          .start()

        val stdin = DataOutputStream(process.outputStream)
        val envPrefix =
          "export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/data/data/com.termux/files/usr/bin:\$PATH\n"
        stdin.writeBytes(envPrefix)
        stdin.writeBytes(command)
        stdin.writeBytes("\nexit\n")
        stdin.flush()
        stdin.close()

        val result = withTimeoutOrNull(timeoutMs) {
          coroutineScope {
            val stdoutDeferred = async { readStream(process.inputStream) }
            val stderrDeferred = async { readStream(process.errorStream) }
            val exitCode = process.waitFor()
            val stdout = stdoutDeferred.await()
            val stderr = stderrDeferred.await()
            ShellResult(
              command = command,
              stdout = stdout.trimEnd(),
              stderr = stderr.trimEnd(),
              exitCode = exitCode,
              timedOut = false,
              durationMs = System.currentTimeMillis() - startedAt,
            )
          }
        }

        if (result != null) {
          result
        } else {
          destroyProcessTree(process)
          ShellResult(
            command = command,
            stdout = "",
            stderr = "Таймаут выполнения команды (${timeoutMs} мс)",
            exitCode = 124,
            timedOut = true,
            durationMs = System.currentTimeMillis() - startedAt,
          )
        }
      } catch (e: IOException) {
        ShellResult(
          command = command,
          stdout = "",
          stderr = "Не удалось запустить su: ${e.message ?: "бинарный файл su не найден"}",
          exitCode = 127,
          timedOut = false,
          durationMs = System.currentTimeMillis() - startedAt,
        )
      } catch (e: Exception) {
        ShellResult(
          command = command,
          stdout = "",
          stderr = "Ошибка выполнения root-команды: ${e.message ?: e::class.java.simpleName}",
          exitCode = -1,
          timedOut = false,
          durationMs = System.currentTimeMillis() - startedAt,
        )
      } finally {
        process?.let {
          if (it.isAlive) {
            destroyProcessTree(it)
          }
        }
      }
    }

  override fun startStreamingRoot(
    scope: CoroutineScope,
    command: String,
    onStdoutLine: suspend (String) -> Unit,
    onStderrLine: suspend (String) -> Unit,
    onExit: suspend (Int) -> Unit,
  ): StreamingProcessHandle {
    val activeFlag = AtomicBoolean(true)
    var processRef: Process? = null
    var remotePid: Int? = null

    val job: Job = scope.launch(ioDispatcher) {
      var exitCode = -1
      try {
        val process = ProcessBuilder("su")
          .redirectErrorStream(false)
          .start()
        processRef = process

        val stdin = DataOutputStream(process.outputStream)
        val envPrefix =
          "export PATH=/system/bin:/system/xbin:/vendor/bin:/sbin:/data/data/com.termux/files/usr/bin:\$PATH\n"
        stdin.writeBytes(envPrefix)
        val trimmedCmd = command.trimStart()
        if (trimmedCmd.startsWith("export ") && trimmedCmd.contains(" && ")) {
          val (exportsPart, execTarget) = trimmedCmd.split(" && ", limit = 2)
          stdin.writeBytes("$exportsPart\n")
          stdin.writeBytes("echo \"__WM_PID__:\$\$\"\n")
          stdin.writeBytes("exec $execTarget\n")
        } else {
          stdin.writeBytes("echo \"__WM_PID__:\$\$\"\n")
          stdin.writeBytes("exec $command\n")
        }
        stdin.flush()
        stdin.close()

        coroutineScope {
          val stdoutJob = launch {
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
              while (isActive) {
                val line = reader.readLine() ?: break
                if (line.startsWith("__WM_PID__:")) {
                  remotePid = line.removePrefix("__WM_PID__:").trim().toIntOrNull()
                } else {
                  onStdoutLine(line)
                }
              }
            }
          }
          val stderrJob = launch {
            BufferedReader(InputStreamReader(process.errorStream)).use { reader ->
              while (isActive) {
                val line = reader.readLine() ?: break
                onStderrLine(line)
              }
            }
          }
          exitCode = process.waitFor()
          stdoutJob.join()
          stderrJob.join()
        }
      } catch (e: IOException) {
        onStderrLine("Не удалось запустить потоковый root-процесс: ${e.message ?: "IOException"}")
      } catch (e: Exception) {
        if (isActive) {
          onStderrLine("Ошибка потокового root-процесса: ${e.message ?: e::class.java.simpleName}")
        }
      } finally {
        activeFlag.set(false)
        processRef?.let {
          if (it.isAlive) destroyProcessTree(it)
        }
        onExit(exitCode)
      }
    }

    return object : StreamingProcessHandle {
      override val isActive: Boolean
        get() = activeFlag.get() && job.isActive

      override suspend fun stop() {
        activeFlag.set(false)
        remotePid?.let { pid ->
          executeRoot("kill -INT $pid 2>/dev/null || true", timeoutMs = 1_500L)
          executeRoot("kill -TERM $pid 2>/dev/null || true", timeoutMs = 1_500L)
        }
        processRef?.let {
          if (it.isAlive) {
            withContext(ioDispatcher) { destroyProcessTree(it) }
          }
        }
        job.cancel()
      }
    }
  }

  override suspend fun findTool(toolName: String): ToolLocation {
    val sanitized = toolName.replace(Regex("[^a-zA-Z0-9._-]"), "")
    val hostChecks = HOST_SEARCH_PATHS.joinToString(" ") { "$it/$sanitized" }
    val chrootPairs = NET_HUNTER_CHROOT_ROOTS.flatMap { root ->
      CHROOT_RELATIVE_BIN_DIRS.map { rel -> root to "$root$rel/$sanitized" }
    }
    val chrootChecks = chrootPairs.joinToString(" ") { it.second }

    val script = buildString {
      append("for p in $hostChecks; do ")
      append("if [ -x \"\$p\" ]; then echo \"HOST|\$p\"; exit 0; fi; ")
      append("done; ")
      append("w=$(command -v $sanitized 2>/dev/null); ")
      append("if [ -n \"\$w\" ] && [ -x \"\$w\" ]; then echo \"HOST|\$w\"; exit 0; fi; ")
      append("for p in $chrootChecks; do ")
      append("if [ -x \"\$p\" ]; then echo \"CHROOT|\$p\"; exit 0; fi; ")
      append("done; ")
      append("exit 1")
    }

    val res = executeRoot(script, timeoutMs = 4_000L)
    if (!res.isSuccess || res.stdout.isBlank()) {
      return ToolLocation(name = sanitized, path = null, sourceLabel = "не найдено")
    }

    val line = res.stdout.lineSequence().firstOrNull { it.contains("|") } ?: return ToolLocation(
      name = sanitized,
      path = null,
      sourceLabel = "не найдено",
    )
    val parts = line.split("|", limit = 2)
    val kind = parts.getOrNull(0).orEmpty()
    val fullPath = parts.getOrNull(1)?.trim().orEmpty()

    return if (kind == "CHROOT") {
      val root = NET_HUNTER_CHROOT_ROOTS.firstOrNull { fullPath.startsWith(it) }
      ToolLocation(
        name = sanitized,
        path = fullPath,
        sourceLabel = "NetHunter chroot",
        chrootRoot = root,
      )
    } else {
      val label = when {
        fullPath.startsWith("/data/data/com.termux") -> "Termux"
        fullPath.startsWith("/vendor/bin") -> "/vendor/bin"
        fullPath.startsWith("/system/xbin") -> "/system/xbin"
        fullPath.startsWith("/system/bin") -> "/system/bin"
        else -> fullPath.substringBeforeLast('/', fullPath)
      }
      ToolLocation(
        name = sanitized,
        path = fullPath,
        sourceLabel = label,
        chrootRoot = null,
      )
    }
  }

  override suspend fun findDiagnosticTools(): Map<String, ToolLocation> {
    val found = linkedMapOf<String, ToolLocation>()
    for (tool in TARGET_TOOLS) {
      found[tool] = findTool(tool)
    }
    return found
  }

  private fun readStream(stream: java.io.InputStream): String {
    val sb = StringBuilder()
    BufferedReader(InputStreamReader(stream)).use { reader ->
      var line = reader.readLine()
      while (line != null) {
        if (sb.isNotEmpty()) sb.append('\n')
        sb.append(line)
        line = reader.readLine()
      }
    }
    return sb.toString()
  }

  private fun destroyProcessTree(process: Process) {
    try {
      process.destroy()
      if (!process.waitFor(250, TimeUnit.MILLISECONDS)) {
        process.destroyForcibly()
      }
    } catch (_: Exception) {
      runCatching { process.destroyForcibly() }
    }
  }
}

typealias RootShellExecutor = RootExecutor
