package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.ai.image.ImageThumbnailQuality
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
import com.fersaiyan.cyanbridge.shared.ble.VendorCommandRefusals
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.VendorVersionInfo
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesEventListener
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesMode
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesRegistry
import com.fersaiyan.cyanbridge.shared.ble.VendorWifiCredentials
import com.fersaiyan.cyanbridge.shared.ble.awaitAudioSettings
import com.fersaiyan.cyanbridge.shared.ble.awaitBattery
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
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesTransferUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanCommands
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanControlReply
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks
import com.fersaiyan.cyanbridge.shared.glasses.TransferReply
import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoSource
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogAction
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.glasses.offlineauth.OfflineUnlockResult
import com.fersaiyan.cyanbridge.shared.media.GlassesMediaList
import com.fersaiyan.cyanbridge.shared.media.GlassesMediaTypes
import com.fersaiyan.cyanbridge.shared.media.IosMediaTransfer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.useContents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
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
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import com.fersaiyan.cyanbridge.shared.ble.awaitOpenClassicBluetooth
import com.fersaiyan.cyanbridge.shared.ui.accessible.glassesAudioConnected

private const val IOS_TRANSFER_IP_TIMEOUT_MS = 15_000L
private const val IOS_HOST_CREDENTIAL_TIMEOUT_MS = 10_000L
private const val IOS_MANUAL_JOIN_TIMEOUT_MS = 180_000L

/** How long a successful sync's result stays on its card before the card goes away. */
private const val SYNC_RESULT_VISIBLE_MS = 4_000L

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

/** Releases asked for before a photo when the glasses refuse (they then keep streaming their microphone). */
private const val AI_MODE_RELEASE_TRIES = 3

/**
 * The AI thumbnail downloaded by the app ([IosHeyCyanGlasses.captureQuestionThumbnail], Android's way): the pause
 * between the quality command and the shutter (Android: 250 ms), how long the glasses get to report the shot, and
 * the wait per 0xFD packet.
 */
private const val THUMBNAIL_SHUTTER_DELAY_MS = 250L
private const val THUMBNAIL_SHUTTER_WAIT_MS = 4_000L

/**
 * Android 2.6.0 HeyCyanThumbnailReceiver (resume mode): an attempt stalls after [THUMBNAIL_PACKET_TIMEOUT_MS] without a
 * packet, below the glasses' own 3 s transfer timeout so a resume still finds their session open; up to
 * [THUMBNAIL_ATTEMPTS] attempts, each resuming at the last packet received (from packet 0 after a "count 0" reply);
 * one attempt never runs past [THUMBNAIL_ATTEMPT_CAP_BASE_MS] + [THUMBNAIL_ATTEMPT_CAP_PER_PACKET_MS] per packet.
 */
private const val THUMBNAIL_PACKET_TIMEOUT_MS = 2_000L
private const val THUMBNAIL_ATTEMPTS = 4
private const val THUMBNAIL_ATTEMPT_CAP_BASE_MS = 3_000L
private const val THUMBNAIL_ATTEMPT_CAP_PER_PACKET_MS = 600L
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

/**
 * The glasses' hotspot (Android 2.6.0 HeyCyanHotspotSync): they close a hotspot nobody joined about 32 s after starting
 * it, so the join comes first, within [HOTSPOT_JOIN_BUDGET_MS], and the address after it: the reported one within
 * [GLASSES_IP_WAIT_MS], then the server is probed for up to [HOTSPOT_REACH_TIMEOUT_MS].
 */
private const val HOTSPOT_JOIN_BUDGET_MS = 30_000L
private const val GLASSES_IP_WAIT_MS = 6_000L
private const val HOTSPOT_REACH_TIMEOUT_MS = 30_000L

/** Between "exit transfer" and the next hotspot command, so the glasses close the old hotspot first. */
private const val HOTSPOT_RESTART_DELAY_MS = 1_500L
private const val HOTSPOT_REACH_POLL_MS = 2_000L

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

/**
 * The thumbnail quality for a question at [level], or null for QCSDK's sharper AI photo (512x384). Without a [chosen]
 * quality: Quick for the view, the AI photo for reading. A chosen one is used for the view as it is; for reading only
 * when its picture is larger than the AI photo (Clearer and up, 640x480).
 */
internal fun questionThumbnailQuality(level: QuestionPhotoDetail.Level, chosen: ImageThumbnailQuality?): ImageThumbnailQuality? =
    when {
        level == QuestionPhotoDetail.Level.FAST -> chosen ?: QuestionPhotoDetail.FAST_QUALITY
        chosen != null && chosen.sdkValue >= ImageThumbnailQuality.CLEARER.sdkValue -> chosen
        else -> null
    }

/** What the HeyCyan session needs from the app controller. */
internal interface IosHeyCyanHost {
    val dashboard: GlassesDashboardUiState
    val isBleConnected: Boolean

    fun updateDashboard(transform: (GlassesDashboardUiState) -> GlassesDashboardUiState)

    /** "Hey Cyan" wake word or the AI button. */
    suspend fun onAiVoice()

    /** An AI photo from the glasses. */
    fun onPhoto(bytes: ByteArray)

    /** Sets the connected glasses up as [family] and connects them again (Android: HeyCyanServiceCheck.switchTo). */
    suspend fun switchFamily(family: DeviceClass)

    /** The activation check of a new connection ended with [result]. */
    fun onActivationSettled(result: OfflineUnlockResult)

    fun onVendorDisconnected()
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

    /** Hides a successful sync's result card after [SYNC_RESULT_VISIBLE_MS] (Android hides it when the sync ends). */
    private var syncCardDismissJob: Job? = null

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

    /** Activation of locked glasses: the front button and the server ticket. */
    private val activation = IosHeyCyanActivation(scope, vendor = { vendor }, bluetoothName = { bleManager.connectedDeviceName })

    /** Starts the glasses' hotspot with a raw command and reads their answer (whole 0x41 frames). */
    private val hotspotStarter = IosHeyCyanHotspotStarter(activation, bluetoothName = { bleManager.connectedDeviceName })

    /** A media sync holds the glasses: wake words, photos and Live wait until it ended. */
    private val syncHoldsGlasses: Boolean get() = GlassesSessionCoordinator.isOwnedBy(GlassesSession.MEDIA_SYNC)

    /** The Wi-Fi IP of the last type-8 device notify since transfer mode was asked for (Android DeviceNotify 0x08). */
    private var notifiedGlassesIp: String? = null

    /**
     * Transfer mode was started with the raw `02 01 04 02` control (AQC glasses, or QCSDK's openWifi failed): it is
     * left with the raw `02 01 09` too ([exitTransferMode]).
     */
    private var transferControlSent = false

    /** Bluetooth and Wi-Fi firmware versions QCSDK reported, for the AQC and 5 GHz (C11M10A) checks. */
    private var firmwareVersion: String? = null

    override val reportedFirmware: String? get() = firmwareVersion

    override val imageQualityChoices: Set<Int> = ImageThumbnailQuality.entries.map { it.sdkValue }.toSet()

