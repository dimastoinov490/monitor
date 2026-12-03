package com.example.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FactCheck
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.RadioButtonChecked
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ModeTestOutcome
import com.example.ModeTestResult
import com.example.PhyChannelInfo
import com.example.R
import com.example.SelectedBandOption
import com.example.WifiHardwareInfo
import com.example.WifiInterfaceMode
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LocalDiagnosticColors

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InteractiveBandAndModeSelector(
  hardware: WifiHardwareInfo,
  selectedMode: WifiInterfaceMode,
  activeMode: WifiInterfaceMode?,
  selectedBand: SelectedBandOption,
  selectedChannel: PhyChannelInfo?,
  enabled: Boolean,
  onSelectMode: (WifiInterfaceMode) -> Unit,
  onSelectBand: (SelectedBandOption) -> Unit,
  onSelectChannel: (PhyChannelInfo?) -> Unit,
) {
  val diagColors = LocalDiagnosticColors.current
  val hardwareScanned = hardware.rootGranted == true && !hardware.interfaceName.isNullOrBlank()
  val has24 = !hardwareScanned || hardware.supportedBands.contains("2.4 GHz") || hardware.channelsForBand(SelectedBandOption.BAND_24).isNotEmpty()
  val has5 = !hardwareScanned || hardware.supportedBands.contains("5 GHz") || hardware.channelsForBand(SelectedBandOption.BAND_5).isNotEmpty()

  Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    // Кликабельный выбор частотного диапазона
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        Icon(
          imageVector = Icons.Rounded.Tune,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(16.dp),
        )
        Text(
          text = stringResource(R.string.hardware_label_bands),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
      ) {
        BandChoiceChip(
          label = SelectedBandOption.AUTO.label,
          selected = selectedBand == SelectedBandOption.AUTO,
          available = true,
          enabled = enabled,
          tag = "band_chip_auto",
          onClick = { onSelectBand(SelectedBandOption.AUTO) },
        )
        BandChoiceChip(
          label = if (has24) "2.4 GHz" else "2.4 GHz (нет)",
          selected = selectedBand == SelectedBandOption.BAND_24,
          available = has24,
          enabled = enabled,
          tag = "band_chip_24",
          onClick = { onSelectBand(SelectedBandOption.BAND_24) },
        )
        BandChoiceChip(
          label = if (has5) "5 GHz" else "5 GHz (нет в phy)",
          selected = selectedBand == SelectedBandOption.BAND_5,
          available = has5,
          enabled = enabled,
          tag = "band_chip_5",
          onClick = { onSelectBand(SelectedBandOption.BAND_5) },
        )
      }

      val channelList = hardware.channelsForBand(selectedBand)
      if (channelList.isNotEmpty()) {
        Text(
          text = stringResource(R.string.hardware_label_channels),
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
          modifier = Modifier.padding(top = 2.dp),
        )
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
          horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
          FilterChip(
            selected = selectedChannel == null,
            onClick = { if (enabled) onSelectChannel(null) },
            enabled = enabled,
            label = {
              Text(
                text = "Авто",
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
              )
            },
            modifier = Modifier.testTag("channel_chip_auto"),
            colors = FilterChipDefaults.filterChipColors(
              selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
              selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ),
          )
          channelList.forEach { ch ->
            val isSelected = selectedChannel?.frequencyMhz == ch.frequencyMhz
            val flags = ch.flagSummary()
            val labelText = if (flags.isNotEmpty()) {
              "CH ${ch.channel} ($flags)"
            } else {
              "CH ${ch.channel}"
            }
            FilterChip(
              selected = isSelected,
              onClick = { if (enabled) onSelectChannel(ch) },
              enabled = enabled,
              label = {
                Text(
                  text = labelText,
                  style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                )
              },
              modifier = Modifier.testTag("channel_chip_${ch.channel}"),
              colors = FilterChipDefaults.filterChipColors(
                containerColor = when {
                  ch.isDisabled -> diagColors.errorContainer.copy(alpha = 0.45f)
                  ch.isNoIr || ch.isRadarDetection -> diagColors.warningContainer.copy(alpha = 0.55f)
                  else -> diagColors.mutedSurface
                },
                labelColor = when {
                  ch.isDisabled -> diagColors.error
                  ch.isNoIr || ch.isRadarDetection -> diagColors.warning
                  else -> MaterialTheme.colorScheme.onSurface
                },
                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
              ),
            )
          }
        }
      }

      if (selectedChannel != null && (selectedChannel.isDisabled || selectedChannel.isNoIr || selectedChannel.isRadarDetection)) {
        val regBg = if (selectedChannel.isDisabled) diagColors.errorContainer else diagColors.warningContainer
        val regFg = if (selectedChannel.isDisabled) diagColors.error else diagColors.warning
        Surface(
          shape = MaterialTheme.shapes.small,
          color = regBg,
          border = BorderStroke(1.dp, regFg.copy(alpha = 0.3f)),
        ) {
          Text(
            text = buildString {
              append("CH ${selectedChannel.channel} (${selectedChannel.frequencyMhz} MHz): ")
              append(selectedChannel.flagSummary())
              append(
                if (selectedChannel.isDisabled) " — канал заблокирован драйвером."
                else " — пассивный приём (monitor/managed) работает, активное излучение (AP/IBSS) может ограничиваться.",
              )
            },
            style = MaterialTheme.typography.labelSmall,
            color = regFg,
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 10.dp, vertical = 6.dp),
          )
        }
      }
    }

    HorizontalDivider(color = diagColors.cardBorder)

    // Кликабельный выбор режимов интерфейса
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          text = stringResource(R.string.hardware_label_modes),
          style = MaterialTheme.typography.labelMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
          text = "Синий = выбран · Зелёный = активен",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        WifiInterfaceMode.entries.forEach { mode ->
          val isSelected = selectedMode == mode
          val isActive = activeMode == mode
          val isAvailable = !hardwareScanned || hardware.isModeAvailable(mode)
          val isSysfsOnlyMonitor = hardwareScanned &&
            mode == WifiInterfaceMode.MONITOR &&
            !hardware.isModeSupportedInPhy(mode) &&
            hardware.hasQcConMode

          ModeSelectorChip(
            mode = mode,
            isSelected = isSelected,
            isActive = isActive,
            isAvailable = isAvailable,
            isSysfsFallback = isSysfsOnlyMonitor,
            enabled = enabled,
            onClick = { onSelectMode(mode) },
          )
        }
      }

      val selectedAvailable = !hardwareScanned || hardware.isModeAvailable(selectedMode)
      if (hardwareScanned && !selectedAvailable) {
        Surface(
          shape = MaterialTheme.shapes.small,
          color = diagColors.errorContainer,
          border = BorderStroke(1.dp, diagColors.error.copy(alpha = 0.35f)),
          modifier = Modifier.testTag("mode_unavailable_reason"),
        ) {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Icon(
              imageVector = Icons.Rounded.Block,
              contentDescription = null,
              tint = diagColors.error,
              modifier = Modifier.size(16.dp),
            )
            Text(
              text = "Режим ${selectedMode.iwName} (${selectedMode.shortDescription}) отсутствует в iw phy для ${hardware.driverName ?: "драйвера"} (${hardware.phyName ?: "phy0"}).",
              style = MaterialTheme.typography.labelSmall,
              color = diagColors.error,
            )
          }
        }
      } else {
        Text(
          text = "Для теста: ${selectedMode.iwName} — ${selectedMode.shortDescription}" +
            if (selectedMode == WifiInterfaceMode.AP && !hardware.apMaxClientsNote.isNullOrBlank()) {
              " (${hardware.apMaxClientsNote})"
            } else "",
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
    }
  }
}

