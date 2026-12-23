package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.bridge.core.AiPhotoCapture
import com.fersaiyan.cyanbridge.bridge.core.BatteryReporting
import com.fersaiyan.cyanbridge.bridge.core.CameraCapture
import com.fersaiyan.cyanbridge.bridge.core.DeviceInfoReporting
import com.fersaiyan.cyanbridge.bridge.core.GlassesConnectionControl
import com.fersaiyan.cyanbridge.bridge.core.MediaSyncTransport
import com.fersaiyan.cyanbridge.bridge.core.OnboardRecording
import com.fersaiyan.cyanbridge.bridge.core.RecordingSettingsControl
import com.fersaiyan.cyanbridge.bridge.core.WearingDetectionControl
import com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks
import com.fersaiyan.cyanbridge.shared.assistant.TranscriptVisionIntent
import com.fersaiyan.cyanbridge.shared.audio.PacketMicrophone
import com.fersaiyan.cyanbridge.shared.ble.BleConnectionState
import com.fersaiyan.cyanbridge.shared.ble.IosBleManager
import com.fersaiyan.cyanbridge.shared.ble.IosEyevueSession
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueHotspot
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevuePhotoCapture
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevuePhotoProblem
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueProtocol
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueSessionState
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString

/** The vendor app's recording limits. */
private val EYEVUE_LIMIT_OPTIONS_SECONDS = listOf(60, 180, 300, 420, 600)

/** Set at every connection, as on Android: the glasses otherwise stop at their own shorter limit. */
private const val EYEVUE_MAX_RECORDING_SECONDS = 600

/**
 * Eyevue glasses over BLE GATT ([IosEyevueSession]; Android: EyevueGlasses over EyevueManager). Media sync and live
 * video use the glasses' own hotspot ([IosEyevueWifi]).
 */
