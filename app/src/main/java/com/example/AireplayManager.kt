package com.example

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

data class AireplayResolution(
  val toolLocation: ToolLocation?,
  val detailMessage: String,
  val missingLibrary: String? = null,
)

interface BinaryExtractor {
  suspend fun resolveAireplay(shellExecutor: ShellExecutor): AireplayResolution

  suspend fun resolveHostapd(shellExecutor: ShellExecutor): AireplayResolution {
    val systemTool = shellExecutor.findTool("hostapd")
    return if (systemTool.isAvailable) {
      AireplayResolution(
        toolLocation = systemTool,
        detailMessage = "Найден системный hostapd (${systemTool.sourceLabel}): ${systemTool.path}",
      )
    } else {
      AireplayResolution(
        toolLocation = null,
        detailMessage = AireplayManager.missingBinaryMessage("hostapd", "libhostapd.so"),
      )
    }
  }

  suspend fun resolveAircrack(shellExecutor: ShellExecutor): AireplayResolution {
    val systemTool = shellExecutor.findTool("aircrack-ng")
    return if (systemTool.isAvailable) {
      AireplayResolution(
        toolLocation = systemTool,
        detailMessage = "Найден системный aircrack-ng (${systemTool.sourceLabel}): ${systemTool.path}",
      )
    } else {
      AireplayResolution(
        toolLocation = null,
        detailMessage = AireplayManager.missingBinaryMessage("aircrack-ng", "libaircrack-ng.so"),
      )
    }
  }

  suspend fun resolveAirmon(shellExecutor: ShellExecutor): AireplayResolution {
    val systemTool = shellExecutor.findTool("airmon-ng")
    return if (systemTool.isAvailable) {
      AireplayResolution(
        toolLocation = systemTool,
        detailMessage = "Найден системный airmon-ng (${systemTool.sourceLabel}): ${systemTool.path}",
      )
    } else {
      AireplayResolution(
        toolLocation = null,
        detailMessage = AireplayManager.missingBinaryMessage("airmon-ng", "airmon-ng"),
      )
    }
  }

  suspend fun resolveWash(shellExecutor: ShellExecutor): AireplayResolution {
    val tool = shellExecutor.findTool("wash")
    return if (tool.isAvailable) {
      AireplayResolution(tool, "Найден системный wash (${tool.sourceLabel}): ${tool.path}")
    } else {
      AireplayResolution(null, AireplayManager.missingBinaryMessage("wash", "libwash.so"))
    }
  }

  suspend fun resolveReaver(shellExecutor: ShellExecutor): AireplayResolution {
    val tool = shellExecutor.findTool("reaver")
    return if (tool.isAvailable) {
      AireplayResolution(tool, "Найден системный reaver (${tool.sourceLabel}): ${tool.path}")
    } else {
      AireplayResolution(null, AireplayManager.missingBinaryMessage("reaver", "libreaver.so"))
    }
  }

  suspend fun resolvePixiewps(shellExecutor: ShellExecutor): AireplayResolution {
    val tool = shellExecutor.findTool("pixiewps")
    return if (tool.isAvailable) {
      AireplayResolution(tool, "Найден системный pixiewps (${tool.sourceLabel}): ${tool.path}")
    } else {
      AireplayResolution(null, AireplayManager.missingBinaryMessage("pixiewps", "libpixiewps.so"))
    }
  }
}

object NoOpBinaryExtractor : BinaryExtractor {
  override suspend fun resolveAireplay(shellExecutor: ShellExecutor): AireplayResolution {
    val systemTool = shellExecutor.findTool("aireplay-ng")
    return if (systemTool.isAvailable) {
      AireplayResolution(
        toolLocation = systemTool,
        detailMessage = "Найден системный aireplay-ng (${systemTool.sourceLabel}): ${systemTool.path}",
      )
    } else {
      AireplayResolution(
        toolLocation = null,
        detailMessage = AireplayManager.missingBinaryMessage("aireplay-ng", "libaireplay-ng.so"),
      )
    }
  }
}

