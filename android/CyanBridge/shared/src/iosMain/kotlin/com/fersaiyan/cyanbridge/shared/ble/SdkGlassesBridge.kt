package com.fersaiyan.cyanbridge.shared.ble

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSData
import kotlin.coroutines.resume

/**
 * A glasses vendor SDK that only exists in Swift (MoYoung CRPSmartGlasses, Meta Wearables DAT,
 * Mentra Bluetooth SDK). Unlike [VendorGlassesBridge] (QCSDK), these SDKs scan and connect on
 * their own, so the Kotlin side passes the identifier picked in the shared pairing screen.
 *
 * Device-specific operations go through [perform] with an action key (see [SdkGlassesActions]),
 * which keeps the Objective-C surface small for all three SDKs.
 */
interface SdkGlassesBridge {
    /** [DeviceClass] name this bridge drives. */
    val deviceClassName: String

    fun setListener(listener: SdkGlassesListener?)

    /**
     * Connects to the glasses with this identifier (empty: the first glasses the SDK finds).
     * On success the message is the identifier to reconnect with next time.
     */
    fun connect(identifier: String, name: String, completion: SdkResultCallback)
    fun disconnect()
    fun requestBattery()
    fun requestMediaCounts()

    /** Takes a photo for the assistant and returns its JPEG bytes (null when it failed). */
    fun captureAiPhoto(completion: SdkPhotoCallback)

    /** Runs a device-specific action; [SdkTextCallback] carries a status or error text. */
    fun perform(action: String, argument: String, completion: SdkTextCallback)
}

/** Events the SDKs push on their own; called on the main thread. */
interface SdkGlassesListener {
    /** [state]: one of the [SdkConnectionState] values. */
    fun onConnectionChanged(state: Int, label: String)
    fun onBattery(level: Int, charging: Boolean)
    fun onMediaCounts(photos: Int, videos: Int, audio: Int)

    /** A photo the glasses took on their own (AI button, capture gesture). */
    fun onAiImage(data: NSData)

    /** A hardware button or gesture, e.g. "press", "long_press". */
    fun onButton(gesture: String)

    /** MoYoung: 40-byte Opus packets of the glasses' microphone, after [SdkGlassesActions.START_MICROPHONE]. */
    fun onMicrophoneAudio(data: NSData)

    /** A status value for the dashboard, keyed by [SdkGlassesStatus]. */
    fun onStatus(key: String, value: String)
}

fun interface SdkResultCallback {
    fun onResult(success: Boolean, message: String)
}

fun interface SdkPhotoCallback {
    fun onResult(data: NSData?, message: String)
}

fun interface SdkTextCallback {
    fun onResult(success: Boolean, value: String)
}

object SdkConnectionState {
    const val DISCONNECTED = 0
    const val CONNECTING = 1
    const val CONNECTED = 2
}

/** Keys for [SdkGlassesBridge.perform]. */
object SdkGlassesActions {
    const val CAPTURE_PHOTO = "capture_photo"
    const val SYNC_TIME = "sync_time"
    const val VERSION = "version"

    /** MoYoung: enter file-sync mode; the value is the glasses' media base URL. */
    const val START_FILE_SYNC = "start_file_sync"
    const val STOP_FILE_SYNC = "stop_file_sync"

    /** MoYoung: live video with the Wi-Fi name and password in the argument (two lines); the value is its RTSP address. */
    const val START_LIVE_VIDEO = "start_live_video"
    const val STOP_LIVE_VIDEO = "stop_live_video"

    /** MoYoung: the glasses' microphone, which arrives in [SdkGlassesListener.onMicrophoneAudio]. */
    const val START_MICROPHONE = "start_microphone"
    const val STOP_MICROPHONE = "stop_microphone"

    /** MoYoung: ends the glasses' own assistant after [SdkGlassesStatus.ASSISTANT_SPEECH]. */
    const val EXIT_ASSISTANT = "exit_assistant"