@Composable
private fun BandChoiceChip(
  label: String,
  selected: Boolean,
  available: Boolean,
  enabled: Boolean,
  tag: String,
  onClick: () -> Unit,
) {
  val diagColors = LocalDiagnosticColors.current
  FilterChip(
    selected = selected,
    onClick = onClick,
    enabled = enabled,
    label = {
      Text(
        text = label,
        style = MaterialTheme.typography.labelSmall.copy(
          fontFamily = JetBrainsMonoFontFamily,
          fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        ),
      )
    },
    modifier = Modifier
      .heightIn(min = 40.dp)
      .testTag(tag),
    colors = FilterChipDefaults.filterChipColors(
      containerColor = if (available) diagColors.mutedSurface else diagColors.errorContainer.copy(alpha = 0.4f),
      labelColor = if (available) MaterialTheme.colorScheme.onSurface else diagColors.error,
      selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
      selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
    ),
    border = FilterChipDefaults.filterChipBorder(
      enabled = enabled,
      selected = selected,
      borderColor = if (available) diagColors.cardBorder else diagColors.error.copy(alpha = 0.35f),
      selectedBorderColor = MaterialTheme.colorScheme.primary,
      selectedBorderWidth = 1.5.dp,
    ),
  )
}

@Composable
private fun ModeSelectorChip(
  mode: WifiInterfaceMode,
  isSelected: Boolean,
  isActive: Boolean,
  isAvailable: Boolean,
  isSysfsFallback: Boolean,
  enabled: Boolean,
  onClick: () -> Unit,
) {
  val diagColors = LocalDiagnosticColors.current

  val bgColor = when {
    isSelected -> MaterialTheme.colorScheme.primaryContainer
    !isAvailable -> diagColors.errorContainer.copy(alpha = 0.4f)
    isActive -> diagColors.successContainer
    else -> diagColors.mutedSurface
  }
  val borderColor = when {
    isSelected -> MaterialTheme.colorScheme.primary
    isActive -> diagColors.success
    !isAvailable -> diagColors.error.copy(alpha = 0.35f)
    else -> diagColors.cardBorder
  }
  val textColor = when {
    isSelected -> MaterialTheme.colorScheme.onPrimaryContainer
    !isAvailable -> diagColors.error
    isActive -> diagColors.success
    else -> MaterialTheme.colorScheme.onSurface
  }

  Surface(
    shape = RoundedCornerShape(10.dp),
    color = bgColor,
    border = BorderStroke(if (isSelected || isActive) 1.5.dp else 1.dp, borderColor),
    modifier = Modifier
      .heightIn(min = 40.dp)
      .clip(RoundedCornerShape(10.dp))
      .clickable(enabled = enabled, onClick = onClick)
      .testTag("mode_chip_${mode.iwName.lowercase()}"),
  ) {
    Row(
      modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      if (isActive) {
        Box(
          modifier = Modifier
            .size(8.dp)
            .clip(CircleShape)
            .background(diagColors.success),
        )
      } else if (isSelected) {
        Icon(
          imageVector = Icons.Rounded.RadioButtonChecked,
          contentDescription = null,
          tint = MaterialTheme.colorScheme.primary,
          modifier = Modifier.size(14.dp),
        )
      } else if (!isAvailable) {
        Icon(
          imageVector = Icons.Rounded.Block,
          contentDescription = null,
          tint = diagColors.error,
          modifier = Modifier.size(13.dp),
        )
      }

      Text(
        text = mode.displayLabel,
        style = MaterialTheme.typography.labelSmall.copy(
          fontFamily = JetBrainsMonoFontFamily,
          fontWeight = if (isSelected || isActive) FontWeight.Bold else FontWeight.Medium,
        ),
        color = textColor,
      )

      if (isActive) {
        Text(
          text = "Активен",
          style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
          color = diagColors.success,
        )
      } else if (!isAvailable) {
        Text(
          text = "нет",
          style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
          color = diagColors.error,
        )
      } else if (isSysfsFallback) {
        Text(
          text = "sysfs",
          style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
          color = diagColors.warning,
        )
      }
    }
  }
}

