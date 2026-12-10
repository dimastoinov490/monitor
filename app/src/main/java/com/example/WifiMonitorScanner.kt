package com.example

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

enum class BandFilter {
  ALL,
  BAND_24,
  BAND_5,
}

enum class NetworkSortOrder {
  RSSI_DESC,
  CHANNEL_ASC,
  SSID_ASC,
}

data class ScannerUiState(
  val isScanning: Boolean = false,
  val activeChannel: Int? = null,
  val activeBand: String? = null,
  val availableChannels: List<Int> = emptyList(),
  val isHoppingPaused: Boolean = false,
  val lockedChannel: Int? = null,
  val bandFilter: BandFilter = BandFilter.ALL,
  val sortOrder: NetworkSortOrder = NetworkSortOrder.RSSI_DESC,
  val allNetworks: List<ScannedWifiNetwork> = emptyList(),
  val visibleNetworks: List<ScannedWifiNetwork> = emptyList(),
  val capturedFramesCount: Int = 0,
  val statusMessage: String? = null,
)

/**
 * Сканер 802.11 сетей в Monitor Mode на базе tcpdump (radiotap + Beacon/Probe Response).
 * Поддерживает переключение каналов по доступным частотам (2.4 / 5 GHz),
 * паузу переключения и фиксацию выбранного канала, фильтрацию по диапазону и сортировку.
 */