/**
 * Помощник запуска бинарников (aireplay-ng, hostapd) и диагностики динамического линковщика Android.
 * Парсит ошибки Bionic (`CANNOT LINK EXECUTABLE`, `library "lib...so" not found`),
 * чтобы сразу показать в UI точное имя недостающей разделяемой библиотеки `.so`.
 */
object BinaryRunner {
  private val MISSING_LIB_REGEX = Regex(
    pattern = """library\s+"([^"]+\.so[^"]*)"\s+not\s+found""",
    option = RegexOption.IGNORE_CASE,
  )
  private val GLIBC_MISSING_LIB_REGEX = Regex(
    pattern = """error while loading shared libraries:\s*([^\s:]+)""",
    option = RegexOption.IGNORE_CASE,
  )

  fun buildLdLibraryPath(
    nativeLibraryDir: String?,
    binDir: String?,
    extraDirs: List<String> = emptyList(),
  ): String = listOfNotNull(nativeLibraryDir, binDir)
    .plus(extraDirs)
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .distinct()
    .joinToString(":")

  fun parseMissingSharedLibrary(output: String): String? {
    if (output.isBlank()) return null
    MISSING_LIB_REGEX.find(output)?.groupValues?.getOrNull(1)?.let { return it.trim() }
    GLIBC_MISSING_LIB_REGEX.find(output)?.groupValues?.getOrNull(1)?.let { return it.trim() }
    return null
  }

  fun hasLinkerFailure(output: String): Boolean {
    if (output.isBlank()) return false
    return output.contains("CANNOT LINK EXECUTABLE", ignoreCase = true) ||
      output.contains("dlopen failed", ignoreCase = true) ||
      output.contains("error while loading shared libraries", ignoreCase = true) ||
      output.contains("cannot locate symbol", ignoreCase = true) ||
      MISSING_LIB_REGEX.containsMatchIn(output)
  }

  fun formatLinkerFailureMessage(binaryName: String, output: String): String {
    val missing = parseMissingSharedLibrary(output)
    return if (missing != null) {
      "Ошибка динамического линковщика при запуске $binaryName: не найдена библиотека \"$missing\". " +
        "Добавьте \"$missing\" в app/src/main/jniLibs/<abi>/."
    } else {
      val snippet = output.lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotEmpty() }
        ?: "CANNOT LINK EXECUTABLE"
      "Ошибка динамического линковщика для $binaryName: $snippet"
    }
  }
}

/**
 * Менеджер разрешения и распаковки бинарников (`aireplay-ng`, `hostapd`) и их `.so`-зависимостей:
 * 1. `applicationInfo.nativeLibraryDir/lib<tool>.so` (распаковывается Android при `extractNativeLibs="true"`).
 * 2. `context.filesDir/bin/<tool>` (из `assets/bin/<abi>/`, вместе со всеми `.so` из `assets/bin/<abi>/`).
 * 3. Системные пути (`/system/bin`, `/system/xbin`, `/vendor/bin`, Termux, NetHunter chroot).
 *
 * При запуске из `nativeLibraryDir` или `filesDir/bin` всегда прокидывает
 * `LD_LIBRARY_PATH="<nativeLibraryDir>:<filesDir>/bin:$LD_LIBRARY_PATH"` и проверяет линковку пробным запуском.
 */
