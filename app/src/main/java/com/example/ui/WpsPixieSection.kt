package com.example.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.WpsScanSource
import com.example.WpsUiState
import com.example.wps.PixieAttackMode
import com.example.wps.WpsAccessPoint
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalDiagnosticColors

/**
 * Панель WPS / Pixie Dust: инструменты, скан WPS-точек, запуск reaver -K 1
 * и встроенного офлайн-движка pixiewps.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WpsPixieSection(
  state: WpsUiState,
  toolsReady: Boolean,
  onRefreshTools: () -> Unit,
  onScan: () -> Unit,
  onScanSource: (WpsScanSource) -> Unit = {},
  onCancel: () -> Unit,
  onSelect: (String) -> Unit,
  onAttack: (PixieAttackMode) -> Unit,
  onCrackNetwork: () -> Unit = {},
  onWifite: () -> Unit = {},
  onCancelWifite: () -> Unit = {},
  onPrepareLinux: () -> Unit = {},
  onPickCapture: (Uri) -> Unit = {},
  onPickWordlist: (Uri) -> Unit = {},
  onUseBuiltinWordlist: () -> Unit = {},
  onCrack: () -> Unit = {},
  onCancelCrack: () -> Unit = {},
  modifier: Modifier = Modifier,
) {
  val diagColors = LocalDiagnosticColors.current
  val busy = state.isScanning || state.isAttacking || state.isCracking || state.isWifiteRunning
  var attackMode by rememberSaveable { mutableStateOf(PixieAttackMode.DUST) }
  var lockPlus by rememberSaveable { mutableStateOf(false) }
  var actionTarget by remember { mutableStateOf<WpsAccessPoint?>(null) }
  val tools = state.tools
  val capturePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    uri?.let(onPickCapture)
  }
  val wordlistPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    uri?.let(onPickWordlist)
  }

  Surface(
    modifier = modifier
      .fillMaxWidth()
      .testTag("wps_pixie_panel"),
    shape = MaterialTheme.shapes.large,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, diagColors.cardBorder),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.primaryContainer,
      ) {
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          Box(
            modifier = Modifier
              .size(36.dp)
              .clip(RoundedCornerShape(12.dp))
              .background(MaterialTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              imageVector = Icons.Rounded.Security,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onPrimary,
              modifier = Modifier.size(20.dp),
            )
          }
          Column(modifier = Modifier.weight(1f)) {
            Text(
              text = "WPS · Pixie Dust",
              style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
              color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
            Text(
              text = "reaver + pixiewps",
              style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
              color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f),
            )
          }
          TextButton(
            onClick = onRefreshTools,
            enabled = !busy,
            modifier = Modifier.testTag("wps_refresh_tools_button"),
          ) {
            Icon(
              imageVector = Icons.Rounded.Refresh,
              contentDescription = null,
              modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(text = "Проверить")
          }
        }
      }

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        ToolPill("reaver", tools.canAttack, tools.reaver?.sourceLabel)
        ToolPill("wash", tools.canScan, tools.wash?.sourceLabel)
        ToolPill("pixiewps", tools.hasPixiewps, tools.pixiewps?.sourceLabel)
        ToolPill("wifite", tools.hasWifite, tools.wifiteSourceLabel)
        ToolPill("движок", true, "Kotlin")
      }

      if (!tools.canAttack && tools.reaverDetail.isNotBlank()) {
        HintBox(text = tools.reaverDetail, color = diagColors.warning, background = diagColors.warningContainer)
      }

      // Два источника списка: быстрый системный скан Android и wash в monitor mode.
      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        WpsScanSource.values().forEach { source ->
          FilterChip(
            selected = state.scanSource == source,
            onClick = { onScanSource(source) },
            enabled = !busy,
            label = { Text(source.label, style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier.testTag("wps_source_${source.name.lowercase()}"),
          )
        }
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
      ) {
        FilledTonalButton(
          onClick = onScan,
          // wash может быть недоступен — тогда скан берёт список из системного скана Android.
          enabled = !busy && toolsReady,
          modifier = Modifier
            .weight(1f)
            .heightIn(min = 48.dp)
            .testTag("wps_scan_button"),
          shape = MaterialTheme.shapes.medium,
        ) {
          if (state.isScanning) {
            CircularProgressIndicator(
              modifier = Modifier.size(18.dp),
              strokeWidth = 2.dp,
              color = MaterialTheme.colorScheme.primary,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = "Скан WPS…")
          } else {
            Text(text = "Сканировать WPS")
          }
        }
        OutlinedButton(
          onClick = onCancel,
          enabled = busy,
          modifier = Modifier
            .heightIn(min = 48.dp)
            .testTag("wps_cancel_button"),
          shape = MaterialTheme.shapes.medium,
        ) {
          Icon(
            imageVector = Icons.Rounded.Cancel,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = "Стоп")
        }
      }

      if (!state.status.isNullOrBlank()) {
        Text(
          text = state.status,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      Text(
        text = "ВЫБЕРИТЕ СЕТЬ ДЛЯ ТЕСТА",
        style = MaterialTheme.typography.labelSmall.copy(
          fontWeight = FontWeight.SemiBold,
          letterSpacing = 1.sp,
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )

      if (state.accessPoints.isEmpty()) {
        HintBox(
          text = "Сетей пока нет. Нажмите «Сканировать WPS»: список берётся из системного скана Android и из wash.",
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          background = diagColors.mutedSurface,
        )
      } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          state.accessPoints.forEach { ap ->
            WpsApRow(
              ap = ap,
              selected = ap.bssid == state.selectedBssid,
              enabled = !busy,
              onClick = {
                onSelect(ap.bssid)
                actionTarget = ap
              },
            )
          }
        }
        Text(
          text = state.selectedAccessPoint?.let { "Выбрано: ${it.displayName} · ${it.bssid}" }
            ?: "Нажмите на сеть, чтобы выбрать её.",
          style = MaterialTheme.typography.labelSmall,
          color = if (state.selectedAccessPoint != null) MaterialTheme.colorScheme.primary
          else MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
          text = "РЕЖИМ АТАКИ",
          style = MaterialTheme.typography.labelSmall.copy(
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.sp,
          ),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          ModeCard(
            title = "Pixie Dust",
            points = listOf("reaver -K 1", "быстрый"),
            selected = attackMode == PixieAttackMode.DUST,
            accent = MaterialTheme.colorScheme.primary,
            enabled = !busy,
            onClick = { attackMode = PixieAttackMode.DUST },
            modifier = Modifier
              .weight(1f)
              .testTag("wps_mode_dust"),
          )
          ModeCard(
            title = "Force",
            points = listOf("pixiewps --force", "дольше"),
            selected = attackMode == PixieAttackMode.FORCE,
            accent = diagColors.warning,
            enabled = !busy,
            onClick = { attackMode = PixieAttackMode.FORCE },
            modifier = Modifier
              .weight(1f)
              .testTag("wps_mode_force"),
          )
        }
      }

      val runAccent = if (attackMode == PixieAttackMode.FORCE) {
        diagColors.warning
      } else {
        MaterialTheme.colorScheme.primary
      }
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Button(
          onClick = { onAttack(attackMode) },
          enabled = !busy && tools.canAttack && state.selectedAccessPoint != null,
          modifier = Modifier
            .weight(1f)
            .heightIn(min = 48.dp)
            .testTag("wps_attack_button"),
          shape = MaterialTheme.shapes.medium,
          colors = ButtonDefaults.buttonColors(
            containerColor = runAccent,
            contentColor = Color.White,
          ),
        ) {
          if (state.isAttacking) {
            CircularProgressIndicator(
              modifier = Modifier.size(18.dp),
              strokeWidth = 2.dp,
              color = Color.White,
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = if (attackMode == PixieAttackMode.FORCE) "Pixie Dust Force…" else "Pixie Dust…")
          } else {
            Icon(
              imageVector = Icons.Rounded.PlayArrow,
              contentDescription = null,
              modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = if (attackMode == PixieAttackMode.FORCE) "Запустить Force" else "Pixie Dust атака")
          }
        }
        FilterChip(
          selected = lockPlus,
          onClick = { lockPlus = !lockPlus },
          enabled = !busy,
          label = { Text("lock+", style = MaterialTheme.typography.labelSmall) },
          modifier = Modifier.testTag("wps_attack_force_button"),
        )
      }

      Surface(
        shape = MaterialTheme.shapes.medium,
        color = diagColors.mutedSurface,
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(12.dp)
            .testTag("aircrack_panel"),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "aircrack-ng · подбор пароля",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
              color = MaterialTheme.colorScheme.onSurface,
            )
            ToolPill("aircrack-ng", tools.canCrack, tools.aircrack?.sourceLabel)
          }
          Text(
            text = "Нужен файл .cap/.pcap с WPA-рукопожатием и словарь паролей.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          OutlinedButton(
            onClick = { capturePicker.launch(arrayOf("*/*")) },
            enabled = !busy,
            modifier = Modifier
              .fillMaxWidth()
              .testTag("aircrack_pick_cap"),
            shape = MaterialTheme.shapes.medium,
          ) {
            Icon(
              imageVector = Icons.Rounded.FolderOpen,
              contentDescription = null,
              modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
              text = state.captureLabel?.let { "CAP: $it" } ?: "Выбрать .cap / .pcap",
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            OutlinedButton(
              onClick = { wordlistPicker.launch(arrayOf("*/*")) },
              enabled = !busy,
              modifier = Modifier
                .weight(1f)
                .testTag("aircrack_pick_wordlist"),
              shape = MaterialTheme.shapes.medium,
            ) {
              Text(
                text = state.wordlistLabel?.let { "Словарь: $it" } ?: "Выбрать словарь",
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
            TextButton(
              onClick = onUseBuiltinWordlist,
              enabled = !busy,
              modifier = Modifier.testTag("aircrack_builtin_wordlist"),
            ) {
              Text(text = "Встроенный")
            }
          }
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Button(
              onClick = onCrack,
              enabled = !busy && tools.canCrack && state.capturePath != null && state.wordlistPath != null,
              modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .testTag("aircrack_crack_button"),
              shape = MaterialTheme.shapes.medium,
            ) {
              if (state.isCracking) {
                CircularProgressIndicator(
                  modifier = Modifier.size(18.dp),
                  strokeWidth = 2.dp,
                  color = MaterialTheme.colorScheme.onPrimary,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(text = "Подбор…")
              } else {
                Text(text = "Подобрать пароль")
              }
            }
            OutlinedButton(
              onClick = onCancelCrack,
              enabled = state.isCracking,
              modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("aircrack_cancel_button"),
              shape = MaterialTheme.shapes.medium,
            ) {
              Text(text = "Стоп")
            }
          }
          if (!tools.canCrack && tools.aircrackDetail.isNotBlank()) {
            HintBox(
              text = tools.aircrackDetail,
              color = diagColors.warning,
              background = diagColors.warningContainer,
            )
          }
          state.crackResult?.let { result ->
            val accent = if (result.success) diagColors.success else diagColors.error
            Surface(
              shape = MaterialTheme.shapes.small,
              color = if (result.success) diagColors.successContainer else diagColors.errorContainer,
              border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
            ) {
              Column(
                modifier = Modifier
                  .fillMaxWidth()
                  .padding(10.dp)
                  .testTag("aircrack_result"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
              ) {
                Text(
                  text = if (result.success) "Пароль найден" else "Результат",
                  style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                  color = accent,
                )
                result.key?.let { key ->
                  SelectionContainer {
                    Text(
                      text = "WPA: $key",
                      style = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = JetBrainsMonoFontFamily,
                        fontWeight = FontWeight.Bold,
                      ),
                      color = MaterialTheme.colorScheme.onSurface,
                    )
                  }
                }
                Text(
                  text = "${result.message} · ${result.elapsedMs / 1000} с",
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
          if (state.crackLog.isNotEmpty()) {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 90.dp, max = 200.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(8.dp),
            ) {
              SelectionContainer {
                Text(
                  text = state.crackLog.joinToString("\n"),
                  style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                  ),
                  color = MaterialTheme.colorScheme.onSurface,
                  modifier = Modifier.verticalScroll(rememberScrollState()),
                )
              }
            }
          }
        }
      }

      Surface(
        shape = MaterialTheme.shapes.medium,
        color = diagColors.mutedSurface,
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(12.dp)
            .testTag("linux_panel"),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "Linux окружение · Kali",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
              color = MaterialTheme.colorScheme.onSurface,
            )
            ToolPill("linux", state.linuxReady, if (state.linuxReady) "Kali" else null)
          }
          Text(
            text = "Внутри APK: Kali Linux, Python 3, wifite, aircrack-ng, reaver, pixiewps. " +
              "Распаковка нужна один раз (около 220 МБ) и требует около 700 МБ свободного места. Нужен root.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Button(
            onClick = onPrepareLinux,
            enabled = !state.isLinuxPreparing && !busy,
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(min = 48.dp)
              .testTag("linux_prepare_button"),
            shape = MaterialTheme.shapes.medium,
          ) {
            if (state.isLinuxPreparing) {
              CircularProgressIndicator(
                modifier = Modifier.size(18.dp),
                strokeWidth = 2.dp,
                color = MaterialTheme.colorScheme.onPrimary,
              )
              Spacer(modifier = Modifier.width(8.dp))
              Text(text = "Распаковка…")
            } else {
              Text(text = if (state.linuxReady) "Проверить окружение" else "Подготовить окружение")
            }
          }
          if (!state.linuxStatus.isNullOrBlank()) {
            Text(
              text = state.linuxStatus,
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }

      Surface(
        shape = MaterialTheme.shapes.medium,
        color = diagColors.mutedSurface,
      ) {
        Column(
          modifier = Modifier
            .fillMaxWidth()
            .padding(12.dp)
            .testTag("wifite_panel"),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              text = "wifite · всё сразу",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
              color = MaterialTheme.colorScheme.onSurface,
            )
            ToolPill("wifite", tools.hasWifite, tools.wifiteSourceLabel)
          }
          Text(
            text = "Атакует выбранную сеть: ловит рукопожатие и подбирает пароль по словарю. " +
              "Работает из встроенного Kali или из Termux.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Button(
              onClick = onWifite,
              enabled = !busy && tools.hasWifite && state.selectedAccessPoint != null,
              modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .testTag("wifite_run_button"),
              shape = MaterialTheme.shapes.medium,
            ) {
              if (state.isWifiteRunning) {
                CircularProgressIndicator(
                  modifier = Modifier.size(18.dp),
                  strokeWidth = 2.dp,
                  color = MaterialTheme.colorScheme.onPrimary,
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(text = "wifite…")
              } else {
                Text(text = "Запустить wifite")
              }
            }
            OutlinedButton(
              onClick = onCancelWifite,
              enabled = state.isWifiteRunning,
              modifier = Modifier
                .heightIn(min = 48.dp)
                .testTag("wifite_cancel_button"),
              shape = MaterialTheme.shapes.medium,
            ) {
              Text(text = "Стоп")
            }
          }
          if (!tools.hasWifite && tools.wifiteDetail.isNotBlank()) {
            HintBox(
              text = tools.wifiteDetail,
              color = diagColors.warning,
              background = diagColors.warningContainer,
            )
          }
          state.wifiteResult?.let { result ->
            val accent = if (result.success) diagColors.success else diagColors.error
            Surface(
              shape = MaterialTheme.shapes.small,
              color = if (result.success) diagColors.successContainer else diagColors.errorContainer,
              border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
            ) {
              Column(
                modifier = Modifier
                  .fillMaxWidth()
                  .padding(10.dp)
                  .testTag("wifite_result"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
              ) {
                Text(
                  text = if (result.success) "wifite нашёл ключ" else "Результат wifite",
                  style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                  color = accent,
                )
                result.key?.let { key ->
                  SelectionContainer {
                    Text(
                      text = "WPA: $key",
                      style = MaterialTheme.typography.bodyMedium.copy(
                        fontFamily = JetBrainsMonoFontFamily,
                        fontWeight = FontWeight.Bold,
                      ),
                      color = MaterialTheme.colorScheme.onSurface,
                    )
                  }
                }
                result.wpsPin?.let { pin ->
                  SelectionContainer {
                    Text(
                      text = "WPS PIN: $pin",
                      style = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                      color = MaterialTheme.colorScheme.onSurface,
                    )
                  }
                }
                Text(
                  text = "${result.message} · ${result.elapsedMs / 1000} с",
                  style = MaterialTheme.typography.labelSmall,
                  color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
              }
            }
          }
          if (state.isWifiteRunning && state.crackLog.isNotEmpty()) {
            Box(
              modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 90.dp, max = 200.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surface)
                .padding(8.dp),
            ) {
              SelectionContainer {
                Text(
                  text = state.crackLog.joinToString("\n"),
                  style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                  ),
                  color = MaterialTheme.colorScheme.onSurface,
                  modifier = Modifier.verticalScroll(rememberScrollState()),
                )
              }
            }
          }
        }
      }

      actionTarget?.let { ap ->
        WpsActionDialog(
          ap = ap,
          wifiteAvailable = tools.hasWifite,
          onDismiss = { actionTarget = null },
          onPixieDust = {
            actionTarget = null
            attackMode = PixieAttackMode.DUST
            onAttack(PixieAttackMode.DUST)
          },
          onForce = {
            actionTarget = null
            attackMode = PixieAttackMode.FORCE
            onAttack(PixieAttackMode.FORCE)
          },
          onAircrack = {
            actionTarget = null
            onCrackNetwork()
          },
          onWifite = {
            actionTarget = null
            onWifite()
          },
        )
      }

      state.result?.let { result ->
        val accent = if (result.success) diagColors.success else diagColors.error
        val container = if (result.success) diagColors.successContainer else diagColors.errorContainer
        Surface(
          shape = MaterialTheme.shapes.medium,
          color = container,
          border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
        ) {
          Column(
            modifier = Modifier
              .fillMaxWidth()
              .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            Text(
              text = if (result.success) "PIN найден" else "Результат",
              style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
              color = accent,
            )
            if (!result.pin.isNullOrBlank()) {
              SelectionContainer {
                Text(
                  text = "WPS PIN: ${result.pin}",
                  style = MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = JetBrainsMonoFontFamily,
                    fontWeight = FontWeight.Bold,
                  ),
                  color = MaterialTheme.colorScheme.onSurface,
                )
              }
            }
            if (!result.psk.isNullOrBlank()) {
              SelectionContainer {
                Text(
                  text = "WPA-PSK: ${result.psk}",
                  style = MaterialTheme.typography.bodyMedium.copy(fontFamily = JetBrainsMonoFontFamily),
                  color = MaterialTheme.colorScheme.onSurface,
                )
              }
            }
            result.ssid?.takeIf { it.isNotBlank() }?.let { ssid ->
              Text(
                text = "SSID: $ssid",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Text(
              text = "${result.message} · движок: ${result.engine} · ${result.elapsedMs / 1000} с",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
        }
      }

      if (state.log.isNotEmpty()) {
        Box(
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 120.dp, max = 260.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(diagColors.mutedSurface)
            .padding(10.dp),
        ) {
          Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(
              imageVector = Icons.Rounded.Terminal,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.onSurfaceVariant,
              modifier = Modifier.size(14.dp),
            )
            SelectionContainer {
              Text(
                text = state.log.joinToString("\n"),
                style = MaterialTheme.typography.labelSmall.copy(
                  fontFamily = JetBrainsMonoFontFamily,
                  fontSize = 10.sp,
                  lineHeight = 14.sp,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.verticalScroll(rememberScrollState()),
              )
            }
          }
        }
      }
    }
  }
}

/** Выбор действия по выбранной сети: Pixie Dust, Force или aircrack-ng. */
@Composable
fun WpsActionDialog(
  ap: WpsAccessPoint,
  onDismiss: () -> Unit,
  onPixieDust: () -> Unit,
  onForce: () -> Unit,
  onAircrack: () -> Unit,
  wifiteAvailable: Boolean = false,
  onWifite: () -> Unit = {},
) {
  val diagColors = LocalDiagnosticColors.current
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(text = ap.displayName) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
          text = buildString {
            append("MAC ")
            append(ap.bssid)
            ap.channel?.let { append(" · CH $it") }
            ap.rssiDbm?.let { append(" · $it dBm") }
            if (ap.securityLabel.isNotBlank()) append(" · ${ap.securityLabel}")
          },
          style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(
          onClick = onPixieDust,
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("wps_action_dust"),
          shape = MaterialTheme.shapes.medium,
        ) {
          Text(text = "Pixie Dust")
        }
        Button(
          onClick = onForce,
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("wps_action_force"),
          shape = MaterialTheme.shapes.medium,
          colors = ButtonDefaults.buttonColors(
            containerColor = diagColors.warning,
            contentColor = Color.White,
          ),
        ) {
          Text(text = "Pixie Dust Force")
        }
        OutlinedButton(
          onClick = onAircrack,
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("wps_action_aircrack"),
          shape = MaterialTheme.shapes.medium,
        ) {
          Text(text = "aircrack-ng: захват и словарь")
        }
        OutlinedButton(
          onClick = onWifite,
          enabled = wifiteAvailable,
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("wps_action_wifite"),
          shape = MaterialTheme.shapes.medium,
        ) {
          Text(text = if (wifiteAvailable) "wifite: всё сразу" else "wifite: не установлен")
        }
      }
    },
    confirmButton = {},
    dismissButton = {
      TextButton(onClick = onDismiss) { Text(text = "Отмена") }
    },
  )
}