    /** MoYoung: the identifier of the connected glasses, as [SdkGlassesBridge.connect] answers it. */
    const val GLASSES_IDENTIFIER = "glasses_identifier"

    /** MoYoung: the battery level now, 0 to 100. */
    const val BATTERY = "battery"

    /** MoYoung: the glasses' Bluetooth address, which only their adverts carry. */
    const val BLUETOOTH_ADDRESS = "bluetooth_address"

    /**
     * MoYoung: the update of the camera chip over the glasses' hotspot, with the Wi-Fi name and password in the argument
     * (two lines); send tells them the file's address and size (two lines). Everything the glasses say about it arrives as
     * [SdkGlassesStatus.CAMERA_FIRMWARE].
     */
    const val START_FIRMWARE_WIFI = "start_firmware_wifi"
    const val SEND_CAMERA_FIRMWARE = "send_camera_firmware"
    const val STOP_FIRMWARE_WIFI = "stop_firmware_wifi"

    /** Meta: registration with the Meta AI app (opens it). */
    const val META_REGISTER = "meta_register"
    const val META_UNREGISTER = "meta_unregister"
    const val META_OPEN_META_AI = "meta_open_meta_ai"
    const val META_DIAGNOSTICS = "meta_diagnostics"

    /**
     * Meta: keep the camera video open for Gemini Live; while it runs, [SdkGlassesBridge.captureAiPhoto] answers with
     * its latest frame (Android GeminiLiveVisionController.startMetaLiveFrames). Stop closes it.
     */
    const val META_LIVE_VIDEO_START = "meta_live_video_start"
    const val META_LIVE_VIDEO_STOP = "meta_live_video_stop"

    /** Meta: Meta AI's firmware or glasses-app update page, whichever the glasses asked for (Android openGlassesUpdate). */
    const val META_OPEN_UPDATE = "meta_open_update"

    /**
     * Ray-Ban Display: opens the display in the device session, and closes it. Whether it can be drawn on arrives as
     * [SdkGlassesStatus.META_DISPLAY_ACTIVE]. A view is a MetaDisplayView as JSON and replaces the whole screen;
     * [CLEAR_DISPLAY] empties it.
     */
    const val META_DISPLAY_START = "meta_display_start"
    const val META_DISPLAY_STOP = "meta_display_stop"
    const val META_DISPLAY_VIEW = "meta_display_view"

    /** Mentra display glasses: show the argument (one wrapped screen) / clear the display. */
    const val DISPLAY_TEXT = "display_text"
    const val CLEAR_DISPLAY = "clear_display"

    /** Mentra Live: a photo that stays in the glasses' gallery. */
    const val SAVE_PHOTO = "save_photo"

    /**
     * A video that stays on the glasses. Mentra Live: start answers with the id that stop takes as its argument.
     * MoYoung: a refusal fails; what runs arrives as [SdkGlassesStatus.VIDEO_RECORDING].
     */
    const val START_VIDEO = "start_video"
    const val STOP_VIDEO = "stop_video"

    /** MoYoung: an audio recording that stays on the glasses; what runs arrives as [SdkGlassesStatus.AUDIO_RECORDING]. */
    const val START_AUDIO = "start_audio"
    const val STOP_AUDIO = "stop_audio"

    /** MoYoung: "true" or "false"; the glasses' answer arrives as [SdkGlassesStatus.WEARING_DETECTION]. */
    const val SET_WEARING_DETECTION = "set_wearing_detection"

    /** Mentra Live: "photos videos" in the glasses' gallery. MoYoung: how many files the glasses list. */
    const val MEDIA_COUNT = "media_count"

    /** Mentra Live: the media volume, 0 to 15. */
    const val VOLUME = "volume"

    /** Mentra Live: the glasses' Wi-Fi for the gallery; on answers four lines: name, password, address, "1" if it was off. */
    const val HOTSPOT_ON = "hotspot_on"
    const val HOTSPOT_OFF = "hotspot_off"

    /** Mentra Live: the glasses' own address on the Wi-Fi network they are in, or nothing. */
    const val WIFI_ADDRESS = "wifi_address"

