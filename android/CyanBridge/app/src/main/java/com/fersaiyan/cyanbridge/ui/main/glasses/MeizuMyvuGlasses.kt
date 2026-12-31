package com.fersaiyan.cyanbridge.ui.main.glasses

import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.bridge.core.GlassesConnectionControl
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.meizumyvu.MeizuMyvuManager
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardAction
import com.fersaiyan.cyanbridge.ui.AutoPairManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Meizu MYVU display glasses over [MeizuMyvuManager] (BLE pairing, RFCOMM relay). */
internal class MeizuMyvuGlasses(context: GlassesDeviceContext) :
    LegacySdkGlasses(GlassesFamilyProfiles.meizuMyvu, context) {
    private val activity get() = context.activity
    private val manager: MeizuMyvuManager get() = context.managers.getOrCreateMeizuMyvuManager()

    private var voiceQuestionJob: Job? = null

    override val connection: GlassesConnectionControl = object : GlassesConnectionControl {
        override fun scan() {
            activity.startActivity(AppRoute.DEVICE_BIND.intent(activity))
        }

        override fun reconnect() {
            AutoPairManager.setAutoReconnectSuppressed(false, reason = "user_reconnect_button")
            DeviceProfileStore.loadLastSelected(activity)?.macAddress?.let {
                manager.connect(it, activity, userInitiated = true)
            } ?: activity.startActivity(AppRoute.DEVICE_BIND.intent(activity))
        }

        override fun disconnect() = userDisconnect()
    }

    override val runsForegroundConnectionService: Boolean = true

    /**
     * Stopping drops the link, and that ACL event used to restart the connection a
     * second later (field log: stop 19:14:30.65, auto-pair start 19:14:31.70).
     */
    private fun userDisconnect() {
        AutoPairManager.setAutoReconnectSuppressed(true, reason = "user_disconnect_button")
        manager.disconnect()
    }

    /** The MYVU panel: connection, test notification and teleprompter, clock and brightness. */
    override fun handlePanelAction(action: GlassesDashboardAction): Boolean {
        when (action) {
            GlassesDashboardAction.MeizuConnect -> {
                AutoPairManager.setAutoReconnectSuppressed(false, reason = "user_reconnect_button")
                DeviceProfileStore.loadLastSelected(activity)?.macAddress?.let {
                    manager.connect(it, activity, userInitiated = true)
                } ?: Toast.makeText(activity, "Select MYVU glasses from Scan first", Toast.LENGTH_LONG).show()
            }
            GlassesDashboardAction.MeizuDisconnect -> userDisconnect()
            GlassesDashboardAction.MeizuSendTestNotification -> manager.sendTestNotification()
            GlassesDashboardAction.MeizuShowTestTeleprompter -> manager.showTeleprompter(
                "CyanBridge",
                "MYVU display connected\n\nNative voice plugins can now use the MYVU headset microphone and display bridge.",
            )
            GlassesDashboardAction.MeizuSyncClock -> manager.syncClock()
            GlassesDashboardAction.MeizuSetComfortBrightness -> manager.setBrightness(70)
            else -> return false
        }
        return true
    }

    override fun renderConnectionStatus(connected: Boolean) {
        val myvu = manager.state.value
        binding.statusText.text = myvu.connectionLabel
        context.screen.updateDashboardState { state ->
            state.copy(
                connectionLabel = myvu.connectionLabel,
                batteryPercent = myvu.batteryPercent,
            )
        }
        context.connection.updateDeviceClassText()
    }

    override fun onSelectedForDashboard() {
        context.meizuMyvuUi.updateMeizuMyvuUiState()
        if (voiceQuestionJob?.isActive == true) return
        voiceQuestionJob = activity.lifecycleScope.launch {
            manager.voiceQuestionRequests.collect {
                if (DeviceProfileStore.selectedClass(activity) == DeviceClass.MEIZU_MYVU) context.binding.btnTestHijackVoice.performClick()
            }
        }
    }

    override fun onActivityResumed() {
        context.managers.getOrCreateMeizuMyvuManager()
    }

    override fun onBackgroundFeaturesRestarted() {
        DeviceProfileStore.loadLastSelected(activity)?.macAddress?.let { address ->
            manager.connect(address, activity)
        }
    }
}
