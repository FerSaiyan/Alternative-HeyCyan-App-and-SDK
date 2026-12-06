package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.assistant.QuestionPhotoDetail
import com.fersaiyan.cyanbridge.shared.assistant.TranscriptVisionIntent
import com.fersaiyan.cyanbridge.shared.ble.awaitGlassesControl
import com.fersaiyan.cyanbridge.shared.ble.awaitThumbnailPacketRequest
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanThumbnailFrames
import com.fersaiyan.cyanbridge.bridge.core.AiPhotoCapture
import com.fersaiyan.cyanbridge.bridge.core.BatteryReporting
import com.fersaiyan.cyanbridge.bridge.core.CameraCapture
import com.fersaiyan.cyanbridge.bridge.core.DeviceInfoReporting
import com.fersaiyan.cyanbridge.bridge.core.GlassesConnectionControl
import com.fersaiyan.cyanbridge.bridge.core.MediaSyncTransport
import com.fersaiyan.cyanbridge.bridge.core.OnboardRecording
import com.fersaiyan.cyanbridge.bridge.core.RecordingSettingsControl
import com.fersaiyan.cyanbridge.bridge.core.VolumeReporting
import com.fersaiyan.cyanbridge.bridge.core.WearingDetectionControl
import com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks
import com.fersaiyan.cyanbridge.shared.ble.BleNotificationListener
import com.fersaiyan.cyanbridge.shared.ble.IosBleManager
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.VendorVersionInfo
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesEventListener
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesMode
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesRegistry
import com.fersaiyan.cyanbridge.shared.ble.VendorWifiCredentials
import com.fersaiyan.cyanbridge.shared.ble.awaitAudioSettings
import com.fersaiyan.cyanbridge.shared.ble.awaitBattery
import com.fersaiyan.cyanbridge.shared.ble.awaitDeleteMedia
import com.fersaiyan.cyanbridge.shared.ble.awaitMediaCounts
import com.fersaiyan.cyanbridge.shared.ble.awaitModeAccepted
import com.fersaiyan.cyanbridge.shared.ble.awaitOpenWifi
import com.fersaiyan.cyanbridge.shared.ble.awaitSetAudioSettings
import com.fersaiyan.cyanbridge.shared.ble.awaitSetVideoSettings
import com.fersaiyan.cyanbridge.shared.ble.awaitSetWearingDetection
import com.fersaiyan.cyanbridge.shared.ble.awaitSyncTime
import com.fersaiyan.cyanbridge.shared.ble.awaitVersion
import com.fersaiyan.cyanbridge.shared.ble.awaitVideoSettings
import com.fersaiyan.cyanbridge.shared.ble.awaitVoiceWakeup
import com.fersaiyan.cyanbridge.shared.ble.awaitVolume
import com.fersaiyan.cyanbridge.shared.ble.awaitWearingDetection
import com.fersaiyan.cyanbridge.shared.ble.awaitWifiIp
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesTransferUiState
import com.fersaiyan.cyanbridge.shared.media.GlassesMediaList
import com.fersaiyan.cyanbridge.shared.media.IosMediaTransfer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSData
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationState
import platform.UIKit.UIImage

private const val IOS_TRANSFER_IP_TIMEOUT_MS = 15_000L
private const val IOS_HOST_CREDENTIAL_TIMEOUT_MS = 10_000L
private const val IOS_MANUAL_JOIN_TIMEOUT_MS = 180_000L
private const val HEYCYAN_DEFAULT_HOTSPOT_PASSWORD = "123456789"
private val AUDIO_DURATION_OPTIONS_SECONDS = listOf(1_800, 3_600, 7_200)
// Android MainActivity meetingTimerOptions: none, 15 min, 1 h, 3 h.
private val IOS_TRANSFER_MODE_COMMAND = byteArrayOf(0x02, 0x01, 0x04)
private const val TAG = "IosHeyCyanGlasses"

/**
 * The camera button only takes a photo (product decision, 2026-11-25): a press, seen on iOS only as
 * a higher photo count, updates the dashboard counts and starts nothing. True brings back the
 * camera-button question ([IosHeyCyanGlasses.startCameraButtonQuestion]: the photo over Wi-Fi, else
 * an AI photo). Questions about the view go through "Hey Cyan" instead (SMART spoken questions).
 */
private const val CAMERA_BUTTON_STARTS_QUESTION = false

/**
 * SMART spoken questions: wait per AI photo for the transfer to start, requests (one retry) and the cap on the whole
 * capture. A photo whose blocks are still arriving is waited for (no gap over [QUESTION_PHOTO_STALL_MS]): on a slow
 * link (2026-11-30, after the iPhone's Bluetooth was switched off and on: ~4 KB/s) a 36 KB photo needs ~11 s, and asking
 * again at 10 s restarted the transfer every time (four photos, no answer).
 */
private const val QUESTION_PHOTO_TIMEOUT_MS = 10_000L
private const val QUESTION_PHOTO_ATTEMPTS = 2
private const val QUESTION_PHOTO_STALL_MS = 3_000L
private const val QUESTION_PHOTO_MAX_WAIT_MS = 30_000L

/** At or below this battery the glasses refuse the camera (and say "battery low" at every request): no retries. */
private const val LOW_BATTERY_PERCENT = 20
private const val QUESTION_PHOTO_BUDGET_MS = 40_000L

/** Pause after releasing the glasses' AI voice mode before asking for the photo (as onGlassesAiVoice). */
private const val AI_MODE_RELEASE_SETTLE_MS = 300L

/**
 * The AI thumbnail downloaded by the app ([IosHeyCyanGlasses.captureQuestionThumbnail], Android's way): the pause
 * between the quality command and the shutter (Android: 250 ms), how long the glasses get to report the shot, and
 * the wait per 0xFD packet.
 */
private const val THUMBNAIL_SHUTTER_DELAY_MS = 250L
private const val THUMBNAIL_SHUTTER_WAIT_MS = 4_000L
private const val THUMBNAIL_PACKET_TIMEOUT_MS = 2_500L
private const val THUMBNAIL_PACKET_RETRIES = 2
/** The thumbnail path failed this often in a row on these glasses: AI-photo mode only until the app restarts. */
private const val THUMBNAIL_FAILURES_TO_GIVE_UP = 2

/** AI photos arriving this long after a spoken question gave up on them are dropped, not asked about. */
private const val LATE_QUESTION_PHOTO_MS = 12_000L

/**
 * The camera button's question (when [CAMERA_BUTTON_STARTS_QUESTION]) uses the photo the button
 * saved, downloaded over the glasses' Wi-Fi, instead of a second (AI) shutter. No shared setting exists for this on iOS (Android's
 * ImageQuestionSource is a per-request choice in its app module), so it is a constant here.
 */
private const val CAMERA_BUTTON_PHOTO_OVER_WIFI = true
private const val AI_PHOTO_AFTER_TRANSFER_SETTLE_MS = 2_000L
private const val AI_PHOTO_DELIVERY_TIMEOUT_MS = 10_000L

/** Free personal-team builds (bundle id ending in ".free") cannot carry the Hotspot Configuration entitlement. */
private fun isFreeProvisioningBuild(): Boolean =
    platform.Foundation.NSBundle.mainBundle.bundleIdentifier?.endsWith(".free") == true

/** Budget for the whole Wi-Fi fetch (transfer mode to photo bytes); past it the AI photo is taken instead. */
private const val CAMERA_BUTTON_WIFI_TIMEOUT_MS = 20_000L

/** Transfer-mode requests for the camera button's photo; the glasses may still be saving it. */
private const val CAMERA_BUTTON_TRANSFER_ATTEMPTS = 2

/** After a Wi-Fi transfer or a camera-button question, photo-count reports this long only update the baseline. */
private const val PHOTO_COUNT_SETTLE_MS = 5_000L

/**
 * iOS QCSDK reports the camera button only as a higher photo count. It is a new camera-button
 * photo unless a Wi-Fi transfer (media sync or the button's own photo download) runs or just
 * ended, or the questions are paused.
 */
internal fun isCameraButtonPhoto(
    previousPhotos: Int?,
    photos: Int,
    wifiTransferActive: Boolean,
    settlingAfterTransfer: Boolean,
    paused: Boolean,
): Boolean =
    previousPhotos != null && photos > previousPhotos && !wifiTransferActive && !settlingAfterTransfer && !paused

