package com.example

import kotlinx.coroutines.CoroutineScope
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
import org.junit.Assert.assertNotNull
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
  fun `evaluateInterfaceLinkStatus treats operstate=down with UP flag as active monitor interface`() {
    val ipLink = "18: wlan0: <BROADCAST,MULTICAST,UP> mtu 1500 qdisc mq state DOWN mode DEFAULT group default"
    val status = WifiHardwareParser.evaluateInterfaceLinkStatus(
      ipLinkOutput = ipLink,
      operState = "down",
      sysfsFlagsHex = "0x1003",
    )
    assertTrue(status.hasUpFlag)
    assertTrue(status.isUpForMonitor)
    assertTrue(status.isOperStateDownWithUpFlag)
  }

  @Test
  fun `parseTcpdump80211Line parses BSSID SSID channel RSSI and encryption types`() {
    val wpa2Line =
      "12:01:10.123456 2437 MHz 11b -54dBm signal antenna 0 BSSID:aa:bb:cc:dd:ee:ff DA:ff:ff:ff:ff:ff:ff SA:aa:bb:cc:dd:ee:ff Beacon (Home_2G) [1.0* 2.0*] ESS CH: 6, PRIVACY [WPA2]"
    val open5gLine =
      "12:01:11.001234 5180 MHz 11a -69 dBm signal BSSID:11:22:33:44:55:66 Probe Response (Cafe_Guest_5G) [6.0*]"
    val hiddenWpa3Line =
      "12:01:12.004567 2462 MHz 11g -77dBm signal BSSID:de:ad:be:ef:00:01 Beacon () CH: 11, PRIVACY [SAE]"

    val net1 = WifiHardwareParser.parseTcpdump80211Line(wpa2Line)
    assertNotNull(net1)
    assertEquals("AA:BB:CC:DD:EE:FF", net1!!.bssid)
    assertEquals("Home_2G", net1.ssid)
    assertEquals(6, net1.channel)
    assertEquals("2.4 GHz", net1.band)
    assertEquals(-54, net1.rssiDbm)
    assertEquals(WifiEncryptionType.WPA2, net1.encryption)

    val net2 = WifiHardwareParser.parseTcpdump80211Line(open5gLine)
    assertNotNull(net2)
    assertEquals("Cafe_Guest_5G", net2!!.ssid)
    assertEquals(36, net2.channel)
    assertEquals("5 GHz", net2.band)
    assertEquals(-69, net2.rssiDbm)
    assertEquals(WifiEncryptionType.OPEN, net2.encryption)

    val net3 = WifiHardwareParser.parseTcpdump80211Line(hiddenWpa3Line)
    assertNotNull(net3)
    assertTrue(net3!!.isHiddenSsid)
    assertEquals(11, net3.channel)
    assertEquals(WifiEncryptionType.WPA3, net3.encryption)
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
    assertEquals(listOf(1, 6), caps.supportedChannels24Ghz)
    assertEquals(listOf(36, 149), caps.supportedChannels5Ghz)
  }

  @Test
  fun `parseAireplayTest detects working injection and driver block recommendation`() {
    val okOutput = """
      14:22:01  Trying broadcast probe requests...
      14:22:01  Injection is working!
      14:22:03  Found 3 APs
    """.trimIndent()
    val resOk = WifiHardwareParser.parseAireplayTest(okOutput)
    assertTrue(resOk.injectionWorking)
    assertEquals(3, resOk.apDetectedCount)

    val blockedOutput = "14:22:05  0/30:   0% No answer"
    val resBlocked = WifiHardwareParser.parseAireplayTest(blockedOutput)
    assertFalse(resBlocked.injectionWorking)
    assertTrue(resBlocked.driverOrFirmwareBlocked)
    assertTrue(resBlocked.summary.contains("USB"))
  }

  @Test
  fun `viewModel accepts operstate=down with UP flag populates networks and runs cascade restore`() = runTest {
    var monitorActive = false
    var conMode = 0
    val executedCommands = mutableListOf<String>()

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

      override suspend fun executeRoot(command: String, timeoutMs: Long): ShellResult {
        executedCommands += command
        val out = when {
          command == "id" -> "uid=0(root) gid=0(root)"
          command.contains("uname -r") -> "Xiaomi Redmi Note 5\n4.4.302-PixelExperience"
          command.contains("/sys/class/net/*") ->
            "IFACE|wlan0|1|/sys/devices/platform/soc/18800000.qcom,icnss/net/wlan0|icnss|up|DRIVER=icnss"
          command.contains("con_mode") && command.contains("ABSENT") -> conMode.toString()
          command.contains("con_mode") && command.contains("&& echo YES") -> "YES"
          command.contains("echo 4 > /sys/module/wlan/parameters/con_mode") -> {
            conMode = 4
            monitorActive = true
            ""
          }
          command.contains("echo 0 > /sys/module/wlan/parameters/con_mode") -> {
            conMode = 0
            monitorActive = false
            ""
          }
          command.contains("cat /sys/module/wlan/parameters/con_mode") -> conMode.toString()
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
          command.contains("link show wlan0") ->
            "18: wlan0: <BROADCAST,MULTICAST,UP> mtu 1500 state DOWN mode DEFAULT"
          command.contains("operstate") -> "down"
          command.contains("flags") -> "0x1003"
          command.contains("tcpdump") -> """
            12:01:10.123456 2437 MHz 11b -54dBm signal BSSID:aa:bb:cc:dd:ee:ff Beacon (Redmi_AP) CH: 6, PRIVACY [WPA2]
            1 packets captured
            1 packets received by filter
          """.trimIndent()
          else -> ""
        }
        return ShellResult(command = command, stdout = out, stderr = "", exitCode = 0)
      }
    }

    val embeddedExtractor = object : BinaryExtractor {
      override suspend fun resolveOrExtractAireplay(shellExecutor: ShellExecutor): EmbeddedBinaryResult =
        EmbeddedBinaryResult(
          toolLocation = ToolLocation("aireplay-ng", "/data/app/lib/arm64/libaireplay-ng.so", "jniLibs"),
          detailMessage = "Найден в jniLibs",
        )
    }

    val vm = MonitorTesterViewModel(
      shellExecutor = fakeShell,
      binaryExtractor = embeddedExtractor,
      autoLoadHardwareOnInit = false,
    )
    vm.runFullDiagnostics()
    advanceUntilIdle()

    val state = vm.uiState.value
    assertEquals(StepStatus.SUCCESS, state.steps[0].status)
    assertEquals(StepStatus.SUCCESS, state.steps[1].status)
    // operstate=down при активном флаге UP — не критическая ошибка!
    assertEquals(StepStatus.SUCCESS, state.steps[2].status)
    assertEquals(StepStatus.SUCCESS, state.steps[3].status)
    assertEquals(1, state.scannedNetworks.size)
    assertEquals("Redmi_AP", state.scannedNetworks.first().ssid)

    vm.restoreManagedMode()
    advanceUntilIdle()
    assertFalse(monitorActive)
    assertEquals(0, conMode)
    assertEquals("managed", vm.uiState.value.hardware.currentMode)
    assertTrue(vm.uiState.value.commandLogs.any { it.isPreExecutionNote && it.command.contains("Каскад [1/5]") })
    assertTrue(executedCommands.any { it.contains("echo 0 > /sys/module/wlan/parameters/con_mode") })
    assertTrue(executedCommands.any { it.contains("svc wifi enable") })
  }
}