/** Карточка режима атаки: точка-радио, название и короткие пункты. */
@Composable
private fun ModeCard(
  title: String,
  points: List<String>,
  selected: Boolean,
  accent: Color,
  enabled: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val diagColors = LocalDiagnosticColors.current
  Surface(
    shape = MaterialTheme.shapes.medium,
    color = if (selected) accent.copy(alpha = 0.10f) else diagColors.mutedSurface,
    border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) accent else diagColors.cardBorder),
    modifier = modifier.clickable(enabled = enabled, onClick = onClick),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(10.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Box(
          modifier = Modifier
            .size(14.dp)
            .clip(CircleShape)
            .border(2.dp, if (selected) accent else diagColors.cardBorder, CircleShape),
          contentAlignment = Alignment.Center,
        ) {
          if (selected) {
            Box(
              modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(accent),
            )
          }
        }
        Text(
          text = title,
          style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
          color = if (selected) accent else MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      points.forEach { point ->
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
          Box(
            modifier = Modifier
              .size(4.dp)
              .clip(CircleShape)
              .background(accent.copy(alpha = 0.8f)),
          )
          Text(
            text = point,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }
    }
  }
}

@Composable
private fun ToolPill(name: String, available: Boolean, source: String?) {
  val diagColors = LocalDiagnosticColors.current
  val color = if (available) diagColors.success else diagColors.error
  val background = if (available) diagColors.successContainer else diagColors.errorContainer
  Surface(shape = RoundedCornerShape(999.dp), color = background) {
    Text(
      text = buildString {
        append(name)
        append(if (available) " ✓" else " ✗")
        source?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
      },
      style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
      color = color,
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
      maxLines = 1,
      overflow = TextOverflow.Ellipsis,
    )
  }
}

