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
)

interface BinaryExtractor {
  suspend fun resolveAireplay(shellExecutor: ShellExecutor): AireplayResolution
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
        detailMessage = AireplayManager.missingBinaryMessage(),
      )
    }
  }
}

/**
 * Менеджер разрешения и распаковки бинарника aireplay-ng в строгом приоритете:
 * 1. nativeLibraryDir/libaireplay-ng.so (из app/src/main/jniLibs/<abi>/libaireplay-ng.so при extractNativeLibs=true)
 * 2. context.filesDir/bin/aireplay-ng (из app/src/main/assets/bin/<abi>/aireplay-ng с правами chmod 0755)
 * 3. Системные пути (/system/bin, /system/xbin, /vendor/bin, Termux, NetHunter chroot)
 */
class AireplayManager(
  private val context: Context,
) : BinaryExtractor {

  companion object {
    fun missingBinaryMessage(): String =
      "Бинарник aireplay-ng не найден. Поместите статическую сборку в " +
        "app/src/main/jniLibs/<abi>/libaireplay-ng.so или app/src/main/assets/bin/<abi>/aireplay-ng " +
        "(либо установите aircrack-ng в Termux / NetHunter)."
  }

  override suspend fun resolveAireplay(shellExecutor: ShellExecutor): AireplayResolution =
    withContext(Dispatchers.IO) {
      // Приоритет 1: nativeLibraryDir/libaireplay-ng.so (распаковано Android из jniLibs)
      val nativeDir = File(context.applicationInfo.nativeLibraryDir)
      val nativeCandidates = listOf("libaireplay-ng.so", "libaireplay_ng.so", "aireplay-ng")
      for (name in nativeCandidates) {
        val candidate = File(nativeDir, name)
        if (candidate.exists() && candidate.length() > 0L) {
          if (!candidate.canExecute()) {
            candidate.setExecutable(true, false)
            shellExecutor.executeRoot("chmod 0755 \"${candidate.absolutePath}\"", timeoutMs = 2_500L)
          }
          return@withContext AireplayResolution(
            toolLocation = ToolLocation(
              name = "aireplay-ng",
              path = candidate.absolutePath,
              sourceLabel = "jniLibs (nativeLibraryDir)",
            ),
            detailMessage = "Используется встроенный бинарник из nativeLibraryDir: ${candidate.absolutePath}",
          )
        }
      }

      // Приоритет 2: распаковка из assets/bin/<abi>/aireplay-ng -> filesDir/bin/aireplay-ng (chmod 0755)
      val extractedFromAssets = extractFromAssetsIfPresent(shellExecutor)
      if (extractedFromAssets != null) {
        return@withContext extractedFromAssets
      }

      // Приоритет 3: системные пути (/system/bin, /system/xbin, Termux, NetHunter chroot)
      val systemTool = shellExecutor.findTool("aireplay-ng")
      if (systemTool.isAvailable) {
        return@withContext AireplayResolution(
          toolLocation = systemTool,
          detailMessage = "Найден системный aireplay-ng (${systemTool.sourceLabel}): ${systemTool.path}",
        )
      }

      AireplayResolution(
        toolLocation = null,
        detailMessage = missingBinaryMessage(),
      )
    }

  private suspend fun extractFromAssetsIfPresent(shellExecutor: ShellExecutor): AireplayResolution? {
    val binDir = File(context.filesDir, "bin").apply { mkdirs() }
    val targetFile = File(binDir, "aireplay-ng")

    val abis = Build.SUPPORTED_ABIS?.toList().orEmpty()
    val assetCandidates = buildList {
      for (abi in abis) {
        add("bin/$abi/aireplay-ng")
        add("$abi/aireplay-ng")
      }
      add("bin/aireplay-ng")
      add("aireplay-ng")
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
    val chmodRes = shellExecutor.executeRoot(
      "chmod 0755 \"${targetFile.absolutePath}\" && [ -x \"${targetFile.absolutePath}\" ] && echo OK",
      timeoutMs = 3_000L,
    )

    val execProbe = shellExecutor.executeRoot(
      "\"${targetFile.absolutePath}\" --help >/dev/null 2>&1; echo \$?",
      timeoutMs = 3_000L,
    )
    val probeCode = execProbe.stdout.trim().toIntOrNull() ?: 126

    if (chmodRes.stdout.contains("OK") && probeCode != 126) {
      return AireplayResolution(
        toolLocation = ToolLocation(
          name = "aireplay-ng",
          path = targetFile.absolutePath,
          sourceLabel = "filesDir (assets)",
        ),
        detailMessage = "Распакован из assets с правами 0755: ${targetFile.absolutePath}",
      )
    }

    // Если /data/user/0 смонтирован с флагом noexec, переносим в /data/local/tmp
    val tmpPath = "/data/local/tmp/wifimonitor_aireplay-ng"
    val copyTmp = shellExecutor.executeRoot(
      "cp \"${targetFile.absolutePath}\" \"$tmpPath\" && chmod 0755 \"$tmpPath\"",
      timeoutMs = 3_000L,
    )
    if (copyTmp.isSuccess) {
      return AireplayResolution(
        toolLocation = ToolLocation(
          name = "aireplay-ng",
          path = tmpPath,
          sourceLabel = "assets -> /data/local/tmp",
        ),
        detailMessage = "Извлечён в $tmpPath с правами 0755 (обход noexec на filesDir)",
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
