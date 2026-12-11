package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.AboutSection
import com.example.ui.ActionControlsSection
import com.example.ui.CompatibilityWarningBanner
import com.example.ui.CrashRecoveryJournalBanner
import com.example.ui.DiagnosticChecklistSection
import com.example.ui.HardwareInfoCard
import com.example.ui.LogsAndDriverSection
import com.example.ui.ModeTestResultsSection
import com.example.ui.MonitorNetworksSection
import com.example.ui.WpsPixieSection
import com.example.ui.theme.LocalDiagnosticColors
import com.example.ui.theme.WiFiMonitorTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      WiFiMonitorTheme {
        val context = LocalContext.current
        val vm: MonitorTesterViewModel = viewModel(
          factory = remember(context) { MonitorTesterViewModel.factory(context) },
        )
        MonitorTesterScreen(viewModel = vm)
      }
    }
  }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MonitorTesterScreen(
  viewModel: MonitorTesterViewModel,
) {
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val snackbarHostState = remember { SnackbarHostState() }
  val clipboardManager = LocalClipboardManager.current
  val coroutineScope = rememberCoroutineScope()
  val context = LocalContext.current
  val diagColors = LocalDiagnosticColors.current

  LaunchedEffect(uiState.lastRestoredMessage) {
    val msg = uiState.lastRestoredMessage
    if (!msg.isNullOrBlank()) {
      snackbarHostState.showSnackbar(msg)
      viewModel.clearRestoredMessage()
    }
  }

  Scaffold(
    modifier = Modifier.fillMaxSize(),
    containerColor = MaterialTheme.colorScheme.background,
    contentWindowInsets = WindowInsets.safeDrawing,
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    topBar = {
      Column {
        TopAppBar(
          colors = TopAppBarDefaults.topAppBarColors(
            containerColor = MaterialTheme.colorScheme.surface,
            titleContentColor = MaterialTheme.colorScheme.onSurface,
          ),
          title = {
            Column {
              Text(
                text = stringResource(R.string.header_title),
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
              Text(
                text = stringResource(R.string.header_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          },
          actions = {
            IconButton(
              onClick = { viewModel.refreshHardwareInfo() },
              enabled = !uiState.isRunningDiagnostics &&
                !uiState.isRestoringManagedMode &&
                !uiState.isScanningNetworks &&
                !uiState.hardware.isDetecting,
              modifier = Modifier
                .size(48.dp)
                .testTag("refresh_hardware_button"),
            ) {
              Icon(
                imageVector = Icons.Rounded.Refresh,
                contentDescription = stringResource(R.string.refresh_hardware_cd),
                tint = MaterialTheme.colorScheme.primary,
              )
            }
          },
        )
        HorizontalDivider(color = diagColors.cardBorder)
      }
    },
  ) { innerPadding ->
    val onCopyReport: () -> Unit = {
      val report = viewModel.buildClipboardReport()
      clipboardManager.setText(AnnotatedString(report))
      coroutineScope.launch {
        snackbarHostState.showSnackbar(context.getString(R.string.logs_copied_snackbar))
      }
    }

    val canToggleScan = !uiState.isRunningDiagnostics && !uiState.isRestoringManagedMode

    BoxWithConstraints(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding),
    ) {
      val isExpandedLayout = maxWidth >= 840.dp

      if (isExpandedLayout) {
        Row(
          modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 24.dp, vertical = 16.dp),
          horizontalArrangement = Arrangement.spacedBy(20.dp),
        ) {
          LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
          ) {
            if (!uiState.unfinishedRecoveryJournal.isNullOrBlank()) {
              item {
                CrashRecoveryJournalBanner(
                  journal = uiState.unfinishedRecoveryJournal,
                  onDismiss = { viewModel.dismissCrashRecoveryJournal() },
                )
              }
            }
            item {
              CompatibilityWarningBanner(
                level = uiState.compatibilityLevel,
                title = uiState.compatibilityWarningTitle,
                reason = uiState.compatibilityWarningReason,
              )
            }
            item {
              HardwareInfoCard(
                hardware = uiState.hardware,
                aireplayTool = uiState.tools["aireplay-ng"],
                hostapdTool = uiState.tools["hostapd"],
                selectedMode = uiState.selectedMode,
                activeMode = uiState.activeInterfaceMode,
                selectedBand = uiState.selectedBand,
                selectedChannel = uiState.selectedChannel,
                controlsEnabled = !uiState.isRunningDiagnostics && !uiState.isRestoringManagedMode,
                onSelectMode = { viewModel.selectMode(it) },
                onSelectBand = { viewModel.selectBand(it) },
                onSelectChannel = { viewModel.selectChannel(it) },
              )
            }
            item {
              ActionControlsSection(
                selectedMode = uiState.selectedMode,
                isRunningDiagnostics = uiState.isRunningDiagnostics,
                isTestingAllModes = uiState.isTestingAllModes,
                isRestoringManagedMode = uiState.isRestoringManagedMode,
                isScanningNetworks = uiState.isScanningNetworks,
                onRunDiagnostics = { viewModel.runSelectedModeTest() },
                onRunAllModes = { viewModel.runAllModeTests() },
                onRestoreManagedMode = { viewModel.restoreManagedMode() },
              )
            }
            item {
              DiagnosticChecklistSection(steps = uiState.steps)
            }
          }

          LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            contentPadding = PaddingValues(bottom = 24.dp),
          ) {
            item {
              MonitorNetworksSection(
                scanner = uiState.scanner,
                canToggleScan = canToggleScan,
                onToggleScan = { viewModel.toggleMonitorScan() },
                onBandFilterChange = { viewModel.setBandFilter(it) },
                onSortOrderChange = { viewModel.setSortOrder(it) },
                onToggleHoppingPause = { viewModel.toggleHoppingPaused() },
                onToggleChannelLock = { viewModel.toggleChannelLock(it) },
                wpsEnabledBssids = (uiState.wps.androidAccessPoints + uiState.wps.monitorAccessPoints)
                  .map { it.bssid }
                  .toSet(),
                onSelectForWps = { viewModel.prepareWpsFromNetwork(it) },
              )
            }
            item {
              WpsPixieSection(
                state = uiState.wps,
                toolsReady = !uiState.isRunningDiagnostics && !uiState.isRestoringManagedMode,
                onRefreshTools = { viewModel.refreshWpsTools() },
                onScan = { viewModel.scanWpsNetworks() },
                onScanSource = { viewModel.setWpsScanSource(it) },
                onCancel = { viewModel.cancelWps() },
                onSelect = { viewModel.selectWpsAccessPoint(it) },
                onAttack = { mode -> viewModel.startPixieDustAttack(mode) },
                onCrackNetwork = { viewModel.startNetworkCrack() },
                onWifite = { viewModel.startWifiteNetwork() },
                onCancelWifite = { viewModel.cancelWifite() },
                onPrepareLinux = { viewModel.prepareLinuxEnvironment() },
                onPickCapture = { uri -> viewModel.pickAircrackCapture(uri) },
                onPickWordlist = { uri -> viewModel.pickAircrackWordlist(uri) },
                onUseBuiltinWordlist = { viewModel.useBuiltinWordlist() },
                onCrack = { viewModel.startAircrackCrack() },
                onCancelCrack = { viewModel.cancelAircrack() },
              )
            }
            item {
              LogsAndDriverSection(
                commandLogs = uiState.commandLogs,
                rawDriverOutput = uiState.rawDriverOutput,
                onCopyReport = onCopyReport,
              )
            }
            item {
              ModeTestResultsSection(
                results = uiState.modeTestResults,
                onClear = { viewModel.clearModeResults() },
              )
            }
            item {
              AboutSection(
                hardware = uiState.hardware,
                tools = uiState.tools,
              )
            }
          }
        }
      } else {
        Box(
          modifier = Modifier.fillMaxSize(),
          contentAlignment = Alignment.TopCenter,
        ) {
          LazyColumn(
            modifier = Modifier
              .fillMaxWidth()
              .widthIn(max = 680.dp)
              .testTag("main_list"),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
          ) {
            if (!uiState.unfinishedRecoveryJournal.isNullOrBlank()) {
              item {
                CrashRecoveryJournalBanner(
                  journal = uiState.unfinishedRecoveryJournal,
                  onDismiss = { viewModel.dismissCrashRecoveryJournal() },
                )
              }
            }
            if (uiState.compatibilityLevel != null &&
              uiState.compatibilityLevel != CompatibilityLevel.COMPATIBLE &&
              !uiState.compatibilityWarningReason.isNullOrBlank()
            ) {
              item {
                CompatibilityWarningBanner(
                  level = uiState.compatibilityLevel,
                  title = uiState.compatibilityWarningTitle,
                  reason = uiState.compatibilityWarningReason,
                )
              }
            }
            item {
              HardwareInfoCard(
                hardware = uiState.hardware,
                aireplayTool = uiState.tools["aireplay-ng"],
                hostapdTool = uiState.tools["hostapd"],
                selectedMode = uiState.selectedMode,
                activeMode = uiState.activeInterfaceMode,
                selectedBand = uiState.selectedBand,
                selectedChannel = uiState.selectedChannel,
                controlsEnabled = !uiState.isRunningDiagnostics && !uiState.isRestoringManagedMode,
                onSelectMode = { viewModel.selectMode(it) },
                onSelectBand = { viewModel.selectBand(it) },
                onSelectChannel = { viewModel.selectChannel(it) },
              )
            }
            item {
              ActionControlsSection(
                selectedMode = uiState.selectedMode,
                isRunningDiagnostics = uiState.isRunningDiagnostics,
                isTestingAllModes = uiState.isTestingAllModes,
                isRestoringManagedMode = uiState.isRestoringManagedMode,
                isScanningNetworks = uiState.isScanningNetworks,
                onRunDiagnostics = { viewModel.runSelectedModeTest() },
                onRunAllModes = { viewModel.runAllModeTests() },
                onRestoreManagedMode = { viewModel.restoreManagedMode() },
              )
            }
            item {
              DiagnosticChecklistSection(steps = uiState.steps)
            }
            item {
              MonitorNetworksSection(
                scanner = uiState.scanner,
                canToggleScan = canToggleScan,
                onToggleScan = { viewModel.toggleMonitorScan() },
                onBandFilterChange = { viewModel.setBandFilter(it) },
                onSortOrderChange = { viewModel.setSortOrder(it) },
                onToggleHoppingPause = { viewModel.toggleHoppingPaused() },
                onToggleChannelLock = { viewModel.toggleChannelLock(it) },
                wpsEnabledBssids = (uiState.wps.androidAccessPoints + uiState.wps.monitorAccessPoints)
                  .map { it.bssid }
                  .toSet(),
                onSelectForWps = { viewModel.prepareWpsFromNetwork(it) },
              )
            }
            item {
              WpsPixieSection(
                state = uiState.wps,
                toolsReady = !uiState.isRunningDiagnostics && !uiState.isRestoringManagedMode,
                onRefreshTools = { viewModel.refreshWpsTools() },
                onScan = { viewModel.scanWpsNetworks() },
                onScanSource = { viewModel.setWpsScanSource(it) },
                onCancel = { viewModel.cancelWps() },
                onSelect = { viewModel.selectWpsAccessPoint(it) },
                onAttack = { mode -> viewModel.startPixieDustAttack(mode) },
                onCrackNetwork = { viewModel.startNetworkCrack() },
                onWifite = { viewModel.startWifiteNetwork() },
                onCancelWifite = { viewModel.cancelWifite() },
                onPrepareLinux = { viewModel.prepareLinuxEnvironment() },
                onPickCapture = { uri -> viewModel.pickAircrackCapture(uri) },
                onPickWordlist = { uri -> viewModel.pickAircrackWordlist(uri) },
                onUseBuiltinWordlist = { viewModel.useBuiltinWordlist() },
                onCrack = { viewModel.startAircrackCrack() },
                onCancelCrack = { viewModel.cancelAircrack() },
              )
            }
            item {
              LogsAndDriverSection(
                commandLogs = uiState.commandLogs,
                rawDriverOutput = uiState.rawDriverOutput,
                onCopyReport = onCopyReport,
              )
            }
            item {
              ModeTestResultsSection(
                results = uiState.modeTestResults,
                onClear = { viewModel.clearModeResults() },
              )
            }
            item {
              AboutSection(
                hardware = uiState.hardware,
                tools = uiState.tools,
              )
            }
          }
        }
      }
    }
  }
}
