package com.example

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.ui.theme.WiFiMonitorTheme
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w412dp-h915dp-xxhdpi")
class ExampleRobolectricTest {

  @get:Rule
  val composeTestRule = createComposeRule()

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("Monitor Mode", appName)
  }

  @Test
  fun `main diagnostic screen renders hardware card checklist scanner filters and logs`() {
    val fakeExecutor = object : ShellExecutor {
      override suspend fun executeRoot(command: String, timeoutMs: Long): ShellResult =
        ShellResult(command = command, stdout = "uid=0(root)", stderr = "", exitCode = 0)

      override fun startStreamingRoot(
        scope: CoroutineScope,
        command: String,
        onStdoutLine: suspend (String) -> Unit,
        onStderrLine: suspend (String) -> Unit,
        onExit: suspend (Int) -> Unit,
      ): StreamingProcessHandle = object : StreamingProcessHandle {
        override val isActive: Boolean = false
        override suspend fun stop() = Unit
      }

      override suspend fun findTool(toolName: String): ToolLocation =
        ToolLocation(toolName, "/system/bin/$toolName", "/system/bin")

      override suspend fun findDiagnosticTools(): Map<String, ToolLocation> =
        RootExecutor.TARGET_TOOLS.associateWith {
          ToolLocation(it, "/system/bin/$it", "/system/bin")
        }
    }
    val fakeCrashSink = object : CrashSafeLogSink {
      override suspend fun recordPendingStep(stepDescription: String) = Unit
      override suspend fun markCascadeFinished() = Unit
      override suspend fun readUnfinishedJournal(): String? = "[2026-12-03] Каскад [4/6]: Запись 0 в con_mode"
      override suspend fun clearJournal() = Unit
    }

    val vm = MonitorTesterViewModel(
      shellExecutor = fakeExecutor,
      binaryExtractor = NoOpBinaryExtractor,
      crashLogSink = fakeCrashSink,
      autoLoadHardwareOnInit = false,
    )

    composeTestRule.setContent {
      WiFiMonitorTheme(dynamicColor = false) {
        MonitorTesterScreen(viewModel = vm)
      }
    }
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("crash_recovery_banner").assertIsDisplayed()
    composeTestRule.onNodeWithTag("dismiss_crash_journal_button").performClick()
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("hardware_info_card").assertIsDisplayed()
    composeTestRule.onNodeWithTag("band_chip_24").assertIsDisplayed().performClick()
    composeTestRule.onNodeWithTag("mode_chip_ap").assertIsDisplayed().performClick()
    composeTestRule.waitForIdle()

    composeTestRule.onNodeWithTag("run_diagnostics_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("run_all_modes_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("restore_managed_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("diagnostic_step_1").assertIsDisplayed()

    composeTestRule.onNodeWithTag("main_list").performScrollToNode(hasTestTag("filter_band_24"))
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("toggle_scan_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("filter_band_24").assertIsDisplayed().performClick()
    composeTestRule.onNodeWithTag("lock_channel_button").assertIsDisplayed()

    composeTestRule.onNodeWithTag("main_list").performScrollToNode(hasTestTag("mode_results_panel"))
    composeTestRule.waitForIdle()
    composeTestRule.onNodeWithTag("mode_results_panel").assertIsDisplayed()
    composeTestRule.onNodeWithTag("tab_raw_driver").assertIsDisplayed()
    composeTestRule.onNodeWithTag("copy_report_button").assertIsDisplayed()
    composeTestRule.onNodeWithTag("tab_raw_driver").performClick()
    composeTestRule.waitForIdle()
  }
}
