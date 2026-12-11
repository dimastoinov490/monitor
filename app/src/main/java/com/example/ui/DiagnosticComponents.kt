package com.example.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material.icons.rounded.Sensors
import androidx.compose.material.icons.rounded.SettingsBackupRestore
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.BandFilter
import com.example.CommandLogEntry
import com.example.CompatibilityLevel
import com.example.DiagnosticStep
import com.example.NetworkSortOrder
import com.example.PhyChannelInfo
import com.example.R
import com.example.ScannedWifiNetwork
import com.example.ScannerUiState
import com.example.SelectedBandOption
import com.example.StepStatus
import com.example.ToolLocation
import com.example.WifiEncryptionType
import com.example.WifiHardwareInfo
import com.example.WifiInterfaceMode
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalDiagnosticColors

@Composable
fun CompatibilityWarningBanner(
  level: CompatibilityLevel?,
  title: String?,
  reason: String?,
  modifier: Modifier = Modifier,
) {
  if (level == null || level == CompatibilityLevel.COMPATIBLE || reason.isNullOrBlank()) return
  val diagColors = LocalDiagnosticColors.current
  val isHardIncompatible = level == CompatibilityLevel.INCOMPATIBLE
  val accent = if (isHardIncompatible) diagColors.error else diagColors.warning
  val container = if (isHardIncompatible) diagColors.errorContainer else diagColors.warningContainer

  Surface(
    modifier = modifier
      .fillMaxWidth()
      .testTag("compatibility_warning_banner"),
    shape = MaterialTheme.shapes.large,
    color = container,
    border = BorderStroke(1.dp, accent.copy(alpha = 0.35f)),
  ) {
    Row(
      modifier = Modifier.padding(14.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.Top,
    ) {
      Icon(
        imageVector = if (isHardIncompatible) Icons.Rounded.ErrorOutline else Icons.Rounded.WarningAmber,
        contentDescription = stringResource(R.string.compat_warning_title),
        tint = accent,
        modifier = Modifier.size(22.dp),
      )
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
          text = title ?: stringResource(R.string.compat_warning_title),
          style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
          color = accent,
        )
        Text(
          text = reason,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurface,
        )
      }
    }
  }
}

