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
  fun `scanner filters by band sorts and locks channel`() = runTest {
    val fakeShell = object : ShellExecutor {
      override suspend fun executeRoot(command: String, timeoutMs: Long): ShellResult =
        ShellResult(command, "", "", 0)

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
        ToolLocation(toolName, null, "не найдено")

      override suspend fun findDiagnosticTools(): Map<String, ToolLocation> = emptyMap()
    }

    val scanner = WifiMonitorScanner(fakeShell)
    scanner.ingestBatchOutput(
      """
      12:01:10.123456 2437 MHz 11b -70dBm signal BSSID:aa:bb:cc:dd:ee:01 Beacon (Net_2G) CH: 6, PRIVACY [WPA2]
      12:01:11.123456 5180 MHz 11a -52dBm signal BSSID:aa:bb:cc:dd:ee:02 Beacon (Net_5G) CH: 36, PRIVACY [WPA2]
      """.trimIndent(),
      fallbackChannel = null,
    )

    assertEquals(2, scanner.state.value.visibleNetworks.size)
    assertEquals("Net_5G", scanner.state.value.visibleNetworks.first().ssid)

    scanner.setBandFilter(BandFilter.BAND_24)
    assertEquals(1, scanner.state.value.visibleNetworks.size)
    assertEquals("Net_2G", scanner.state.value.visibleNetworks.first().ssid)

    scanner.setBandFilter(BandFilter.ALL)
    scanner.setSortOrder(NetworkSortOrder.SSID_ASC)
    assertEquals("Net_2G", scanner.state.value.visibleNetworks.first().ssid)

    scanner.toggleLockCurrentOrChannel(6, this)
    assertEquals(6, scanner.state.value.lockedChannel)
    assertTrue(scanner.state.value.isHoppingPaused)
  }

  @Test
  fun `compatibilityChecker flags incompatible kernel when monitor and con_mode absent`() = runTest {
    val fakeShell = object : ShellExecutor {
      override suspend fun findTool(toolName: String): ToolLocation = when (toolName) {
        "aireplay-ng" -> ToolLocation(toolName, null, "не найдено")
        else -> ToolLocation(toolName, "/system/bin/$toolName", "/system/bin")
      }

      override suspend fun findDiagnosticTools(): Map<String, ToolLocation> =
        RootExecutor.TARGET_TOOLS.associateWith { findTool(it) }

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
        val out = when {
          command == "id" -> "uid=0(root)"
          command.contains("uname -r") -> "Generic Phone\n5.15.41-stock"
          command.contains("/sys/class/net/*") ->
            "IFACE|wlan0|1|/sys/devices/platform/soc/wlan|wlan|up|10|DRIVER=wlan_stock"
          command.contains("con_mode") -> ""
          command.endsWith("dev") -> "phy#0\n\tInterface wlan0\n\t\ttype managed"
          command.contains("phy") -> """
            Wiphy phy0
                Supported interface modes:
                     * managed
                     * AP
          """.trimIndent()
          else -> ""
        }
        return ShellResult(command, out, "", if (command.contains("con_mode")) 1 else 0)
      }
    }

    val checker = CompatibilityChecker(fakeShell, NoOpBinaryExtractor)
    val report = checker.inspect()
    assertEquals(CompatibilityLevel.INCOMPATIBLE, report.level)
    assertFalse(report.isCompatible)
    assertNotNull(report.warningReason)
  }

  @Test
  fun `viewModel adapts to ifindex change operstate=down and runs cascade restore`() = runTest {
    var monitorActive = false
    var conMode = 0
    var currentIfIndex = 18
    val executedCommands = mutableListOf<String>()

    val fakeShell = object : ShellExecutor {
      override suspend fun findTool(toolName: String): ToolLocation = when (toolName) {
        "aireplay-ng" -> ToolLocation("aireplay-ng", null, "не найдено")
        else -> ToolLocation(toolName, "/system/bin/$toolName", "/system/bin")
      }

      override suspend fun findDiagnosticTools(): Map<String, ToolLocation> =
        RootExecutor.TARGET_TOOLS.associateWith { name ->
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
            "IFACE|wlan0|1|/sys/devices/platform/soc/18800000.qcom,icnss/net/wlan0|icnss|up|$currentIfIndex|DRIVER=icnss"
          command.contains("for p in /sys/module/wlan/parameters/con_mode") ->
            "/sys/module/wlan/parameters/con_mode"
          command.contains("echo 4 >") -> {
            conMode = 4
            monitorActive = true
            currentIfIndex = 19
            ""
          }
          command.contains("echo 0 >") -> {
            conMode = 0
            monitorActive = false
            currentIfIndex = 20
            ""
          }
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
          command.contains("link show dev wlan0") ->
            "$currentIfIndex: wlan0: <BROADCAST,MULTICAST,UP> mtu 1500 state DOWN mode DEFAULT"
          command.contains("OPER=") ->
            "OPER=down\nFLAGS=0x1003\nIFIDX=$currentIfIndex\nCON=$conMode"
          command.contains("ifindex") -> currentIfIndex.toString()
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
      override suspend fun resolveAireplay(shellExecutor: ShellExecutor): AireplayResolution =
        AireplayResolution(
          toolLocation = ToolLocation("aireplay-ng", "/data/app/lib/arm64/libaireplay-ng.so", "jniLibs (nativeLibraryDir)"),
          detailMessage = "Используется встроенный бинарник из nativeLibraryDir",
        )
    }

    val vm = MonitorTesterViewModel(
      shellExecutor = fakeShell,
      binaryExtractor = embeddedExtractor,
      crashLogSink = NoOpCrashLogSink,
      autoLoadHardwareOnInit = false,
    )
    vm.runFullDiagnostics()
    advanceUntilIdle()

    val state = vm.uiState.value
    assertEquals(StepStatus.SUCCESS, state.steps[0].status)
    assertEquals(StepStatus.SUCCESS, state.steps[1].status)
    assertEquals(StepStatus.SUCCESS, state.steps[2].status)
    assertEquals(StepStatus.SUCCESS, state.steps[3].status)
    // Пустой вывод без "Injection is working!" даёт PARTIAL для встроенного адаптера
    assertEquals(StepStatus.PARTIAL, state.steps[4].status)
    assertEquals(19, state.hardware.ifIndex)
    assertEquals(1, state.scannedNetworks.size)
    assertEquals("Redmi_AP", state.scannedNetworks.first().ssid)

    vm.restoreManagedMode()
    advanceUntilIdle()
    assertFalse(monitorActive)
    assertEquals(0, conMode)
    assertEquals(20, vm.uiState.value.hardware.ifIndex)
    assertEquals("managed", vm.uiState.value.hardware.currentMode)
    assertTrue(executedCommands.any { it.contains("echo 0 >") })
    assertTrue(executedCommands.any { it.contains("svc wifi enable") })
  }

  @Test
  fun `monitorModeController executes strict 6-step cascade and records crash journal`() = runTest {
    val executed = mutableListOf<String>()
    val syncedSteps = mutableListOf<String>()
    var journalFinished = false

    val fakeShell = object : ShellExecutor {
      override suspend fun executeRoot(command: String, timeoutMs: Long): ShellResult {
        executed += command
        val out = when {
          command.contains("for d in /sys/class/net/*") ->
            "wlan0|/sys/devices/platform/soc/icnss/net/wlan0\np2p0|/sys/devices/platform/soc/icnss/net/p2p0"
          command.contains("pgrep") -> "DEAD"
          command.endsWith("dev") -> "phy#0\n\tInterface wlan0\n\t\ttype managed"
          command.contains("ifindex") -> "21"
          else -> ""
        }
        return ShellResult(command, out, "", 0)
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

      override suspend fun findTool(toolName: String): ToolLocation =
        ToolLocation(toolName, "/system/bin/$toolName", "/system/bin")

      override suspend fun findDiagnosticTools(): Map<String, ToolLocation> = emptyMap()
    }

    val recordingSink = object : CrashSafeLogSink {
      override suspend fun recordPendingStep(stepDescription: String) {
        syncedSteps += stepDescription
      }

      override suspend fun markCascadeFinished() {
        journalFinished = true
      }

      override suspend fun readUnfinishedJournal(): String? = null
      override suspend fun clearJournal() = Unit
    }

    val controller = MonitorModeController(fakeShell, recordingSink)
    val res = controller.restoreManagedMode(
      iface = "wlan0",
      iwTool = ToolLocation("iw", "/system/bin/iw", "/system/bin"),
      ipTool = ToolLocation("ip", "/system/bin/ip", "/system/bin"),
      conModePath = "/sys/module/wlan/parameters/con_mode",
      stopActiveProcesses = {},
    )

    assertTrue(res.success)
    assertTrue(journalFinished)
    assertEquals(6, syncedSteps.size)
    assertTrue(syncedSteps[0].contains("[1/6]"))
    assertTrue(syncedSteps[3].contains("[4/6]"))
    assertTrue(syncedSteps[5].contains("[6/6]"))

    val p2pDownIdx = executed.indexOfFirst { it.contains("link set dev p2p0 down") }
    val wlanDownIdx = executed.indexOfFirst { it.contains("link set dev wlan0 down") }
    val conResetIdx = executed.indexOfFirst { it.contains("echo 0 >") }
    val wlanUpIdx = executed.indexOfFirst { it.contains("link set dev wlan0 up") }
    val svcEnableIdx = executed.indexOfFirst { it.contains("svc wifi enable") }

    assertTrue(p2pDownIdx >= 0 && wlanDownIdx > p2pDownIdx)
    assertTrue(conResetIdx > wlanDownIdx)
    assertTrue(wlanUpIdx > conResetIdx)
    assertTrue(svcEnableIdx > wlanUpIdx)
  }

  @Test
  fun `packetInjectionTester classifies ioctl and 0-30 as BLOCKED_BY_DRIVER and working as WORKING`() = runTest {
    val resolver = object : BinaryExtractor {
      override suspend fun resolveAireplay(shellExecutor: ShellExecutor): AireplayResolution =
        AireplayResolution(
          toolLocation = ToolLocation("aireplay-ng", "/data/local/tmp/libaireplay-ng.so", "jniLibs (nativeLibraryDir)"),
          detailMessage = "OK",
        )
    }

    val ioctlShell = object : ShellExecutor {
      override suspend fun executeRoot(command: String, timeoutMs: Long): ShellResult =
        ShellResult(command, "Trying broadcast probe requests...\nioctl(SIOCSIWMODE) failed: Operation not supported\n0/30: 0%", "", 1)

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

      override suspend fun findTool(toolName: String): ToolLocation = ToolLocation(toolName, null, "")
      override suspend fun findDiagnosticTools(): Map<String, ToolLocation> = emptyMap()
    }

    val blockedResult = PacketInjectionTester(ioctlShell, resolver).runInjectionTest(
      iface = "wlan0",
      isMonitorMode = true,
      iwTool = ToolLocation("iw", "/system/bin/iw", "/system/bin"),
    )
    assertEquals(InjectionStatus.BLOCKED_BY_DRIVER, blockedResult.status)
    assertTrue(blockedResult.summary.contains("Захват работает, но инъекция пакетов заблокирована прошивкой/драйвером встроенного Wi-Fi модуля"))

    val okShell = object : ShellExecutor by ioctlShell {
      override suspend fun executeRoot(command: String, timeoutMs: Long): ShellResult =
        ShellResult(command, "Trying broadcast probe requests...\nInjection is working!\nFound 3 APs\n30/30: 100%", "", 0)
    }

    val okResult = PacketInjectionTester(okShell, resolver).runInjectionTest(
      iface = "wlan0",
      isMonitorMode = true,
      iwTool = ToolLocation("iw", "/system/bin/iw", "/system/bin"),
    )
    assertEquals(InjectionStatus.WORKING, okResult.status)
    assertTrue(okResult.summary.contains("100%"))
  }

  @Test
  fun `monitorModeController skips con_mode cleanly on pure cfg80211 drivers without sysfs con_mode`() = runTest {
    val executed = mutableListOf<String>()
    var currentType = "monitor"
    val fakeShell = object : ShellExecutor {
      override suspend fun executeRoot(command: String, timeoutMs: Long): ShellResult {
        executed += command
        if (command.contains("set type managed")) {
          currentType = "managed"
        }
        val out = when {
          command.contains("for d in /sys/class/net/*") ->
            "wlan0|/sys/devices/platform/soc/wlan/net/wlan0"
          command.contains("pgrep") -> "DEAD"
          command.endsWith("dev") -> "phy#0\n\tInterface wlan0\n\t\ttype $currentType"
          command.contains("ifindex") -> "12"
          else -> ""
        }
        return ShellResult(command, out, "", 0)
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

      override suspend fun findTool(toolName: String): ToolLocation =
        ToolLocation(toolName, "/system/bin/$toolName", "/system/bin")

      override suspend fun findDiagnosticTools(): Map<String, ToolLocation> = emptyMap()
    }

    val controller = MonitorModeController(fakeShell, NoOpCrashLogSink)
    val res = controller.restoreManagedMode(
      iface = "wlan0",
      iwTool = ToolLocation("iw", "/system/bin/iw", "/system/bin"),
      ipTool = ToolLocation("ip", "/system/bin/ip", "/system/bin"),
      conModePath = null,
      stopActiveProcesses = {},
    )

    assertTrue(res.success)
    assertEquals("managed", res.currentMode)
    assertFalse(executed.any { it.contains("echo 0 >") })
    assertTrue(executed.any { it.contains("set type managed") })
    assertTrue(executed.any { it.contains("link set dev wlan0 up") })
    assertTrue(executed.any { it.contains("svc wifi enable") })
  }

  @Test
  fun `parseIwPhy extracts channel flags (disabled, no IR, radar detection), HT-IBSS, and AP limits`() {
    val phyOutput = """
      Wiphy phy0
          Supported interface modes:
               * IBSS
               * managed
               * AP
               * monitor
               * P2P-client
               * P2P-GO
          HT-IBSS
          valid interface combinations:
               * #{ managed } <= 1, #{ AP, P2P-GO } <= 1, total <= 2
          Band 1:
              Frequencies:
                  * 2412 MHz [1] (20.0 dBm)
                  * 2484 MHz [14] (disabled)
          Band 2:
              Frequencies:
                  * 5180 MHz [36] (20.0 dBm) (no IR)
                  * 5260 MHz [52] (20.0 dBm) (no IR, radar detection)
    """.trimIndent()

    val caps = WifiHardwareParser.parseIwPhy(phyOutput)
    assertTrue(caps.supportsHtIbss)
    assertTrue(caps.supportsApMode)
    assertTrue(caps.isModeSupportedInPhy(WifiInterfaceMode.IBSS))
    assertTrue(caps.isModeSupportedInPhy(WifiInterfaceMode.P2P_GO))
    assertNotNull(caps.apMaxClientsNote)

    val ch1 = caps.channels.first { it.channel == 1 }
    assertTrue(ch1.isUsableForActiveTx)
    val ch14 = caps.channels.first { it.channel == 14 }
    assertTrue(ch14.isDisabled)
    val ch36 = caps.channels.first { it.channel == 36 }
    assertTrue(ch36.isNoIr)
    assertFalse(ch36.isRadarDetection)
    val ch52 = caps.channels.first { it.channel == 52 }
    assertTrue(ch52.isNoIr)
    assertTrue(ch52.isRadarDetection)
  }

  @Test
  fun `viewModel selects mode and band and executes full mode matrix safely returning to managed`() = runTest {
    var currentType = "managed"
    val executed = mutableListOf<String>()

    val fakeShell = object : ShellExecutor {
      override suspend fun findTool(toolName: String): ToolLocation = when (toolName) {
        "aireplay-ng" -> ToolLocation(toolName, null, "не найдено")
        else -> ToolLocation(toolName, "/system/bin/$toolName", "/system/bin")
      }

      override suspend fun findDiagnosticTools(): Map<String, ToolLocation> =
        RootExecutor.TARGET_TOOLS.associateWith { findTool(it) }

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
        executed += command
        when {
          command.contains("set type __ap") || command.contains("set type ap") -> currentType = "AP"
          command.contains("set type ibss") -> currentType = "IBSS"
          command.contains("set type monitor") -> currentType = "monitor"
          command.contains("set type managed") -> currentType = "managed"
        }
        val out = when {
          command == "id" -> "uid=0(root)"
          command.contains("uname -r") -> "Test Device\n5.10.0-gki"
          command.contains("/sys/class/net/*") ->
            "IFACE|wlan0|1|/sys/devices/platform/soc/wlan|wlan|up|10|DRIVER=qcacld"
          command.contains("con_mode") -> ""
          command.contains("pgrep") -> "DEAD"
          command.endsWith("dev") -> "phy#0\n\tInterface wlan0\n\t\ttype $currentType"
          command.contains("dev wlan0 info") -> "Interface wlan0\n\ttype $currentType"
          command.contains("dev wlan0 link") -> "Connected to aa:bb:cc:dd:ee:ff\n\tSSID: TestNet\n\tfreq: 5180"
          command.contains("dev wlan0 scan") -> "BSS aa:bb:cc:dd:ee:ff(on wlan0)\n\tfreq: 5180\nBSS 11:22:33:44:55:66(on wlan0)\n\tfreq: 2437"
          command.contains("link show dev wlan0") -> "10: wlan0: <BROADCAST,MULTICAST,UP> mtu 1500 state UP"
          command.contains("phy phy0 info") || command.endsWith("phy") -> """
            Wiphy phy0
                Supported interface modes:
                     * IBSS
                     * managed
                     * AP
                     * monitor
                     * P2P-client
                Band 1:
                    Frequencies:
                        * 2437 MHz [6] (20.0 dBm)
                Band 2:
                    Frequencies:
                        * 5180 MHz [36] (20.0 dBm)
          """.trimIndent()
          command.contains("hostapd") -> "AP-ENABLED"
          else -> ""
        }
        return ShellResult(command, out, "", if (command.contains("con_mode")) 1 else 0)
      }
    }

    val vm = MonitorTesterViewModel(
      shellExecutor = fakeShell,
      binaryExtractor = NoOpBinaryExtractor,
      crashLogSink = NoOpCrashLogSink,
      autoLoadHardwareOnInit = false,
    )

    vm.selectMode(WifiInterfaceMode.AP)
    vm.selectBand(SelectedBandOption.BAND_24)
    assertEquals(WifiInterfaceMode.AP, vm.uiState.value.selectedMode)
    assertEquals(SelectedBandOption.BAND_24, vm.uiState.value.selectedBand)

    vm.runSelectedModeTest()
    advanceUntilIdle()

    val apResult = vm.uiState.value.modeTestResults.firstOrNull { it.mode == WifiInterfaceMode.AP }
    assertNotNull(apResult)
    assertEquals(ModeTestOutcome.WORKS, apResult!!.outcome)
    assertEquals("managed", vm.uiState.value.hardware.currentMode)

    vm.runAllModeTests()
    advanceUntilIdle()

    val results = vm.uiState.value.modeTestResults
    assertEquals(6, results.size)
    assertEquals(ModeTestOutcome.UNSUPPORTED, results.first { it.mode == WifiInterfaceMode.P2P_GO }.outcome)
    assertEquals(ModeTestOutcome.WORKS, results.first { it.mode == WifiInterfaceMode.IBSS }.outcome)
    assertTrue(executed.any { it.contains("ibss leave") })
    assertTrue(executed.any { it.contains("dev __p2pcl del") })
    assertEquals("managed", vm.uiState.value.hardware.currentMode)
  }

  @Test
  fun `toolLocation formats LD_LIBRARY_PATH safely and BinaryRunner detects missing shared libs`() = runTest {
    val ld = BinaryRunner.buildLdLibraryPath(
      nativeLibraryDir = "/data/app/com.example/lib/arm64",
      binDir = "/data/user/0/com.example/files/bin",
    )
    val tool = ToolLocation(
      name = "aireplay-ng",
      path = "/data/app/com.example/lib/arm64/libaireplay-ng.so",
      sourceLabel = "jniLibs (nativeLibraryDir)",
      ldLibraryPath = ld,
    )
    val cmd = "timeout 8 ${tool.formatInvocation("--test wlan0")}"
    assertEquals(
      "timeout 8 env LD_LIBRARY_PATH=\"/data/app/com.example/lib/arm64:/data/user/0/com.example/files/bin:\$LD_LIBRARY_PATH\" /data/app/com.example/lib/arm64/libaireplay-ng.so --test wlan0",
      cmd,
    )

    val linkerErr = """
      CANNOT LINK EXECUTABLE "/data/app/com.example/lib/arm64/libaireplay-ng.so": library "libnl-3.so" not found
    """.trimIndent()
    assertTrue(BinaryRunner.hasLinkerFailure(linkerErr))
    assertEquals("libnl-3.so", BinaryRunner.parseMissingSharedLibrary(linkerErr))

    val resolver = object : BinaryExtractor {
      override suspend fun resolveAireplay(shellExecutor: ShellExecutor): AireplayResolution =
        AireplayResolution(toolLocation = tool, detailMessage = "OK")
    }
    val fakeShell = object : ShellExecutor {
      override suspend fun executeRoot(command: String, timeoutMs: Long): ShellResult =
        ShellResult(command, "", linkerErr, 1)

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

      override suspend fun findTool(toolName: String): ToolLocation = ToolLocation(toolName, null, "")
      override suspend fun findDiagnosticTools(): Map<String, ToolLocation> = emptyMap()
    }

    val res = PacketInjectionTester(fakeShell, resolver).runInjectionTest(
      iface = "wlan0",
      isMonitorMode = true,
      iwTool = ToolLocation("iw", "/system/bin/iw", "/system/bin"),
    )
    assertEquals(InjectionStatus.TIMEOUT_OR_ERROR, res.status)
    assertTrue(res.summary.contains("libnl-3.so"))
  }

  @Test
  fun `modeTestEngine runs bundled hostapd with LD_LIBRARY_PATH and cascade kills hostapd`() = runTest {
    val executed = mutableListOf<String>()
    val fakeShell = object : ShellExecutor {
      override suspend fun executeRoot(command: String, timeoutMs: Long): ShellResult {
        executed += command
        val out = when {
          command.contains("for d in /sys/class/net/*") ->
            "wlan0|/sys/devices/platform/soc/icnss/net/wlan0"
          command.contains("pgrep") -> "DEAD"
          command.endsWith("dev") -> "phy#0\n\tInterface wlan0\n\t\ttype AP"
          command.contains("link show dev wlan0") -> "10: wlan0: <BROADCAST,MULTICAST,UP> mtu 1500 state UP"
          command.contains("libhostapd.so") -> "wlan0: AP-ENABLED"
          else -> ""
        }
        return ShellResult(command, out, "", 0)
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

      override suspend fun findTool(toolName: String): ToolLocation =
        ToolLocation(toolName, "/system/bin/$toolName", "/system/bin")

      override suspend fun findDiagnosticTools(): Map<String, ToolLocation> = emptyMap()
    }

    val extractor = object : BinaryExtractor {
      override suspend fun resolveAireplay(shellExecutor: ShellExecutor): AireplayResolution =
        AireplayResolution(null, "missing")

      override suspend fun resolveHostapd(shellExecutor: ShellExecutor): AireplayResolution =
        AireplayResolution(
          toolLocation = ToolLocation(
            name = "hostapd",
            path = "/data/app/lib/arm64/libhostapd.so",
            sourceLabel = "jniLibs (nativeLibraryDir)",
            ldLibraryPath = "/data/app/lib/arm64:/data/user/0/app/files/bin",
          ),
          detailMessage = "OK",
        )
    }

    val controller = MonitorModeController(fakeShell, NoOpCrashLogSink)
    val restorer = SafeManagedRestorer(fakeShell, controller)
    val scanner = WifiMonitorScanner(fakeShell)
    val engine = ModeTestEngine(
      shellExecutor = fakeShell,
      modeController = controller,
      safeManagedRestorer = restorer,
      monitorScanner = scanner,
      packetInjectionTester = PacketInjectionTester(fakeShell, extractor),
      binaryExtractor = extractor,
    )

    val hw = WifiHardwareInfo(
      interfaceName = "wlan0",
      phyName = "phy0",
      supportedBands = listOf("2.4 GHz"),
      supportedModes = listOf("managed", "AP"),
      supportedChannels24Ghz = listOf(6),
      phyChannels = listOf(PhyChannelInfo(6, 2437, "2.4 GHz")),
      rootGranted = true,
    )
    val tools = mapOf(
      "iw" to ToolLocation("iw", "/system/bin/iw", "/system/bin"),
      "ip" to ToolLocation("ip", "/system/bin/ip", "/system/bin"),
    )

    val apRes = engine.testMode(
      mode = WifiInterfaceMode.AP,
      hardware = hw,
      tools = tools,
      selectedBand = SelectedBandOption.BAND_24,
      selectedChannel = null,
    )

    assertEquals(ModeTestOutcome.WORKS, apRes.outcome)
    assertTrue(apRes.details.contains("AP-ENABLED"))
    assertTrue(executed.any { it.contains("LD_LIBRARY_PATH=") && it.contains("libhostapd.so -dd") })
    assertTrue(executed.any { it.contains("pkill -INT") && it.contains("libhostapd") })
  }

  @Test
  fun `capabilityDetector resolves bundled aireplay hostapd aircrack and airmon with LD_LIBRARY_PATH`() = runTest {
    val fakeShell = object : ShellExecutor {
      override suspend fun executeRoot(command: String, timeoutMs: Long): ShellResult =
        ShellResult(command, "", "", 0)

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
        RootExecutor.TARGET_TOOLS.associateWith { findTool(it) }
    }

    val ld = "/data/app/lib/arm64:/data/user/0/app/files/bin"
    val extractor = object : BinaryExtractor {
      override suspend fun resolveAireplay(shellExecutor: ShellExecutor): AireplayResolution =
        AireplayResolution(ToolLocation("aireplay-ng", "/data/app/lib/arm64/libaireplay-ng.so", "jniLibs", ldLibraryPath = ld), "OK")

      override suspend fun resolveHostapd(shellExecutor: ShellExecutor): AireplayResolution =
        AireplayResolution(ToolLocation("hostapd", "/data/app/lib/arm64/libhostapd.so", "jniLibs", ldLibraryPath = ld), "OK")

      override suspend fun resolveAircrack(shellExecutor: ShellExecutor): AireplayResolution =
        AireplayResolution(ToolLocation("aircrack-ng", "/data/app/lib/arm64/libaircrack-ng.so", "jniLibs", ldLibraryPath = ld), "OK")

      override suspend fun resolveAirmon(shellExecutor: ShellExecutor): AireplayResolution =
        AireplayResolution(ToolLocation("airmon-ng", "/data/user/0/app/files/bin/airmon-ng", "filesDir (assets)", ldLibraryPath = ld), "OK")
    }

    val tools = CapabilityAndBandDetector(fakeShell, extractor).resolveTools()
    assertEquals("/data/app/lib/arm64/libaireplay-ng.so", tools["aireplay-ng"]?.path)
    assertEquals("/data/app/lib/arm64/libhostapd.so", tools["hostapd"]?.path)
    assertEquals("/data/app/lib/arm64/libaircrack-ng.so", tools["aircrack-ng"]?.path)
    assertEquals("/data/user/0/app/files/bin/airmon-ng", tools["airmon-ng"]?.path)
    assertEquals(ld, tools["aircrack-ng"]?.ldLibraryPath)
  }
}