    /** Bluetooth hardware and firmware versions of the connected glasses (the controls guide request), or null. */
    var bleVersions: Pair<String, String>? = null
        private set
    private var wifiFirmwareVersion: String? = null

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
                batteryCharging = charging
                batteryReadAtMs = platformCurrentTimeMillis()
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
                    if (syncHoldsGlasses) refuseDuringSync("wake word") else scope.launch { host.onAiVoice() }
                }
                if (type == 0x02) {
                    IosQuestionLatency.step("glasses took the photo (notify 0x2)")
                    photoTakenWaiter?.complete(Unit)
                    IosQuestionPhotoPrefetch.onPhotoTaken()
                }
            }

            override fun onSerialFrame(data: NSData) {
                val frame = HeyCyanSerialFrame.parse(data.toKotlinBytes()) ?: return
                activation.onFrame(frame.opcode, frame.payload)
                hotspotStarter.onFrame(frame)
                frame.notifiedGlassesIp()?.let { ip ->
                    if (ip != notifiedGlassesIp) PlatformLogger.i(TAG, "Glasses reported Wi-Fi IP $ip (device notify 0x8)")
                    notifiedGlassesIp = ip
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
                if (syncHoldsGlasses) return refuseDuringSync("AI photo")
                host.onPhoto(bytes)
            }
        })
        scope.launch {
            // Latest: a lost link ends the setup of the old one, which can be waiting for the front button.
            bleManager.isVendorAttached.collectLatest { attached ->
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
            scope.launch {
                if (host.isBleConnected && explainMissingService()) return@launch
                if (!IosLowBatteryWarning.confirmOrCancel(batteryPercent, batteryCharging, batteryReadAtMs)) return@launch
                if (vendor != null) startVendorSync() else startHotspotSync()
            }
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
            if (GlassesSessionCoordinator.currentSession() != null) return false
            if (requestVendorAiPhoto(bridge)) return true
            if (batteryLow) return false
            PlatformLogger.i(TAG, "AI photo refused; releasing the glasses AI mode and asking again")
            releaseAiModeForPhoto(bridge)
            return requestVendorAiPhoto(bridge)
        }
    }

    override val canTakeAiPhoto: Boolean get() = vendor != null

    private val hotspotLiveVideo = IosHeyCyanLiveVideo(
        vendor = { vendor },
        attached = bleManager.isVendorAttached,
        cameraVersion = { IosHeyCyanCameraVersions.known(bleManager.connectedDeviceMac.value) },
        starter = hotspotStarter,
        wifi = object : IosHeyCyanWifiSteps {
            override suspend fun join(credentials: VendorWifiCredentials): String? = joinWithinBudget(credentials)

            override suspend fun glassesAddresses(bridge: VendorGlassesBridge): List<String> {
                val reported = reportedGlassesIp(bridge)
                // On their own hotspot the glasses are the gateway: that guess is better than the usual addresses.
                val wifi = IosNetworkInterfaces.wifiIpv4()
                val gateway = HeyCyanHotspotPlan.gatewayGuess(wifi?.address, wifi?.netmask)
                return listOfNotNull(notifiedGlassesIp, gateway) + hotspotCandidates(reported)
            }
        },
        wifiP2pManager = wifiP2pManager,
        onStart = { notifiedGlassesIp = null },
    )

    /** The glasses' camera over their own hotspot; only glasses driven by QCSDK. */
    override val liveVideo: GlassesLiveVideoSource? get() = hotspotLiveVideo.takeIf { vendor != null }

    /**
     * Live's stills: always the Quick AI thumbnail (320x240), the size SMART questions use. Android caps Live at Clearer
     * (GeminiLiveVisionController: "so they land before the turn ends"), but over iOS Bluetooth Clearer (640x480,
     * 33-64 KB) took 12-23 s and missed the turn's 6.5 s hold 9 times in 13 (2026-12-11 16:43): Gemini answered from
     * the previous photo. Quick (9-22 KB) arrives in 3.6-6 s from the request, as did QCSDK's 512x384 AI photo in 7-9 s
     * (3 misses in 5, 2026-12-10). Null on failure (Live then takes the AI photo) or with a low battery (each refused
     * request makes the glasses say "battery low").
     */
    override suspend fun captureLiveStill(): ByteArray? {
        val bridge = vendor ?: return null
        if (GlassesSessionCoordinator.currentSession() != null) return null
        if (batteryLow || thumbnailFailures >= THUMBNAIL_FAILURES_TO_GIVE_UP) return null
        return captureQuestionThumbnail(bridge, QuestionPhotoDetail.FAST_QUALITY)?.also { thumbnailFailures = 0 } ?: run {
            thumbnailFailures++
            PlatformLogger.w(TAG, "Live still: thumbnail failed ($thumbnailFailures in a row); the AI photo instead")
            null
        }
    }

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
        if (GlassesSessionCoordinator.currentSession() != null) return null
        val earlyLevel = IosQuestionPhotoPrefetch.earlyLevel
        val early = IosQuestionPhotoPrefetch.takeEarly() ?: return captureQuestionPhoto()
        early.await()?.let {
            // A thumbnail started from the first words, for a question that turned out to need reading: a sharp one.
            if (earlyLevel == QuestionPhotoDetail.Level.FAST && IosQuestionPhotoPrefetch.level == QuestionPhotoDetail.Level.SHARP &&
                questionThumbnailQuality(QuestionPhotoDetail.Level.SHARP, chosenThumbnailQuality()) == null
            ) {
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

    /** Whether the glasses said they were charging with that level; null when the reading did not say. */
    private var batteryCharging: Boolean? = null

    /** When [batteryPercent] was read (wall clock), for the low-battery check before a sync. */
    private var batteryReadAtMs = 0L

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
            if (battery != null) batteryReadAtMs = platformCurrentTimeMillis()
            host.updateDashboard { it.copy(batteryPercent = battery) }
        }
    }

    private fun requestFirmwareVersion() {
        scope.launch {
            val bridge = vendor
            val label = if (bridge != null) {
                bridge.awaitVersion()?.also(::rememberFirmware)?.let(::formatVendorVersion)
            } else {
                runCatching { bleManager.requestFirmwareVersion() }.getOrNull()?.let { getString(Res.string.i18n_ios_glasses_firmware, it) }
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

    /**
     * Keeps the firmware versions for the hotspot steps; AQC firmware turns AQC mode on for these glasses (Android:
     * DeviceProfileStore.onHeyCyanFirmwareVersion), so their transfer mode uses the 4-byte hotspot command.
     */
    private fun rememberFirmware(info: VendorVersionInfo) {
        firmwareVersion = info.firmware
        wifiFirmwareVersion = info.wifiFirmware
        bleVersions = info.hardware to info.firmware
        IosAqcMode.onFirmwareVersion(bleManager.connectedDeviceMac.value, info.firmware, info.wifiFirmware)
        IosHeyCyanCameraVersions.onRead(bleManager.connectedDeviceMac.value, info.wifiFirmware)
    }

    /** These glasses are in AQC mode (the AQC pairing choice, or AQC firmware seen on a connection). */
    private fun isAqcMode(): Boolean = IosAqcMode.isEnabled(bleManager.connectedDeviceMac.value)

    private suspend fun onVendorConnected() {
        IosHeyCyanCameraVersions.onConnected()
        host.updateDashboard { it.copy(agentLastError = "") }
        vendor?.awaitSyncTime()
        val bridge = vendor ?: return
        bridge.awaitBattery()?.let { (level, charging) ->
            if (level != batteryPercent) PlatformLogger.i(TAG, "Glasses battery: $level%")
            batteryPercent = level
            batteryCharging = charging
            batteryReadAtMs = platformCurrentTimeMillis()
            host.updateDashboard { it.copy(batteryPercent = level) }
        }
        bridge.awaitVersion()?.let { info ->
            rememberFirmware(info)
            host.updateDashboard { it.copy(deviceInfoLabel = formatVendorVersion(info)) }
        }
        val activated = scope.async { activation.onConnected() }
        try {
            loadCountsAndLimits(bridge)
            bridge.awaitWearingDetection()?.let { enabled -> host.updateDashboard { it.copy(wearingDetectionEnabled = enabled) } }
            enableAssistantAndAudio(bridge)
            // Locked glasses refused the counts and limits above; they answer once they are activated.
            val result = activated.await()
            if (result == OfflineUnlockResult.SUCCESS) loadCountsAndLimits(bridge)
            host.onActivationSettled(result)
        } finally {
            activated.cancel()
        }
        // Android GlassesControlsGuideService.onConnected: refresh the controls guide, offer the walkthrough once.
        // After the activation check, whose capability reply names the control layout.
        IosGlassesGuide.onConnected()
    }

    private suspend fun loadCountsAndLimits(bridge: VendorGlassesBridge) {
        bridge.awaitMediaCounts()?.let { counts -> showMediaCounts(counts.photos, counts.videos, counts.audio) }
        val (video, audio) = loadRecordingSettings(showErrors = false)
        applyMaximumRecordingLimits(bridge, video, audio)
    }

    /** Android AutoPairManager.scheduleHeyCyanMaximumDurations: every connection asks for the longest recordings. */
    private suspend fun applyMaximumRecordingLimits(bridge: VendorGlassesBridge, video: Int?, audio: Int?) {
        // Never during a sync; the next connection applies them.
        if (syncHoldsGlasses) return
        if (video != null && video != HeyCyanCommands.MAX_VIDEO_SECONDS &&
            bridge.awaitSetVideoSettings(videoAngle, HeyCyanCommands.MAX_VIDEO_SECONDS)
        ) {
            PlatformLogger.i(TAG, "Video limit raised from $video s to the maximum")
            host.updateDashboard { it.copy(videoRecordingDurationSeconds = HeyCyanCommands.MAX_VIDEO_SECONDS) }
        }
        if (audio != null && audio != HeyCyanCommands.MAX_AUDIO_SECONDS &&
            bridge.awaitSetAudioSettings(audioAngle, HeyCyanCommands.MAX_AUDIO_SECONDS)
        ) {
            PlatformLogger.i(TAG, "Audio limit raised from $audio s to the maximum")
            host.updateDashboard { it.copy(audioRecordingDurationSeconds = HeyCyanCommands.MAX_AUDIO_SECONDS) }
        }
    }

    private suspend fun enableAssistantAndAudio(bridge: VendorGlassesBridge) {
        // Android (configureHeyCyanWakeWordIfNeeded) enables the onboard wake word on every connection.
        PlatformLogger.i(TAG, "Hey Cyan wake word enabled=${bridge.awaitVoiceWakeup(true)}")
        // Android HeyCyanClassicBond: the glasses may keep their audio side off until asked (vendor setBTStatus).
        if (glassesAudioConnected() == false) {
            PlatformLogger.i(TAG, "Glasses audio not connected; Classic Bluetooth on=${bridge.awaitOpenClassicBluetooth()}")
        }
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

    /** Shows the glasses' recording limits; returns the video and audio one, null when they did not answer. */
    private suspend fun loadRecordingSettings(showErrors: Boolean): Pair<Int?, Int?> {
        val bridge = vendor ?: return null to null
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
        return video?.durationSeconds to audio?.durationSeconds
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

    /** The "Image quality" the user picked on the dashboard; null while it was never touched. */
    private fun chosenThumbnailQuality(): ImageThumbnailQuality? {
        val pref = AssistantPrefs.ImageQuestions.thumbnailQuality
        val store = createPlatformPreferences(pref.storeName)
        if (!pref.isSet(store)) return null
        return ImageThumbnailQuality.entries.firstOrNull { it.sdkValue == store[pref] }
    }

    /**
     * The question's photo at the detail SMART chose ([IosQuestionPhotoPrefetch.level], [QuestionPhotoDetail]): the AI
     * thumbnail downloaded by the app (~9 KB, ~2 s) for questions about the view, QCSDK's AI photo (512x384, ~40 KB,
     * ~10 s) for reading, and when the thumbnail fails.
     */
    private suspend fun captureQuestionPhoto(): ByteArray? {
        val level = IosQuestionPhotoPrefetch.level
        val bridge = vendor
        val quality = questionThumbnailQuality(level, chosenThumbnailQuality())
        if (quality != null && bridge != null && thumbnailFailures < THUMBNAIL_FAILURES_TO_GIVE_UP) {
            captureQuestionThumbnail(bridge, quality)?.let {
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
     * glasses' "photo taken" notify 0x02, then the thumbnail packet by packet over big-data 0xFD
     * ([downloadThumbnail]). Null on any failure (the caller takes QCSDK's AI photo).
     */
    private suspend fun captureQuestionThumbnail(
        bridge: VendorGlassesBridge,
        quality: ImageThumbnailQuality = QuestionPhotoDetail.FAST_QUALITY,
    ): ByteArray? {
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
            val assembler = HeyCyanThumbnailAssembly()
            if (!downloadThumbnail(bridge, frames, assembler, ::elapsed)) return null
            val jpeg = assembler.bytes()
            val size = IosMediaPlatform.imageSizeLabel(jpeg.toNSData())
            PlatformLogger.i(
                ASSISTANT_TAG,
                "SMART thumbnail: ${jpeg.size} bytes, $size, ${assembler.total} packets in ${elapsed() - shotAt} ms " +
                    "(${elapsed()} ms in all, ${quality.label})",
            )
            IosQuestionLatency.step("photo received (${jpeg.size} bytes, thumbnail)")
            return jpeg
        } finally {
            bridge.setThumbnailCapture(false)
            frames.close()
            if (thumbnailFrames === frames) thumbnailFrames = null
            if (photoTakenWaiter === taken) photoTakenWaiter = null
        }
    }

    /**
     * The thumbnail's 0xFD packets into [assembler] (Android 2.6.0 HeyCyanThumbnailReceiver, resume mode): each packet
     * kept asks for the next; an attempt ends when no frame came for [THUMBNAIL_PACKET_TIMEOUT_MS] (below the glasses'
     * 3 s session timeout), on an inconsistent packet or past its cap, and the next attempt resumes at the last packet
     * received, or from packet 0 after the glasses' "count 0" reply. True once [assembler] holds a whole JPEG.
     */
    private suspend fun downloadThumbnail(
        bridge: VendorGlassesBridge,
        frames: Channel<ByteArray>,
        assembler: HeyCyanThumbnailAssembly,
        elapsed: () -> Long,
    ): Boolean {
        for (attempt in 1..THUMBNAIL_ATTEMPTS) {
            if (assembler.mustRestart) assembler.restart()
            val from = assembler.nextIndex
            if (attempt > 1) {
                val where = if (from == 0) "from packet 0" else "resuming at packet $from of ${assembler.total}"
                PlatformLogger.i(ASSISTANT_TAG, "SMART thumbnail: attempt $attempt $where")
            }
            if (!bridge.awaitThumbnailPacketRequest(from)) {
                PlatformLogger.w(ASSISTANT_TAG, "SMART thumbnail: packet $from request not written")
                return false
            }
            val attemptStartedAt = platformElapsedRealtimeMillis()
            while (true) {
                val cap = THUMBNAIL_ATTEMPT_CAP_BASE_MS + THUMBNAIL_ATTEMPT_CAP_PER_PACKET_MS * maxOf(assembler.total, 40)
                val left = cap - (platformElapsedRealtimeMillis() - attemptStartedAt)
                if (left <= 0) {
                    PlatformLogger.w(ASSISTANT_TAG, "SMART thumbnail: attempt $attempt over its $cap ms cap at packet ${assembler.nextIndex}")
                    break
                }
                val frame = withTimeoutOrNull(minOf(THUMBNAIL_PACKET_TIMEOUT_MS, left)) { frames.receive() }
                if (frame == null) {
                    PlatformLogger.w(
                        ASSISTANT_TAG,
                        "SMART thumbnail: stalled at packet ${assembler.nextIndex} of ${assembler.total} (attempt $attempt, ${elapsed()} ms)",
                    )
                    break
                }
                val packet = HeyCyanThumbnailFrames.parse(frame) ?: continue
                when (assembler.accept(packet)) {
                    HeyCyanThumbnailAssembly.Outcome.NEXT -> {
                        if (assembler.nextIndex == 1) IosQuestionLatency.step("thumbnail: ${assembler.total} packets")
                        if (!bridge.awaitThumbnailPacketRequest(assembler.nextIndex)) {
                            PlatformLogger.w(ASSISTANT_TAG, "SMART thumbnail: packet ${assembler.nextIndex} request not written")
                            return false
                        }
                    }
                    HeyCyanThumbnailAssembly.Outcome.COMPLETE -> {
                        val jpeg = assembler.bytes()
                        if (HeyCyanThumbnailFrames.isCompleteJpeg(jpeg)) return true
                        // Every packet arrived but they do not make a picture: start over.
                        PlatformLogger.w(ASSISTANT_TAG, "SMART thumbnail: ${jpeg.size} bytes are not a whole JPEG; starting over")
                        assembler.restart()
                        break
                    }
                    HeyCyanThumbnailAssembly.Outcome.IGNORED -> Unit
                    HeyCyanThumbnailAssembly.Outcome.RESTART -> {
                        PlatformLogger.w(
                            ASSISTANT_TAG,
                            "SMART thumbnail: the glasses ended the transfer (packet ${packet.index}, count ${packet.total}); " +
                                "the next attempt starts at packet 0",
                        )
                        break
                    }
                    HeyCyanThumbnailAssembly.Outcome.FAILED -> {
                        PlatformLogger.w(
                            ASSISTANT_TAG,
                            "SMART thumbnail: unexpected packet ${packet.index} of ${packet.total} " +
                                "(${packet.data.size} bytes) while waiting for ${assembler.nextIndex}",
                        )
                        break
                    }
                }
            }
        }
        PlatformLogger.w(ASSISTANT_TAG, "SMART thumbnail: no whole picture after $THUMBNAIL_ATTEMPTS attempts (${elapsed()} ms)")
        return false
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

    /**
     * Leaves the glasses' AI voice mode before a photo. A refusal comes back at once, and the glasses then keep streaming
     * their microphone, which slows the photo to 11-12 s or stalls it (5 of 14 photo questions, 2026-12-11 17:20-17:29;
     * all 9 accepted releases gave a 5-7 s photo): asked again up to [AI_MODE_RELEASE_TRIES] times.
     */
    private suspend fun releaseAiModeForPhoto(bridge: VendorGlassesBridge) {
        for (attempt in 1..AI_MODE_RELEASE_TRIES) {
            val released = QcsdkAssistantHooks(bridge).releaseAiMode()
            delay(AI_MODE_RELEASE_SETTLE_MS)
            if (released) return
            PlatformLogger.w(ASSISTANT_TAG, "AI-mode release refused before a photo (try $attempt of $AI_MODE_RELEASE_TRIES)")
        }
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
                val hotspot = when (val start = enterTransferMode(bridge, CAMERA_BUTTON_TRANSFER_ATTEMPTS)) {
                    is HotspotStart.Ready -> start.hotspot
                    is HotspotStart.Stopped -> {
                        stepDone("not started by the glasses (${start.stage})")
                        return@withTimeout null
                    }
                }
                stepDone("on, hotspot ${hotspot.credentials.ssid} (${hotspot.source})")

                // Joined first: the glasses close a hotspot nobody joined after about 32 s.
                step = "hotspot join"
                val (joined, joinError) = joinTransferHotspot(bridge, hotspot) { }
                if (joinError != null) {
                    // Free-team builds have no Hotspot Configuration entitlement; also a declined prompt.
                    // Either way, later presses go straight to the AI photo until the app restarts.
                    hotspotJoinPossible = false
                    stepDone("refused by iOS ($joinError)")
                    return@withTimeout null
                }
                stepDone("accepted by iOS (${joined.credentials.ssid})")

                step = "glasses IP"
                val reportedIp = reportedGlassesIp(bridge)
                stepDone("reported ${reportedIp ?: "none"}, notified ${notifiedGlassesIp ?: "none"}")

                step = "glasses reachable"
                val ip = awaitReachableIp(pollDelayMs = 500L) { firstAnsweringIp(hotspotCandidates(reportedIp)) }
                useGlassesIp(joined, ip)
                stepDone("at $ip")

                step = "media list"
                val entries = mediaTransfer.listMedia(ip)
                val newestName = GlassesMediaList.newestImage(entries.map { it.name })
                val newest = entries.firstOrNull { it.name == newestName }
                if (newest == null) {
                    stepDone("lists no photo (${entries.size} files)")
                    return@withTimeout null
                }
                val photosListed = entries.count { GlassesMediaTypes.isImage(it.name) }
                stepDone("lists ${entries.size} files ($photosListed photos, glasses count $lastPhotoCount), newest photo ${newest.name}")

                step = "download of ${newest.name}"
                val bytes = mediaTransfer.downloadBytes(newest)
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

    /** The sync's card with only the reason it did not start. */
    private fun showSyncBlocked(reason: StringResource) {
        scope.launch {
            val text = getString(reason)
            val flow = getString(Res.string.i18n_ios_glasses_sync_flow_hotspot)
            host.updateDashboard {
                it.copy(transfer = GlassesTransferUiState(isVisible = true, flowLabel = flow, detail = text, isFinished = true))
            }
        }
    }

    /** The glasses asked for the assistant during a sync, which owns their connection and the phone's Wi-Fi. */
    private fun refuseDuringSync(what: String) {
        PlatformLogger.i(TAG, "$what during a media sync: not answered")
        scope.launch {
            val text = getString(Res.string.ios_heycyan_during_sync)
            host.updateDashboard { it.copy(agentLastError = text) }
        }
    }

    /**
     * Glasses set up as HeyCyan without HeyCyan's Bluetooth service ignore every command, so a sync can only time out
     * (Android: HeyCyanServiceCheck). Says so, offers the family they look like, and returns true. False when the
     * service is there or the services are not known yet.
     */
    private suspend fun explainMissingService(): Boolean {
        val missing = BleDeviceClassifier.missingHeyCyanService(bleManager.discoveredServiceUuids()) ?: return false
        val family = missing.family
        DiagnosticEvents.info(
            DiagnosticSubsystem.SYNC,
            "sync blocked: no HeyCyan service",
            mapOf("looks_like" to (family?.name ?: "unknown")),
        )
        val reason = getString(Res.string.ios_heycyan_service_reason)
        if (family == null) {
            AppDialogs.alert(
                title = getString(Res.string.ios_heycyan_service_unknown_title),
                message = reason + "\n\n" + getString(Res.string.ios_heycyan_service_unknown_message),
                confirm = AppDialogAction(getString(Res.string.ios_heycyan_ok)),
            )
            return true
        }
        val name = family.displayName()
        val switch = AppDialogs.confirm(
            title = getString(Res.string.ios_heycyan_service_title, name),
            message = reason + "\n\n" + getString(Res.string.ios_heycyan_service_switch_message, name),
            confirmLabel = getString(Res.string.ios_heycyan_service_switch, name),
            cancelLabel = getString(Res.string.ios_heycyan_not_now),
        )
        if (switch) host.switchFamily(family)
        return true
    }

    private fun startVendorSync() {
        val bridge = vendor ?: return
        if (syncJob?.isActive == true) return
        val lease = when {
            com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.isRunning -> return showSyncBlocked(Res.string.ios_heycyan_live_ai_running)
            questionPhotoWaiter != null || thumbnailFrames != null || IosGlassesVoiceStream.isCapturing -> null
            else -> GlassesSessionCoordinator.tryAcquireLease(GlassesSession.MEDIA_SYNC)
        } ?: return showSyncBlocked(Res.string.ios_heycyan_in_use)
        syncCardDismissJob?.cancel()
        var synced = false
        // What the support report says about this sync.
        var stage = "cancelled"
        DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "sync started", mapOf("flow" to "HOTSPOT", "aqc" to isAqcMode().toString()))
        // The camera button's own Wi-Fi fetch releases transfer mode and the hotspot before the sync takes them.
        val cameraButtonFetch = cameraButtonJob?.takeIf { it.isActive }?.also { job ->
            PlatformLogger.i(TAG, "Media sync started; cancelling the camera button's Wi-Fi photo fetch")
            job.cancel()
        }
        syncJob = scope.launch {
            cameraButtonFetch?.join()
            // iOS suspends the app soon after the screen locks, which would end the download.
            val application = UIApplication.sharedApplication
            val keptAwake = application.idleTimerDisabled
            fun detail(text: String, progress: Float? = null) = host.updateDashboard {
                it.copy(transfer = it.transfer.copy(isVisible = true, detail = text, progress = progress))
            }
            // iOS has no Wi-Fi Direct for apps: the phone joins the glasses' own hotspot (Android's Hotspot flow).
            val flow = getString(Res.string.i18n_ios_glasses_sync_flow_hotspot)
            host.updateDashboard { it.copy(agentLastError = "", transfer = GlassesTransferUiState(isVisible = true, flowLabel = flow)) }

            // Transfer mode is always left again (Android: HeyCyanHotspotSync's finally), also after a failure or Stop.
            var inTransferMode = false
            suspend fun leaveTransferMode() {
                if (!inTransferMode) return
                inTransferMode = false
                withContext(NonCancellable) { exitTransferMode(bridge) }
            }
            try {
                application.idleTimerDisabled = true
                activation.onUserAction()
                activation.syncBlockedBy()?.let { blocked ->
                    stage = "activation_${blocked.name.lowercase()}"
                    detail(activation.refusalMessage())
                    activation.explain(blocked)
                    return@launch
                }
                // Like the vendor app: nothing pending means no Wi-Fi at all. AQC firmware does not answer the question.
                if (!isAqcMode()) {
                    val pending = bridge.awaitMediaCounts()
                    DiagnosticEvents.info(
                        DiagnosticSubsystem.SYNC,
                        "pending media",
                        mapOf("counts" to (pending?.let { "${it.photos}/${it.videos}/${it.audio}" } ?: "no answer")),
                    )
                    if (pending != null && HeyCyanSyncChecks.nothingToSync(pending.photos, pending.videos, pending.audio)) {
                        stage = "nothing_new"
                        showMediaCounts(pending.photos, pending.videos, pending.audio)
                        detail(getString(Res.string.ios_heycyan_nothing_new), 1f)
                        synced = true
                        return@launch
                    }
                }
                detail(getString(Res.string.i18n_ios_glasses_sync_enabling_transfer))
                stage = "transfer_mode"
                inTransferMode = true
                val hotspot = when (val start = enterTransferMode(bridge, attempts = 1) { text -> detail(text) }) {
                    is HotspotStart.Ready -> start.hotspot
                    is HotspotStart.Stopped -> {
                        stage = start.stage
                        inTransferMode = transferControlSent
                        detail(start.message)
                        return@launch
                    }
                }
                stage = "join"

                // Joined first, within 30 s: the glasses close a hotspot nobody joined after about 32 s.
                detail(getString(Res.string.i18n_ios_glasses_sync_joining_hotspot, hotspot.credentials.ssid))
                val (joined, joinError) = joinTransferHotspot(bridge, hotspot) { text -> detail(text) }
                val credentials = joined.credentials
                detail(getString(Res.string.i18n_ios_glasses_sync_looking, credentials.ssid))
                val reportedIp = reportedGlassesIp(bridge)
                var ip: String?
                if (joinError == null) {
                    ip = withTimeoutOrNull(HOTSPOT_REACH_TIMEOUT_MS) {
                        awaitReachableIp(HOTSPOT_REACH_POLL_MS) { firstAnsweringIp(hotspotCandidates(reportedIp)) }
                    }
                } else {
                    PlatformLogger.w(TAG, "iOS did not join ${credentials.ssid}: $joinError")
                    // The phone may already be on it (joined by hand for an earlier sync).
                    ip = firstAnsweringIp(hotspotCandidates(reportedIp))
                    if (ip == null) {
                        // Free-account builds cannot join automatically; the user joins in Settings.
                        val password = credentials.passphrase.ifBlank { HEYCYAN_DEFAULT_HOTSPOT_PASSWORD }
                        val instructions = getString(
                            Res.string.i18n_ios_glasses_join_wifi_instructions,
                            credentials.ssid,
                            password,
                            HEYCYAN_DEFAULT_HOTSPOT_PASSWORD,
                        )
                        detail(instructions)
                        IosMediaPlatform.showCopyAlert(
                            title = getString(Res.string.i18n_ios_glasses_join_wifi_title),
                            message = instructions,
                            copyTitle = getString(Res.string.i18n_ios_glasses_copy_password),
                            copyValue = password,
                        )
                        ip = withTimeoutOrNull(IOS_MANUAL_JOIN_TIMEOUT_MS) {
                            awaitReachableIp(pollDelayMs = 3_000L) { firstReachableIp(hotspotCandidates(reportedIp)) }
                        }
                    }
                }
                if (ip == null) {
                    detail(
                        getString(
                            Res.string.i18n_ios_glasses_sync_unreachable,
                            hotspotCandidates(reportedIp).joinToString(),
                            credentials.ssid,
                        ),
                    )
                    return@launch
                }
                useGlassesIp(joined, ip)

                stage = "download"
                detail(getString(Res.string.i18n_ios_glasses_sync_reading_list))
                val downloadedTemplate = getString(Res.string.i18n_ios_glasses_sync_downloaded)
                val result = try {
                    mediaTransfer.sync(ip) { completed, total ->
                        detail(downloadedTemplate.fillResourceArgs(completed, total), if (total == 0) 1f else completed.toFloat() / total)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    PlatformLogger.w(TAG, "Media sync failed: ${error.message}", error)
                    val indexMissing = HeyCyanSyncChecks.isMediaIndexListError(error.message)
                    stage = if (indexMissing) "media_index" else "download_failed"
                    detail(
                        if (indexMissing) {
                            getString(Res.string.ios_heycyan_media_index)
                        } else {
                            error.message ?: getString(Res.string.i18n_ios_glasses_sync_failed)
                        },
                    )
                    return@launch
                }

                val newRecords = result.newRecords
                val newCounts = getString(
                    Res.string.i18n_ios_glasses_counts_label,
                    newRecords.count { r -> GlassesMediaTypes.isImage(r.filename) },
                    newRecords.count { r -> GlassesMediaTypes.isVideo(r.filename) },
                    newRecords.count { r -> GlassesMediaTypes.isAudio(r.filename) },
                )
                host.updateDashboard { it.copy(transfer = it.transfer.copy(countsLabel = newCounts)) }

                var savedToPhotos = 0
                newRecords.filter { GlassesMediaTypes.isImage(it.filename) || GlassesMediaTypes.isVideo(it.filename) }
                    .forEach { record ->
                        if (IosMediaPlatform.saveToPhotoLibrary(record.filePath, GlassesMediaTypes.isVideo(record.filename))) {
                            savedToPhotos++
                        }
                    }
                leaveTransferMode()
                // What could not be downloaded stays on the card under every result below.
                val leftOut = result.skipped.takeIf { it.isNotEmpty() }
                    ?.let { "\n" + getString(Res.string.i18n_ios_glasses_sync_left_out, it.joinToString()) }.orEmpty()
                result.stoppedBy?.let { reason ->
                    stage = "download_stopped"
                    detail(reason + leftOut)
                    return@launch
                }
                detail(getString(Res.string.i18n_ios_glasses_sync_complete_saved, newRecords.size, savedToPhotos) + leftOut, 1f)
                // With files left out the card stays until closed, so their names can be read.
                synced = result.skipped.isEmpty()
                stage = if (synced) "done" else "done_with_skipped_files"
            } finally {
                leaveTransferMode()
                application.idleTimerDisabled = keptAwake
            }
        }.also { job ->
            job.invokeOnCompletion { cause ->
                GlassesSessionCoordinator.release(lease)
                DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "sync ended", mapOf("stage" to stage, "success" to synced.toString()))
                settlePhotoCountAfterTransfer()
                onSyncEnded(cause, synced)
            }
        }
    }

    /**
     * A sync that ended by itself (not by Stop): its card keeps the result with Close in place of Stop sync, and a
     * successful one goes away after [SYNC_RESULT_VISIBLE_MS]; a failure stays until closed, so its reason can be read.
     */
    private fun onSyncEnded(cause: Throwable?, succeeded: Boolean) {
        if (cause != null) return
        host.updateDashboard { state ->
            if (state.transfer.isVisible) state.copy(transfer = state.transfer.copy(isFinished = true)) else state
        }
        if (!succeeded) return
        syncCardDismissJob?.cancel()
        syncCardDismissJob = scope.launch {
            delay(SYNC_RESULT_VISIBLE_MS)
            host.updateDashboard { state ->
                if (state.transfer.isFinished) state.copy(transfer = GlassesTransferUiState()) else state
            }
        }
    }

    // ── Wi-Fi transfer steps shared by the media sync and the camera button's photo ──

    /**
     * Puts the glasses in transfer mode and returns their hotspot (Android 2.6.0 HeyCyanHotspotSync), or why there is
     * none: busy, not activated, or no answer. QCSDK's openWifi first ([attempts] tries), except for glasses in AQC mode,
     * whose firmware never acknowledges HeyCyan's 3-byte transfer command, and C11M10A, whose hotspot must be asked for
     * 2.4 GHz from the start (many iPhones do not find its 5 GHz one in time). Then the 4-byte hotspot control
     * ([IosHeyCyanHotspotStarter]).
     */
    private suspend fun enterTransferMode(
        bridge: VendorGlassesBridge,
        attempts: Int,
        onDetail: (String) -> Unit = {},
    ): HotspotStart {
        notifiedGlassesIp = null
        transferControlSent = false
        val fiveGhz = isFiveGhzHotspotFirmware()
        if (isAqcMode() || fiveGhz) {
            PlatformLogger.i(TAG, "Transfer mode with the hotspot control (AQC=${isAqcMode()}, 5 GHz firmware=$fiveGhz)")
            if (fiveGhz) onDetail(getString(Res.string.i18n_ios_glasses_sync_asking_24ghz))
        } else {
            for (attempt in 1..attempts) {
                val watch = hotspotStarter.watch(HeyCyanControlReply.TRANSFER)
                bridge.awaitOpenWifi(VendorGlassesMode.TRANSFER)?.let { return HotspotStart.Ready(TransferHotspot(it, "QCSDK")) }
                // Refused or busy: the control below would get the same answer, and handles an activation.
                watch.busyWork?.let {
                    return HotspotStart.Stopped(IosHeyCyanHotspotStarter.STAGE_BUSY, IosHeyCyanHotspotStarter.busyMessage(it))
                }
                if (watch.transferReply == TransferReply.REFUSED) break
                if (attempt < attempts) {
                    PlatformLogger.w(TAG, "Transfer mode refused (attempt $attempt of $attempts); retrying")
                    delay(1_500L)
                }
            }
            PlatformLogger.w(TAG, "QCSDK transfer mode failed; asking for the hotspot with the control 02 01 04 02")
        }
        val command = if (fiveGhz) AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT_24GHZ else AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT
        return startHotspotByControl(bridge, command, previous = null, onDetail = onDetail)
    }

    private fun isFiveGhzHotspotFirmware(): Boolean =
        HeyCyanHotspotPlan.isFiveGhzHotspotFirmware(firmwareVersion, wifiFirmwareVersion)

    private suspend fun startHotspotByControl(
        bridge: VendorGlassesBridge,
        command: ByteArray,
        previous: TransferHotspot?,
        onDetail: (String) -> Unit,
    ): HotspotStart {
        // Set first: a cancelled start is left again too.
        transferControlSent = true
        return hotspotStarter.start(
            bridge = bridge,
            workType = HeyCyanControlReply.TRANSFER,
            command = command,
            previous = previous,
            onActivating = { onDetail(getString(Res.string.ios_heycyan_activating)) },
        ).also { start ->
            // Glasses that refuse this command refuse the exit command too; it would only start the activation again.
            if (start is HotspotStart.Stopped && start.stage == IosHeyCyanHotspotStarter.STAGE_REFUSED) transferControlSent = false
        }
    }

    /**
     * Asks iOS to join [hotspot] within [HOTSPOT_JOIN_BUDGET_MS]. On C11M10A firmware, asked for 2.4 GHz first, a
     * failed join asks the glasses once for their default band and joins again (Android: HeyCyanHotspotSync). Returns
     * the hotspot joined (or last tried) and null, or iOS's error.
     */
    private suspend fun joinTransferHotspot(
        bridge: VendorGlassesBridge,
        hotspot: TransferHotspot,
        onDetail: (String) -> Unit,
    ): Pair<TransferHotspot, String?> {
        val firstError = joinWithinBudget(hotspot.credentials) ?: return hotspot to null
        if (!isFiveGhzHotspotFirmware()) return hotspot to firstError
        PlatformLogger.w(TAG, "2.4 GHz hotspot join failed ($firstError); asking the glasses for their default band")
        DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "hotspot default-band retry", mapOf("reason" to firstError))
        onDetail(getString(Res.string.ios_heycyan_default_band))
        bridge.awaitGlassesControl(AqcHotspotProtocol.EXIT_TRANSFER_MODE)
        delay(HOTSPOT_RESTART_DELAY_MS)
        val retry = when (val start = startHotspotByControl(bridge, AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT, previous = hotspot, onDetail)) {
            is HotspotStart.Ready -> start.hotspot
            is HotspotStart.Stopped -> return hotspot to start.message
        }
        onDetail(getString(Res.string.i18n_ios_glasses_sync_joining_hotspot, retry.credentials.ssid))
        return retry to joinWithinBudget(retry.credentials)
    }

    /** Null when iOS joined [credentials] within [HOTSPOT_JOIN_BUDGET_MS], else why not. */
    private suspend fun joinWithinBudget(credentials: VendorWifiCredentials): String? {
        class Joined(val error: String?)
        val joined = withTimeoutOrNull(HOTSPOT_JOIN_BUDGET_MS) {
            Joined(wifiP2pManager.requestHotspotJoin(credentials.ssid, credentials.passphrase))
        }
        return if (joined == null) "iOS did not join within ${HOTSPOT_JOIN_BUDGET_MS / 1_000} s" else joined.error
    }

    /**
     * The address the glasses report once the phone joined (Android waits [GLASSES_IP_WAIT_MS] for the BLE-reported
     * one): QCSDK's answer, polled until a type-8 device notify ([notifiedGlassesIp]) or the wait ends. Null when QCSDK
     * reported none; [hotspotCandidates] still has the notified address, the common gateways and the guessed one.
     */
    private suspend fun reportedGlassesIp(bridge: VendorGlassesBridge): String? {
        val deadline = platformElapsedRealtimeMillis() + GLASSES_IP_WAIT_MS
        while (notifiedGlassesIp == null) {
            val left = deadline - platformElapsedRealtimeMillis()
            if (left <= 0L) break
            withTimeoutOrNull(left) { bridge.awaitWifiIp() }?.let { reported ->
                PlatformLogger.i(TAG, "QCSDK reports the glasses at $reported")
                return reported
            }
            delay(minOf(1_000L, (deadline - platformElapsedRealtimeMillis()).coerceAtLeast(0L)))
        }
        return null
    }

    /** [HeyCyanHotspotPlan.ipCandidates] with the latest notified address and the phone's Wi-Fi address right now. */
    private fun hotspotCandidates(reportedIp: String?): List<String> {
        val wifi = IosNetworkInterfaces.wifiIpv4()
        return HeyCyanHotspotPlan.ipCandidates(
            qcsdkIp = reportedIp,
            notifiedIp = notifiedGlassesIp,
            guessedGateway = HeyCyanHotspotPlan.gatewayGuess(wifi?.address, wifi?.netmask),
        )
    }

    /** Polls [probe] until it finds the glasses; callers bound it with a timeout. */
    private suspend fun awaitReachableIp(pollDelayMs: Long, probe: suspend () -> String?): String {
        while (true) {
            probe()?.let { return it }
            delay(pollDelayMs)
        }
    }

    private fun useGlassesIp(hotspot: TransferHotspot, ip: String) {
        PlatformLogger.i(
            "IosGlassesSync",
            "Transfer hotspot ${hotspot.credentials.ssid} (${hotspot.source}, password ${hotspot.credentials.passphrase.length} chars), glasses at $ip",
        )
        IosTransferModeConfiguration.configurePreparedHotspot(hotspot.credentials.ssid, hotspot.credentials.passphrase, ip)
        wifiP2pManager.setGlassesIpAddress(ip)
        wifiP2pManager.markConnected()
    }

    /**
     * Leaves transfer mode so the glasses can capture again (the official app does after downloads): QCSDK's
     * TRANSFER_STOP when QCSDK started it, the raw `02 01 09` when the hotspot control did (or QCSDK does not accept
     * the stop). Then iOS leaves the hotspot.
     */
    private suspend fun exitTransferMode(bridge: VendorGlassesBridge) {
        val viaControl = transferControlSent
        transferControlSent = false
        if (viaControl || !bridge.awaitModeAccepted(VendorGlassesMode.TRANSFER_STOP)) {
            val written = bridge.awaitGlassesControl(AqcHotspotProtocol.EXIT_TRANSFER_MODE)
            PlatformLogger.i(
                TAG,
                "Transfer mode exit 02 01 09 ${if (written) "sent" else "not written"}" +
                    if (viaControl) "" else " (QCSDK did not accept TRANSFER_STOP)",
            )
        }
        wifiP2pManager.disconnect()
    }

    private fun resetVendorState() {
        cameraButtonJob?.cancel()
        firmwareVersion = null
        wifiFirmwareVersion = null
        bleVersions = null
        activation.onDisconnected()
        IosGlassesGuide.onDisconnected()
        host.onVendorDisconnected()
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
            activation.onUserAction()
            val refusals = VendorCommandRefusals.count
            if (bridge.awaitModeAccepted(mode)) {
                onAccepted()
                host.updateDashboard { it.copy(agentLastError = "") }
            } else if (VendorCommandRefusals.count != refusals) {
                PlatformLogger.w(TAG, "$label: refused, the glasses are not activated")
                val refused = getString(Res.string.ios_heycyan_command_refused)
                host.updateDashboard { it.copy(agentLastError = refused) }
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

    private suspend fun showMediaCounts(photos: Int, videos: Int, audio: Int) {
        lastPhotoCount = photos
        val countsLabel = getString(Res.string.i18n_ios_glasses_counts_label, photos, videos, audio)
        host.updateDashboard {
            it.copy(
                storageLabel = "$photos photos / $videos videos / $audio audio",
                mediaCounts = com.fersaiyan.cyanbridge.shared.glasses.GlassesMediaCounts(photos, videos, audio),
                transfer = it.transfer.copy(countsLabel = countsLabel),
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
        syncCardDismissJob?.cancel()
        var synced = false
        syncJob = scope.launch {
            val preparing = getString(Res.string.i18n_ios_glasses_sync_preparing)
            val flow = getString(Res.string.i18n_ios_glasses_sync_flow_hotspot)
            host.updateDashboard {
                it.copy(
                    transfer = GlassesTransferUiState(
                        isVisible = true,
                        flowLabel = flow,
                        detail = preparing,
                    ),
                    agentLastError = "",
                )
            }
            /** Shows [text] as the transfer card's detail line. */
            fun detail(text: String) = host.updateDashboard { it.copy(transfer = it.transfer.copy(detail = text)) }

            if (!host.isBleConnected) {
                detail(getString(Res.string.i18n_ios_glasses_sync_connect_bluetooth_first))
                return@launch
            }

            if (!bleManager.awaitCommandReady()) {
                detail(getString(Res.string.i18n_ios_glasses_sync_command_not_ready))
                return@launch
            }

            var hotspotCredentials = IosTransferModeConfiguration.current()
            if (hotspotCredentials?.transferModePrepared == true) {
                detail(getString(Res.string.i18n_ios_glasses_sync_host_prepared))
            } else {
                detail(getString(Res.string.i18n_ios_glasses_sync_requesting_transfer))
                runCatching { bleManager.sendCommand(IOS_TRANSFER_MODE_COMMAND) }
                .onFailure { error ->
                    detail(error.message ?: getString(Res.string.i18n_ios_glasses_sync_transfer_unavailable))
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
                detail(getString(Res.string.i18n_ios_glasses_sync_waiting_credentials))
                hotspotCredentials = IosTransferModeConfiguration.awaitCredentials(IOS_HOST_CREDENTIAL_TIMEOUT_MS)
            }

            hotspotCredentials?.deviceIp?.let(wifiP2pManager::setGlassesIpAddress)
            ip = wifiP2pManager.glassesIpAddress.value ?: ip
            val credentials = hotspotCredentials
            if (credentials != null) {
                detail(getString(Res.string.i18n_ios_glasses_sync_waiting_wifi_ready))
                ip = awaitGlassesIp(ip)
                if (ip == null) {
                    detail(getString(Res.string.i18n_ios_glasses_sync_no_wifi_ip))
                    return@launch
                }

                detail(getString(Res.string.i18n_ios_glasses_sync_joining_hotspot, credentials.ssid))
                runCatching {
                    wifiP2pManager.connectToHotspot(credentials.ssid, credentials.passphrase)
                }.onFailure { error ->
                    detail(error.message ?: getString(Res.string.i18n_ios_glasses_sync_join_failed))
                    return@launch
                }
            } else if (!wifiP2pManager.isConnected() && ip == null && !hasCurrentWifi) {
                detail(getString(Res.string.i18n_ios_glasses_sync_no_credentials))
                return@launch
            } else {
                detail(getString(Res.string.i18n_ios_glasses_sync_using_current_wifi))
            }

            if (!wifiP2pManager.bindToP2pNetwork()) {
                detail(getString(Res.string.i18n_ios_glasses_sync_wifi_changed))
                return@launch
            }

            ip = awaitGlassesIp(ip)
            if (ip == null) {
                detail(getString(Res.string.i18n_ios_glasses_sync_waiting_ip))
                return@launch
            }

            detail(getString(Res.string.i18n_ios_glasses_sync_downloading_config))
            val downloadedTemplate = getString(Res.string.i18n_ios_glasses_sync_downloaded)
            val completeText = getString(Res.string.i18n_ios_glasses_sync_complete)
            val failedText = getString(Res.string.i18n_ios_glasses_sync_failed)
            runCatching {
                mediaTransfer.sync(ip) { completed, total ->
                    host.updateDashboard {
                        it.copy(
                            transfer = it.transfer.copy(
                                isVisible = true,
                                detail = downloadedTemplate.fillResourceArgs(completed, total),
                                progress = if (total == 0) 1f else completed.toFloat() / total,
                            ),
                        )
                    }
                }
            }.onSuccess { result ->
                synced = result.stoppedBy == null && result.skipped.isEmpty()
                val leftOut = result.skipped.takeIf { it.isNotEmpty() }
                    ?.let { "\n" + getString(Res.string.i18n_ios_glasses_sync_left_out, it.joinToString()) }.orEmpty()
                val text =(result.stoppedBy ?: completeText) + leftOut
                host.updateDashboard { it.copy(transfer = it.transfer.copy(detail = text, progress = if (result.stoppedBy == null) 1f else null)) }
            }.onFailure { error ->
                host.updateDashboard { it.copy(transfer = it.transfer.copy(detail = error.message ?: failedText)) }
            }
        }.also { job -> job.invokeOnCompletion { cause -> onSyncEnded(cause, synced) } }
    }

    private suspend fun awaitGlassesIp(existingIp: String?): String? {
        existingIp?.takeIf { it.isNotBlank() }?.let { return it }
        return withTimeoutOrNull(IOS_TRANSFER_IP_TIMEOUT_MS) {
            wifiP2pManager.glassesIpAddress.filterNotNull().first()
        }
    }

    private fun stopMediaSync() {
        syncCardDismissJob?.cancel()
        syncCardDismissJob = null
        if (syncJob?.isActive != true) {
            // Close on a finished sync's card: transfer mode and the hotspot were already left.
            syncJob = null
            host.updateDashboard { it.copy(transfer = GlassesTransferUiState()) }
            return
        }
        // The job itself leaves transfer mode and the hotspot, and only then gives the glasses free.
        syncJob?.cancel()
        scope.launch {
            val stopped = getString(Res.string.i18n_ios_glasses_sync_stopped)
            host.updateDashboard { it.copy(transfer = GlassesTransferUiState(detail = stopped)) }
        }
    }

    private fun sendGlassesCommand(label: String, command: ByteArray) {
        scope.launch {
            runCatching { bleManager.sendCommand(command) }
                .onFailure { error ->
                    host.updateDashboard { it.copy(agentLastError = "$label failed: ${error.message ?: "BLE command error"}") }
                }
        }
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