/** What the HeyCyan session needs from the app controller. */
internal interface IosHeyCyanHost {
    val dashboard: GlassesDashboardUiState
    val isBleConnected: Boolean

    fun updateDashboard(transform: (GlassesDashboardUiState) -> GlassesDashboardUiState)

    /** "Hey Cyan" wake word or the AI button. */
    suspend fun onAiVoice()

    /** An AI photo from the glasses. */
    fun onPhoto(bytes: ByteArray)
}

/**
 * HeyCyan glasses on iOS (Android: HeyCyanGlasses over the glasses_sdk controls). Device builds
 * drive them through QCSDK once it attached to the peripheral; otherwise the documented raw BLE
 * commands and the hotspot flow of IosTransferModeConfiguration are used.
 */
internal class IosHeyCyanGlasses(
    private val bleManager: IosBleManager,
    private val wifiP2pManager: IosWifiP2pManager,
    private val mediaTransfer: IosMediaTransfer,
    private val scope: CoroutineScope,
    private val host: IosHeyCyanHost,
    override val connection: GlassesConnectionControl,
) : IosGlassesDevice {
    override val profile: GlassesFamilyProfile = GlassesFamilyProfiles.heyCyan

    override val isLinked: Boolean get() = host.isBleConnected

    private val vendorBridge = VendorGlassesRegistry.bridge

    /** QCSDK's advertised services, so the pairing scan recognizes HeyCyan glasses. */
    val serviceUuids: List<String> get() = vendorBridge?.serviceUuids.orEmpty()

    /** The QCSDK bridge while it drives the connected glasses. */
    val vendor: VendorGlassesBridge? get() = vendorBridge?.takeIf { bleManager.isVendorAttached.value }
    private var syncJob: Job? = null

    /** The camera button's question while it fetches the photo (over Wi-Fi) or takes the AI photo. */
    private var cameraButtonJob: Job? = null

    /** Uptime until which photo-count increases follow a Wi-Fi transfer rather than the camera button. */
    private var photoCountSettlesAtMs = 0L
    private var videoAngle = 0
    private var audioAngle = 0
    private var lastPhotoCount: Int? = null

    private val isWifiTransferActive: Boolean
        get() = syncJob?.isActive == true || cameraButtonJob?.isActive == true


    /**
     * False once iOS refused to join the glasses hotspot in this session, and from the start in
     * free-team builds (no Hotspot Configuration entitlement). Entering transfer mode for nothing
     * left the glasses unable to deliver the fallback AI photo (iPhone 13, 2026-11-25).
     */
    private var hotspotJoinPossible = !isFreeProvisioningBuild()

    /** Counts AI photos delivered by QCSDK, so the camera-button fallback can wait for its own. */
    private val aiImageArrivals = kotlinx.coroutines.flow.MutableStateFlow(0)

    /** Pauses the camera-button questions (debug photo cycle). */
    var pauseCameraButtonQuestions = false

    /** The SMART spoken question waiting for its AI photo ([captureQuestionPhoto]). */
    private var questionPhotoWaiter: CompletableDeferred<ByteArray>? = null

    /** Uptime until which AI photos belong to a spoken question that stopped waiting for them. */
    private var lateQuestionPhotoUntilMs = 0L

    /** The app's own thumbnail download ([captureQuestionThumbnail]): its 0xFD frames and the glasses' "photo taken". */
    private var thumbnailFrames: Channel<ByteArray>? = null
    private var photoTakenWaiter: CompletableDeferred<Unit>? = null
    private var thumbnailFailures = 0

    init {
        // Lets the live transcript start the question photo early (SMART spoken questions).
        IosQuestionPhotoPrefetch.capture = { if (vendor != null) captureQuestionPhoto() else null }
        // Questions with the screen off go through the glasses' microphone over Bluetooth.
        IosGlassesVoiceStream.bridge = { vendor }
        bleManager.addNotificationListener(object : BleNotificationListener {
            override fun onNotification(characteristicId: String, data: ByteArray) {
                // With QCSDK attached the sync flow resolves the IP itself; raw vendor
                // frames are offset differently on iOS and decode to bogus addresses.
                if (vendor != null) return
                extractGlassesIp(data)?.let(wifiP2pManager::setGlassesIpAddress)
            }
        })
        bleManager.vendorBridge = vendorBridge
        vendorBridge?.setEventListener(object : VendorGlassesEventListener {
            override fun onBatteryChanged(level: Int, charging: Boolean) {
                if (level != batteryPercent) PlatformLogger.i(TAG, "Glasses battery: $level%" + if (charging) " (charging)" else "")
                batteryPercent = level
                scope.launch { host.updateDashboard { it.copy(batteryPercent = level) } }
            }

            override fun onMediaCountsChanged(photos: Int, videos: Int, audio: Int) {
                PlatformLogger.i(TAG, "Glasses media counts: $photos photos, $videos videos, $audio audio")
                val previousPhotos = lastPhotoCount
                lastPhotoCount = photos
                scope.launch { showMediaCounts(photos, videos, audio) }
                // iOS QCSDK only reports the camera button as a new photo in the count (Android
                // gets a photo-ready notify). The button only takes the photo unless
                // CAMERA_BUTTON_STARTS_QUESTION; then it is answered like the AI-photo button.
                if (isCameraButtonPhoto(
                        previousPhotos = previousPhotos,
                        photos = photos,
                        wifiTransferActive = isWifiTransferActive,
                        settlingAfterTransfer = platformElapsedRealtimeMillis() < photoCountSettlesAtMs,
                        paused = pauseCameraButtonQuestions,
                    )
                ) {
                    if (CAMERA_BUTTON_STARTS_QUESTION) {
                        startCameraButtonQuestion()
                    } else {
                        PlatformLogger.i(TAG, "Camera button photo saved (count $photos); photo only, no question")
                    }
                } else if (previousPhotos != null && photos > previousPhotos) {
                    PlatformLogger.i(TAG, "Photo count rose to $photos during or right after a Wi-Fi transfer (or paused); no question")
                }
            }

            override fun onVoicePcm(data: NSData) = IosGlassesVoiceStream.onPcm(data)

            override fun onRawNotify(data: NSData) {
                val bytes = data.toKotlinBytes()
                // Android DeviceNotify: cmd 0x73 (ACTION_DEVICE_DATA_REPORTING), payload[0] = type.
                if (bytes.size < 7 || bytes[0] != 0xBC.toByte() || bytes[1] != 0x73.toByte()) return
                val type = bytes[6].toInt() and 0xFF
                PlatformLogger.i(TAG, "Glasses notify 0x${type.toString(16)}: ${bytes.joinToString(" ") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }}")
                // 0x03 with payload[1] == 1: AI voice ("Hey Cyan" wake word or the AI button).
                // Our own Bluetooth microphone stream also reports "AI mic opened" (0x03 01): not a wake word.
                if (type == 0x03 && bytes.size > 7 && bytes[7].toInt() == 1 && !IosGlassesVoiceStream.isCapturing) {
                    scope.launch { host.onAiVoice() }
                }
                if (type == 0x02) {
                    IosQuestionLatency.step("glasses took the photo (notify 0x2)")
                    photoTakenWaiter?.complete(Unit)
                    IosQuestionPhotoPrefetch.onPhotoTaken()
                }
            }

            override fun onThumbnailFrame(data: NSData) {
                thumbnailFrames?.trySend(data.toKotlinBytes())
            }

            override fun onAiImage(data: NSData) {
                // Fired by the glasses' AI photo button, by TestImageQuestion and by SMART spoken questions.
                val bytes = data.toKotlinBytes()
                val size = IosMediaPlatform.imageSizeLabel(data)
                PlatformLogger.i(TAG, "AI photo received from the glasses: ${bytes.size} bytes, $size")
                IosQuestionLatency.step("photo received (${bytes.size} bytes)")
                aiImageArrivals.value += 1
                if (takenBySpokenQuestion(bytes)) return
                host.onPhoto(bytes)
            }
        })
        scope.launch {
            bleManager.isVendorAttached.collect { attached ->
                if (attached) onVendorConnected() else resetVendorState()
            }
        }
    }

    override val camera = CameraCapture {
        if (vendor != null) {
            vendorMode(VendorGlassesMode.PHOTO, "Photo")
        } else {
            sendGlassesCommand("camera", byteArrayOf(0x02, 0x01, 0x01))
        }
    }

    override val recording = object : OnboardRecording {
        override fun toggleVideoRecording() = toggleVideo()

        override fun toggleAudioRecording() {
            if (vendor != null) {
                toggleAudio()
            } else {
                sendGlassesCommand("audio recording", byteArrayOf(0x02, 0x01, 0x08))
            }
        }
    }

    override val mediaSync = object : MediaSyncTransport {
        override fun requestMediaCount() {
            if (vendor != null) {
                requestMediaCounts()
            } else {
                sendGlassesCommand("media count", byteArrayOf(0x02, 0x04))
            }
        }

        override fun startSync() {
            if (vendor != null) startVendorSync() else startHotspotSync()
        }

        override fun stopSync() = stopMediaSync()
    }

    override val battery = object : BatteryReporting {
        override val pollsPeriodically: Boolean = false

        override fun requestBattery() = requestBatteryLevel()

        override fun refreshAfterSelection() = Unit
    }

    override val deviceInfo = object : DeviceInfoReporting {
        override fun requestVersion() = requestFirmwareVersion()

        override fun syncTime() = syncGlassesTime()
    }

    override val volume = VolumeReporting { requestVolume() }

    override val recordingSettings = object : RecordingSettingsControl {
        override fun refreshRecordingSettings() = this@IosHeyCyanGlasses.refreshRecordingSettings(showErrors = true)

        override fun setRecordingDuration(isAudio: Boolean, seconds: Int) = setRecordingLimit(isAudio, seconds)
    }

    override val wearingDetection = WearingDetectionControl { enabled -> setWearingDetection(enabled) }

    /** QCSDK's AI-photo mode; the photo arrives through [IosHeyCyanHost.onPhoto]. */
    override val aiPhoto = object : AiPhotoCapture {
        // Live's photos and the other callers: a refusal right after "Hey Cyan" is the glasses' own AI voice mode
        // (2026-11-29: Live's opening photo refused 3 times, Live ran with images=0); leave it and ask once more, as
        // spoken questions do. Not with a low battery: every refused request makes the glasses say "battery low".
        override suspend fun requestAiPhoto(): Boolean {
            val bridge = vendor ?: return false
            if (requestVendorAiPhoto(bridge)) return true
            if (batteryLow) return false
            PlatformLogger.i(TAG, "AI photo refused; releasing the glasses AI mode and asking again")
            releaseAiModeForPhoto(bridge)
            return requestVendorAiPhoto(bridge)
        }
    }

    override val canTakeAiPhoto: Boolean get() = vendor != null

    /** The AI-speak modes, the release of the glasses' AI mode around an answer and SMART question photos. */
    override val assistantHooks: AssistantGlassesHooks
        get() = vendor?.let {
            // The photo started while the user was still speaking (IosQuestionPhotoPrefetch), or a new one.
            QcsdkAssistantHooks(it, questionPhoto = ::questionPhoto, photoProblem = ::photoProblemCue)
        } ?: AssistantGlassesHooks.None

    /**
     * The photo started while the user was still speaking (IosQuestionPhotoPrefetch) when there is one, else a new
     * one. An early photo the glasses refused with a low battery is not asked for again (each request makes them say
     * "battery low").
     */
    private suspend fun questionPhoto(): ByteArray? {
        val earlyLevel = IosQuestionPhotoPrefetch.earlyLevel
        val early = IosQuestionPhotoPrefetch.takeEarly() ?: return captureQuestionPhoto()
        early.await()?.let {
            // A thumbnail started from the first words, for a question that turned out to need reading: a sharp one.
            if (earlyLevel == QuestionPhotoDetail.Level.FAST && IosQuestionPhotoPrefetch.level == QuestionPhotoDetail.Level.SHARP) {
                IosQuestionLatency.step("early thumbnail too small for reading; sharp photo")
                return captureQuestionPhoto()
            }
            IosQuestionLatency.step("photo from the early request")
            return it
        }
        // The early request already asked twice and waited for its transfer: asking again doubled the photos and the
        // wait (2026-11-30: four photos, 40 s, no answer). The question says the photo failed instead.
        IosQuestionLatency.step("early photo failed; not asking again")
        return null
    }

    /** The last reported battery level (onBatteryChanged), for the photo checks. */
    private var batteryPercent: Int? = null

    /** The last question photo was refused by the glasses (not just late). */
    private var lastPhotoRefused = false

    private val batteryLow: Boolean get() = (batteryPercent ?: 100) <= LOW_BATTERY_PERCENT

    /** A refused photo with a low battery is the battery: say that instead of "try again". */
    private fun photoProblemCue(): String? =
        if (lastPhotoRefused && batteryLow) TranscriptVisionIntent.lowBatteryPhotoCue(platformLanguageTag()) else null

    private fun requestBatteryLevel() {
        scope.launch {
            val battery = vendor?.let { bridge -> bridge.awaitBattery()?.first }
                ?: runCatching { bleManager.requestBatteryLevel() }.getOrNull()
            if (battery != batteryPercent) PlatformLogger.i(TAG, "Glasses battery: $battery%")
            batteryPercent = battery
            host.updateDashboard { it.copy(batteryPercent = battery) }
        }
    }

    private fun requestFirmwareVersion() {
        scope.launch {
            val bridge = vendor
            val label = if (bridge != null) {
                bridge.awaitVersion()?.let(::formatVendorVersion)
            } else {
                runCatching { bleManager.requestFirmwareVersion() }.getOrNull()?.let { "Firmware: $it" }
            }
            host.updateDashboard {
                it.copy(
                    deviceInfoLabel = label ?: it.deviceInfoLabel,
                    agentLastError = label ?: "Firmware version unavailable",
                )
            }
        }
    }

    // ── HeyCyan vendor SDK (QCSDK) session ──

    private suspend fun onVendorConnected() {
        host.updateDashboard { it.copy(agentLastError = "") }
        vendor?.awaitSyncTime()
        val bridge = vendor ?: return
        bridge.awaitBattery()?.let { (level, _) ->
            if (level != batteryPercent) PlatformLogger.i(TAG, "Glasses battery: $level%")
            batteryPercent = level
            host.updateDashboard { it.copy(batteryPercent = level) }
        }
        bridge.awaitVersion()?.let { info -> host.updateDashboard { it.copy(deviceInfoLabel = formatVendorVersion(info)) } }
        bridge.awaitMediaCounts()?.let { counts -> showMediaCounts(counts.photos, counts.videos, counts.audio) }
        bridge.awaitWearingDetection()?.let { enabled -> host.updateDashboard { it.copy(wearingDetectionEnabled = enabled) } }
        refreshRecordingSettings(showErrors = false)
        // Android (configureHeyCyanWakeWordIfNeeded) enables the onboard wake word on every connection.
        PlatformLogger.i(TAG, "Hey Cyan wake word enabled=${bridge.awaitVoiceWakeup(true)}")
    }

    private fun requestVolume() {
        val bridge = vendor ?: return reportVendorRequired("Volume")
        scope.launch {
            val volume = bridge.awaitVolume()
            host.updateDashboard {
                it.copy(
                    agentLastError = volume?.let { v ->
                        "Volume: music ${v.musicCurrent}/${v.musicMax} · call ${v.callCurrent}/${v.callMax} · " +
                            "system ${v.systemCurrent}/${v.systemMax}"
                    } ?: "Volume unavailable",
                )
            }
        }
    }

    private fun setWearingDetection(enabled: Boolean) {
        val bridge = vendor ?: return reportVendorRequired("Wearing detection")
        scope.launch {
            if (bridge.awaitSetWearingDetection(enabled)) {
                host.updateDashboard { it.copy(wearingDetectionEnabled = enabled) }
            } else {
                host.updateDashboard { it.copy(agentLastError = "Wearing detection change failed") }
            }
        }
    }

    private suspend fun loadRecordingSettings(showErrors: Boolean) {
        val bridge = vendor ?: return
        val video = bridge.awaitVideoSettings()
        val audio = bridge.awaitAudioSettings()
        video?.let { videoAngle = it.angle }
        audio?.let { audioAngle = it.angle }
        host.updateDashboard {
            it.copy(
                videoRecordingDurationSeconds = video?.durationSeconds ?: it.videoRecordingDurationSeconds,
                videoRecordingDurationOptionsSeconds = VIDEO_DURATION_OPTIONS_SECONDS,
                audioRecordingDurationSeconds = audio?.durationSeconds ?: it.audioRecordingDurationSeconds,
                audioRecordingDurationOptionsSeconds = AUDIO_DURATION_OPTIONS_SECONDS,
                agentLastError = if (showErrors && (video == null || audio == null)) {
                    "Recording limits unavailable"
                } else {
                    it.agentLastError
                },
            )
        }
    }

    private fun refreshRecordingSettings(showErrors: Boolean) {
        if (vendor == null) {
            if (showErrors) reportVendorRequired("Recording limits")
            return
        }
        scope.launch { loadRecordingSettings(showErrors) }
    }

    private fun setRecordingLimit(isAudio: Boolean, seconds: Int) {
        val allowed = if (isAudio) AUDIO_DURATION_OPTIONS_SECONDS else VIDEO_DURATION_OPTIONS_SECONDS
        if (seconds !in allowed) return
        val bridge = vendor ?: return reportVendorRequired("Recording limits")
        scope.launch {
            val saved = if (isAudio) {
                bridge.awaitSetAudioSettings(audioAngle, seconds)
            } else {
                bridge.awaitSetVideoSettings(videoAngle, seconds)
            }
            if (saved) {
                host.updateDashboard {
                    if (isAudio) it.copy(audioRecordingDurationSeconds = seconds) else it.copy(videoRecordingDurationSeconds = seconds)
                }
            } else {
                host.updateDashboard { it.copy(agentLastError = "Recording limit change failed") }
            }
        }
    }

    /**
     * QCSDK's AI-photo mode. Android also sends a quality command ([02 01 06 q q]); on iOS that
     * command (via sendGlassesControl) makes the glasses shoot, but QCSDK never downloads a
     * photo it did not request, so it only added a shutter sound and a 12 s wait. AI photos on
     * iOS therefore stay at the glasses' default size (512x384) for now.
     */
    private suspend fun requestVendorAiPhoto(bridge: VendorGlassesBridge): Boolean =
        bridge.awaitModeAccepted(VendorGlassesMode.AI_PHOTO).also { accepted ->
            PlatformLogger.i(TAG, "AI photo requested via QCSDK mode: accepted=$accepted")
            IosQuestionLatency.step("photo requested (accepted=$accepted)")
        }

    /**
     * SMART "Hey Cyan": one AI photo for a spoken question about the view. QCSDK's AI-photo mode is
     * asked (once more after releasing the glasses' AI voice mode when they refuse), the photo is
     * awaited for [QUESTION_PHOTO_TIMEOUT_MS], and the whole request is repeated once. The photo goes
     * to the question, not to [IosHeyCyanHost.onPhoto], so no photo turn ("Pergunte.") starts.
     * Null when no photo came within [QUESTION_PHOTO_BUDGET_MS].
     */
    /**
     * The photo accepted at [acceptedAtMs]: null when its transfer did not start within [QUESTION_PHOTO_TIMEOUT_MS],
     * stalled for [QUESTION_PHOTO_STALL_MS], or took over [QUESTION_PHOTO_MAX_WAIT_MS].
     */
    private suspend fun awaitQuestionPhoto(waiter: CompletableDeferred<ByteArray>, acceptedAtMs: Long): ByteArray? {
        var extended = false
        while (true) {
            withTimeoutOrNull(250L) { waiter.await() }?.let { return it }
            val now = platformElapsedRealtimeMillis()
            val waited = now - acceptedAtMs
            val lastBlock = CyanBridgeTimeline.lastPhotoBlockAtMs
            val arriving = lastBlock > acceptedAtMs && now - lastBlock < QUESTION_PHOTO_STALL_MS
            if (waited >= QUESTION_PHOTO_MAX_WAIT_MS) return null
            if (waited >= QUESTION_PHOTO_TIMEOUT_MS) {
                if (!arriving) return null
                if (!extended) {
                    extended = true
                    PlatformLogger.i(ASSISTANT_TAG, "SMART photo: still arriving after $waited ms; waiting for it")
                    IosQuestionLatency.step("photo still arriving, waiting")
                }
            }
        }
    }

    /**
     * The question's photo at the detail SMART chose ([IosQuestionPhotoPrefetch.level], [QuestionPhotoDetail]): the AI
     * thumbnail downloaded by the app (~9 KB, ~2 s) for questions about the view, QCSDK's AI photo (512x384, ~40 KB,
     * ~10 s) for reading, and when the thumbnail fails.
     */
    private suspend fun captureQuestionPhoto(): ByteArray? {
        val level = IosQuestionPhotoPrefetch.level
        val bridge = vendor
        if (level == QuestionPhotoDetail.Level.FAST && bridge != null && thumbnailFailures < THUMBNAIL_FAILURES_TO_GIVE_UP) {
            captureQuestionThumbnail(bridge)?.let {
                thumbnailFailures = 0
                return it
            }
            thumbnailFailures++
            PlatformLogger.w(
                ASSISTANT_TAG,
                "SMART photo: thumbnail failed ($thumbnailFailures in a row); QCSDK AI photo instead" +
                    if (thumbnailFailures >= THUMBNAIL_FAILURES_TO_GIVE_UP) " (thumbnails off until the app restarts)" else "",
            )
            IosQuestionLatency.step("thumbnail failed; sharp photo instead")
        } else {
            IosQuestionLatency.step("sharp photo (${level.name.lowercase()})")
        }
        return captureSharpQuestionPhoto()
    }

    /**
     * Android's AI photo (ImageQuestionCapture + HeyCyanThumbnailReceiver), without QCSDK: the quality command
     * [02 01 06 q q], the shutter [02 01 01] 250 ms later (the quality command alone took no photo, 2026-11-30), the
     * glasses' "photo taken" notify 0x02, then the thumbnail packet by packet over big-data 0xFD. Null on any
     * failure (the caller takes QCSDK's AI photo).
     */
    private suspend fun captureQuestionThumbnail(bridge: VendorGlassesBridge): ByteArray? {
        val quality = QuestionPhotoDetail.FAST_QUALITY
        val startedAt = platformElapsedRealtimeMillis()
        fun elapsed() = platformElapsedRealtimeMillis() - startedAt
        val taken = CompletableDeferred<Unit>()
        val frames = Channel<ByteArray>(Channel.UNLIMITED)
        photoTakenWaiter = taken
        thumbnailFrames = frames
        try {
            // With the screen off the glasses are still in their AI voice mode and ignore camera commands.
            if (IosBackgroundExecution.isInBackground) releaseAiModeForPhoto(bridge)
            val q = quality.sdkValue.toByte()
            IosQuestionLatency.step("thumbnail requested (${quality.label})")
            if (!bridge.awaitGlassesControl(byteArrayOf(0x02, 0x01, 0x06, q, q))) {
                PlatformLogger.w(ASSISTANT_TAG, "SMART thumbnail: quality command not written")
                return null
            }
            delay(THUMBNAIL_SHUTTER_DELAY_MS)
            if (!taken.isCompleted) bridge.awaitGlassesControl(byteArrayOf(0x02, 0x01, 0x01))
            if (withTimeoutOrNull(THUMBNAIL_SHUTTER_WAIT_MS) { taken.await() } == null) {
                PlatformLogger.w(ASSISTANT_TAG, "SMART thumbnail: the glasses reported no photo after ${elapsed()} ms")
                return null
            }
            val shotAt = elapsed()
            bridge.setThumbnailCapture(true)
            val assembler = HeyCyanThumbnailFrames.Assembler()
            var retries = 0
            while (true) {
                val index = assembler.nextIndex
                if (!bridge.awaitThumbnailPacketRequest(index)) {
                    PlatformLogger.w(ASSISTANT_TAG, "SMART thumbnail: packet $index request not written")
                    return null
                }
                val packet = withTimeoutOrNull(THUMBNAIL_PACKET_TIMEOUT_MS) {
                    var received: HeyCyanThumbnailFrames.Packet? = null
                    // Late repeats of earlier packets are skipped.
                    while (received == null || received.index < index) received = HeyCyanThumbnailFrames.parse(frames.receive())
                    received
                }
                if (packet == null) {
                    if (++retries > THUMBNAIL_PACKET_RETRIES) {
                        PlatformLogger.w(ASSISTANT_TAG, "SMART thumbnail: packet $index never came (${elapsed()} ms)")
                        return null
                    }
                    continue
                }
                if (index == 0) IosQuestionLatency.step("thumbnail: ${packet.total} packets")
                if (assembler.accept(packet)) break
            }
            val jpeg = assembler.bytes()
            if (!HeyCyanThumbnailFrames.isCompleteJpeg(jpeg)) {
                PlatformLogger.w(ASSISTANT_TAG, "SMART thumbnail: ${jpeg.size} bytes are not a whole JPEG")
                return null
            }
            val size = IosMediaPlatform.imageSizeLabel(jpeg.toNSData())
            PlatformLogger.i(
                ASSISTANT_TAG,
                "SMART thumbnail: ${jpeg.size} bytes, $size, ${assembler.total} packets in ${elapsed() - shotAt} ms " +
                    "(${elapsed()} ms in all, ${quality.label})",
            )
            IosQuestionLatency.step("photo received (${jpeg.size} bytes, thumbnail)")
            return jpeg
        } catch (invalid: IllegalArgumentException) {
            PlatformLogger.w(ASSISTANT_TAG, "SMART thumbnail: ${invalid.message} (${elapsed()} ms)")
            return null
        } finally {
            bridge.setThumbnailCapture(false)
            frames.close()
            if (thumbnailFrames === frames) thumbnailFrames = null
            if (photoTakenWaiter === taken) photoTakenWaiter = null
        }
    }

    /** QCSDK's AI-photo mode (512x384): [QUESTION_PHOTO_ATTEMPTS] requests, each awaited while its blocks arrive. */
    private suspend fun captureSharpQuestionPhoto(): ByteArray? {
        val startedAt = platformElapsedRealtimeMillis()
        fun elapsed() = platformElapsedRealtimeMillis() - startedAt
        val waiter = CompletableDeferred<ByteArray>()
        questionPhotoWaiter = waiter
        var accepted = 0
        lastPhotoRefused = false
        try {
            val photo = withTimeoutOrNull(QUESTION_PHOTO_BUDGET_MS) {
                for (attempt in 1..QUESTION_PHOTO_ATTEMPTS) {
                    val bridge = vendor ?: run {
                        PlatformLogger.w(ASSISTANT_TAG, "SMART photo: glasses not attached (try $attempt, ${elapsed()} ms)")
                        return@withTimeoutOrNull null
                    }
                    // The first request may have been accepted and never delivered: retry from a released AI mode.
                    if (attempt > 1) releaseAiModeForPhoto(bridge)
                    var requested = requestVendorAiPhoto(bridge)
                    if (!requested && batteryLow) {
                        // Every refused request makes the glasses say "battery low" again: one is enough.
                        PlatformLogger.w(ASSISTANT_TAG, "SMART photo: refused with the battery at $batteryPercent%; not asking again")
                        lastPhotoRefused = true
                        return@withTimeoutOrNull null
                    }
                    if (!requested) {
                        PlatformLogger.w(ASSISTANT_TAG, "SMART photo: refused after ${elapsed()} ms (try $attempt); releasing the glasses AI mode")
                        releaseAiModeForPhoto(bridge)
                        requested = requestVendorAiPhoto(bridge)
                    }
                    if (!requested) {
                        // Refused twice in a row: the glasses will not take it now (busy, battery); stop asking.
                        PlatformLogger.w(ASSISTANT_TAG, "SMART photo: refused again after ${elapsed()} ms (try $attempt); giving up")
                        lastPhotoRefused = true
                        return@withTimeoutOrNull null
                    }
                    accepted++
                    val acceptedAt = elapsed()
                    PlatformLogger.i(ASSISTANT_TAG, "SMART photo: accepted after $acceptedAt ms (try $attempt); waiting up to $QUESTION_PHOTO_TIMEOUT_MS ms")
                    val delivered = awaitQuestionPhoto(waiter, platformElapsedRealtimeMillis())
                    if (delivered != null) {
                        PlatformLogger.i(
                            ASSISTANT_TAG,
                            "SMART photo: ${delivered.size} bytes after ${elapsed()} ms (${elapsed() - acceptedAt} ms after acceptance, try $attempt)",
                        )
                        return@withTimeoutOrNull delivered
                    }
                    PlatformLogger.w(ASSISTANT_TAG, "SMART photo: not delivered after ${elapsed() - acceptedAt} ms (try $attempt; none started or the transfer stalled)")
                    IosQuestionLatency.step("photo NOT delivered in $QUESTION_PHOTO_TIMEOUT_MS ms (try $attempt), asking again")
                }
                null
            }
            if (photo == null) PlatformLogger.w(ASSISTANT_TAG, "SMART photo: none after ${elapsed()} ms; answering by voice")
            return photo
        } catch (cancelled: CancellationException) {
            PlatformLogger.i(ASSISTANT_TAG, "SMART photo: question replaced after ${elapsed()} ms")
            throw cancelled
        } finally {
            if (questionPhotoWaiter === waiter) questionPhotoWaiter = null
            // A photo still on its way (timed out, or a second request) must not start a photo question.
            if (accepted > (if (waiter.isCompleted) 1 else 0)) {
                lateQuestionPhotoUntilMs = platformElapsedRealtimeMillis() + LATE_QUESTION_PHOTO_MS
            }
        }
    }

    private suspend fun releaseAiModeForPhoto(bridge: VendorGlassesBridge) {
        QcsdkAssistantHooks(bridge).releaseAiMode()
        delay(AI_MODE_RELEASE_SETTLE_MS)
    }

    /** True when [bytes] is the photo a SMART spoken question waits for, or a late one it gave up on. */
    private fun takenBySpokenQuestion(bytes: ByteArray): Boolean {
        if (questionPhotoWaiter?.complete(bytes) == true) {
            PlatformLogger.i(ASSISTANT_TAG, "SMART photo: AI photo handed to the spoken question")
            return true
        }
        if (platformElapsedRealtimeMillis() < lateQuestionPhotoUntilMs) {
            PlatformLogger.i(ASSISTANT_TAG, "SMART photo: late AI photo (${bytes.size} bytes) dropped; its question moved on")
            return true
        }
        return false
    }

    /** The camera button stored a photo: ask about it while [isWifiTransferActive] holds off other questions. */
    private fun startCameraButtonQuestion() {
        val bridge = vendor ?: return
        cameraButtonJob = scope.launch { askAboutCameraButtonPhoto(bridge) }.also { job ->
            job.invokeOnCompletion { settlePhotoCountAfterTransfer() }
        }
    }

    /**
     * The camera button's question: the photo it saved, over the glasses' Wi-Fi
     * ([cameraButtonPhotoOverWifi]); when that is not possible, an AI photo of the same view, which
     * arrives through [IosHeyCyanHost.onPhoto] like the AI button's (a second shutter sound).
     */
    private suspend fun askAboutCameraButtonPhoto(bridge: VendorGlassesBridge) {
        val startedAt = platformElapsedRealtimeMillis()
        val triedWifi = CAMERA_BUTTON_PHOTO_OVER_WIFI && hotspotJoinPossible &&
            // Joining the glasses Wi-Fi takes the internet away and would drop the Live socket.
            !com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.isRunning
        if (CAMERA_BUTTON_PHOTO_OVER_WIFI && !hotspotJoinPossible) {
            PlatformLogger.i(TAG, "Camera button Wi-Fi: skipped (iOS cannot join the glasses hotspot in this build/session)")
        }
        if (triedWifi) {
            val photo = cameraButtonPhotoOverWifi(bridge)
            if (photo != null) {
                PlatformLogger.i(
                    TAG,
                    "Camera button: original photo (${photo.size} bytes) handed to the question " +
                        "${platformElapsedRealtimeMillis() - startedAt} ms after the press was seen",
                )
                host.onPhoto(photo)
                return
            }
            PlatformLogger.w(
                TAG,
                "Camera button: no Wi-Fi photo after ${platformElapsedRealtimeMillis() - startedAt} ms; " +
                    "falling back to an AI photo",
            )
        }
        val current = vendor ?: run {
            host.updateDashboard { it.copy(agentLastError = "Camera button: the glasses disconnected before the photo arrived") }
            return
        }
        PlatformLogger.i(TAG, "Camera button photo detected; requesting an AI photo for a question")
        host.updateDashboard {
            it.copy(
                agentLastError = if (CAMERA_BUTTON_PHOTO_OVER_WIFI) {
                    "Camera button: Wi-Fi photo unavailable; taking a new photo for your question…"
                } else {
                    "Camera button: getting the photo for your question…"
                },
            )
        }
        // Right after transfer mode the glasses accepted the AI photo and reported it ready, but never
        // delivered it: give them time to leave Wi-Fi, then wait for the image and ask once more.
        if (triedWifi) delay(AI_PHOTO_AFTER_TRANSFER_SETTLE_MS)
        repeat(2) { delivery ->
            val arrivalsBefore = aiImageArrivals.value
            var accepted = false
            // The glasses may still be saving the photo; retry while they report busy.
            for (attempt in 1..3) {
                if (requestVendorAiPhoto(current)) {
                    accepted = true
                    break
                }
                PlatformLogger.w(TAG, "AI photo after camera button rejected (attempt $attempt)")
                delay(1_500L)
            }
            if (!accepted) {
                host.updateDashboard { it.copy(agentLastError = "The glasses were busy; press Test description to ask about the view") }
                return
            }
            val delivered = withTimeoutOrNull(AI_PHOTO_DELIVERY_TIMEOUT_MS) {
                aiImageArrivals.first { it > arrivalsBefore }
            } != null
            if (delivered) return
            PlatformLogger.w(TAG, "AI photo accepted but not delivered within $AI_PHOTO_DELIVERY_TIMEOUT_MS ms (try ${delivery + 1})")
        }
        host.updateDashboard { it.copy(agentLastError = "The glasses did not send the photo; press Test description to ask about the view") }
    }

    /**
     * The original photo the camera button just saved, over the glasses' Wi-Fi: transfer mode, the
     * hotspot (joined automatically; never the manual-join alert of the user-started sync),
     * media.config, then only the newest image ([GlassesMediaList.newestImage]). Null when a step
     * fails or [CAMERA_BUTTON_WIFI_TIMEOUT_MS] passes. Transfer mode and the hotspot are always
     * released before this returns, so the question's cloud request has internet again. The photo
     * is not stored or recorded, so the regular sync still downloads it.
     */
    @OptIn(ExperimentalForeignApi::class)
    private suspend fun cameraButtonPhotoOverWifi(bridge: VendorGlassesBridge): ByteArray? {
        // NEHotspotConfiguration only joins for a foreground app (the phone is often in a pocket).
        if (UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateBackground) {
            PlatformLogger.i(TAG, "Camera button Wi-Fi: app in the background, iOS would not join the hotspot")
            return null
        }
        host.updateDashboard { it.copy(agentLastError = "Camera button: downloading the photo over the glasses Wi-Fi…") }
        val startedAt = platformElapsedRealtimeMillis()
        var stepStartedAt = startedAt
        var step = "transfer mode"
        fun stepDone(result: String) {
            val now = platformElapsedRealtimeMillis()
            PlatformLogger.i(TAG, "Camera button Wi-Fi: $step $result in ${now - stepStartedAt} ms (total ${now - startedAt} ms)")
            stepStartedAt = now
        }
        var transferRequested = false
        try {
            return withTimeout(CAMERA_BUTTON_WIFI_TIMEOUT_MS) {
                transferRequested = true
                val credentials = enterTransferMode(bridge, CAMERA_BUTTON_TRANSFER_ATTEMPTS)
                if (credentials == null) {
                    stepDone("refused by the glasses")
                    return@withTimeout null
                }
                stepDone("on, hotspot ${credentials.ssid}")

                step = "glasses IP"
                val candidates = awaitHotspotCandidates(bridge, credentials)
                if (candidates == null) {
                    stepDone("never reported")
                    return@withTimeout null
                }
                stepDone("candidates ${candidates.joinToString()}")

                step = "hotspot join"
                val joinError = wifiP2pManager.requestHotspotJoin(credentials.ssid, credentials.passphrase)
                if (joinError != null) {
                    // Free-team builds have no Hotspot Configuration entitlement; also a declined prompt.
                    // Either way, later presses go straight to the AI photo until the app restarts.
                    hotspotJoinPossible = false
                    stepDone("refused by iOS ($joinError)")
                    return@withTimeout null
                }
                stepDone("accepted by iOS")

                step = "glasses reachable"
                val ip = awaitReachableIp(candidates, pollDelayMs = 500L, probe = ::firstAnsweringIp)
                useGlassesIp(ip)
                stepDone("at $ip")

                step = "media.config"
                val filenames = mediaTransfer.fetchMediaList(ip)
                val newest = GlassesMediaList.newestImage(filenames)
                if (newest == null) {
                    stepDone("lists no photo (${filenames.size} files)")
                    return@withTimeout null
                }
                val photosListed = filenames.count(IosMediaPlatform::isImage)
                stepDone("lists ${filenames.size} files ($photosListed photos, glasses count $lastPhotoCount), newest photo $newest")

                step = "download of $newest"
                val bytes = mediaTransfer.downloadBytes(ip, newest)
                val size = UIImage.imageWithData(bytes.toNSData())?.let { image ->
                    image.size.useContents { "${width.toInt()}x${height.toInt()}" }
                }
                if (size == null) {
                    stepDone("is not a readable image (${bytes.size} bytes)")
                    return@withTimeout null
                }
                stepDone("done: ${bytes.size} bytes, $size")
                bytes
            }
        } catch (timeout: TimeoutCancellationException) {
            PlatformLogger.w(TAG, "Camera button Wi-Fi: timed out after $CAMERA_BUTTON_WIFI_TIMEOUT_MS ms during $step")
            return null
        } catch (cancelled: CancellationException) {
            PlatformLogger.i(TAG, "Camera button Wi-Fi: cancelled during $step")
            throw cancelled
        } catch (error: Exception) {
            PlatformLogger.w(TAG, "Camera button Wi-Fi: $step failed: ${error.message}", error)
            return null
        } finally {
            if (transferRequested) {
                withContext(NonCancellable) {
                    val exitStartedAt = platformElapsedRealtimeMillis()
                    exitTransferMode(bridge)
                    PlatformLogger.i(
                        TAG,
                        "Camera button Wi-Fi: transfer mode left and hotspot released in " +
                            "${platformElapsedRealtimeMillis() - exitStartedAt} ms (total ${platformElapsedRealtimeMillis() - startedAt} ms)",
                    )
                }
            }
        }
    }

    /**
     * Ends the quiet period that follows a Wi-Fi transfer: count reports until then only set the
     * baseline, and the glasses' count read at its end becomes the new baseline, so a count the
     * transfer changed never reads as a camera-button press.
     */
    private fun settlePhotoCountAfterTransfer() {
        photoCountSettlesAtMs = platformElapsedRealtimeMillis() + PHOTO_COUNT_SETTLE_MS
        scope.launch {
            delay(PHOTO_COUNT_SETTLE_MS)
            if (isWifiTransferActive) return@launch
            val counts = vendor?.awaitMediaCounts() ?: return@launch
            PlatformLogger.i(TAG, "Photo count baseline after a Wi-Fi transfer: ${counts.photos}")
            showMediaCounts(counts.photos, counts.videos, counts.audio)
        }
    }

    private fun reportVendorRequired(label: String) {
        host.updateDashboard { it.copy(agentLastError = "$label needs HeyCyan glasses connected through the vendor SDK") }
    }

    // ── Media sync through QCSDK (Android: startDataDownload) ──

    private fun startVendorSync() {
        val bridge = vendor ?: return
        syncJob?.cancel()
        // The camera button's own Wi-Fi fetch releases transfer mode and the hotspot before the sync takes them.
        val cameraButtonFetch = cameraButtonJob?.takeIf { it.isActive }?.also { job ->
            PlatformLogger.i(TAG, "Media sync started; cancelling the camera button's Wi-Fi photo fetch")
            job.cancel()
        }
        syncJob = scope.launch {
            cameraButtonFetch?.join()
            fun detail(text: String, progress: Float? = null) = host.updateDashboard {
                it.copy(transfer = it.transfer.copy(isVisible = true, detail = text, progress = progress))
            }
            host.updateDashboard { it.copy(agentLastError = "", transfer = GlassesTransferUiState(isVisible = true)) }

            detail("Enabling glasses transfer mode")
            val credentials = enterTransferMode(bridge, attempts = 1)
            if (credentials == null) {
                detail("The glasses did not enter transfer mode. Make sure they are not recording, then retry.")
                return@launch
            }

            detail("Waiting for the glasses hotspot ${credentials.ssid}")
            val candidates = awaitHotspotCandidates(bridge, credentials)
            if (candidates == null) {
                detail("The glasses hotspot did not report an IP address. Retry sync.")
                return@launch
            }

            var ip = firstReachableIp(candidates)
            if (ip == null) {
                val joinError = wifiP2pManager.requestHotspotJoin(credentials.ssid, credentials.passphrase)
                if (joinError == null) {
                    detail("Joining ${credentials.ssid}")
                } else {
                    // Free-account builds cannot join automatically; the user joins in Settings.
                    val password = credentials.passphrase.ifBlank { HEYCYAN_DEFAULT_HOTSPOT_PASSWORD }
                    val instructions = "Open Settings ▸ Wi-Fi and join:\n${credentials.ssid}\n" +
                        "Password: $password\n(if rejected, try $HEYCYAN_DEFAULT_HOTSPOT_PASSWORD)\n\nThen return to CyanBridge."
                    detail(instructions)
                    IosMediaPlatform.showCopyAlert(
                        title = "Join the glasses Wi-Fi",
                        message = instructions,
                        copyTitle = "Copy password",
                        copyValue = password,
                    )
                }
                ip = withTimeoutOrNull(IOS_MANUAL_JOIN_TIMEOUT_MS) {
                    awaitReachableIp(candidates, pollDelayMs = 3_000L, probe = ::firstReachableIp)
                }
                if (ip == null) {
                    detail("Could not reach the glasses (tried ${candidates.joinToString()}). Join ${credentials.ssid} and retry sync.")
                    return@launch
                }
            }
            useGlassesIp(ip)

            detail("Downloading media.config")
            val result = runCatching {
                mediaTransfer.sync(ip) { completed, total ->
                    detail("Downloaded $completed of $total files", if (total == 0) 1f else completed.toFloat() / total)
                }
            }.getOrElse { error ->
                detail(error.message ?: "Sync failed")
                exitTransferMode(bridge)
                return@launch
            }

            val newRecords = result.newRecords
            host.updateDashboard {
                it.copy(
                    transfer = it.transfer.copy(
                        countsLabel = "Photos: ${newRecords.count { r -> IosMediaPlatform.isImage(r.filePath) }}  " +
                            "Videos: ${newRecords.count { r -> IosMediaPlatform.isVideo(r.filePath) }}  " +
                            "Audio: ${newRecords.count { r -> r.filename.endsWith(".opus", ignoreCase = true) }}",
                    ),
                )
            }

            var savedToPhotos = 0
            newRecords.filter { IosMediaPlatform.isImage(it.filePath) || IosMediaPlatform.isVideo(it.filePath) }
                .forEach { record ->
                    if (IosMediaPlatform.saveToPhotoLibrary(record.filePath, IosMediaPlatform.isVideo(record.filePath))) {
                        savedToPhotos++
                    }
                }
            exitTransferMode(bridge)
            detail("Sync complete: ${newRecords.size} new files, $savedToPhotos saved to Photos", 1f)

            if (newRecords.isNotEmpty() && IosMediaPlatform.confirm(
                    title = "Delete from glasses?",
                    message = "${newRecords.size} files are now on this iPhone. Delete them from the glasses to free space?",
                    confirmTitle = "Delete",
                    cancelTitle = "Keep",
                )
            ) {
                val deleted = newRecords.count { bridge.awaitDeleteMedia(it.filename) }
                detail("Sync complete. Deleted $deleted of ${newRecords.size} files from the glasses.", 1f)
                bridge.awaitMediaCounts()?.let { counts -> showMediaCounts(counts.photos, counts.videos, counts.audio) }
            }
        }.also { job -> job.invokeOnCompletion { settlePhotoCountAfterTransfer() } }
    }

    // ── Wi-Fi transfer steps shared by the media sync and the camera button's photo ──

    /** Puts the glasses in transfer mode; null when they refused [attempts] times (busy, recording). */
    private suspend fun enterTransferMode(bridge: VendorGlassesBridge, attempts: Int): VendorWifiCredentials? {
        for (attempt in 1..attempts) {
            bridge.awaitOpenWifi(VendorGlassesMode.TRANSFER)?.let { return it }
            if (attempt < attempts) {
                PlatformLogger.w(TAG, "Transfer mode refused (attempt $attempt of $attempts); retrying")
                delay(1_500L)
            }
        }
        return null
    }

    /**
     * The hotspot address QCSDK reports once transfer mode is on, as the HTTP addresses to try
     * ([glassesIpCandidates]); null when the glasses never report one.
     */
    private suspend fun awaitHotspotCandidates(bridge: VendorGlassesBridge, credentials: VendorWifiCredentials): List<String>? {
        var reportedIp: String? = null
        for (attempt in 1..10) {
            reportedIp = bridge.awaitWifiIp()
            if (reportedIp != null) break
            delay(2_000L)
        }
        if (reportedIp == null) return null
        PlatformLogger.i(
            "IosGlassesSync",
            "Transfer hotspot ${credentials.ssid} (password ${credentials.passphrase.length} chars), QCSDK IP $reportedIp",
        )
        val candidates = glassesIpCandidates(reportedIp)
        IosTransferModeConfiguration.configurePreparedHotspot(credentials.ssid, credentials.passphrase, candidates.first())
        return candidates
    }

    /** Polls [probe] until one of [candidates] answers; callers bound it with a timeout. */
    private suspend fun awaitReachableIp(
        candidates: List<String>,
        pollDelayMs: Long,
        probe: suspend (List<String>) -> String?,
    ): String {
        while (true) {
            probe(candidates)?.let { return it }
            delay(pollDelayMs)
        }
    }

    private fun useGlassesIp(ip: String) {
        wifiP2pManager.setGlassesIpAddress(ip)
        wifiP2pManager.markConnected()
    }

    private suspend fun exitTransferMode(bridge: VendorGlassesBridge) {
        // The official app leaves transfer mode after downloads so the glasses can capture again.
        bridge.awaitModeAccepted(VendorGlassesMode.TRANSFER_STOP)
        wifiP2pManager.disconnect()
    }

    private fun resetVendorState() {
        cameraButtonJob?.cancel()
        host.updateDashboard {
            it.copy(
                isVideoRecording = false,
                isAudioRecording = false,
                storageLabel = "--",
                mediaCounts = null,
            )
        }
    }

    private fun vendorMode(mode: Int, label: String, onAccepted: () -> Unit = {}) {
        val bridge = vendor ?: run {
            host.updateDashboard { it.copy(agentLastError = "$label needs HeyCyan glasses connected through the vendor SDK") }
            return
        }
        scope.launch {
            if (bridge.awaitModeAccepted(mode)) {
                onAccepted()
                host.updateDashboard { it.copy(agentLastError = "") }
            } else {
                PlatformLogger.w(TAG, "$label: glasses rejected or did not answer mode $mode")
                host.updateDashboard { it.copy(agentLastError = "$label was rejected by the glasses (they may be busy)") }
            }
        }
    }

    private fun toggleVideo() {
        val recording = host.dashboard.isVideoRecording
        vendorMode(if (recording) VendorGlassesMode.VIDEO_STOP else VendorGlassesMode.VIDEO, "Video recording") {
            host.updateDashboard { it.copy(isVideoRecording = !recording) }
        }
    }

    private fun toggleAudio() {
        val recording = host.dashboard.isAudioRecording
        vendorMode(if (recording) VendorGlassesMode.AUDIO_STOP else VendorGlassesMode.AUDIO, "Audio recording") {
            host.updateDashboard { it.copy(isAudioRecording = !recording) }
        }
    }

    private fun requestMediaCounts() {
        val bridge = vendor ?: return
        scope.launch {
            val counts = bridge.awaitMediaCounts()
            if (counts != null) {
                showMediaCounts(counts.photos, counts.videos, counts.audio)
            } else {
                host.updateDashboard { it.copy(agentLastError = "Media count unavailable") }
            }
        }
    }

    private fun syncGlassesTime() {
        val bridge = vendor ?: run {
            host.updateDashboard { it.copy(agentLastError = "Clock sync needs HeyCyan glasses connected through the vendor SDK") }
            return
        }
        scope.launch {
            val synced = bridge.awaitSyncTime()
            host.updateDashboard { it.copy(agentLastError = if (synced) "Glasses clock synced" else "Clock sync failed") }
        }
    }

    private fun showMediaCounts(photos: Int, videos: Int, audio: Int) {
        lastPhotoCount = photos
        host.updateDashboard {
            it.copy(
                storageLabel = "$photos photos / $videos videos / $audio audio",
                mediaCounts = com.fersaiyan.cyanbridge.shared.glasses.GlassesMediaCounts(photos, videos, audio),
                transfer = it.transfer.copy(countsLabel = "Photos: $photos  Videos: $videos  Audio: $audio"),
            )
        }
    }

    private fun formatVendorVersion(info: VendorVersionInfo): String =
        listOf(
            "BT FW: ${info.firmware}",
            "BT HW: ${info.hardware}",
            "Wi-Fi FW: ${info.wifiFirmware}",
            "Wi-Fi HW: ${info.wifiHardware}",
        ).joinToString("\n")

    private fun startHotspotSync() {
        syncJob?.cancel()
        host.updateDashboard {
            it.copy(
                transfer = GlassesTransferUiState(
                    isVisible = true,
                    detail = "Preparing glasses for Wi-Fi transfer",
                ),
                agentLastError = "",
            )
        }
        syncJob = scope.launch {
            if (!host.isBleConnected) {
                host.updateDashboard {
                    it.copy(transfer = it.transfer.copy(detail = "Connect to the glasses over Bluetooth first"))
                }
                return@launch
            }

            if (!bleManager.awaitCommandReady()) {
                host.updateDashboard {
                    it.copy(
                        transfer = it.transfer.copy(
                            detail = "Bluetooth is connected, but the glasses command channel is not ready",
                        ),
                    )
                }
                return@launch
            }

            var hotspotCredentials = IosTransferModeConfiguration.current()
            if (hotspotCredentials?.transferModePrepared == true) {
                host.updateDashboard {
                    it.copy(transfer = it.transfer.copy(detail = "Using host-prepared glasses transfer mode"))
                }
            } else {
                host.updateDashboard {
                    it.copy(transfer = it.transfer.copy(detail = "Requesting glasses transfer mode over Bluetooth"))
                }
                runCatching { bleManager.sendCommand(IOS_TRANSFER_MODE_COMMAND) }
                .onFailure { error ->
                    host.updateDashboard { it.copy(transfer = it.transfer.copy(detail = error.message ?: "Unable to enter transfer mode")) }
                    return@launch
                }
            }

            var ip = wifiP2pManager.glassesIpAddress.value
            val hasCurrentWifi = hotspotCredentials == null && wifiP2pManager.hasCurrentWifiConnection()
            if (hotspotCredentials == null &&
                !wifiP2pManager.isConnected() &&
                ip == null &&
                !hasCurrentWifi
            ) {
                host.updateDashboard {
                    it.copy(
                        transfer = it.transfer.copy(
                            detail = "Waiting for iOS hotspot credentials from the host",
                        ),
                    )
                }
                hotspotCredentials = IosTransferModeConfiguration.awaitCredentials(IOS_HOST_CREDENTIAL_TIMEOUT_MS)
            }

            hotspotCredentials?.deviceIp?.let(wifiP2pManager::setGlassesIpAddress)
            ip = wifiP2pManager.glassesIpAddress.value ?: ip
            val credentials = hotspotCredentials
            if (credentials != null) {
                host.updateDashboard {
                    it.copy(transfer = it.transfer.copy(detail = "Waiting for the glasses Wi-Fi readiness signal"))
                }
                ip = awaitGlassesIp(ip)
                if (ip == null) {
                    host.updateDashboard {
                        it.copy(
                            transfer = it.transfer.copy(
                                detail = "The glasses did not report a Wi-Fi IP. Retry transfer mode or wire the host QCSDK readiness callback.",
                            ),
                        )
                    }
                    return@launch
                }

                host.updateDashboard {
                    it.copy(transfer = it.transfer.copy(detail = "Joining glasses hotspot ${credentials.ssid}"))
                }
                runCatching {
                    wifiP2pManager.connectToHotspot(credentials.ssid, credentials.passphrase)
                }.onFailure { error ->
                    host.updateDashboard {
                        it.copy(
                            transfer = it.transfer.copy(
                                detail = error.message ?: "Unable to join the glasses hotspot",
                            ),
                        )
                    }
                    return@launch
                }
            } else if (!wifiP2pManager.isConnected() && ip == null && !hasCurrentWifi) {
                host.updateDashboard {
                    it.copy(
                        transfer = it.transfer.copy(
                            detail = "iOS hotspot credentials are unavailable. The host must call IosTransferModeConfiguration.configurePreparedHotspot after QCSDK openWifiWithMode, or join the hotspot first.",
                        ),
                    )
                }
                return@launch
            } else {
                host.updateDashboard {
                    it.copy(transfer = it.transfer.copy(detail = "Using the current iOS Wi-Fi connection; verifying media.config"))
                }
            }

            if (!wifiP2pManager.bindToP2pNetwork()) {
                host.updateDashboard {
                    it.copy(transfer = it.transfer.copy(detail = "The iOS Wi-Fi connection changed before transfer started"))
                }
                return@launch
            }

            ip = awaitGlassesIp(ip)
            if (ip == null) {
                host.updateDashboard {
                    it.copy(transfer = it.transfer.copy(detail = "Waiting for the glasses BLE IP notification"))
                }
                return@launch
            }

            host.updateDashboard { it.copy(transfer = it.transfer.copy(detail = "Downloading media.config")) }
            runCatching {
                mediaTransfer.sync(ip) { completed, total ->
                    host.updateDashboard {
                        it.copy(
                            transfer = it.transfer.copy(
                                isVisible = true,
                                detail = "Downloaded $completed of $total files",
                                progress = if (total == 0) 1f else completed.toFloat() / total,
                            ),
                        )
                    }
                }
            }.onSuccess {
                host.updateDashboard { it.copy(transfer = it.transfer.copy(detail = "Sync complete", progress = 1f)) }
            }.onFailure { error ->
                host.updateDashboard { it.copy(transfer = it.transfer.copy(detail = error.message ?: "Sync failed")) }
            }
        }
    }

    private suspend fun awaitGlassesIp(existingIp: String?): String? {
        existingIp?.takeIf { it.isNotBlank() }?.let { return it }
        return withTimeoutOrNull(IOS_TRANSFER_IP_TIMEOUT_MS) {
            wifiP2pManager.glassesIpAddress.filterNotNull().first()
        }
    }

    private fun stopMediaSync() {
        syncJob?.cancel()
        syncJob = null
        vendor?.let { bridge -> scope.launch { exitTransferMode(bridge) } }
        host.updateDashboard { it.copy(transfer = GlassesTransferUiState(detail = "Sync stopped")) }
    }

    private fun sendGlassesCommand(label: String, command: ByteArray) {
        scope.launch {
            runCatching { bleManager.sendCommand(command) }
                .onFailure { error ->
                    host.updateDashboard { it.copy(agentLastError = "$label failed: ${error.message ?: "BLE command error"}") }
                }
        }
    }

    /**
     * QCSDK reports the hotspot IP rotated by one octet (for example 3.192.168.31);
     * the vendor demo probes common hotspot addresses for the same reason.
     */
    private fun glassesIpCandidates(reportedIp: String): List<String> {
        val octets = reportedIp.split('.').mapNotNull { it.toIntOrNull() }
        val candidates = mutableListOf<String>()
        if (octets.size == 4) {
            if (octets[0] in setOf(10, 172, 192)) candidates += reportedIp
            if (octets[1] in setOf(10, 172, 192)) candidates += (octets.drop(1) + octets[0]).joinToString(".")
        }
        candidates += listOf("192.168.31.1", reportedIp, "192.168.43.1", "192.168.4.1")
        return candidates.distinct()
    }

    private suspend fun firstReachableIp(candidates: List<String>): String? =
        candidates.firstOrNull { mediaTransfer.isReachable(it) }

    /** Like [firstReachableIp], but probes every candidate at once and takes the first to answer. */
    private suspend fun firstAnsweringIp(candidates: List<String>): String? =
        channelFlow {
            candidates.forEach { ip -> launch { if (mediaTransfer.isReachable(ip)) send(ip) } }
        }.firstOrNull()

    private fun extractGlassesIp(data: ByteArray): String? {
        if (data.size >= 11 && data[6].toInt() and 0xFF == 0x08) {
            return data.slice(7..10).joinToString(".") { (it.toInt() and 0xFF).toString() }
        }
        return Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b")
            .find(data.decodeToString())
            ?.value
    }

}
