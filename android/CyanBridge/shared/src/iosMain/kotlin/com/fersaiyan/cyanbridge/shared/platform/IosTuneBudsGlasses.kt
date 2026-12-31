package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.bridge.core.AiPhotoCapture
import com.fersaiyan.cyanbridge.bridge.core.BatteryReporting
import com.fersaiyan.cyanbridge.bridge.core.CameraCapture
import com.fersaiyan.cyanbridge.bridge.core.DeviceInfoReporting
import com.fersaiyan.cyanbridge.bridge.core.GlassesConnectionControl
import com.fersaiyan.cyanbridge.bridge.core.MediaSyncTransport
import com.fersaiyan.cyanbridge.bridge.core.OnboardRecording
import com.fersaiyan.cyanbridge.shared.ota.IosFirmwareUpdates
import com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks
import com.fersaiyan.cyanbridge.shared.ble.BleConnectionState
import com.fersaiyan.cyanbridge.shared.ble.IosBleManager
import com.fersaiyan.cyanbridge.shared.ble.IosTuneBudsSession
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsAiPhoto
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsPhotoProblem
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsRefusedException
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsSession
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsSessionState
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.GlassesMediaCounts
import com.fersaiyan.cyanbridge.shared.glasses.withIosFamilyGating
import com.fersaiyan.cyanbridge.shared.live.video.IosGlassesLiveVideo
import com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString

/**
 * TuneBuds / AB Mate glasses over BLE ([IosTuneBudsSession]; Android: TuneBudsGlasses over the RFCOMM TuneBudsManager).
 * Media sync and live video use the glasses' own hotspot ([IosTuneBudsWifi]).
 */