@Composable
fun ModeTestResultsSection(
  results: List<ModeTestResult>,
  onClear: () -> Unit,
  modifier: Modifier = Modifier,
) {
  val diagColors = LocalDiagnosticColors.current

  Surface(
    modifier = modifier
      .fillMaxWidth()
      .testTag("mode_results_panel"),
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
            imageVector = Icons.AutoMirrored.Rounded.FactCheck,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(20.dp),
          )
          Text(
            text = stringResource(R.string.results_section_title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
          )
        }

        if (results.isNotEmpty()) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
          ) {
            StatusPillCompact(
              text = "${results.size}/6",
              color = MaterialTheme.colorScheme.primary,
              background = MaterialTheme.colorScheme.primaryContainer,
            )
            TextButton(
              onClick = onClear,
              modifier = Modifier.testTag("clear_mode_results_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.DeleteSweep,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
              )
              Spacer(modifier = Modifier.width(4.dp))
              Text(text = stringResource(R.string.results_clear))
            }
          }
        }
      }

      if (results.isEmpty()) {
        Surface(
          shape = MaterialTheme.shapes.small,
          color = diagColors.mutedSurface,
          border = BorderStroke(1.dp, diagColors.cardBorder),
        ) {
          Text(
            text = stringResource(R.string.results_empty),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
              .fillMaxWidth()
              .padding(12.dp),
          )
        }
      } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          results.forEach { res ->
            ModeResultCard(result = res)
          }
        }
      }
    }
  }
}