    /** Mentra Live: publish the camera, without sound, to the RTMP address in the argument; stop ends it. */
    const val START_STREAM = "start_stream"
    const val STOP_STREAM = "stop_stream"
}

/** Keys for [SdkGlassesListener.onStatus]. */
object SdkGlassesStatus {
    /** MoYoung: "true" while the glasses record a video. */
    const val VIDEO_RECORDING = "video_recording"

    /** MoYoung: "true" while the glasses record audio. */
    const val AUDIO_RECORDING = "audio_recording"

    /** MoYoung: "true" when the wear sensor is on. */
    const val WEARING_DETECTION = "wearing_detection"

    /** MoYoung: the wake word or the AI button started the glasses' own assistant, or it sent more speech. */
    const val ASSISTANT_SPEECH = "assistant_speech"

    /** MoYoung: what the glasses say during an update of their camera chip, in the words of MoyoungCameraEvent.parse. */
    const val CAMERA_FIRMWARE = "camera_firmware"

    const val META_REGISTRATION = "meta_registration"
    const val META_DEVICE_NAME = "meta_device_name"
    const val META_DEVICE_COUNT = "meta_device_count"
    const val META_AI_INSTALLED = "meta_ai_installed"
    const val META_DISPLAY_CAPABLE = "meta_display_capable"

    /** "true" while the display takes views. */
    const val META_DISPLAY_ACTIVE = "meta_display_active"

    /** The id of the MetaDisplayButton the wearer pressed. */
    const val META_DISPLAY_PRESS = "meta_display_press"

    /** "true" when Info.plist carries a registered MetaAppID (not "0"); gates the email invite path. */
    const val META_APP_ID_CONFIGURED = "meta_app_id_configured"
    const val ERROR = "error"
}

/** The Swift host registers the SDK bridges it was built with before the Compose controller starts. */
object SdkGlassesRegistry {
    private val bridges = mutableMapOf<String, SdkGlassesBridge>()

    fun register(bridge: SdkGlassesBridge) {
        bridges[bridge.deviceClassName] = bridge
    }

    fun bridgeFor(deviceClass: DeviceClass): SdkGlassesBridge? = bridges[deviceClass.name]

    fun isAvailable(deviceClass: DeviceClass): Boolean = deviceClass.name in bridges
}

private const val SDK_CONNECT_TIMEOUT_MS = 30_000L
private const val SDK_PHOTO_TIMEOUT_MS = 90_000L
private const val SDK_ACTION_TIMEOUT_MS = 60_000L

/** Succeeds with the SDK's identifier for the connected glasses (saved to reconnect later). */
suspend fun SdkGlassesBridge.awaitConnect(identifier: String, name: String): Result<String> =
    withTimeoutOrNull(SDK_CONNECT_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            connect(identifier, name) { success, message ->
                if (continuation.isActive) {
                    continuation.resume(if (success) Result.success(message) else Result.failure(IllegalStateException(message)))
                }
            }
        }
    } ?: Result.failure(IllegalStateException("The glasses did not connect within ${SDK_CONNECT_TIMEOUT_MS / 1000}s"))

suspend fun SdkGlassesBridge.awaitAiPhoto(): Result<NSData> =
    withTimeoutOrNull(SDK_PHOTO_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            captureAiPhoto { data, message ->
                if (continuation.isActive) {
                    continuation.resume(data?.let { Result.success(it) } ?: Result.failure(IllegalStateException(message)))
                }
            }
        }
    } ?: Result.failure(IllegalStateException("The glasses photo did not arrive"))

suspend fun SdkGlassesBridge.awaitPerform(action: String, argument: String = ""): Result<String> =
    withTimeoutOrNull(SDK_ACTION_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            perform(action, argument) { success, value ->
                if (continuation.isActive) {
                    continuation.resume(if (success) Result.success(value) else Result.failure(IllegalStateException(value)))
                }
            }
        }
    } ?: Result.failure(IllegalStateException("The glasses did not answer ($action)"))