@Composable
private fun WpsApRow(
  ap: WpsAccessPoint,
  selected: Boolean,
  enabled: Boolean,
  onClick: () -> Unit,
) {
  val diagColors = LocalDiagnosticColors.current
  Surface(
    shape = MaterialTheme.shapes.small,
    color = if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f) else diagColors.mutedSurface,
    border = BorderStroke(
      1.dp,
      if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f) else diagColors.cardBorder,
    ),
    modifier = Modifier
      .fillMaxWidth()
      .clickable(enabled = enabled, onClick = onClick),
  ) {
    Row(
      modifier = Modifier
        .fillMaxWidth()
        .padding(10.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          text = ap.displayName,
          style = MaterialTheme.typography.titleSmall,
          color = MaterialTheme.colorScheme.onSurface,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
        Text(
          text = buildString {
            append("MAC ")
            append(ap.bssid)
            ap.channel?.let { append(" · CH $it") }
            ap.rssiDbm?.let { append(" · $it dBm") }
            val wps = if (ap.wpsVersion.isBlank() || ap.wpsVersion == "?") "не виден" else ap.wpsVersion
            append(" · WPS $wps")
            if (ap.securityLabel.isNotBlank()) append(" · ${ap.securityLabel}")
            if (ap.vendor.isNotBlank()) append(" · ${ap.vendor}")
          },
          style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      if (ap.locked) {
        Text(
          text = "LOCKED",
          style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
          color = diagColors.error,
        )
      }
    }
  }
}

@Composable
private fun HintBox(text: String, color: Color, background: Color) {
  Surface(
    shape = MaterialTheme.shapes.small,
    color = background,
    border = BorderStroke(1.dp, color.copy(alpha = 0.25f)),
  ) {
    Text(
      text = text,
      style = MaterialTheme.typography.bodySmall,
      color = color,
      modifier = Modifier
        .fillMaxWidth()
        .padding(10.dp),
    )
  }
}
