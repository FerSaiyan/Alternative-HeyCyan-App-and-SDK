package com.fersaiyan.cyanbridge.ui.main.glasses

import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.ai.questions.MoyoungQuestionPhoto
import com.fersaiyan.cyanbridge.ai.questions.QuestionPhotoSource
import com.fersaiyan.cyanbridge.bridge.core.BatteryReporting
import com.fersaiyan.cyanbridge.bridge.core.CameraCapture
import com.fersaiyan.cyanbridge.bridge.core.DeviceInfoReporting
import com.fersaiyan.cyanbridge.bridge.core.GlassesConnectionControl
import com.fersaiyan.cyanbridge.bridge.core.LivePreviewTransport
import com.fersaiyan.cyanbridge.bridge.core.MediaSyncTransport
import com.fersaiyan.cyanbridge.bridge.core.OnboardRecording
import com.fersaiyan.cyanbridge.bridge.core.VoiceWakeUpControl
import com.fersaiyan.cyanbridge.bridge.core.WearingDetectionControl
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungInlineLiveVideo
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.media.autocapture.AutoAudioCaptureService
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.glasses.LivePreviewUiState
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungControlTexts
import com.fersaiyan.cyanbridge.ui.AutoPairManager
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import kotlinx.coroutines.launch

/** MoYoung / W620 glasses over [MoyoungW620Manager]; they do not understand the HeyCyan SDK's commands. */
internal class MoyoungW620Glasses(private val context: GlassesDeviceContext) : AndroidGlassesDevice {
    override val profile: GlassesFamilyProfile = GlassesFamilyProfiles.moyoungW620

    private val activity get() = context.activity
    private val manager: MoyoungW620Manager get() = context.managers.getOrCreateMoyoungW620Manager()

    override val questionPhoto: QuestionPhotoSource = MoyoungQuestionPhoto { manager }

    override val connection: GlassesConnectionControl = object : GlassesConnectionControl {
        override fun scan() {
            activity.startActivity(AppRoute.DEVICE_BIND.intent(activity))
        }

        override fun reconnect() {
            // As EyeVue/MYVU/MemoMind: Reconnect undoes Disconnect, so the link comes back by itself again later.
            AutoPairManager.setAutoReconnectSuppressed(false, reason = "user_reconnect_button")
            DeviceProfileStore.loadLastSelected(activity)?.let { profile ->
                manager.connect(profile.macAddress, profile.advertisedName)
            } ?: activity.startActivity(AppRoute.DEVICE_BIND.intent(activity))
        }

        override fun disconnect() {
            context.managers.moyoungLivePreviewManager?.stop()
            AutoPairManager.setAutoReconnectSuppressed(true, reason = "user_disconnect_button")
            manager.disconnect()
        }
    }

    override val camera = CameraCapture {
        perform { manager.takePhoto()?.let { taken -> MoyoungControlTexts.photo(taken) } ?: MoyoungControlTexts.notConnected() }
    }

    override val recording = object : OnboardRecording {
        // The button itself turns into "Stop"; only a refusal needs words.
        override fun toggleVideoRecording() = perform { refusal(manager.toggleVideo()) }

        override fun toggleAudioRecording() = perform { refusal(manager.toggleAudio()) }
    }

    override val wearingDetection = WearingDetectionControl { manager.setWearingDetection(it) }

    override val voiceWakeUp = VoiceWakeUpControl { manager.setVoiceWakeUp(it) }

    override val mediaSync: MediaSyncTransport = object : MediaSyncTransport {
        override fun requestMediaCount() = ifConnected { manager.requestMediaCount() }

        override fun startSync() {
            context.actions.startMoyoungW620MediaSync()
        }

        override fun stopSync() {
            context.actions.stopMoyoungW620MediaSync()
        }
    }

    override val livePreview = object : LivePreviewTransport {
        override fun startPreview() {
            context.transportPermissions.ensureGlassesTransportPermissions("MoYoung / W620 live preview") { startLiveVideo() }
        }

        override fun stopPreview() {
            context.managers.moyoungLivePreviewManager?.stop()
        }
    }

    override fun dashboardLivePreview(): LivePreviewUiState {
        val video = context.managers.moyoungLivePreviewManager
        return context.livePreviewUiState(video?.uiState?.value, isAvailable = true)
            .copy(inlineVideo = video?.let(::MoyoungInlineLiveVideo))
    }

    /** Under the shared session lease, so that a media sync and live video cannot fight over the glasses' Wi-Fi. */
    private fun startLiveVideo() {
        if (!manager.isConnected()) return perform { MoyoungControlTexts.notConnected() }
        if (AutoAudioCaptureService.isRunning() || manager.state.value.run { isVideoRecording || isAudioRecording }) {
            return perform { "Stop the recording before starting live preview." }
        }
        val video = context.managers.getOrCreateMoyoungLivePreviewManager()
        if (video.isActive) return
        val lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.LIVE_PREVIEW)
            ?: return perform {
                "Stop the ${GlassesSessionCoordinator.currentSession()?.label ?: "other glasses task"} before starting live preview."
            }
        video.start { GlassesSessionCoordinator.release(lease) }
    }

    override val battery: BatteryReporting = object : BatteryReporting {
        override val pollsPeriodically: Boolean = false

        override fun requestBattery() = ifConnected { manager.requestBattery() }

        // The gating just cleared the text, and an unchanged level is not reported as new.
        override fun refreshAfterSelection() {
            if (!manager.isConnected()) return
            context.connection.updateBatteryText(manager.state.value.batteryPercent)
            manager.requestBattery()
        }
    }

    override val deviceInfo = object : DeviceInfoReporting {
        // The versions appear above the button (DeviceConnectionCoordinator).
        override fun requestVersion() = perform {
            when {
                !manager.isConnected() -> MoyoungControlTexts.notConnected()
                manager.readVersions() == null -> MoyoungControlTexts.commandFailed()
                else -> null
            }
        }

        override fun syncTime() = ifConnected { manager.syncTime() }
    }

    override val legacyCameraButton: CameraCapture get() = camera

    /** The hidden Wi-Fi download control (plugin shortcut, Tasker) starts the MoYoung sync. */
    override val legacyDataDownload: MediaSyncTransport get() = mediaSync

    override fun renderConnectionStatus(connected: Boolean) {
        context.connection.onMoyoungW620StateChanged(manager.state.value)
        context.connection.updateDeviceClassText()
    }

    override fun onSelectedForDashboard() {
        manager.takeIf { it.isConnected() }?.requestMediaCount()
    }

    override fun stopMediaSyncForActivityDestroy() {
        context.host.stopVendorMediaSyncForDestroy {
            context.managers.moyoungW620Manager?.stopMediaSync()
        }
    }

    private fun ifConnected(command: () -> Unit) {
        if (manager.isConnected()) command() else perform { MoyoungControlTexts.notConnected() }
    }

    private suspend fun refusal(accepted: Boolean?): String? = when (accepted) {
        true -> null
        false -> MoyoungControlTexts.commandFailed()
        null -> MoyoungControlTexts.notConnected()
    }

    /** Runs [command] and shows the text it returns, if any. */
    private fun perform(command: suspend () -> String?) {
        activity.lifecycleScope.launch {
            command()?.let { Toast.makeText(activity, it, Toast.LENGTH_LONG).show() }
        }
    }
}