@Composable
fun CrashRecoveryJournalBanner(
  journal: String?,
  onDismiss: () -> Unit,
  modifier: Modifier = Modifier,
) {
  if (journal.isNullOrBlank()) return
  val diagColors = LocalDiagnosticColors.current
  Surface(
    modifier = modifier
      .fillMaxWidth()
      .testTag("crash_recovery_banner"),
    shape = MaterialTheme.shapes.large,
    color = diagColors.errorContainer,
    border = BorderStroke(1.dp, diagColors.error.copy(alpha = 0.4f)),
  ) {
    Column(
      modifier = Modifier.padding(14.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Row(
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          verticalAlignment = Alignment.CenterVertically,
          modifier = Modifier.weight(1f),
        ) {
          Icon(
            imageVector = Icons.Rounded.WarningAmber,
            contentDescription = stringResource(R.string.crash_journal_title),
            tint = diagColors.error,
            modifier = Modifier.size(20.dp),
          )
          Text(
            text = stringResource(R.string.crash_journal_title),
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = diagColors.error,
          )
        }
        TextButton(
          onClick = onDismiss,
          modifier = Modifier.testTag("dismiss_crash_journal_button"),
        ) {
          Text(text = stringResource(R.string.crash_journal_dismiss))
        }
      }
      Box(
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(max = 220.dp)
          .clip(RoundedCornerShape(8.dp))
          .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.72f))
          .border(1.dp, diagColors.error.copy(alpha = 0.25f), RoundedCornerShape(8.dp))
          .padding(10.dp),
      ) {
        val journalScroll = rememberScrollState()
        SelectionContainer {
          Text(
            text = journal,
            style = MaterialTheme.typography.bodySmall.copy(
              fontFamily = JetBrainsMonoFontFamily,
              fontSize = 11.sp,
              lineHeight = 15.sp,
            ),
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier
              .fillMaxWidth()
              .verticalScroll(journalScroll),
          )
        }
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HardwareInfoCard(
  hardware: WifiHardwareInfo,
  aireplayTool: ToolLocation? = null,
  hostapdTool: ToolLocation? = null,
  selectedMode: WifiInterfaceMode = WifiInterfaceMode.MONITOR,
  activeMode: WifiInterfaceMode? = null,
  selectedBand: SelectedBandOption = SelectedBandOption.AUTO,
  selectedChannel: PhyChannelInfo? = null,
  controlsEnabled: Boolean = true,
  onSelectMode: (WifiInterfaceMode) -> Unit = {},
  onSelectBand: (SelectedBandOption) -> Unit = {},
  onSelectChannel: (PhyChannelInfo?) -> Unit = {},
  modifier: Modifier = Modifier,
) {
  val diagColors = LocalDiagnosticColors.current

  Surface(
    modifier = modifier
      .fillMaxWidth()
      .testTag("hardware_info_card"),
    shape = MaterialTheme.shapes.large,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, diagColors.cardBorder),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(12.dp),
          modifier = Modifier.weight(1f),
        ) {
          Box(
            modifier = Modifier
              .size(40.dp)
              .clip(RoundedCornerShape(10.dp))
              .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center,
          ) {
            Icon(
              imageVector = Icons.Rounded.Wifi,
              contentDescription = null,
              tint = MaterialTheme.colorScheme.primary,
              modifier = Modifier.size(22.dp),
            )
          }
          Column {
            Text(
              text = stringResource(R.string.hardware_card_title),
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
              text = hardware.deviceModel.ifBlank { stringResource(R.string.hardware_not_detected) },
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
          }
        }

        Spacer(modifier = Modifier.width(8.dp))

        when {
          hardware.isDetecting -> StatusPill(
            text = "Сканирование…",
            color = MaterialTheme.colorScheme.primary,
            background = MaterialTheme.colorScheme.primaryContainer,
          )
          hardware.rootGranted == true -> StatusPill(
            text = "Root OK",
            color = diagColors.success,
            background = diagColors.successContainer,
          )
          hardware.rootGranted == false -> StatusPill(
            text = "Нет Root",
            color = diagColors.error,
            background = diagColors.errorContainer,
          )
          else -> StatusPill(
            text = "Ожидание",
            color = diagColors.pending,
            background = diagColors.pendingContainer,
          )
        }
      }

      HorizontalDivider(color = diagColors.cardBorder)

      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HardwareSpecRow(
          label = stringResource(R.string.hardware_label_interface),
          value = buildString {
            append(hardware.interfaceName ?: stringResource(R.string.hardware_not_detected))
            if (!hardware.phyName.isNullOrBlank()) append(" (${hardware.phyName})")
            if (hardware.ifIndex != null) append(" · ifindex=${hardware.ifIndex}")
          },
          monospace = true,
        )
        HardwareSpecRow(
          label = stringResource(R.string.hardware_label_current_mode),
          value = hardware.currentMode ?: "—",
          monospace = true,
        )
        HardwareSpecRow(
          label = stringResource(R.string.hardware_label_driver),
          value = listOfNotNull(hardware.driverName, hardware.chipsetInfo)
            .joinToString(" · ")
            .ifBlank { "—" },
          monospace = true,
        )
        HardwareSpecRow(
          label = stringResource(R.string.hardware_label_kernel),
          value = hardware.kernelVersion,
          monospace = true,
        )
        if (!hardware.conModePath.isNullOrBlank()) {
          HardwareSpecRow(
            label = stringResource(R.string.hardware_label_con_mode),
            value = hardware.conModePath,
            monospace = true,
          )
        }
        if (aireplayTool != null) {
          val missing = aireplayTool.missingSharedLib
          HardwareSpecRow(
            label = stringResource(R.string.hardware_label_aireplay),
            value = when {
              !missing.isNullOrBlank() ->
                "${aireplayTool.sourceLabel} · ошибка линковки: не найдена $missing"
              aireplayTool.isAvailable ->
                "${aireplayTool.sourceLabel} (${aireplayTool.path})"
              else ->
                "не найден (jniLibs / assets / система)"
            },
            monospace = true,
            valueColor = if (!missing.isNullOrBlank()) diagColors.error else MaterialTheme.colorScheme.onSurface,
          )
        }
        if (hostapdTool != null) {
          val missing = hostapdTool.missingSharedLib
          HardwareSpecRow(
            label = stringResource(R.string.hardware_label_hostapd),
            value = when {
              !missing.isNullOrBlank() ->
                "${hostapdTool.sourceLabel} · ошибка линковки: не найдена $missing"
              hostapdTool.isAvailable ->
                "${hostapdTool.sourceLabel} (${hostapdTool.path})"
              else ->
                "не найден (опционально для SoftAP)"
            },
            monospace = true,
            valueColor = if (!missing.isNullOrBlank()) diagColors.error else MaterialTheme.colorScheme.onSurface,
          )
        }
      }

      HorizontalDivider(color = diagColors.cardBorder)

      InteractiveBandAndModeSelector(
        hardware = hardware,
        selectedMode = selectedMode,
        activeMode = activeMode,
        selectedBand = selectedBand,
        selectedChannel = selectedChannel,
        enabled = controlsEnabled,
        onSelectMode = onSelectMode,
        onSelectBand = onSelectBand,
        onSelectChannel = onSelectChannel,
      )

      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.Memory,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.size(14.dp),
        )
        Text(
          text = stringResource(R.string.hardware_internal_only_note),
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

@Composable
private fun HardwareSpecRow(
  label: String,
  value: String,
  monospace: Boolean = false,
  valueColor: Color = MaterialTheme.colorScheme.onSurface,
) {
  Row(
    modifier = Modifier.fillMaxWidth(),
    horizontalArrangement = Arrangement.SpaceBetween,
    verticalAlignment = Alignment.Top,
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.bodySmall,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
      modifier = Modifier.weight(0.40f),
    )
    Text(
      text = value,
      style = if (monospace) {
        MaterialTheme.typography.bodySmall.copy(
          fontFamily = JetBrainsMonoFontFamily,
          fontWeight = FontWeight.Medium,
        )
      } else {
        MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium)
      },
      color = valueColor,
      modifier = Modifier.weight(0.60f),
    )
  }
}

