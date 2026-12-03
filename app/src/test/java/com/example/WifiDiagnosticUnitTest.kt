package com.example

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WifiDiagnosticUnitTest {

  private val testDispatcher = StandardTestDispatcher()

  @Before
  fun setUp() {
    Dispatchers.setMain(testDispatcher)
  }

  @After
  fun tearDown() {
    Dispatchers.resetMain()
  }

  @Test
  fun `selectPrimaryInternalInterface ignores USB OTG adapters and picks internal wlan0`() {
    val entries = listOf(
      SysfsNetEntry(
        name = "wlan1",
        hasWirelessDir = true,
        deviceLinkPath = "/sys/devices/platform/soc/usb1/1-1/1-1:1.0",
        ueventContent = "DEVTYPE=usb_interface\nDRIVER=ath9k_htc",
        driverLinkName = "ath9k_htc",
        operState = "down",
      ),
      SysfsNetEntry(
        name = "wlan0",
        hasWirelessDir = true,
        deviceLinkPath = "/sys/devices/platform/soc/18800000.qcom,icnss/net/wlan0",
        ueventContent = "DRIVER=icnss2\nOF_COMPATIBLE_0=qcom,icnss",
        driverLinkName = "icnss2",
        operState = "up",
      ),
    )

    val selected = WifiHardwareParser.selectPrimaryInternalInterface(entries, emptyList())
    assertEquals("wlan0", selected)
  }

  @Test
  fun `parseIwPhy extracts modes and 2_4 and 5 GHz bands`() {
    val samplePhy = """
      Wiphy phy0
          Supported interface modes:
               * IBSS
               * managed
               * AP
               * monitor
               * P2P-client
               * P2P-GO
          Band 1:
              Frequencies:
                  * 2412 MHz [1] (20.0 dBm)
                  * 2437 MHz [6] (20.0 dBm)
          Band 2:
              Frequencies:
                  * 5180 MHz [36] (20.0 dBm)
                  * 5745 MHz [149] (20.0 dBm)
    """.trimIndent()

    val caps = WifiHardwareParser.parseIwPhy(samplePhy, "phy0")
    assertTrue(caps.supportsMonitorMode)
    assertTrue(caps.supportsApMode)
    assertEquals(listOf("2.4 GHz", "5 GHz"), caps.supportedBands)
    assertTrue(caps.supportedModes.containsAll(listOf("managed", "AP", "monitor", "P2P-client", "P2P-GO")))
  }

  @Test
  fun `parseAireplayTest detects working injection`() {
    val output = """
      14:22:01  Trying broadcast probe requests...
      14:22:01  Injection is working!
      14:22:03  Found 3 APs
    """.trimIndent()

    val res = WifiHardwareParser.parseAireplayTest(output)
    assertTrue(res.injectionWorking)
    assertEquals(3, res.apDetectedCount)
    assertTrue(res.summary.contains("Injection is working!"))
  }

  @Test
  fun `viewModel runs all 5 steps and marks missing aireplay-ng as skipped`() = runTest {
    var monitorActive = false
    val fakeShell = object : ShellExecutor {
      override suspend fun findTool(toolName: String): ToolLocation = when (toolName) {
        "aireplay-ng" -> ToolLocation("aireplay-ng", null, "не найдено")
        else -> ToolLocation(toolName, "/system/bin/$toolName", "/system/bin")
      }

      override suspend fun findDiagnosticTools(): Map<String, ToolLocation> =
        RootShellExecutor.TARGET_TOOLS.associateWith { name ->
          if (name == "aireplay-ng") {
            ToolLocation(name, null, "не найдено")
          } else {
            ToolLocation(name, "/system/bin/$name", "/system/bin")
          }
        }

      override suspend fun executeRoot(command: String, timeoutMs: Long): ShellResult {
        val out = when {
          command == "id" -> "uid=0(root) gid=0(root)"
          command.contains("uname -r") -> "Google Pixel 7\n5.10.157-android13-4"
          command.contains("/sys/class/net/*") ->
            "IFACE|wlan0|1|/sys/devices/platform/bcmdhd|bcmdhd|up|DRIVER=bcmdhd"
          command.contains("con_mode") && command.contains("ABSENT") -> "ABSENT"
          command.contains("con_mode") -> "NO"
          command.contains("set type monitor") -> {
            monitorActive = true
            ""
          }
          command.contains("set type managed") -> {
            monitorActive = false
            ""
          }
          command.endsWith("dev") -> if (monitorActive) {
            "phy#0\n\tInterface wlan0\n\t\ttype monitor"
          } else {
            "phy#0\n\tInterface wlan0\n\t\ttype managed"
          }
          command.contains("phy phy0 info") || command.endsWith("phy") -> """
            Wiphy phy0
                Supported interface modes:
                     * managed
                     * AP
                     * monitor
                Band 1:
                    Frequencies:
                        * 2412 MHz [1] (20.0 dBm)
                Band 2:
                    Frequencies:
                        * 5180 MHz [36] (20.0 dBm)
          """.trimIndent()
          command.contains("link show wlan0") -> "5: wlan0: <BROADCAST,MULTICAST,UP,LOWER_UP> mtu 1500 state UP"
          command.contains("operstate") -> "up"
          command.contains("tcpdump") -> "5 packets captured\n5 packets received by filter"
          else -> ""
        }
        return ShellResult(command = command, stdout = out, stderr = "", exitCode = 0)
      }
    }

    val vm = MonitorTesterViewModel(shellExecutor = fakeShell, autoLoadHardwareOnInit = false)
    vm.runFullDiagnostics()
    advanceUntilIdle()

    val steps = vm.uiState.value.steps
    assertEquals(StepStatus.SUCCESS, steps[0].status)
    assertEquals(StepStatus.SUCCESS, steps[1].status)
    assertEquals(StepStatus.SUCCESS, steps[2].status)
    assertEquals(StepStatus.SUCCESS, steps[3].status)
    assertEquals(StepStatus.PARTIAL, steps[4].status)
    assertEquals("Утилита aireplay-ng не найдена (пропущено)", steps[4].detail)

    vm.restoreManagedMode()
    advanceUntilIdle()
    assertFalse(monitorActive)
    assertEquals("managed", vm.uiState.value.hardware.currentMode)
  }
}
