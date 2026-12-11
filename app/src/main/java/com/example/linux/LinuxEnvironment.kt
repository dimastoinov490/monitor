package com.example.linux

import android.content.Context
import com.example.DiagnosticLogger
import com.example.ShellExecutor
import com.example.ShellResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/** Итог подготовки встроенного Linux-окружения. */
data class LinuxPrepareResult(
  val success: Boolean,
  val message: String,
  val elapsedMs: Long,
)

/**
 * Встроенное Linux-окружение (Kali Linux, arm64) из `assets/linux/kali-arm64.rootfs`.
 *
 * Внутри: Python 3, wifite 3.0, aircrack-ng (`airodump-ng`, `aireplay-ng`, `aircrack-ng`),
 * reaver, pixiewps, iw, net-tools.
 * Ставится один раз в `/data/local/tmp/wm_linux/root`, запускается через `chroot`.
 * Нужен root: без него `chroot` не работает.
 */
class LinuxEnvironment(
  private val shellExecutor: ShellExecutor,
) {
  companion object {
    const val BASE_DIR = "/data/local/tmp/wm_linux"
    const val ROOT_DIR = "$BASE_DIR/root"
    const val MARKER = "$ROOT_DIR/.wm_ready"
    const val ASSET_NAME = "linux/kali-arm64.rootfs"
    const val CACHE_FILE = "kali-arm64.tar.gz"
    const val CHROOT_PATH =
      "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
  }

  /** Окружение уже распаковано и готово. */
  suspend fun isPrepared(): Boolean {
    val res = shellExecutor.executeRoot("test -f \"$MARKER\" && echo READY", timeoutMs = 5_000L)
    return res.stdout.contains("READY")
  }

  /** Распаковывает архив из assets. Повторный вызов ничего не ломает. */
  suspend fun prepare(
    context: Context,
    logger: DiagnosticLogger? = null,
    onLine: (String) -> Unit = {},
  ): LinuxPrepareResult = withContext(Dispatchers.IO) {
    val started = System.currentTimeMillis()
    fun done(success: Boolean, message: String) = LinuxPrepareResult(
      success = success,
      message = message,
      elapsedMs = System.currentTimeMillis() - started,
    )

    if (isPrepared()) return@withContext done(true, "Окружение уже готово: $ROOT_DIR")

    val cacheFile = File(context.cacheDir, CACHE_FILE)
    val assetFile = withContext(Dispatchers.IO) {
      runCatching {
        if (!cacheFile.isFile || cacheFile.length() == 0L) {
          context.assets.open(ASSET_NAME).use { input ->
            cacheFile.outputStream().use { output -> input.copyTo(output) }
          }
        }
        cacheFile
      }.getOrNull()
    } ?: return@withContext done(false, "Не удалось прочитать $ASSET_NAME из APK")

    onLine("[linux] Архив: ${assetFile.length() / 1024 / 1024} МБ")
    val freeKb = shellExecutor.executeRoot("df -k /data/local/tmp | tail -n 1 | awk '{print \$4}'", timeoutMs = 5_000L)
      .stdout.trim().toLongOrNull()
    if (freeKb != null && freeKb < 700_000L) {
      return@withContext done(false, "Мало места: нужно около 700 МБ, есть ${freeKb / 1024} МБ")
    }

    val cmd = buildString {
      append("rm -rf \"$ROOT_DIR\" && ")
      append("mkdir -p \"$ROOT_DIR\" && ")
      append("(tar -xzf \"${assetFile.absolutePath}\" -C \"$ROOT_DIR\" 2>/dev/null ")
      append("|| (gzip -dc \"${assetFile.absolutePath}\" | tar -x -C \"$ROOT_DIR\")) && ")
      append("chmod 0755 \"$ROOT_DIR\" && ")
      append("touch \"$MARKER\"")
    }
    logger?.logBefore("Распаковка Linux-окружения: $cmd")
    onLine("[linux] Распаковка…")
    val res = shellExecutor.executeRoot(cmd, timeoutMs = 300_000L)
    logger?.logAfter(res, stepLabel = "Linux окружение")

    val ok = isPrepared()
    if (ok) {
      done(true, "Окружение готово: Kali, Python, wifite, aircrack-ng, reaver, pixiewps")
    } else {
      val detail = listOf(res.stderr, res.stdout).firstOrNull { it.isNotBlank() }
        ?.lineSequence()?.lastOrNull { it.isNotBlank() } ?: "нет вывода"
      done(false, "Распаковка не удалась: $detail")
    }
  }

  /** Копирует файл с телефона внутрь окружения. Возвращает путь внутри chroot. */
  suspend fun copyInto(hostPath: String, targetName: String): String? {
    val target = "/root/$targetName"
    val res = shellExecutor.executeRoot(
      "mkdir -p \"$ROOT_DIR/root\" && cp -f \"$hostPath\" \"$ROOT_DIR$target\" && chmod 0644 \"$ROOT_DIR$target\"",
      timeoutMs = 15_000L,
    )
    return if (res.isSuccess) target else null
  }

  /** Обёртка команды: bind-mount /dev, /sys, /proc и `chroot`. */
  fun wrap(command: String): String = buildString {
    append("mount --bind /dev \"$ROOT_DIR/dev\" 2>/dev/null; ")
    append("mount --bind /sys \"$ROOT_DIR/sys\" 2>/dev/null; ")
    append("mount --bind /proc \"$ROOT_DIR/proc\" 2>/dev/null; ")
    append("chroot \"$ROOT_DIR\" /usr/bin/env -i PATH=$CHROOT_PATH HOME=/root TERM=dumb $command; ")
    append("rc=\$?; ")
    append("umount -l \"$ROOT_DIR/dev\" 2>/dev/null; ")
    append("umount -l \"$ROOT_DIR/sys\" 2>/dev/null; ")
    append("umount -l \"$ROOT_DIR/proc\" 2>/dev/null; ")
    append("exit \$rc")
  }

  /** Быстрая проверка: chroot ищет python3, wifite, reaver и aircrack-ng. */
  suspend fun selfCheck(): ShellResult = shellExecutor.executeRoot(
    wrap(
      "/bin/sh -c 'python3 --version; wifite --version 2>&1 | head -n 1; " +
        "reaver -h 2>&1 | head -n 1; aircrack-ng --help 2>&1 | head -n 1'",
    ),
    timeoutMs = 60_000L,
  )

  /** Запуск команды внутри окружения с потоковым выводом. */
  suspend fun runStreaming(
    scope: CoroutineScope,
    command: String,
    timeoutSeconds: Int,
    onLine: (String) -> Unit = {},
    isCancelled: () -> Boolean = { false },
  ): Int? {
    val handle = shellExecutor.startStreamingRoot(
      scope = scope,
      command = wrap(command),
      onStdoutLine = { line -> onLine(line) },
      onStderrLine = { line -> if (line.isNotBlank()) onLine("[stderr] $line") },
    )
    val finished = withTimeoutOrNull(timeoutSeconds * 1000L) {
      while (handle.isActive && !isCancelled()) delay(500L)
      true
    }
    handle.stop()
    return if (finished == null) null else 0
  }
}
