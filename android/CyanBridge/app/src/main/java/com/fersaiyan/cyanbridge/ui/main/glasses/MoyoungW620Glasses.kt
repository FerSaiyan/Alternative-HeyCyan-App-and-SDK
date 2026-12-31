package com.fersaiyan.cyanbridge.ui.main.glasses

import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.ai.questions.MoyoungQuestionPhoto
import com.fersaiyan.cyanbridge.ai.questions.QuestionPhotoSource
import com.fersaiyan.cyanbridge.bridge.core.BatteryReporting
import com.fersaiyan.cyanbridge.bridge.core.CameraCapture
import com.fersaiyan.cyanbridge.bridge.core.DeviceInfoReporting
import com.fersaiyan.cyanbridge.bridge.core.GlassesConnectionControl
import com.fersaiyan.cyanbridge.bridge.core.LivePreviewTransport
import com.fersaiyan.cyanbridge.bridge.core.MediaSyncTransport
import com.fersaiyan.cyanbridge.bridge.core.OnboardRecording
import com.fersaiyan.cyanbridge.bridge.core.WearingDetectionControl
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungLivePreviewManager
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.glasses.LivePreviewUiState
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungControlTexts
import com.fersaiyan.cyanbridge.ui.AutoPairManager
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** MoYoung / W620 glasses over [MoyoungW620Manager]; they do not understand the HeyCyan SDK's commands. */
internal class MoyoungW620Glasses(private val context: GlassesDeviceContext) : AndroidGlassesDevice {
    override val profile: GlassesFamilyProfile = GlassesFamilyProfiles.moyoungW620

    private val activity get() = context.activity
    private var previewObserver: Job? = null
    private val isSelected: Boolean get() = DeviceProfileStore.selectedClass(activity) == DeviceClass.MOYOUNG_W620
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
            AutoPairManager.setAutoReconnectSuppressed(true, reason = "user_disconnect_button")
            manager.disconnect()
        }
    }

    override val camera = CameraCapture {
        perform { manager.takePhoto()?.let { taken -> MoyoungControlTexts.photo(taken) } ?: MoyoungControlTexts.notConnected() }
    }

    override val recording = object : OnboardRecording {
        override fun toggleVideoRecording() = toggle { manager.toggleVideo() }

        override fun toggleAudioRecording() = toggle { manager.toggleAudio() }

        // The button itself turns into "Stop"; only a refusal needs words.
        private fun toggle(command: suspend () -> Boolean?) = perform {
            when (command()) {
                true -> null
                false -> MoyoungControlTexts.commandFailed()
                null -> MoyoungControlTexts.notConnected()
            }
        }
    }

    override val wearingDetection = WearingDetectionControl { enabled -> ifConnected { manager.setWearingDetection(enabled) } }

    override val mediaSync: MediaSyncTransport = object : MediaSyncTransport {
        override fun requestMediaCount() = ifConnected { manager.requestMediaCount() }

        override fun startSync() {
            context.actions.startMoyoungW620MediaSync()
        }

        override fun stopSync() {
            context.actions.stopMoyoungW620MediaSync()
        }
    }

    /** The glasses' own Wi-Fi and RTSP server through the shared relay and player ([MoyoungLivePreviewManager]). */
    override val livePreview = object : LivePreviewTransport {
        override fun startPreview() = startLivePreview()

        override fun stopPreview() {
            MoyoungLivePreviewManager.dashboardOrNull()?.stop()
        }
    }

    private fun startLivePreview(): Unit = ifConnected {
        context.transportPermissions.ensureGlassesTransportPermissions("MoYoung live view") {
            val preview = MoyoungLivePreviewManager.forDashboard(activity)
            if (preview.isActive) return@ensureGlassesTransportPermissions
            val lease = if (manager.state.value.isVideoRecording || manager.state.value.isAudioRecording) null
            else GlassesSessionCoordinator.tryAcquireLease(GlassesSession.LIVE_PREVIEW)
            if (lease == null) {
                Toast.makeText(activity, R.string.moyoung_live_preview_busy, Toast.LENGTH_LONG).show()
            } else {
                preview.start { GlassesSessionCoordinator.release(lease) }
            }
        }
    }

    override fun dashboardLivePreview(): LivePreviewUiState =
        context.livePreviewUiState(MoyoungLivePreviewManager.dashboardOrNull()?.uiState?.value, isAvailable = true).copy(
            inlineVideo = MoyoungInlineLiveVideo,
        )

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
        if (previewObserver?.isActive == true) return
        previewObserver = activity.lifecycleScope.launch {
            MoyoungLivePreviewManager.forDashboard(activity).uiState.collect {
                if (isSelected) context.screen.updateDashboardState { it.copy(livePreview = dashboardLivePreview()) }
            }
        }
    }

    override fun stopMediaSyncForActivityDestroy() {
        context.host.stopVendorMediaSyncForDestroy {
            context.managers.moyoungW620Manager?.stopMediaSync()
        }
    }

    private fun ifConnected(command: () -> Unit) {
        if (manager.isConnected()) command() else perform { MoyoungControlTexts.notConnected() }
    }

    /** Runs [command] and shows the text it returns, if any. */
    private fun perform(command: suspend () -> String?) {
        activity.lifecycleScope.launch {
            command()?.let { Toast.makeText(activity, it, Toast.LENGTH_LONG).show() }
        }
    }
}
