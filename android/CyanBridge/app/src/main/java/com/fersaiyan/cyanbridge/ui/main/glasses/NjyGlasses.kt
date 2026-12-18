package com.fersaiyan.cyanbridge.ui.main.glasses

import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.bridge.core.BatteryReporting
import com.fersaiyan.cyanbridge.bridge.core.CameraCapture
import com.fersaiyan.cyanbridge.bridge.core.GlassesConnectionControl
import com.fersaiyan.cyanbridge.bridge.core.MediaSyncTransport
import com.fersaiyan.cyanbridge.bridge.core.OnboardRecording
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.njy.NjyManager
import com.fersaiyan.cyanbridge.devices.njy.NjyMediaSync
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyCaptureAction
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyProtocol
import com.fersaiyan.cyanbridge.ui.AutoPairManager
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Microwear W AI 3 Pro / W AI 4 glasses over [NjyManager]: connection, capture, battery and Wi-Fi Direct media sync. */
internal class NjyGlasses(private val context: GlassesDeviceContext) : AndroidGlassesDevice {
    override val profile: GlassesFamilyProfile = GlassesFamilyProfiles.njy

    private val activity get() = context.activity
    private val manager: NjyManager get() = context.managers.getOrCreateNjyManager()
    private val sync by lazy { NjyMediaSync(context.screen, manager) }
    private var assistantButton: Job? = null

    override val connection: GlassesConnectionControl = object : GlassesConnectionControl {
        override fun scan() {
            activity.startActivity(AppRoute.DEVICE_BIND.intent(activity))
        }

        override fun reconnect() {
            AutoPairManager.setAutoReconnectSuppressed(false, reason = "user_reconnect_button")
            DeviceProfileStore.loadLastSelected(activity)?.let { saved ->
                manager.connect(saved.macAddress, saved.advertisedName)
            } ?: scan()
        }

        override fun disconnect() {
            AutoPairManager.setAutoReconnectSuppressed(true, reason = "user_disconnect_button")
            manager.disconnect()
        }
    }

    override val camera = CameraCapture { capture(NjyCaptureAction.PHOTO) }

    override val recording: OnboardRecording = object : OnboardRecording {
        override fun toggleVideoRecording() {
            val recording = manager.state.value.isRecordingVideo
            capture(if (recording) NjyCaptureAction.VIDEO_STOP else NjyCaptureAction.VIDEO_START)
        }

        override fun toggleAudioRecording() {
            val recording = manager.state.value.isRecordingAudio
            capture(if (recording) NjyCaptureAction.AUDIO_STOP else NjyCaptureAction.AUDIO_START)
        }
    }

    private fun capture(action: NjyCaptureAction) {
        if (manager.send(NjyProtocol.capture(action))) return

        Toast.makeText(activity, "Connect the Microwear W AI glasses first.", Toast.LENGTH_SHORT).show()
    }

    override val mediaSync: MediaSyncTransport = object : MediaSyncTransport {
        override fun requestMediaCount() {
            manager.requestMediaCount()
        }

        override fun startSync() {
            context.transportPermissions.ensureGlassesTransportPermissions("Microwear W AI media sync") { sync.start() }
        }

        override fun stopSync() {
            sync.stop()
        }
    }

    override val battery: BatteryReporting = object : BatteryReporting {
        override val pollsPeriodically: Boolean = false

        override fun requestBattery() {
            manager.requestBattery()
        }

        override fun refreshAfterSelection() {
            // The dashboard gating just cleared the label, and an unchanged level would not be published again.
            // No request here: this runs on every state change, and each reply would trigger the next one.
            context.connection.updateBatteryText(manager.state.value.batteryPercent)
        }
    }

    /** The glasses button asks the same voice question as the dashboard's Test voice button. */
    override fun onSelectedForDashboard() {
        if (assistantButton?.isActive == true) return

        assistantButton = activity.lifecycleScope.launch {
            manager.assistantButtonPresses.collect {
                if (DeviceProfileStore.selectedClass(activity) == DeviceClass.NJY) {
                    context.binding.btnTestHijackVoice.performClick()
                }
            }
        }
    }

    /** The hidden Wi-Fi download control (plugin shortcut, Tasker) starts this sync. */
    override val legacyDataDownload: MediaSyncTransport get() = mediaSync

    override fun renderConnectionStatus(connected: Boolean) {
        val glasses = manager.state.value
        val counts = glasses.mediaCountsLabel ?: NO_VALUE

        context.binding.statusText.text = glasses.connectionLabel
        context.binding.storageText.text = counts
        context.connection.updateBatteryText(glasses.batteryPercent)
        context.screen.updateDashboardState { state ->
            state.copy(
                connectionLabel = glasses.connectionLabel,
                batteryPercent = glasses.batteryPercent,
                storageLabel = counts,
                deviceInfoLabel = glasses.firmware?.let { "Firmware: $it" },
                isVideoRecording = glasses.isRecordingVideo,
                isAudioRecording = glasses.isRecordingAudio,
                transfer = state.transfer.copy(countsLabel = counts),
            )
        }
        context.connection.updateDeviceClassText()
    }

    override fun onBackgroundFeaturesRestarted() {
        if (manager.isConnected()) return

        DeviceProfileStore.loadLastSelected(activity)?.let { manager.connect(it.macAddress, it.advertisedName) }
    }

    override fun stopMediaSyncForActivityDestroy() {
        sync.stop()
    }

    private companion object {
        const val NO_VALUE = "--"
    }
}