class WifiMonitorScanner(
  private val shellExecutor: ShellExecutor,
) {
  companion object {
    private val DEFAULT_CHANNELS_24 = listOf(1, 6, 11, 2, 7, 3, 8, 4, 9, 5, 10, 12, 13)
    private val DEFAULT_CHANNELS_5 = listOf(36, 40, 44, 48, 149, 153, 157, 161)
  }

  private val _state = MutableStateFlow(ScannerUiState())
  val state: StateFlow<ScannerUiState> = _state.asStateFlow()

  private val networkCache = ConcurrentHashMap<String, ScannedWifiNetwork>()
  private var streamHandle: StreamingProcessHandle? = null
  private var channelHopJob: Job? = null
  private var currentIface: String = "wlan0"
  private var currentIwTool: ToolLocation? = null

  fun buildAvailableChannels(hw: WifiHardwareInfo): List<Int> {
    val ch24 = hw.supportedChannels24Ghz.ifEmpty { DEFAULT_CHANNELS_24 }
    val ch5 = when {
      hw.supportedChannels5Ghz.isNotEmpty() -> hw.supportedChannels5Ghz.take(12)
      hw.supportedBands.contains("5 GHz") -> DEFAULT_CHANNELS_5
      else -> emptyList()
    }
    return (ch24 + ch5).distinct().ifEmpty { DEFAULT_CHANNELS_24 }
  }

  fun start(
    scope: CoroutineScope,
    iface: String,
    hardware: WifiHardwareInfo,
    iwTool: ToolLocation?,
    tcpdumpTool: ToolLocation,
    logger: DiagnosticLogger? = null,
  ) {
    currentIface = iface
    currentIwTool = iwTool
    networkCache.clear()

    val channels = buildAvailableChannels(hardware)
    val cmd = tcpdumpTool.formatInvocation("-l -n -e -v -s 512 -i $iface")
    logger?.logBefore("Запуск живого захвата 802.11 кадров ($cmd)")

    _state.update {
      it.copy(
        isScanning = true,
        availableChannels = channels,
        allNetworks = emptyList(),
        visibleNetworks = emptyList(),
        capturedFramesCount = 0,
        statusMessage = "Сканирование 802.11 на $iface…",
      )
    }

    val handle = shellExecutor.startStreamingRoot(
      scope = scope,
      command = cmd,
      onStdoutLine = { line ->
        val parsed = WifiHardwareParser.parseTcpdump80211Line(
          line = line,
          nowMs = System.currentTimeMillis(),
          fallbackChannel = _state.value.activeChannel,
        )
        if (parsed != null) {
          ingestNetwork(parsed)
        }
      },
      onStderrLine = { err ->
        if (err.contains("Operation not permitted", ignoreCase = true) ||
          err.contains("No such device", ignoreCase = true)
        ) {
          _state.update { it.copy(statusMessage = "Ошибка tcpdump: $err") }
        }
      },
      onExit = { code ->
        if (_state.value.isScanning) {
          _state.update {
            it.copy(
              isScanning = false,
              activeChannel = null,
              activeBand = null,
              statusMessage = "Захват завершён (код $code). Найдено сетей: ${networkCache.size}.",
            )
          }
        }
      },
    )
    streamHandle = handle

    channelHopJob?.cancel()
    channelHopJob = scope.launch {
      var idx = 0
      while (isActive && _state.value.isScanning) {
        val snapshot = _state.value
        val locked = snapshot.lockedChannel
        if (locked != null) {
          if (snapshot.activeChannel != locked) {
            tuneChannel(iface, iwTool, locked)
          }
          delay(600L)
          continue
        }
        if (snapshot.isHoppingPaused) {
          delay(400L)
          continue
        }

        val hopPool = filterChannelsByBand(channels, snapshot.bandFilter).ifEmpty { channels }
        val ch = hopPool[idx % hopPool.size]
        tuneChannel(iface, iwTool, ch)
        idx++
        delay(850L)
      }
    }
  }

  suspend fun stop(logger: DiagnosticLogger? = null) {
    channelHopJob?.cancel()
    channelHopJob = null

    val handle = streamHandle
    streamHandle = null
    if (handle != null) {
      logger?.logBefore("Остановка потокового захвата tcpdump на $currentIface")
      handle.stop()
      logger?.logNote("Потоковый захват остановлен (найдено сетей: ${networkCache.size})")
    }

    _state.update {
      it.copy(
        isScanning = false,
        activeChannel = null,
        activeBand = null,
        statusMessage = if (networkCache.isNotEmpty()) {
          "Сканирование остановлено. Найдено сетей: ${networkCache.size}."
        } else {
          it.statusMessage
        },
      )
    }
  }

  fun ingestBatchOutput(stdout: String, fallbackChannel: Int?) {
    if (stdout.isBlank()) return
    val now = System.currentTimeMillis()
    for (line in stdout.lineSequence()) {
      val parsed = WifiHardwareParser.parseTcpdump80211Line(line, now, fallbackChannel)
      if (parsed != null) {
        ingestNetwork(parsed)
      }
    }
  }

  fun clearNetworks() {
    networkCache.clear()
    _state.update {
      it.copy(
        allNetworks = emptyList(),
        visibleNetworks = emptyList(),
        capturedFramesCount = 0,
      )
    }
  }

  fun setBandFilter(filter: BandFilter) {
    _state.update { state ->
      state.copy(
        bandFilter = filter,
        visibleNetworks = applyFilterAndSort(state.allNetworks, filter, state.sortOrder),
      )
    }
  }

  fun setSortOrder(order: NetworkSortOrder) {
    _state.update { state ->
      state.copy(
        sortOrder = order,
        visibleNetworks = applyFilterAndSort(state.allNetworks, state.bandFilter, order),
      )
    }
  }

  fun toggleHoppingPaused() {
    _state.update { state ->
      val nextPaused = !state.isHoppingPaused
      state.copy(
        isHoppingPaused = nextPaused,
        lockedChannel = if (!nextPaused) null else state.lockedChannel,
      )
    }
  }

  fun toggleLockCurrentOrChannel(channel: Int?, scope: CoroutineScope) {
    val currentLocked = _state.value.lockedChannel
    val target = channel ?: _state.value.activeChannel ?: 6
    if (currentLocked == target) {
      _state.update { it.copy(lockedChannel = null, isHoppingPaused = false) }
    } else {
      _state.update { it.copy(lockedChannel = target, isHoppingPaused = true) }
      if (_state.value.isScanning) {
        scope.launch {
          tuneChannel(currentIface, currentIwTool, target)
        }
      }
    }
  }

  private suspend fun tuneChannel(iface: String, iwTool: ToolLocation?, channel: Int) {
    val band = WifiHardwareParser.bandForFrequencyOrChannel(null, channel)
    _state.update { it.copy(activeChannel = channel, activeBand = band) }
    if (iwTool?.isAvailable == true) {
      shellExecutor.executeRoot(
        iwTool.formatInvocation("dev $iface set channel $channel"),
        timeoutMs = 1_500L,
      )
    }
  }

  private fun ingestNetwork(incoming: ScannedWifiNetwork) {
    val existing = networkCache[incoming.bssid]
    val merged = if (existing == null) {
      incoming
    } else {
      val resolvedSsid = if (!incoming.isHiddenSsid) incoming.ssid else existing.ssid
      val resolvedHidden = existing.isHiddenSsid && incoming.isHiddenSsid
      val resolvedEnc = if (incoming.encryption != WifiEncryptionType.UNKNOWN) {
        incoming.encryption
      } else {
        existing.encryption
      }
      existing.copy(
        ssid = resolvedSsid,
        isHiddenSsid = resolvedHidden,
        frequencyMhz = incoming.frequencyMhz ?: existing.frequencyMhz,
        channel = incoming.channel ?: existing.channel,
        band = if (incoming.band != "—") incoming.band else existing.band,
        rssiDbm = incoming.rssiDbm ?: existing.rssiDbm,
        encryption = resolvedEnc,
        cipher = incoming.cipher ?: existing.cipher,
        akm = incoming.akm ?: existing.akm,
        isEnterprise = incoming.isEnterprise || existing.isEnterprise,
        frameCount = existing.frameCount + 1,
        lastSeenMs = incoming.lastSeenMs,
      )
    }
    networkCache[incoming.bssid] = merged

    _state.update { state ->
      val allSorted = applyFilterAndSort(
        networkCache.values.toList(),
        BandFilter.ALL,
        state.sortOrder,
      )
      val visible = applyFilterAndSort(allSorted, state.bandFilter, state.sortOrder)
      state.copy(
        allNetworks = allSorted,
        visibleNetworks = visible,
        capturedFramesCount = state.capturedFramesCount + 1,
      )
    }
  }

  private fun filterChannelsByBand(channels: List<Int>, filter: BandFilter): List<Int> = when (filter) {
    BandFilter.ALL -> channels
    BandFilter.BAND_24 -> channels.filter { it in 1..14 }
    BandFilter.BAND_5 -> channels.filter { it >= 32 }
  }

  private fun applyFilterAndSort(
    list: List<ScannedWifiNetwork>,
    filter: BandFilter,
    sortOrder: NetworkSortOrder,
  ): List<ScannedWifiNetwork> {
    val filtered = when (filter) {
      BandFilter.ALL -> list
      BandFilter.BAND_24 -> list.filter { it.band == "2.4 GHz" || (it.channel != null && it.channel in 1..14) }
      BandFilter.BAND_5 -> list.filter { it.band == "5 GHz" || (it.channel != null && it.channel >= 32) }
    }
    return when (sortOrder) {
      NetworkSortOrder.RSSI_DESC -> filtered.sortedWith(
        compareByDescending<ScannedWifiNetwork> { it.rssiDbm ?: Int.MIN_VALUE }
          .thenByDescending { it.frameCount },
      )
      NetworkSortOrder.CHANNEL_ASC -> filtered.sortedWith(
        compareBy<ScannedWifiNetwork> { it.channel ?: Int.MAX_VALUE }
          .thenByDescending { it.rssiDbm ?: Int.MIN_VALUE },
      )
      NetworkSortOrder.SSID_ASC -> filtered.sortedWith(
        compareBy<ScannedWifiNetwork> { it.isHiddenSsid }
          .thenBy { it.ssid.lowercase() },
      )
    }
  }
}
