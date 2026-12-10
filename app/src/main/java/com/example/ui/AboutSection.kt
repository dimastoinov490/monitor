package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.ToolLocation
import com.example.WifiHardwareInfo
import com.example.ui.theme.LocalDiagnosticColors

/**
 * Раздел «О программе»: версия приложения и техническая информация о железе,
 * драйвере и встроенных инструментах. Показывает только то, что реально прочитано
 * из root-команд и sysfs; неизвестные значения помечаются «—».
 */
@Composable
fun AboutSection(
  hardware: WifiHardwareInfo,
  tools: Map<String, ToolLocation>,
  modifier: Modifier = Modifier,
) {
  val diagColors = LocalDiagnosticColors.current
  val context = LocalContext.current
  val packageInfo = runCatching {
    context.packageManager.getPackageInfo(context.packageName, 0)
  }.getOrNull()
  val versionName = packageInfo?.versionName ?: "—"
  val versionCode = packageInfo?.longVersionCode?.toString() ?: "—"

  Surface(
    modifier = modifier
      .fillMaxWidth()
      .testTag("about_panel"),
    shape = MaterialTheme.shapes.large,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, diagColors.cardBorder),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
      Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Icon(
          imageVector = Icons.Rounded.Info,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(20.dp),
        )
        androidx.compose.foundation.layout.Spacer(modifier = Modifier.width(8.dp))
        Text(
          text = "О программе",
          style = MaterialTheme.typography.titleMedium,
          color = MaterialTheme.colorScheme.onSurface,
        )
      }

      AboutGroup(
        title = "Приложение",
        rows = listOf(
          "Пакет" to context.packageName,
          "Версия" to "$versionName (код $versionCode)",
          "Android" to "${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})",
          "Устройство" to hardware.deviceModel,
          "Root (uid=0)" to when (hardware.rootGranted) {
            true -> "получен"
            false -> "нет"
            null -> "не проверялся"
          },
        ),
      )

      AboutGroup(
        title = "Wi-Fi адаптер и драйвер",
        rows = listOf(
          "Интерфейс" to listOfNotNull(
            hardware.interfaceName,
            hardware.ifIndex?.let { "ifindex $it" },
            hardware.phyName,
          ).joinToString(" · ").ifBlank { "—" },
          "Текущий режим" to (hardware.currentMode ?: "—"),
          "Драйвер" to (hardware.driverName ?: "—"),
          "Чипсет" to (hardware.chipsetInfo ?: "—"),
          "Прошивка" to (hardware.firmwareVersion ?: "—"),
          "MAC" to (hardware.macAddress ?: "—"),
          "Ядро Linux" to hardware.kernelVersion,
          "con_mode" to (hardware.conModePath ?: "нет sysfs-параметра"),
        ),
      )

      AboutGroup(
        title = "Возможности чипа",
        rows = listOf(
          "Диапазоны" to hardware.supportedBands.joinToString(" / ").ifBlank { "—" },
          "Режимы" to hardware.supportedModes.joinToString(", ").ifBlank { "—" },
          "Каналы 2.4 GHz" to hardware.supportedChannels24Ghz.joinToString(", ").ifBlank { "—" },
          "Каналы 5 GHz" to hardware.supportedChannels5Ghz.joinToString(", ").ifBlank { "—" },
          "HT-IBSS / VHT-IBSS" to "${hardware.supportsHtIbss} / ${hardware.supportsVhtIbss}",
        ),
      )

      AboutGroup(
        title = "Инструменты",
        rows = tools.values
          .sortedBy { it.name }
          .map { tool ->
            tool.name to when {
              tool.path.isNullOrBlank() -> "не найден"
              !tool.missingSharedLib.isNullOrBlank() -> "${tool.sourceLabel} · не хватает ${tool.missingSharedLib}"
              else -> "${tool.sourceLabel} · ${tool.path}"
            }
          },
      )

      Text(
        text = "Данные читаются root-командами (iw, ip, sysfs). Пустое значение «—» значит, что драйвер не отдал эту информацию.",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun AboutGroup(
  title: String,
  rows: List<Pair<String, String>>,
) {
  if (rows.isEmpty()) return
  Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
    Text(
      text = title,
      style = MaterialTheme.typography.labelMedium,
      color = MaterialTheme.colorScheme.primary,
    )
    rows.forEach { (key, value) ->
      Row(modifier = Modifier.fillMaxWidth()) {
        Text(
          text = "$key:",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.width(132.dp),
        )
        Text(
          text = value,
          style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 3,
          overflow = TextOverflow.Ellipsis,
        )
      }
    }
  }
}