@Composable
private fun CapabilityChip(
  label: String,
  highlighted: Boolean,
) {
  val diagColors = LocalDiagnosticColors.current
  val bgColor = if (highlighted) diagColors.successContainer else diagColors.mutedSurface
  val borderColor = if (highlighted) diagColors.success.copy(alpha = 0.35f) else diagColors.cardBorder
  val textColor = if (highlighted) diagColors.success else MaterialTheme.colorScheme.onSurface

  Surface(
    shape = RoundedCornerShape(8.dp),
    color = bgColor,
    border = BorderStroke(1.dp, borderColor),
  ) {
    Text(
      text = label,
      style = MaterialTheme.typography.labelSmall.copy(
        fontFamily = JetBrainsMonoFontFamily,
        fontWeight = FontWeight.Medium,
      ),
      color = textColor,
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
    )
  }
}

@Composable
fun ActionControlsSection(
  selectedMode: WifiInterfaceMode = WifiInterfaceMode.MONITOR,
  isRunningDiagnostics: Boolean,
  isTestingAllModes: Boolean = false,
  isRestoringManagedMode: Boolean,
  isScanningNetworks: Boolean,
  onRunDiagnostics: () -> Unit,
  onRunAllModes: () -> Unit = {},
  onRestoreManagedMode: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val busy = isRunningDiagnostics || isRestoringManagedMode

  Column(
    modifier = modifier
      .fillMaxWidth()
      .testTag("actions_row"),
    verticalArrangement = Arrangement.spacedBy(10.dp),
  ) {
    BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
      val useRow = maxWidth >= 520.dp
      if (useRow) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          RunDiagnosticsButton(
            selectedMode = selectedMode,
            isRunning = isRunningDiagnostics && !isTestingAllModes,
            enabled = !busy && !isScanningNetworks,
            onClick = onRunDiagnostics,
            modifier = Modifier.weight(1f),
          )
          RestoreManagedButton(
            isRestoring = isRestoringManagedMode,
            enabled = !busy,
            onClick = onRestoreManagedMode,
            modifier = Modifier.weight(1f),
          )
        }
      } else {
        Column(
          modifier = Modifier.fillMaxWidth(),
          verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          RunDiagnosticsButton(
            selectedMode = selectedMode,
            isRunning = isRunningDiagnostics && !isTestingAllModes,
            enabled = !busy && !isScanningNetworks,
            onClick = onRunDiagnostics,
            modifier = Modifier.fillMaxWidth(),
          )
          RestoreManagedButton(
            isRestoring = isRestoringManagedMode,
            enabled = !busy,
            onClick = onRestoreManagedMode,
            modifier = Modifier.fillMaxWidth(),
          )
        }
      }
    }

    FilledTonalButton(
      onClick = onRunAllModes,
      enabled = !busy && !isScanningNetworks,
      modifier = Modifier
        .fillMaxWidth()
        .heightIn(min = 48.dp)
        .testTag("run_all_modes_button"),
      shape = MaterialTheme.shapes.medium,
      contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
    ) {
      if (isTestingAllModes) {
        CircularProgressIndicator(
          modifier = Modifier.size(18.dp),
          strokeWidth = 2.dp,
          color = MaterialTheme.colorScheme.primary,
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = stringResource(R.string.action_running_all_modes))
      } else {
        Text(text = stringResource(R.string.action_run_all_modes))
      }
    }
  }
}

