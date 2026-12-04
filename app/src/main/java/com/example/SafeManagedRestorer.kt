package com.example

/**
 * Безопасный каскадный восстановитель Managed Mode и очиститель временных интерфейсов (SafeManagedRestorer).
 * Делегирует основное 6-шаговое переключение в MonitorModeController с синхронным журналом и паузами,
 * дополнительно удаляя временные виртуальные интерфейсы (__p2pcl, __p2pgo) и закрывая IBSS перед сбросом.
 */
class SafeManagedRestorer(
  private val shellExecutor: ShellExecutor,
  private val modeController: MonitorModeController,
) {

  val isRestoreInProgress: Boolean
    get() = modeController.isSwitchInProgress

  suspend fun restoreManaged(
    iface: String,
    iwTool: ToolLocation?,
    ipTool: ToolLocation?,
    conModePath: String?,
    tempInterfacesToRemove: List<String> = emptyList(),
    leaveIbssOnIface: Boolean = false,
    stopActiveProcesses: suspend () -> Unit,
    logger: DiagnosticLogger? = null,
  ): RestoreManagedResult {
    if (modeController.isSwitchInProgress) {
      return modeController.busyRestoreResult()
    }

    return modeController.restoreManagedMode(
      iface = iface,
      iwTool = iwTool,
      ipTool = ipTool,
      conModePath = conModePath,
      preSwitchCleanup = {
        if (leaveIbssOnIface && iwTool?.isAvailable == true) {
          val leaveCmd = iwTool.formatInvocation("dev $iface ibss leave 2>/dev/null || true")
          logger?.logBefore("Выход из тестовой IBSS-сети на $iface")
          val leaveRes = shellExecutor.executeRoot(leaveCmd, timeoutMs = 2_500L)
          logger?.logAfter(leaveRes, stepLabel = "Каскад [1/6]")
        }

        // Удаляем временные виртуальные интерфейсы (__p2pcl, __p2pgo и др.) перед переводом wlan0 в DOWN
        if (iwTool?.isAvailable == true) {
          val candidates = (tempInterfacesToRemove + listOf("__p2pcl", "__p2pgo")).distinct()
          for (tmp in candidates) {
            val delCmd = iwTool.formatInvocation("dev $tmp del 2>/dev/null || true")
            shellExecutor.executeRoot(delCmd, timeoutMs = 2_000L)
          }
        }
      },
      stopActiveProcesses = stopActiveProcesses,
      logger = logger,
    )
  }
}