internal class IosTuneBudsGlasses(
    private val bleManager: IosBleManager,
    private val scope: CoroutineScope,
    private val host: IosGlassesHost,
    override val connection: GlassesConnectionControl,
    private val isSelected: () -> Boolean,
) : IosGlassesDevice {
    override val profile: GlassesFamilyProfile = GlassesFamilyProfiles.tuneBuds

    val tuneBuds: IosTuneBudsSession = IosTuneBudsSession(
        bleManager = bleManager,
        scope = scope,
        onPhoto = { image -> host.onGlassesPhoto(image) },
        onPhotoFailed = { if (isSelected()) status(Res.string.i18n_ios_eyevue_photo_incomplete) },
        // Android DeviceConnectionCoordinator.onTuneBudsWakeWord: the phone answers and closes the glasses' AI chat.
        onWake = { if (isSelected()) host.onGlassesWake("tunebuds") { tuneBuds.closeAiChat() } },
    )
    private val wifi = IosTuneBudsWifi(tuneBuds, bleManager)
    private val sync = IosTuneBudsMediaSync(tuneBuds, wifi, scope, host)
    private val video = IosTuneBudsLiveVideo(tuneBuds, bleManager, wifi, onUnsupported = ::rememberNoLiveVideo)
    private val prefs = createPlatformPreferences("cyanbridge_tunebuds")

    /** These glasses are linked, as TuneBuds: the shared BLE link also serves other families. */
    private var sessionActive = false

    /** The connected or last connected glasses. */
    private var identifier = ""

    /** What the dashboard was last told these glasses can do. */
    private var shownAbilities: Pair<Boolean, Boolean>? = null

    /** A requested photo has not ended yet. */
    private var photoPending = false
    private val photoIsPending = { photoPending }

    /** Why the last photo for a question failed, to say. */
    private var photoProblem: String? = null
    private var unavailableMessage = IMAGE_QUESTION_NEEDS_GLASSES

    init {
        scope.launch { unavailableMessage = getString(Res.string.i18n_ios_eyevue_not_connected) }
        scope.launch {
            tuneBuds.state.collect { state ->
                // Photo failures are reported where the photo was asked for; a kept error would show again and again.
                state.lastError?.let(tuneBuds.session::clearError)
                if (isSelected() && sessionActive) show(state)
            }
        }
        scope.launch {
            bleManager.connectionState.collect { link -> if (link == BleConnectionState.DISCONNECTED) onDisconnected() }
        }
    }

    override val isLinked: Boolean get() = host.isBleConnected

    override val reportedFirmware: String?
        get() = tuneBuds.state.value.let { state ->
            listOfNotNull(state.firmwareVersion, state.coprocessorVersion?.let { "camera $it" }).joinToString(", ").ifEmpty { null }
        }

    /** The BLE link came up with TuneBuds selected. */
    suspend fun onConnected() {
        sessionActive = true
        identifier = bleManager.connectedDeviceMac.value.orEmpty()
        IosPhotoFirst.isPending = photoIsPending
        // During a transfer the glasses' camera must be left alone.
        if (!tuneBuds.onConnected(readStatus = !wifi.inUse)) status(Res.string.ios_other_no_answer)
        rememberHotspot(tuneBuds.state.value)
        IosGlassesGuide.onConnected()
    }

    private fun onDisconnected() {
        if (IosPhotoFirst.isPending === photoIsPending) IosPhotoFirst.isPending = null
        if (!sessionActive) return
        sessionActive = false
        IosGlassesGuide.onDisconnected()
        tuneBuds.session.reset()
        host.updateDashboard { it.copy(batteryPercent = null, isVideoRecording = false, isAudioRecording = false) }
    }

    private suspend fun show(state: TuneBudsSessionState) {
        val storage = state.storage?.let { getString(Res.string.i18n_ios_glasses_storage_mib, it.usedMiB, it.freeMiB) }
        val info = listOfNotNull(
            state.model?.let { getString(Res.string.i18n_ios_glasses_model, it) },
            state.firmwareVersion?.let { getString(Res.string.i18n_ios_glasses_firmware, it) },
            state.coprocessorVersion?.let { getString(Res.string.i18n_ios_glasses_camera_version, it) },
            state.serialNumber?.let { getString(Res.string.i18n_ios_glasses_serial, it) },
        ).joinToString("\n")
        host.updateDashboard {
            it.copy(
                batteryPercent = state.batteryPercent ?: it.batteryPercent,
                storageLabel = storage ?: it.storageLabel,
                mediaCounts = state.mediaCounts?.let { counts ->
                    GlassesMediaCounts(counts.images.toInt(), counts.videos.toInt(), counts.audio.toInt())
                } ?: it.mediaCounts,
                isVideoRecording = state.isVideoRecording,
                isAudioRecording = state.isAudioRecording,
                deviceInfoLabel = info.ifBlank { it.deviceInfoLabel },
            )
        }
        showAbilities()
    }

    // ── What this model can do ──

    /** Learned from the glasses and kept, so the dashboard is right before they answered. */
    private val hasHotspot: Boolean
        get() = tuneBuds.state.value.canOpenHotspot && !prefs.getBoolean(NO_HOTSPOT + identifier, false)

    private fun rememberHotspot(state: TuneBudsSessionState) {
        if (state.wifiSupportMask == null) return
        prefs.putBoolean(NO_HOTSPOT + identifier, !state.canOpenHotspot)
        showAbilities()
    }

    private fun rememberNoLiveVideo() {
        prefs.putString(NO_LIVE_VIDEO + identifier, tuneBuds.state.value.firmwareVersion ?: "?")
        showAbilities()
    }

    /** They said so with the firmware they have now; an update may bring it. */
    private val saidNoLiveVideo: Boolean
        get() {
            val said = prefs.getString(NO_LIVE_VIDEO + identifier, "").ifEmpty { return false }
            return (tuneBuds.state.value.firmwareVersion ?: said) == said
        }

    /** The controls follow the abilities; they are read after the link came up, when the dashboard was already set. */
    private fun showAbilities() {
        val abilities = canSyncMedia to (liveVideo != null)
        if (abilities == shownAbilities || !isSelected()) return
        shownAbilities = abilities
        host.updateDashboard {
            it.withIosFamilyGating(this, IosGlassesLiveVideo.preview.value.takeIf { liveVideo != null }, IosFirmwareUpdates::canInstall)
        }
    }

    override val canSyncMedia: Boolean get() = hasHotspot

    override val liveVideo: GlassesLiveVideoSource?
        get() = video.takeIf { hasHotspot && !saidNoLiveVideo }

    // ── Commands ──

    private fun status(message: org.jetbrains.compose.resources.StringResource) {
        scope.launch { statusText(getString(message)) }
    }

    private fun statusText(text: String) = host.updateDashboard { it.copy(agentLastError = text) }

    /** [usesCamera]: one at a time, and not while the camera serves the Wi-Fi mode. */
    private fun command(label: String, usesCamera: Boolean = false, job: suspend (TuneBudsSession) -> Unit) {
        if (usesCamera && wifi.inUse) return status(Res.string.i18n_ios_eyevue_wifi_in_use)
        scope.launch {
            val error = if (usesCamera) tuneBuds.runCamera(label) { job(this) } else tuneBuds.run(label) { job(this) }
            if (error == null) return@launch
            status(
                when {
                    !bleManager.isConnected() -> Res.string.i18n_ios_eyevue_not_connected
                    error is TuneBudsRefusedException && error.status == STATUS_BUSY -> Res.string.ios_other_camera_busy
                    error is TuneBudsRefusedException && error.status == STATUS_FULL && usesCamera -> Res.string.ios_other_storage_full
                    else -> Res.string.i18n_ios_eyevue_command_failed
                },
            )
        }
    }

    override val camera = CameraCapture {
        // Closing the camera after the photo would end a recording.
        val state = tuneBuds.state.value
        if (state.isVideoRecording || state.isAudioRecording) return@CameraCapture status(Res.string.i18n_ios_eyevue_wifi_recording)
        command("CapturePhoto", usesCamera = true) { it.takeSavedPhoto() }
    }

    override val recording = object : OnboardRecording {
        override fun toggleVideoRecording() = command("ToggleVideo", usesCamera = true) { it.toggleVideo() }

        override fun toggleAudioRecording() = command("StartAudioRecording", usesCamera = true) { it.toggleAudio() }
    }

    override val mediaSync = object : MediaSyncTransport {
        override fun requestMediaCount() = command("RequestMediaCount", usesCamera = true) { it.requestStorageAndMediaCounts() }

        override fun startSync() = sync.start()

        override fun stopSync() = sync.stop()
    }

    override val battery = object : BatteryReporting {
        override val pollsPeriodically: Boolean = false

        override fun requestBattery() = command("RequestBattery") { it.requestBattery() }

        override fun refreshAfterSelection() = Unit
    }

    override val deviceInfo = object : DeviceInfoReporting {
        override fun requestVersion() = command("RequestVersion") { it.requestVersion() }

        override fun syncTime() = command("SyncTime") {
            it.syncTime()
            status(Res.string.i18n_ios_eyevue_clock_synced)
        }
    }

    // ── AI photo ──

    /** The photo arrives through [IosGlassesHost.onGlassesPhoto]; a failure ends the question waiting for it. */
    override val aiPhoto = object : AiPhotoCapture {
        override suspend fun requestAiPhoto(): Boolean {
            val accepted = CompletableDeferred<Boolean>()
            photoPending = true
            scope.launch {
                val photo = takePhoto(onAccepted = { accepted.complete(true) })
                val jpeg = photo.jpeg
                if (jpeg != null) {
                    host.onGlassesPhoto(jpeg)
                } else {
                    IosPhotoQuestionWait.photoFailed("tunebuds ${photo.problem} ${photo.detail}", photoProblem)
                    photoProblem?.let(::statusText)
                }
                accepted.complete(false)
            }
            return accepted.await()
        }
    }

    override val canTakeAiPhoto: Boolean get() = isLinked && !wifi.inUse

    override val aiPhotoUnavailableMessage: String get() = unavailableMessage

    /** Gemini Live's stills belong to Live, so one try each: Live asks again by itself. */
    override suspend fun captureLiveStill(): ByteArray? = takePhoto(attempts = 1).jpeg

    /** Sets [photoProblem]. */
    private suspend fun takePhoto(attempts: Int = 2, onAccepted: () -> Unit = {}): TuneBudsAiPhoto {
        photoProblem = null
        photoPending = true
        try {
            if (wifi.inUse) {
                photoProblem = getString(Res.string.i18n_ios_eyevue_photo_wifi)
                return TuneBudsAiPhoto(null, TuneBudsPhotoProblem.BUSY, "Wi-Fi in use")
            }
            val photo = tuneBuds.captureAiPhoto(attempts, onAccepted)
            photoProblem = photo.problem?.let { getString(describe(it)) }
            return photo
        } finally {
            photoPending = false
        }
    }

    private fun describe(problem: TuneBudsPhotoProblem) = when (problem) {
        TuneBudsPhotoProblem.NOT_CONNECTED -> Res.string.i18n_ios_eyevue_not_connected
        TuneBudsPhotoProblem.BUSY -> Res.string.ios_other_camera_busy
        TuneBudsPhotoProblem.STORAGE_FULL -> Res.string.ios_other_storage_full
        TuneBudsPhotoProblem.REFUSED, TuneBudsPhotoProblem.NO_ANSWER -> Res.string.i18n_ios_eyevue_photo_no_answer
        TuneBudsPhotoProblem.INCOMPLETE -> Res.string.i18n_ios_eyevue_photo_incomplete
    }

    /** SMART questions about the view take one AI photo, after the user spoke: the call microphone shares its radio. */
    private val hooks = IosQuestionPhotoHooks(
        takePhoto = { takePhoto().jpeg },
        photoProblem = { photoProblem },
        photoWhileListening = false,
    )

    override val assistantHooks: AssistantGlassesHooks get() = if (canTakeAiPhoto) hooks else AssistantGlassesHooks.None

    private companion object {
        const val STATUS_BUSY = 1
        const val STATUS_FULL = 3
        const val NO_HOTSPOT = "no_hotspot_"
        const val NO_LIVE_VIDEO = "no_live_video_"
    }
}