@Composable
private fun RunDiagnosticsButton(
  selectedMode: WifiInterfaceMode,
  isRunning: Boolean,
  enabled: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  Button(
    onClick = onClick,
    enabled = enabled,
    modifier = modifier
      .heightIn(min = 48.dp)
      .testTag("run_diagnostics_button"),
    shape = MaterialTheme.shapes.medium,
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    colors = ButtonDefaults.buttonColors(
      containerColor = MaterialTheme.colorScheme.primary,
      contentColor = MaterialTheme.colorScheme.onPrimary,
    ),
  ) {
    if (isRunning) {
      CircularProgressIndicator(
        modifier = Modifier.size(18.dp),
        strokeWidth = 2.dp,
        color = MaterialTheme.colorScheme.onPrimary,
      )
      Spacer(modifier = Modifier.width(8.dp))
      Text(
        text = "Тест: ${selectedMode.iwName}…",
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    } else {
      Icon(
        imageVector = Icons.Rounded.PlayArrow,
        contentDescription = null,
        modifier = Modifier.size(20.dp),
      )
      Spacer(modifier = Modifier.width(8.dp))
      Text(
        text = "Запустить тест: ${selectedMode.iwName}",
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
private fun RestoreManagedButton(
  isRestoring: Boolean,
  enabled: Boolean,
  onClick: () -> Unit,
  modifier: Modifier = Modifier,
) {
  OutlinedButton(
    onClick = onClick,
    enabled = enabled,
    modifier = modifier
      .heightIn(min = 48.dp)
      .testTag("restore_managed_button"),
    shape = MaterialTheme.shapes.medium,
    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
  ) {
    if (isRestoring) {
      CircularProgressIndicator(
        modifier = Modifier.size(18.dp),
        strokeWidth = 2.dp,
        color = MaterialTheme.colorScheme.primary,
      )
      Spacer(modifier = Modifier.width(8.dp))
      Text(
        text = stringResource(R.string.action_restoring_managed),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    } else {
      Icon(
        imageVector = Icons.Rounded.SettingsBackupRestore,
        contentDescription = null,
        modifier = Modifier.size(18.dp),
      )
      Spacer(modifier = Modifier.width(8.dp))
      Text(
        text = stringResource(R.string.action_restore_managed),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
    }
  }
}

@Composable
fun DiagnosticChecklistSection(
  steps: List<DiagnosticStep>,
  modifier: Modifier = Modifier,
) {
  Column(
    modifier = modifier
      .fillMaxWidth()
      .testTag("diagnostic_checklist"),
    verticalArrangement = Arrangement.spacedBy(8.dp),
  ) {
    Text(
      text = stringResource(R.string.checklist_section_title),
      style = MaterialTheme.typography.titleMedium,
      color = MaterialTheme.colorScheme.onBackground,
      modifier = Modifier.padding(horizontal = 2.dp),
    )

    steps.forEach { step ->
      DiagnosticStepCard(step = step)
    }
  }
}

@Composable
private fun DiagnosticStepCard(step: DiagnosticStep) {
  val diagColors = LocalDiagnosticColors.current

  val statusColor: Color
  val statusBg: Color
  val statusLabel: String
  when (step.status) {
    StepStatus.PENDING -> {
      statusColor = diagColors.pending
      statusBg = diagColors.pendingContainer
      statusLabel = stringResource(R.string.status_pending)
    }
    StepStatus.RUNNING -> {
      statusColor = MaterialTheme.colorScheme.primary
      statusBg = MaterialTheme.colorScheme.primaryContainer
      statusLabel = stringResource(R.string.status_running)
    }
    StepStatus.SUCCESS -> {
      statusColor = diagColors.success
      statusBg = diagColors.successContainer
      statusLabel = stringResource(R.string.status_success)
    }
    StepStatus.PARTIAL -> {
      statusColor = diagColors.warning
      statusBg = diagColors.warningContainer
      statusLabel = stringResource(R.string.status_partial)
    }
    StepStatus.FAILED -> {
      statusColor = diagColors.error
      statusBg = diagColors.errorContainer
      statusLabel = step.statusLabel ?: stringResource(R.string.status_failed)
    }
  }

  val animatedBorder by animateColorAsState(
    targetValue = if (step.status == StepStatus.RUNNING) {
      MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
    } else {
      diagColors.cardBorder
    },
    label = "step_border",
  )

  Surface(
    modifier = Modifier
      .fillMaxWidth()
      .testTag("diagnostic_step_${step.number}"),
    shape = MaterialTheme.shapes.medium,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, animatedBorder),
  ) {
    Row(
      modifier = Modifier.padding(14.dp),
      horizontalArrangement = Arrangement.spacedBy(12.dp),
      verticalAlignment = Alignment.Top,
    ) {
      Box(
        modifier = Modifier
          .size(36.dp)
          .clip(CircleShape)
          .background(statusBg),
        contentAlignment = Alignment.Center,
      ) {
        when (step.status) {
          StepStatus.PENDING -> Icon(
            imageVector = Icons.Rounded.RadioButtonUnchecked,
            contentDescription = statusLabel,
            tint = statusColor,
            modifier = Modifier.size(18.dp),
          )
          StepStatus.RUNNING -> CircularProgressIndicator(
            modifier = Modifier.size(18.dp),
            strokeWidth = 2.dp,
            color = statusColor,
          )
          StepStatus.SUCCESS -> Icon(
            imageVector = Icons.Rounded.CheckCircle,
            contentDescription = statusLabel,
            tint = statusColor,
            modifier = Modifier.size(20.dp),
          )
          StepStatus.PARTIAL -> Icon(
            imageVector = Icons.Rounded.WarningAmber,
            contentDescription = statusLabel,
            tint = statusColor,
            modifier = Modifier.size(20.dp),
          )
          StepStatus.FAILED -> Icon(
            imageVector = Icons.Rounded.Cancel,
            contentDescription = statusLabel,
            tint = statusColor,
            modifier = Modifier.size(20.dp),
          )
        }
      }

      Column(
        modifier = Modifier.weight(1f),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(
            text = step.title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(1f),
          )
          Spacer(modifier = Modifier.width(8.dp))
          StatusPill(
            text = statusLabel,
            color = statusColor,
            background = statusBg,
          )
        }

        Text(
          text = step.detail,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MonitorNetworksSection(
  scanner: ScannerUiState,
  canToggleScan: Boolean,
  onToggleScan: () -> Unit,
  onBandFilterChange: (BandFilter) -> Unit,
  onSortOrderChange: (NetworkSortOrder) -> Unit,
  onToggleHoppingPause: () -> Unit,
  onToggleChannelLock: (Int?) -> Unit,
  wpsEnabledBssids: Set<String> = emptySet(),
  onSelectForWps: (ScannedWifiNetwork) -> Unit = {},
  modifier: Modifier = Modifier,
) {
  val diagColors = LocalDiagnosticColors.current

  Surface(
    modifier = modifier
      .fillMaxWidth()
      .testTag("monitor_networks_panel"),
    shape = MaterialTheme.shapes.large,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, diagColors.cardBorder),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.weight(1f),
        ) {
          Icon(
            imageVector = Icons.Rounded.Sensors,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
          )
          Column {
            Text(
              text = stringResource(R.string.scanner_section_title),
              style = MaterialTheme.typography.titleMedium,
              color = MaterialTheme.colorScheme.onSurface,
              maxLines = 2,
              overflow = TextOverflow.Ellipsis,
            )
            if (scanner.isScanning && scanner.activeChannel != null) {
              val lockNote = if (scanner.lockedChannel != null) " [зафиксирован]"
              else if (scanner.isHoppingPaused) " [пауза]"
              else ""
              Text(
                text = "CH ${scanner.activeChannel} (${scanner.activeBand ?: "—"})$lockNote · кадров: ${scanner.capturedFramesCount}",
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                color = MaterialTheme.colorScheme.primary,
              )
            }
          }
        }

        Spacer(modifier = Modifier.width(8.dp))

        StatusPill(
          text = "${scanner.visibleNetworks.size}/${scanner.allNetworks.size}",
          color = if (scanner.visibleNetworks.isNotEmpty()) diagColors.success else diagColors.pending,
          background = if (scanner.visibleNetworks.isNotEmpty()) diagColors.successContainer else diagColors.pendingContainer,
        )
      }

      FilledTonalButton(
        onClick = onToggleScan,
        enabled = canToggleScan || scanner.isScanning,
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(min = 48.dp)
          .testTag("toggle_scan_button"),
        shape = MaterialTheme.shapes.medium,
      ) {
        if (scanner.isScanning) {
          Icon(
            imageVector = Icons.Rounded.Stop,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(text = stringResource(R.string.scanner_stop_button))
        } else {
          Icon(
            imageVector = Icons.Rounded.Sensors,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
          )
          Spacer(modifier = Modifier.width(8.dp))
          Text(text = stringResource(R.string.scanner_start_button))
        }
      }

      // Фильтр диапазонов (Все / 2.4 GHz / 5 GHz) + управление переключением каналов (Пауза / Фиксация)
      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
      ) {
        FilterChip(
          selected = scanner.bandFilter == BandFilter.ALL,
          onClick = { onBandFilterChange(BandFilter.ALL) },
          label = { Text(stringResource(R.string.scanner_filter_all)) },
          modifier = Modifier.testTag("filter_band_all"),
          colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
          ),
        )
        FilterChip(
          selected = scanner.bandFilter == BandFilter.BAND_24,
          onClick = { onBandFilterChange(BandFilter.BAND_24) },
          label = { Text(stringResource(R.string.scanner_filter_24)) },
          modifier = Modifier.testTag("filter_band_24"),
          colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
          ),
        )
        FilterChip(
          selected = scanner.bandFilter == BandFilter.BAND_5,
          onClick = { onBandFilterChange(BandFilter.BAND_5) },
          label = { Text(stringResource(R.string.scanner_filter_5)) },
          modifier = Modifier.testTag("filter_band_5"),
          colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
            selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
          ),
        )
        FilterChip(
          selected = scanner.isHoppingPaused,
          onClick = onToggleHoppingPause,
          leadingIcon = {
            Icon(
              imageVector = if (scanner.isHoppingPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
              contentDescription = null,
              modifier = Modifier.size(16.dp),
            )
          },
          label = {
            Text(
              if (scanner.isHoppingPaused) stringResource(R.string.scanner_resume_hop)
              else stringResource(R.string.scanner_pause_hop),
            )
          },
          modifier = Modifier.testTag("toggle_hop_pause_button"),
        )
        FilterChip(
          selected = scanner.lockedChannel != null,
          onClick = { onToggleChannelLock(scanner.activeChannel) },
          leadingIcon = {
            Icon(
              imageVector = if (scanner.lockedChannel != null) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
              contentDescription = null,
              modifier = Modifier.size(16.dp),
            )
          },
          label = {
            Text(
              if (scanner.lockedChannel != null) "CH ${scanner.lockedChannel}"
              else stringResource(R.string.scanner_lock_channel),
            )
          },
          modifier = Modifier.testTag("lock_channel_button"),
        )
      }

      // Сортировка списка сетей
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.fillMaxWidth(),
      ) {
        Text(
          text = "Сортировка:",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        listOf(
          NetworkSortOrder.RSSI_DESC to "Сигнал",
          NetworkSortOrder.CHANNEL_ASC to "Канал",
          NetworkSortOrder.SSID_ASC to "SSID",
        ).forEach { (order, title) ->
          FilterChip(
            selected = scanner.sortOrder == order,
            onClick = { onSortOrderChange(order) },
            label = { Text(title, style = MaterialTheme.typography.labelSmall) },
            modifier = Modifier.testTag("sort_${order.name.lowercase()}"),
          )
        }
      }

      if (!scanner.statusMessage.isNullOrBlank()) {
        Text(
          text = scanner.statusMessage,
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      if (scanner.visibleNetworks.isEmpty()) {
        Surface(
          shape = MaterialTheme.shapes.small,
          color = diagColors.mutedSurface,
          border = BorderStroke(1.dp, diagColors.cardBorder),
        ) {
          Text(
            text = stringResource(R.string.scanner_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
              .fillMaxWidth()
              .padding(12.dp),
          )
        }
      } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          if (scanner.allNetworks.isNotEmpty()) {
            SecuritySummaryLine(networks = scanner.allNetworks, wpsEnabledBssids = wpsEnabledBssids)
          }
          scanner.visibleNetworks.forEach { net ->
            ScannedNetworkRow(
              network = net,
              isChannelLocked = scanner.lockedChannel != null && scanner.lockedChannel == net.channel,
              hasWps = wpsEnabledBssids.contains(net.bssid),
              onLockChannel = { ch -> onToggleChannelLock(ch) },
              onSelectForWps = { onSelectForWps(net) },
            )
          }
        }
      }
    }
  }
}

/** Короткая сводка: какие типы защиты встречаются в эфире и у скольких сетей включён WPS. */
@Composable
private fun SecuritySummaryLine(
  networks: List<ScannedWifiNetwork>,
  wpsEnabledBssids: Set<String>,
) {
  val counts = networks.groupingBy { it.encryption }.eachCount()
  val order = listOf(
    WifiEncryptionType.WPA3,
    WifiEncryptionType.WPA2_WPA3,
    WifiEncryptionType.WPA2,
    WifiEncryptionType.WPA_WPA2,
    WifiEncryptionType.ENTERPRISE,
    WifiEncryptionType.OWE,
    WifiEncryptionType.WPA,
    WifiEncryptionType.WEP,
    WifiEncryptionType.OPEN,
  )
  val parts = order.mapNotNull { type ->
    val n = counts[type] ?: return@mapNotNull null
    "${type.label}: $n"
  }
  val wpsCount = networks.count { wpsEnabledBssids.contains(it.bssid) }
  val clientsInAir = networks.sumOf { it.clientCount }
  if (parts.isEmpty() && wpsCount == 0 && clientsInAir == 0) return
  Text(
    text = buildString {
      append("Защита в эфире — ")
      append(parts.joinToString(" · ").ifBlank { "нет данных" })
      if (wpsCount > 0) append(" · WPS включён: $wpsCount")
      if (clientsInAir > 0) append(" · клиентов в эфире: $clientsInAir")
    },
    style = MaterialTheme.typography.labelSmall,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.testTag("security_summary"),
  )
}

@Composable
private fun ScannedNetworkRow(
  network: ScannedWifiNetwork,
  isChannelLocked: Boolean,
  hasWps: Boolean,
  onLockChannel: (Int?) -> Unit,
  onSelectForWps: () -> Unit = {},
) {
  val diagColors = LocalDiagnosticColors.current
  val rssi = network.rssiDbm
  val rssiColor = when {
    rssi == null -> diagColors.pending
    rssi >= -60 -> diagColors.success
    rssi >= -75 -> diagColors.warning
    else -> diagColors.error
  }
  val rssiBg = when {
    rssi == null -> diagColors.pendingContainer
    rssi >= -60 -> diagColors.successContainer
    rssi >= -75 -> diagColors.warningContainer
    else -> diagColors.errorContainer
  }

  val encColor = when (network.encryption) {
    WifiEncryptionType.OPEN -> diagColors.warning
    WifiEncryptionType.WEP -> diagColors.error
    WifiEncryptionType.WPA3 -> diagColors.success
    else -> MaterialTheme.colorScheme.primary
  }
  val encBg = when (network.encryption) {
    WifiEncryptionType.OPEN -> diagColors.warningContainer
    WifiEncryptionType.WEP -> diagColors.errorContainer
    WifiEncryptionType.WPA3 -> diagColors.successContainer
    else -> MaterialTheme.colorScheme.primaryContainer
  }

  Surface(
    onClick = { if (network.channel != null) onLockChannel(network.channel) },
    shape = MaterialTheme.shapes.small,
    color = if (isChannelLocked) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f) else diagColors.mutedSurface,
    border = BorderStroke(
      1.dp,
      if (isChannelLocked) MaterialTheme.colorScheme.primary.copy(alpha = 0.45f) else diagColors.cardBorder,
    ),
  ) {
    Column(
      modifier = Modifier
        .fillMaxWidth()
        .padding(10.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = network.ssid,
          style = MaterialTheme.typography.titleSmall.copy(
            fontStyle = if (network.isHiddenSsid) FontStyle.Italic else FontStyle.Normal,
          ),
          color = if (network.isHiddenSsid) {
            MaterialTheme.colorScheme.onSurfaceVariant
          } else {
            MaterialTheme.colorScheme.onSurface
          },
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        StatusPill(
          text = if (rssi != null) "$rssi dBm" else "— dBm",
          color = rssiColor,
          background = rssiBg,
        )
      }

      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = buildString {
            append(network.bssid)
            network.channel?.let { append(" · CH $it") }
            if (network.band != "—") append(" (${network.band})")
            append(" · ×${network.frameCount}")
          },
          style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
          modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        StatusPill(
          text = network.encryption.label,
          color = encColor,
          background = encBg,
        )
        TextButton(
          onClick = onSelectForWps,
          contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
          modifier = Modifier
            .padding(start = 4.dp)
            .testTag("network_wps_button"),
        ) {
          Text(text = "WPS", style = MaterialTheme.typography.labelSmall)
        }
      }

      Text(
        text = buildString {
          append("Защита: ")
          append(network.encryption.securityLabel)
          network.cipher?.let { append(" · шифр $it") }
          network.akm?.let { append(" · ключ $it") }
          append(if (hasWps) " · WPS включён" else " · WPS не виден")
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.testTag("network_security_detail"),
      )

      if (network.clientCount > 0) {
        Text(
          text = "Клиентов в эфире: ${network.clientCount} (посчитано по MAC кадров)",
          style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
          color = diagColors.success,
          modifier = Modifier.testTag("network_client_count"),
        )
      }
    }
  }
}

@Composable
private fun StatusPill(
  text: String,
  color: Color,
  background: Color,
) {
  Surface(
    shape = RoundedCornerShape(999.dp),
    color = background,
  ) {
    Text(
      text = text,
      style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
      color = color,
      modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
      maxLines = 1,
    )
  }
}

@Composable
fun LogsAndDriverSection(
  commandLogs: List<CommandLogEntry>,
  rawDriverOutput: String,
  onCopyReport: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val diagColors = LocalDiagnosticColors.current
  var selectedTab by rememberSaveable { mutableIntStateOf(0) }

  Surface(
    modifier = modifier
      .fillMaxWidth()
      .testTag("logs_panel"),
    shape = MaterialTheme.shapes.large,
    color = MaterialTheme.colorScheme.surface,
    border = BorderStroke(1.dp, diagColors.cardBorder),
  ) {
    Column(
      modifier = Modifier.padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Row(
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(8.dp),
          modifier = Modifier.weight(1f),
        ) {
          Icon(
            imageVector = Icons.Rounded.Terminal,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
          )
          Text(
            text = stringResource(R.string.logs_section_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }

        TextButton(
          onClick = onCopyReport,
          modifier = Modifier
            .heightIn(min = 48.dp)
            .testTag("copy_report_button"),
        ) {
          Icon(
            imageVector = Icons.Rounded.ContentCopy,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
          )
          Spacer(modifier = Modifier.width(6.dp))
          Text(text = stringResource(R.string.logs_copy_report))
        }
      }

      SingleChoiceSegmentedButtonRow(
        modifier = Modifier.fillMaxWidth(),
      ) {
        SegmentedButton(
          selected = selectedTab == 0,
          onClick = { selectedTab = 0 },
          shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
          modifier = Modifier.testTag("tab_command_logs"),
          colors = SegmentedButtonDefaults.colors(
            activeContainerColor = MaterialTheme.colorScheme.primaryContainer,
            activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            inactiveContainerColor = MaterialTheme.colorScheme.surface,
            inactiveContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
          ),
        ) {
          Text(
            text = "${stringResource(R.string.logs_tab_commands)} (${commandLogs.size})",
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
        SegmentedButton(
          selected = selectedTab == 1,
          onClick = { selectedTab = 1 },
          shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
          modifier = Modifier.testTag("tab_raw_driver"),
          colors = SegmentedButtonDefaults.colors(
            activeContainerColor = MaterialTheme.colorScheme.primaryContainer,
            activeContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            inactiveContainerColor = MaterialTheme.colorScheme.surface,
            inactiveContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
          ),
        ) {
          Text(
            text = stringResource(R.string.logs_tab_raw_driver),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
          )
        }
      }

      Box(
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(min = 180.dp, max = 380.dp)
          .clip(MaterialTheme.shapes.small)
          .background(diagColors.mutedSurface)
          .border(1.dp, diagColors.cardBorder, MaterialTheme.shapes.small)
          .padding(12.dp),
      ) {
        if (selectedTab == 0) {
          if (commandLogs.isEmpty()) {
            Text(
              text = stringResource(R.string.logs_empty),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          } else {
            val vScroll = rememberScrollState()
            SelectionContainer {
              Column(
                modifier = Modifier
                  .fillMaxWidth()
                  .verticalScroll(vScroll),
                verticalArrangement = Arrangement.spacedBy(10.dp),
              ) {
                commandLogs.forEach { entry ->
                  CommandLogBlock(entry = entry)
                }
              }
            }
          }
        } else {
          if (rawDriverOutput.isBlank()) {
            Text(
              text = stringResource(R.string.raw_driver_empty),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          } else {
            val vScroll = rememberScrollState()
            val hScroll = rememberScrollState()
            SelectionContainer {
              Text(
                text = rawDriverOutput,
                style = MaterialTheme.typography.bodySmall.copy(
                  fontFamily = JetBrainsMonoFontFamily,
                  fontSize = 11.5.sp,
                  lineHeight = 16.sp,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                  .fillMaxWidth()
                  .verticalScroll(vScroll)
                  .horizontalScroll(hScroll),
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun CommandLogBlock(entry: CommandLogEntry) {
  val diagColors = LocalDiagnosticColors.current
  val stepBadge = entry.stepLabel?.takeIf { it.isNotBlank() }
  if (entry.isPreExecutionNote) {
    val isErr = entry.exitCode != 0
    Surface(
      modifier = Modifier.fillMaxWidth(),
      shape = RoundedCornerShape(8.dp),
      color = if (isErr) diagColors.errorContainer else MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f),
      border = BorderStroke(
        1.dp,
        if (isErr) diagColors.error.copy(alpha = 0.35f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.25f),
      ),
    ) {
      Column(
        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
      ) {
        if (stepBadge != null) {
          Text(
            text = stepBadge,
            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
            color = if (isErr) diagColors.error else MaterialTheme.colorScheme.primary,
          )
        }
        Text(
          text = "[${entry.timestamp}] ${entry.command}",
          style = MaterialTheme.typography.bodySmall.copy(
            fontWeight = FontWeight.Medium,
            fontSize = 11.5.sp,
          ),
          color = if (isErr) diagColors.error else MaterialTheme.colorScheme.onPrimaryContainer,
        )
      }
    }
    return
  }

  val exitOk = entry.exitCode == 0 && !entry.timedOut

  Column(
    modifier = Modifier
      .fillMaxWidth()
      .clip(RoundedCornerShape(8.dp))
      .background(if (exitOk) MaterialTheme.colorScheme.surface else diagColors.errorContainer.copy(alpha = 0.32f))
      .border(
        1.dp,
        if (exitOk) diagColors.cardBorder else diagColors.error.copy(alpha = 0.45f),
        RoundedCornerShape(8.dp),
      )
      .padding(10.dp),
    verticalArrangement = Arrangement.spacedBy(4.dp),
  ) {
    Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(
        text = buildString {
          if (stepBadge != null) append("$stepBadge · ")
          append("${entry.timestamp} · ${entry.durationMs} мс")
        },
        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
        color = if (exitOk) MaterialTheme.colorScheme.onSurfaceVariant else diagColors.error,
        modifier = Modifier.weight(1f),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
      )
      Spacer(modifier = Modifier.width(6.dp))
      Text(
        text = if (entry.timedOut) "TIMEOUT (exit=${entry.exitCode})" else "exit=${entry.exitCode}",
        style = MaterialTheme.typography.labelSmall.copy(
          fontFamily = JetBrainsMonoFontFamily,
          fontWeight = FontWeight.SemiBold,
        ),
        color = if (exitOk) diagColors.success else diagColors.error,
      )
    }

    Text(
      text = "# ${entry.command}",
      style = MaterialTheme.typography.bodySmall.copy(
        fontFamily = JetBrainsMonoFontFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
      ),
      color = MaterialTheme.colorScheme.primary,
    )

    if (entry.stdout.isNotBlank()) {
      Text(
        text = entry.stdout,
        style = MaterialTheme.typography.bodySmall.copy(
          fontFamily = JetBrainsMonoFontFamily,
          fontSize = 11.sp,
          lineHeight = 15.sp,
        ),
        color = MaterialTheme.colorScheme.onSurface,
      )
    }

    if (entry.stderr.isNotBlank() || !exitOk) {
      Text(
        text = "STDERR: ${entry.stderr.ifBlank { "(пусто)" }}",
        style = MaterialTheme.typography.bodySmall.copy(
          fontFamily = JetBrainsMonoFontFamily,
          fontSize = 11.sp,
          lineHeight = 15.sp,
        ),
        color = diagColors.error,
      )
    }
  }
}
