package com.fersaiyan.cyanbridge.ui.main

import com.fersaiyan.cyanbridge.devices.meizumyvu.MeizuMyvuConnectionPolicy
import com.fersaiyan.cyanbridge.devices.meizumyvu.MeizuMyvuFailure
import com.fersaiyan.cyanbridge.shared.devices.GlassesControlPanel
import com.fersaiyan.cyanbridge.shared.glasses.MeizuMyvuUiState
import com.fersaiyan.cyanbridge.ui.debug.DebugLogSupport

/** Meizu MYVU section of the dashboard and its connection-failure support prompt. */
internal class MeizuMyvuUiController(
    host: MainScreenHost,
    private val devices: DeviceManagerRegistry,
) : MainScreenController(host) {
    var pendingMeizuMyvuFailure: MeizuMyvuFailure? = null

    fun showPendingMeizuMyvuFailureIfNeeded() {
        val failure = pendingMeizuMyvuFailure ?: devices.meizuMyvuManager?.failurePrompt?.value ?: return
        if (devices.selectedProfile().controlPanel != GlassesControlPanel.MEIZU_MYVU) {
            pendingMeizuMyvuFailure = null
            devices.meizuMyvuManager?.consumeFailurePrompt()
            return
        }
        if (!activity.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return

        val manager = devices.getOrCreateMeizuMyvuManager()
        pendingMeizuMyvuFailure = null
        manager.consumeFailurePrompt()
        val heyCyanGlasses = MeizuMyvuConnectionPolicy.looksLikeHeyCyan(failure.reason)
        DebugLogSupport.showSupportOptionsDialog(
            activity = activity,
            title = if (heyCyanGlasses) "These are not MYVU glasses" else "MYVU connection failed",
            issueType = "Meizu MYVU connection failure",
            description = buildString {
                if (heyCyanGlasses) {
                    appendLine(MeizuMyvuConnectionPolicy.HEYCYAN_GLASSES_HINT)
                    appendLine()
                }
                appendLine("CyanBridge could not finish the MYVU connection during ${failure.stage}.")
                appendLine()
                appendLine("Reason: ${failure.reason}")
                if (!heyCyanGlasses) {
                    appendLine()
                    append(
                        "Keep CyanBridge open while it connects and accept Android's Bluetooth pairing request if one appears. " +
                            "Close the official MYVU app, since it can hold the glasses. If it keeps failing, turn the glasses " +
                            "off and on, then tap Connect. You can send the redacted diagnostics below to CyanBridge support.",
                    )
                }
            },
            extraInfo = linkedMapOf(
                "myvu_failure_stage" to failure.stage,
                "myvu_failure_reason" to failure.reason,
            ),
            dismissButtonLabel = "Later",
        )
    }

    fun updateMeizuMyvuUiState() {
        val manager = devices.meizuMyvuManager ?: return
        val myvu = manager.state.value
        val connected = myvu.relayReady
        updateDashboardState { state ->
            state.copy(
                connectionLabel = myvu.connectionLabel,
                batteryPercent = myvu.batteryPercent,
                meizuMyvu = MeizuMyvuUiState(
                    connectionLabel = myvu.connectionLabel,
                    protocolState = myvu.protocolState,
                    deviceName = myvu.deviceName,
                    batteryPercent = myvu.batteryPercent,
                    lastError = myvu.lastError,
                    canConnect = !connected && myvu.selectedAddress != null,
                    canDisconnect = myvu.protocolState != com.myvu.client.service.ConnectionState.IDLE.name,
                    canSend = connected,
                ),
            )
        }
    }
}
