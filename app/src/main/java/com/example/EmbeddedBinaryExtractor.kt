package com.example

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

data class EmbeddedBinaryResult(
  val toolLocation: ToolLocation?,
  val detailMessage: String,
)

interface BinaryExtractor {
  suspend fun resolveOrExtractAireplay(shellExecutor: ShellExecutor): EmbeddedBinaryResult
}

object NoOpBinaryExtractor : BinaryExtractor {
  override suspend fun resolveOrExtractAireplay(shellExecutor: ShellExecutor): EmbeddedBinaryResult =
    EmbeddedBinaryResult(
      toolLocation = null,
      detailMessage = "Встроенный бинарник aireplay-ng не найден в jniLibs/assets",
    )
}

/**
 * Извлекает встроенный бинарник aireplay-ng из jniLibs (nativeLibraryDir) или assets
 * с выставлением прав исполнения 0755 и проверкой исполнения в пользовательской или tmp-директории.
 */
class EmbeddedBinaryExtractor(
  private val context: Context,
) : BinaryExtractor {

  override suspend fun resolveOrExtractAireplay(shellExecutor: ShellExecutor): EmbeddedBinaryResult =
    withContext(Dispatchers.IO) {
      // 1. Проверяем jniLibs (nativeLibraryDir): Android распаковывает lib*.so с правами 0755
      val nativeDir = File(context.applicationInfo.nativeLibraryDir)
      val jniCandidates = listOf("libaireplay-ng.so", "libaireplay_ng.so", "aireplay-ng")
      for (name in jniCandidates) {
        val candidate = File(nativeDir, name)
        if (candidate.exists() && candidate.length() > 0L) {
          if (!candidate.canExecute()) {
            candidate.setExecutable(true, false)
            shellExecutor.executeRoot("chmod 0755 \"${candidate.absolutePath}\"", timeoutMs = 2_500L)
          }
          return@withContext EmbeddedBinaryResult(
            toolLocation = ToolLocation(
              name = "aireplay-ng",
              path = candidate.absolutePath,
              sourceLabel = "jniLibs",
            ),
            detailMessage = "Найден встроенный бинарник в jniLibs: ${candidate.absolutePath}",
          )
        }
      }

      // 2. Проверяем assets (bin/<abi>/aireplay-ng, <abi>/aireplay-ng, bin/aireplay-ng, aireplay-ng)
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
      if (matchedAsset == null) {
        return@withContext EmbeddedBinaryResult(
          toolLocation = null,
          detailMessage = "Встроенный aireplay-ng отсутствует в jniLibs и assets",
        )
      }

      // 3. Распаковка в filesDir/bin/aireplay-ng и установка прав 0755
      val binDir = File(context.filesDir, "bin").apply { mkdirs() }
      val targetFile = File(binDir, "aireplay-ng")
      val extractedOk = extractAssetToFile(matchedAsset, targetFile)
      if (!extractedOk) {
        return@withContext EmbeddedBinaryResult(
          toolLocation = null,
          detailMessage = "Ошибка распаковки $matchedAsset во внутреннюю память",
        )
      }

      targetFile.setReadable(true, false)
      targetFile.setExecutable(true, false)
      val chmodLocal = shellExecutor.executeRoot(
        "chmod 0755 \"${targetFile.absolutePath}\" && [ -x \"${targetFile.absolutePath}\" ] && echo OK",
        timeoutMs = 3_000L,
      )

      // Проверяем, не смонтирован ли /data/user/0 с флагом noexec; при необходимости переносим в /data/local/tmp
      val execProbe = shellExecutor.executeRoot(
        "\"${targetFile.absolutePath}\" --help >/dev/null 2>&1; echo \$?",
        timeoutMs = 3_000L,
      )
      val execCode = execProbe.stdout.trim().toIntOrNull() ?: 126
      if (chmodLocal.stdout.contains("OK") && execCode != 126) {
        return@withContext EmbeddedBinaryResult(
          toolLocation = ToolLocation(
            name = "aireplay-ng",
            path = targetFile.absolutePath,
            sourceLabel = "assets ($matchedAsset)",
          ),
          detailMessage = "Распакован из assets с правами 0755: ${targetFile.absolutePath}",
        )
      }

      // Fallback в /data/local/tmp (если SELinux/noexec блокирует запуск из app filesDir)
      val tmpPath = "/data/local/tmp/wifimonitor_aireplay-ng"
      val copyTmp = shellExecutor.executeRoot(
        "cp \"${targetFile.absolutePath}\" \"$tmpPath\" && chmod 0755 \"$tmpPath\"",
        timeoutMs = 3_000L,
      )
      if (copyTmp.isSuccess) {
        return@withContext EmbeddedBinaryResult(
          toolLocation = ToolLocation(
            name = "aireplay-ng",
            path = tmpPath,
            sourceLabel = "assets -> /data/local/tmp",
          ),
          detailMessage = "Распакован из assets в $tmpPath (chmod 0755)",
        )
      }

      EmbeddedBinaryResult(
        toolLocation = null,
        detailMessage = "Бинарник извлечён из $matchedAsset, но система блокирует запуск (${copyTmp.stderr.ifBlank { chmodLocal.stderr }})",
      )
    }

  private fun assetExists(path: String): Boolean {
    return try {
      context.assets.open(path).use { true }
    } catch (_: Exception) {
      false
    }
  }

  private fun extractAssetToFile(assetPath: String, destination: File): Boolean {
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