internal class IosEyevueGlasses(
    private val bleManager: IosBleManager,
    private val scope: CoroutineScope,
    private val host: IosGlassesHost,
    override val connection: GlassesConnectionControl,
) : IosGlassesDevice {
    override val profile: GlassesFamilyProfile = GlassesFamilyProfiles.eyevue

    private val session: IosEyevueSession = IosEyevueSession(
        bleManager = bleManager,
        scope = scope,
        onPhoto = { image -> host.onGlassesPhoto(image) },
        // The phone answers the AI wake word (Android DeviceConnectionCoordinator.onEyevueWakeWord).
        onWakeWord = {
            if (!IosGlassesVoiceStream.isCapturing) host.onGlassesWake("eyevue") { session.stopVoiceRecognition() }
        },
    )
    /** For the firmware section (IosEyevueOta): model, versions and battery. */
    val firmwareSession: IosEyevueSession get() = session
    private val wifi = IosEyevueWifi(session)
    private val sync = IosEyevueMediaSync(session, wifi, scope, host)
    private val prefs = createPlatformPreferences("cyanbridge_eyevue")

    /** These glasses are linked, as Eyevue: the shared BLE link also serves other families. */
    private var sessionActive = false
    private var recordingLimitSeconds = EYEVUE_MAX_RECORDING_SECONDS

    /** Why the last photo for a question failed, to say. */
    private var photoProblem: String? = null
    private var unavailableMessage = IMAGE_QUESTION_NEEDS_GLASSES

    init {
        scope.launch { unavailableMessage = getString(Res.string.i18n_ios_eyevue_not_connected) }
        scope.launch { session.state.collect { state -> if (sessionActive && state.isConnected) show(state) } }
        scope.launch {
            bleManager.connectionState.collect { link -> if (link == BleConnectionState.DISCONNECTED) onDisconnected() }
        }
    }

    override val isLinked: Boolean get() = host.isBleConnected

    override val reportedFirmware: String?
        get() = session.state.value.deviceInfo?.let { info ->
            listOfNotNull(info.bluetoothVersion, info.cameraVersion?.let { "camera $it" }).joinToString(", ")
        }

    /** The BLE link came up with Eyevue selected. */
    suspend fun onConnected() {
        sessionActive = true
        IosGlassesVoiceStream.packetMicrophone = microphone
        session.onConnected(recordingLimitSeconds)
        IosGlassesGuide.onConnected()
    }

    /** Model code and Bluetooth firmware for the controls guide; null until the glasses said both. */
    val guideVersions: Pair<String, String>?
        get() = session.state.value.let { state ->
            val model = GlassesIdentity.eyevueModelCode(state.project, state.customer) ?: return@let null
            state.deviceInfo?.let { model to it.bluetoothVersion }
        }

    private fun onDisconnected() {
        if (IosGlassesVoiceStream.packetMicrophone === microphone) IosGlassesVoiceStream.packetMicrophone = null
        if (!sessionActive) return
        sessionActive = false
        IosGlassesGuide.onDisconnected()
        session.onDisconnected()
        host.updateDashboard {
            it.copy(
                batteryPercent = null,
                storageLabel = "--",
                isVideoRecording = false,
                isAudioRecording = false,
                deviceInfoLabel = null,
            )
        }
    }

    private suspend fun show(state: EyevueSessionState) {
        val info = deviceInfoLabel(state)
        state.wearingDetection?.let { prefs.putBoolean(wearingKey(), it) }
        // The glasses never report this setting by themselves, only when it changes: until then, the last one known
        // for them, or off as in the vendor app.
        val wearing = state.wearingDetection ?: prefs.getBoolean(wearingKey(), false)
        host.updateDashboard {
            it.copy(
                batteryPercent = state.batteryPercent ?: it.batteryPercent,
                storageLabel = state.mediaCount?.toString() ?: it.storageLabel,
                isVideoRecording = state.isVideoRecording,
                isAudioRecording = state.isAudioRecording,
                wearingDetectionEnabled = wearing,
                videoRecordingDurationSeconds = state.recordingLimitSeconds,
                videoRecordingDurationOptionsSeconds = EYEVUE_LIMIT_OPTIONS_SECONDS,
                audioRecordingDurationSeconds = state.recordingLimitSeconds,
                audioRecordingDurationOptionsSeconds = EYEVUE_LIMIT_OPTIONS_SECONDS,
                deviceInfoLabel = info ?: it.deviceInfoLabel,
            )
        }
    }

    private fun wearingKey() = "wearing_detection_${bleManager.connectedDeviceMac.value.orEmpty()}"

    private suspend fun deviceInfoLabel(state: EyevueSessionState): String? = listOfNotNull(
        GlassesIdentity.eyevueModelCode(state.project, state.customer)?.let { getString(Res.string.i18n_ios_glasses_model, it) },
        state.deviceInfo?.bluetoothVersion?.let { getString(Res.string.i18n_ios_glasses_firmware, it) },
        state.deviceInfo?.cameraVersion?.let { getString(Res.string.i18n_ios_glasses_camera_version, it) },
    ).joinToString("\n").ifEmpty { null }

    /** Runs [command]; false means the glasses did not get it, and the user is told. */
    private fun launchCommand(command: suspend () -> Boolean) {
        scope.launch {
            if (!command()) {
                status(getString(if (isLinked) Res.string.i18n_ios_eyevue_command_failed else Res.string.i18n_ios_eyevue_not_connected))
            }
        }
    }

    private fun status(text: String) = host.updateDashboard { it.copy(agentLastError = text) }

    /** The shutter: the photo is stored on the glasses. */
    override val camera = CameraCapture { launchCommand { session.takeSavedPhoto() } }

    override val recording = object : OnboardRecording {
        override fun toggleVideoRecording() = launchCommand { session.toggleVideoRecording() }

        override fun toggleAudioRecording() = launchCommand { session.toggleAudioRecording() }
    }

    override val mediaSync = object : MediaSyncTransport {
        override fun requestMediaCount() {
            scope.launch {
                if (session.readMediaCount() == null) status(getString(Res.string.i18n_ios_eyevue_no_media_count))
            }
        }

        override fun startSync() = sync.start()

        override fun stopSync() = sync.stop()
    }

    override val liveVideo: GlassesLiveVideoSource = IosEyevueLiveVideo(session, wifi)

    override val battery = object : BatteryReporting {
        override val pollsPeriodically: Boolean = false

        override fun requestBattery() {
            scope.launch { if (session.readBattery() == null) status(getString(Res.string.i18n_ios_eyevue_no_battery)) }
        }

        override fun refreshAfterSelection() = Unit
    }

    override val deviceInfo = object : DeviceInfoReporting {
        /** The glasses' own report, else the standard BLE device information. */
        override fun requestVersion() {
            scope.launch {
                if (session.readDeviceInfo() != null) return@launch
                val version = withTimeoutOrNull(STANDARD_VERSION_TIMEOUT_MS) {
                    runCatching { bleManager.requestFirmwareVersion() }.getOrNull()
                }
                if (version == null) return@launch status(getString(Res.string.i18n_ios_eyevue_no_version))
                val label = getString(Res.string.i18n_ios_glasses_firmware, version)
                host.updateDashboard { it.copy(deviceInfoLabel = label) }
            }
        }

        override fun syncTime() = launchCommand {
            session.syncTime().also { if (it) status(getString(Res.string.i18n_ios_eyevue_clock_synced)) }
        }
    }

    override val recordingSettings = object : RecordingSettingsControl {
        /** The limit is written at every connection and the glasses confirm it: there is nothing to load. */
        override fun refreshRecordingSettings() = Unit

        /** One limit for video and audio. */
        override fun setRecordingDuration(isAudio: Boolean, seconds: Int) = launchCommand {
            recordingLimitSeconds = seconds
            session.setRecordingLimit(seconds)
        }
    }

    override val wearingDetection = WearingDetectionControl { enabled -> launchCommand { session.setWearingDetection(enabled) } }

    // ── AI photo ──

    /** The photo arrives through [IosGlassesHost.onGlassesPhoto]; a failure ends the question waiting for it. */
    override val aiPhoto = object : AiPhotoCapture {
        override suspend fun requestAiPhoto(): Boolean {
            val accepted = CompletableDeferred<Boolean>()
            scope.launch {
                val photo = takePhoto(onAccepted = { accepted.complete(true) })
                val jpeg = photo?.jpeg
                if (jpeg != null) {
                    host.onGlassesPhoto(jpeg)
                } else {
                    IosPhotoQuestionWait.photoFailed("eyevue ${photo?.problem ?: "Wi-Fi in use"}", photoProblem)
                    photoProblem?.let(::status)
                }
                accepted.complete(false)
            }
            return accepted.await()
        }
    }

    override val canTakeAiPhoto: Boolean get() = isLinked && !wifi.inUse

    override val aiPhotoUnavailableMessage: String get() = unavailableMessage

    /** Gemini Live's stills belong to Live, so one try each: Live asks again by itself. */
    override suspend fun captureLiveStill(): ByteArray? = takePhoto(attempts = 1)?.jpeg

    private suspend fun captureQuestionPhoto(): ByteArray? = takePhoto()?.jpeg

    /** Null while the camera belongs to the Wi-Fi mode. Sets [photoProblem]. */
    private suspend fun takePhoto(attempts: Int = 2, onAccepted: () -> Unit = {}): EyevuePhotoCapture? {
        photoProblem = null
        if (wifi.inUse) {
            photoProblem = getString(Res.string.i18n_ios_eyevue_photo_wifi)
            return null
        }
        val photo = session.capturePhoto(attempts, onAccepted)
        photoProblem = photo.problem?.let { describe(it) }
        return photo
    }

    private suspend fun describe(problem: EyevuePhotoProblem): String = when {
        problem == EyevuePhotoProblem.NOT_SENT -> getString(Res.string.i18n_ios_eyevue_not_connected)
        problem == EyevuePhotoProblem.NO_ANSWER && batteryLow -> TranscriptVisionIntent.lowBatteryPhotoCue(platformLanguageTag())
        !session.photosFitTheLink -> getString(Res.string.i18n_ios_eyevue_photo_link_small, session.largestNotification)
        problem == EyevuePhotoProblem.NO_ANSWER -> getString(Res.string.i18n_ios_eyevue_photo_no_answer)
        else -> getString(Res.string.i18n_ios_eyevue_photo_incomplete)
    }

    private val batteryLow: Boolean
        get() = (session.state.value.batteryPercent ?: 100) <= EyevueHotspot.LOWEST_REFUSED_BATTERY_PERCENT

    /**
     * SMART questions about the view take one AI photo. Not while the user still speaks: an open microphone, over the
     * call link or over Bluetooth data, costs the photo parts that the glasses never send again.
     */
    private val hooks = IosQuestionPhotoHooks(
        takePhoto = ::captureQuestionPhoto,
        photoProblem = { photoProblem },
        photoWhileListening = false,
    )

    override val assistantHooks: AssistantGlassesHooks get() = if (canTakeAiPhoto) hooks else AssistantGlassesHooks.None

    // ── Microphone ──

    private val microphone = object : PacketMicrophone {
        override val isAvailable: Boolean
            get() = sessionActive && isLinked && bleManager.preferredWriteCharacteristicUuid == EyevueProtocol.COMMAND_WRITE_UUID

        override val isPhotoPending: Boolean get() = session.photoTransferActive.value

        override suspend fun startBleMicrophone(onPacket: (ByteArray) -> Unit): Boolean = session.startBleMicrophone(onPacket)

        override suspend fun stopBleMicrophone() = session.stopBleMicrophone()
    }

    private companion object {
        const val STANDARD_VERSION_TIMEOUT_MS = 5_000L
    }
}