class AireplayManager(
  private val context: Context,
) : BinaryExtractor {

  companion object {
    fun missingBinaryMessage(
      toolName: String = "aireplay-ng",
      jniLibName: String = "libaireplay-ng.so",
    ): String =
      "Бинарник $toolName не найден. Поместите сборку (и её .so-зависимости) в " +
        "app/src/main/jniLibs/<abi>/$jniLibName или app/src/main/assets/bin/<abi>/$toolName."
  }

  override suspend fun resolveAireplay(shellExecutor: ShellExecutor): AireplayResolution =
    resolveBundledBinary(
      binaryName = "aireplay-ng",
      jniCandidates = listOf("libaireplay-ng.so", "libaireplay_ng.so", "aireplay-ng"),
      probeArg = "--help",
      shellExecutor = shellExecutor,
    )

  override suspend fun resolveHostapd(shellExecutor: ShellExecutor): AireplayResolution =
    resolveBundledBinary(
      binaryName = "hostapd",
      jniCandidates = listOf("libhostapd.so", "hostapd"),
      probeArg = "-v",
      shellExecutor = shellExecutor,
    )

  override suspend fun resolveAircrack(shellExecutor: ShellExecutor): AireplayResolution =
    resolveBundledBinary(
      binaryName = "aircrack-ng",
      jniCandidates = listOf("libaircrack-ng.so", "aircrack-ng"),
      probeArg = "--help",
      shellExecutor = shellExecutor,
    )

  override suspend fun resolveAirmon(shellExecutor: ShellExecutor): AireplayResolution =
    resolveBundledBinary(
      binaryName = "airmon-ng",
      jniCandidates = emptyList(),
      probeArg = "--help",
      shellExecutor = shellExecutor,
      isShellScript = true,
    )

  override suspend fun resolveWash(shellExecutor: ShellExecutor): AireplayResolution =
    resolveBundledBinary(
      binaryName = "wash",
      jniCandidates = listOf("libwash.so", "wash"),
      probeArg = "--help",
      shellExecutor = shellExecutor,
    )

  override suspend fun resolveReaver(shellExecutor: ShellExecutor): AireplayResolution =
    resolveBundledBinary(
      binaryName = "reaver",
      jniCandidates = listOf("libreaver.so", "reaver"),
      probeArg = "--help",
      shellExecutor = shellExecutor,
    )

  override suspend fun resolvePixiewps(shellExecutor: ShellExecutor): AireplayResolution =
    resolveBundledBinary(
      binaryName = "pixiewps",
      jniCandidates = listOf("libpixiewps.so", "pixiewps"),
      probeArg = "--help",
      shellExecutor = shellExecutor,
    )

  private suspend fun resolveBundledBinary(
    binaryName: String,
    jniCandidates: List<String>,
    probeArg: String,
    shellExecutor: ShellExecutor,
    isShellScript: Boolean = false,
  ): AireplayResolution = withContext(Dispatchers.IO) {
    val nativeDir = File(context.applicationInfo.nativeLibraryDir)
    val binDir = File(context.filesDir, "bin").apply { mkdirs() }

    // Синхронизируем дополнительные .so из assets/bin/<abi>/, если они туда положены
    syncSharedLibsFromAssets(binDir, shellExecutor)

    val ldPath = BinaryRunner.buildLdLibraryPath(nativeDir.absolutePath, binDir.absolutePath)
    var bundledBrokenCandidate: AireplayResolution? = null

    // Приоритет 1: nativeLibraryDir/lib<tool>.so (при android:extractNativeLibs="true")
    for (candidateName in jniCandidates) {
      val candidate = File(nativeDir, candidateName)
      if (candidate.exists() && candidate.length() > 0L) {
        if (!candidate.canExecute()) {
          candidate.setExecutable(true, false)
          shellExecutor.executeRoot("chmod 0755 \"${candidate.absolutePath}\"", timeoutMs = 2_500L)
        }
        val tool = ToolLocation(
          name = binaryName,
          path = candidate.absolutePath,
          sourceLabel = "jniLibs (nativeLibraryDir)",
          ldLibraryPath = ldPath,
        )
        val missingLib = probeLinker(tool, probeArg, shellExecutor)
        if (missingLib == null) {
          return@withContext AireplayResolution(
            toolLocation = tool,
            detailMessage = "Используется встроенный $binaryName из nativeLibraryDir (LD_LIBRARY_PATH настроен): ${candidate.absolutePath}",
          )
        } else {
          bundledBrokenCandidate = AireplayResolution(
            toolLocation = tool.copy(missingSharedLib = missingLib),
            detailMessage = "Найден ${candidate.absolutePath}, но не хватает библиотеки \"$missingLib\".",
            missingLibrary = missingLib,
          )
        }
      }
    }

    // Приоритет 2: assets/bin/<abi>/<binaryName> -> filesDir/bin/<binaryName> (chmod 0755)
    val extracted = extractFromAssetsIfPresent(
      binaryName = binaryName,
      nativeDir = nativeDir,
      binDir = binDir,
      probeArg = probeArg,
      shellExecutor = shellExecutor,
      isShellScript = isShellScript,
    )
    if (extracted != null) {
      if (extracted.missingLibrary == null) {
        return@withContext extracted
      }
      if (bundledBrokenCandidate == null) {
        bundledBrokenCandidate = extracted
      }
    }

    // Приоритет 3: системные пути (/system/bin, /system/xbin, Termux, NetHunter chroot)
    val systemTool = shellExecutor.findTool(binaryName)
    if (systemTool.isAvailable) {
      val sysMissing = if (systemTool.chrootRoot == null) {
        probeLinker(systemTool, probeArg, shellExecutor)
      } else {
        null
      }
      if (sysMissing == null) {
        return@withContext AireplayResolution(
          toolLocation = systemTool,
          detailMessage = "Найден системный $binaryName (${systemTool.sourceLabel}): ${systemTool.path}",
        )
      }
      if (bundledBrokenCandidate == null) {
        bundledBrokenCandidate = AireplayResolution(
          toolLocation = systemTool.copy(missingSharedLib = sysMissing),
          detailMessage = "Найден системный $binaryName, но не хватает библиотеки \"$sysMissing\".",
          missingLibrary = sysMissing,
        )
      }
    }

    bundledBrokenCandidate ?: AireplayResolution(
      toolLocation = null,
      detailMessage = missingBinaryMessage(binaryName, jniCandidates.first()),
    )
  }

  private suspend fun probeLinker(
    tool: ToolLocation,
    probeArg: String,
    shellExecutor: ShellExecutor,
  ): String? {
    val cmd = tool.formatInvocation(probeArg, timeoutSeconds = 2)
    val res = shellExecutor.executeRoot(cmd, timeoutMs = 3_500L)
    val combined = "${res.stdout}\n${res.stderr}"
    if (!BinaryRunner.hasLinkerFailure(combined)) {
      return null
    }
    return BinaryRunner.parseMissingSharedLibrary(combined)
      ?: combined.lineSequence().firstOrNull { it.isNotBlank() }?.take(80)
      ?: "unknown .so"
  }

  private suspend fun syncSharedLibsFromAssets(
    binDir: File,
    shellExecutor: ShellExecutor,
  ) {
    val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
    val dirs = buildList {
      for (abi in abis) {
        add("bin/$abi")
        add(abi)
      }
      add("bin")
    }
    var copiedAny = false
    for (dir in dirs) {
      val entries = runCatching { context.assets.list(dir)?.toList().orEmpty() }.getOrDefault(emptyList())
      for (entry in entries) {
        if (entry.endsWith(".so") || entry.contains(".so.")) {
          val dest = File(binDir, entry)
          if (!dest.exists() || dest.length() == 0L) {
            if (copyAssetToFile("$dir/$entry", dest)) {
              dest.setReadable(true, false)
              dest.setExecutable(true, false)
              copiedAny = true
            }
          }
        }
      }
    }
    if (copiedAny) {
      shellExecutor.executeRoot("chmod 0755 \"${binDir.absolutePath}\"/*.so* 2>/dev/null || true", timeoutMs = 2_500L)
    }
  }

  private suspend fun extractFromAssetsIfPresent(
    binaryName: String,
    nativeDir: File,
    binDir: File,
    probeArg: String,
    shellExecutor: ShellExecutor,
    isShellScript: Boolean = false,
  ): AireplayResolution? {
    val targetFile = File(binDir, binaryName)

    val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
    val assetCandidates = buildList {
      for (abi in abis) {
        add("bin/$abi/$binaryName")
        add("$abi/$binaryName")
      }
      add("bin/$binaryName")
      add(binaryName)
    }

    val matchedAsset = assetCandidates.firstOrNull { assetExists(it) }
    if (matchedAsset != null) {
      val extractedOk = copyAssetToFile(matchedAsset, targetFile)
      if (!extractedOk) {
        return AireplayResolution(
          toolLocation = null,
          detailMessage = "Ошибка извлечения $matchedAsset в ${targetFile.absolutePath}",
        )
      }
    } else if (!targetFile.exists() || targetFile.length() == 0L) {
      return null
    }

    targetFile.setReadable(true, false)
    targetFile.setExecutable(true, false)
    val ldPath = BinaryRunner.buildLdLibraryPath(nativeDir.absolutePath, binDir.absolutePath)

    val chmodRes = shellExecutor.executeRoot(
      "chmod 0755 \"${targetFile.absolutePath}\" && [ -x \"${targetFile.absolutePath}\" ] && echo OK",
      timeoutMs = 3_000L,
    )

    val filesDirTool = ToolLocation(
      name = binaryName,
      path = targetFile.absolutePath,
      sourceLabel = "filesDir (assets)",
      ldLibraryPath = ldPath,
    )

    val probeCmd = if (isShellScript) {
      "sh -n \"${targetFile.absolutePath}\" 2>&1; echo __EXIT:\$?"
    } else {
      "${filesDirTool.formatInvocation(probeArg, timeoutSeconds = 2)} 2>&1; echo __EXIT:\$?"
    }
    val execProbe = shellExecutor.executeRoot(probeCmd, timeoutMs = 3_000L)
    val probeOutput = execProbe.stdout + "\n" + execProbe.stderr
    val probeCode = execProbe.stdout.lineSequence()
      .firstOrNull { it.startsWith("__EXIT:") }
      ?.removePrefix("__EXIT:")
      ?.trim()
      ?.toIntOrNull() ?: 126

    val isNoExec = !isShellScript && probeCode == 126 && !BinaryRunner.hasLinkerFailure(probeOutput)
    if (chmodRes.stdout.contains("OK") && !isNoExec) {
      val missingLib = if (!isShellScript && BinaryRunner.hasLinkerFailure(probeOutput)) {
        BinaryRunner.parseMissingSharedLibrary(probeOutput) ?: "unknown .so"
      } else {
        null
      }
      return AireplayResolution(
        toolLocation = filesDirTool.copy(missingSharedLib = missingLib),
        detailMessage = if (missingLib != null) {
          "Распакован из assets в ${targetFile.absolutePath}, но не хватает библиотеки \"$missingLib\"."
        } else {
          "Распакован из assets с правами 0755 (LD_LIBRARY_PATH настроен): ${targetFile.absolutePath}"
        },
        missingLibrary = missingLib,
      )
    }

    // Если /data/user/0 смонтирован с флагом noexec, переносим бинарник и .so в /data/local/tmp
    val tmpDir = "/data/local/tmp/wm_bin"
    val tmpPath = "$tmpDir/$binaryName"
    val copyTmp = shellExecutor.executeRoot(
      "mkdir -p \"$tmpDir\" && cp \"${targetFile.absolutePath}\" \"$tmpPath\" && " +
        "cp \"${binDir.absolutePath}\"/*.so* \"$tmpDir/\" 2>/dev/null || true; " +
        "chmod 0755 \"$tmpDir\"/*",
      timeoutMs = 3_500L,
    )
    if (copyTmp.isSuccess) {
      val tmpLd = BinaryRunner.buildLdLibraryPath(nativeDir.absolutePath, tmpDir, listOf(binDir.absolutePath))
      val tmpTool = ToolLocation(
        name = binaryName,
        path = tmpPath,
        sourceLabel = "assets -> /data/local/tmp",
        ldLibraryPath = tmpLd,
      )
      val missingLib = probeLinker(tmpTool, probeArg, shellExecutor)
      return AireplayResolution(
        toolLocation = tmpTool.copy(missingSharedLib = missingLib),
        detailMessage = if (missingLib != null) {
          "Извлечён в $tmpPath (обход noexec), но не хватает библиотеки \"$missingLib\"."
        } else {
          "Извлечён в $tmpPath с правами 0755 (обход noexec на filesDir)"
        },
        missingLibrary = missingLib,
      )
    }

    return null
  }

  private fun assetExists(path: String): Boolean {
    return try {
      context.assets.open(path).use { true }
    } catch (_: Exception) {
      false
    }
  }

  private fun copyAssetToFile(assetPath: String, destination: File): Boolean {
    return try {
      context.assets.open(assetPath).use { input ->
        FileOutputStream(destination, false).use { output ->
          input.copyTo(output)
          output.flush()
        }
      }
      destination.exists() && destination.length() > 0L
    } catch (_: Exception) {
      false
    }
  }
}