@Composable
private fun ModeResultCard(result: ModeTestResult) {
  val diagColors = LocalDiagnosticColors.current
  val statusColor: Color
  val statusBg: Color
  val icon = when (result.outcome) {
    ModeTestOutcome.WORKS -> {
      statusColor = diagColors.success
      statusBg = diagColors.successContainer
      Icons.Rounded.CheckCircle
    }
    ModeTestOutcome.PARTIAL -> {
      statusColor = diagColors.warning
      statusBg = diagColors.warningContainer
      Icons.Rounded.WarningAmber
    }
    ModeTestOutcome.UNSUPPORTED -> {
      statusColor = diagColors.pending
      statusBg = diagColors.pendingContainer
      Icons.Rounded.Block
    }
    ModeTestOutcome.ERROR -> {
      statusColor = diagColors.error
      statusBg = diagColors.errorContainer
      Icons.Rounded.ErrorOutline
    }
  }

  Surface(
    modifier = Modifier
      .fillMaxWidth()
      .testTag("mode_result_${result.mode.iwName.lowercase()}"),
    shape = MaterialTheme.shapes.medium,
    color = diagColors.mutedSurface,
    border = BorderStroke(1.dp, statusColor.copy(alpha = 0.28f)),
  ) {
    Column(
      modifier = Modifier.padding(12.dp),
      verticalArrangement = Arrangement.spacedBy(6.dp),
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
            imageVector = icon,
            contentDescription = result.outcome.label,
            tint = statusColor,
            modifier = Modifier.size(18.dp),
          )
          Text(
            text = result.mode.iwName,
            style = MaterialTheme.typography.titleSmall.copy(
              fontFamily = JetBrainsMonoFontFamily,
              fontWeight = FontWeight.Bold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
          )
          StatusPillCompact(
            text = buildString {
              append(result.bandLabel)
              result.channelLabel?.let { append(" · $it") }
            },
            color = MaterialTheme.colorScheme.onSecondaryContainer,
            background = MaterialTheme.colorScheme.secondaryContainer,
          )
        }
        Spacer(modifier = Modifier.width(6.dp))
        StatusPillCompact(
          text = result.outcome.label,
          color = statusColor,
          background = statusBg,
        )
      }

      Text(
        text = result.summary,
        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
        color = MaterialTheme.colorScheme.onSurface,
      )

      if (result.details.isNotBlank()) {
        Text(
          text = result.details,
          style = MaterialTheme.typography.labelSmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }

      Text(
        text = "Проверено в ${result.timestamp}",
        style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily, fontSize = 10.sp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
    }
  }
}

@Composable
private fun StatusPillCompact(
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
      overflow = TextOverflow.Ellipsis,
    )
  }
}
