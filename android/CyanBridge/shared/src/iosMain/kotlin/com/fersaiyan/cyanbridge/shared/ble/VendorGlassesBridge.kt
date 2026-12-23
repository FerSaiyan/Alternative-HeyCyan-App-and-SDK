package com.fersaiyan.cyanbridge.shared.ble

import com.fersaiyan.cyanbridge.shared.devices.UnitMac
import com.fersaiyan.cyanbridge.shared.platform.toNSData
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import platform.CoreBluetooth.CBPeripheral
import platform.Foundation.NSData
import kotlin.coroutines.resume

/**
 * Vendor SDK operations for HeyCyan glasses, implemented in Swift by the iOS host
 * with QCSDK.framework (the iOS counterpart of Android's glasses_sdk AAR).
 *
 * QCSDK owns the peripheral after [attach], so the generic CoreBluetooth path in
 * [IosBleManager] stays out of the way while a vendor session is active.
 */
interface VendorGlassesBridge {
    /** 128-bit or 16-bit service UUIDs the vendor glasses advertise. */
    val serviceUuids: List<String>

    fun attach(peripheral: CBPeripheral, completion: VendorResultCallback)
    fun detach(peripheral: CBPeripheral)
    fun setEventListener(listener: VendorGlassesEventListener?)

    fun setDeviceMode(mode: Int, completion: VendorModeCallback)
    fun requestBattery(completion: VendorBatteryCallback)
    fun requestVersion(completion: VendorVersionCallback)
    fun requestMediaCounts(completion: VendorMediaCountsCallback)
    fun syncTime(completion: VendorResultCallback)

    /** Turns the glasses' Classic Bluetooth (calls, media) on, so the iPhone can see and pair it. */
    fun openClassicBluetooth(completion: VendorResultCallback)

    /** Puts the glasses in a Wi-Fi mode and returns the hotspot SSID and passphrase. */
    fun openWifi(mode: Int, completion: VendorWifiCallback)
    fun requestWifiIp(completion: VendorTextCallback)

    /** The glasses' classic Bluetooth address as the vendor SDK reports it (not the peripheral identifier). */
    fun requestClassicMac(completion: VendorTextCallback)
    fun requestVolume(completion: VendorVolumeCallback)
    fun requestWearingDetection(completion: VendorToggleCallback)
    fun setWearingDetection(enabled: Boolean, completion: VendorResultCallback)
    fun requestVideoSettings(completion: VendorRecordingSettingsCallback)
    fun setVideoSettings(angle: Int, durationSeconds: Int, completion: VendorResultCallback)
    fun requestAudioSettings(completion: VendorRecordingSettingsCallback)
    fun setAudioSettings(angle: Int, durationSeconds: Int, completion: VendorResultCallback)

    /** Turns the glasses' onboard "Hey Cyan" detector on or off (Android: aiVoiceWake). */
    fun setVoiceWakeup(enabled: Boolean, completion: VendorResultCallback)

    /**
     * Raw glasses command (Android LargeDataHandler.glassesControl), e.g. AI-photo quality, the hotspot transfer mode
     * `02 01 04 02` and its exit `02 01 09`. The result only says the frame was written; replies arrive as
     * [VendorGlassesEventListener.onSerialFrame].
     */
    fun sendGlassesControl(payload: NSData, completion: VendorResultCallback)

    /**
     * Writes a complete serial frame `[0xBC, cmd, len LE16, crc LE16, payload]`, cut to the link's write size. The
     * result only says it was written; the reply arrives as [VendorGlassesEventListener.onSerialFrame].
     */
    fun sendSerialFrame(frame: NSData, completion: VendorResultCallback)

    /** Thumbnail of the photo at [pocket] (QCSDK getThumbnail); empty data on failure. */
    fun requestThumbnail(pocket: Int, completion: VendorThumbnailCallback)

    /**
     * The AI thumbnail downloaded by the app, as Android does (LargeDataHandler.syncPictureThumbnails), not by QCSDK's
     * AI-photo mode: while [active], the glasses' 0xFD frames go to [VendorGlassesEventListener.onThumbnailFrame]
     * instead of QCSDK.
     */
    fun setThumbnailCapture(active: Boolean)

    /** Asks the glasses for packet [index] of the AI thumbnail (big-data 0xFD, payload [01, index LE16]). */
    fun requestThumbnailPacket(index: Int, completion: VendorResultCallback)

    /** Drives the glasses' AI speaking/thinking indicator (QGAISpeakMode raw values). */
    fun setAiSpeakMode(mode: Int, completion: VendorResultCallback)

    /**
     * The glasses' microphone over Bluetooth data (QC speech-recognition mode 7, as Android's HeyCyanMicCapture):
     * Opus on big-data 0x59, decoded by the host and delivered to [VendorGlassesEventListener.onVoicePcm], with the
     * voice heartbeat every 3 s. Unlike the phone microphone it also works with the screen off.
     */
    fun startVoiceStream(completion: VendorResultCallback)

    /** Closes the stream (mode 11) and stops the heartbeat. */
    fun stopVoiceStream(completion: VendorResultCallback)

    /**
     * Decodes the stream the glasses opened by themselves (their "Hey Cyan" AI voice mode is the same mode 7) without
     * changing their mode: no second beep. [stopVoiceStream] still closes it.
     */
    fun listenVoiceStream(completion: VendorResultCallback)

    // QCSDK's documented Bluetooth firmware update, one call each (switchToDFU, initDFUFirmwareType, sendFilePacketData,
    // checkMyFirmware, finishDFU). Only HeyCyanBluetoothUpdate decides their order.

    fun dfuStart(completion: VendorDfuCallback)
    fun dfuDescribeImage(size: Int, checksum: Int, crc16: Int, completion: VendorDfuCallback)

    /** [number] counts from 1; [block] has at most 1024 bytes. */
    fun dfuSendBlock(number: Int, block: NSData, completion: VendorDfuCallback)
    fun dfuVerify(completion: VendorDfuCallback)
    fun dfuActivate(completion: VendorDfuCallback)

    /** Tells the glasses to fetch and write the Wi-Fi chip's image at [url] (QCSDK sendOTAFileLink); only HeyCyanWifiUpdate. */
    fun sendFirmwareLink(url: String, completion: VendorResultCallback)
}

/** [problem] null: the glasses accepted the step; otherwise what QCSDK reported (a refusal or no answer in time). */
fun interface VendorDfuCallback {
    fun onResult(problem: String?)
}

fun interface VendorThumbnailCallback {
    fun onResult(success: Boolean, data: NSData?, width: Int, height: Int)
}

fun interface VendorResultCallback {
    fun onResult(success: Boolean)
}

/** [currentMode] is the device's mode when the request is rejected. */
fun interface VendorModeCallback {
    fun onResult(success: Boolean, currentMode: Int)
}

fun interface VendorBatteryCallback {
    fun onResult(success: Boolean, level: Int, charging: Boolean)
}

fun interface VendorVersionCallback {
    fun onResult(
        success: Boolean,
        hardware: String,
        firmware: String,
        wifiHardware: String,
        wifiFirmware: String,
    )
}

fun interface VendorMediaCountsCallback {
    fun onResult(success: Boolean, photos: Int, videos: Int, audio: Int)
}

fun interface VendorWifiCallback {
    fun onResult(success: Boolean, ssid: String, passphrase: String, currentMode: Int)
}

fun interface VendorTextCallback {
    fun onResult(success: Boolean, value: String)
}

fun interface VendorToggleCallback {
    fun onResult(success: Boolean, enabled: Boolean)
}

fun interface VendorRecordingSettingsCallback {
    fun onResult(success: Boolean, angle: Int, durationSeconds: Int)
}

/** Current/max levels per QCVolumeInfoModel mode (music, call, system). */
fun interface VendorVolumeCallback {
    fun onResult(
        success: Boolean,
        musicCurrent: Int,
        musicMax: Int,
        callCurrent: Int,
        callMax: Int,
        systemCurrent: Int,
        systemMax: Int,
    )
}

/** Unsolicited updates pushed by the glasses through QCSDKManagerDelegate. */
interface VendorGlassesEventListener {
    fun onBatteryChanged(level: Int, charging: Boolean)
    fun onMediaCountsChanged(photos: Int, videos: Int, audio: Int)
    fun onAiImage(data: NSData)

    /**
     * Raw serial-port notification seen before QCSDK, as CoreBluetooth delivered it: a frame longer than the link's
     * notification size arrives here in pieces. Use [onSerialFrame] for anything that reads past the first chunk.
     */
    fun onRawNotify(data: NSData)

    /**
     * One whole serial-port frame `[0xBC, cmd, len LE16, crc LE16, payload]`, joined by the host from the pieces it
     * arrived in (Android: the raw reply channel's reassembled frames). Carries the glasses' delayed hotspot
     * announcement (command 0x41) and the device notifies (0x73, e.g. type 8 = Wi-Fi IP). The bulk frames, AI-photo
     * blocks (0xFD) and the microphone stream (0x59), stay in the host.
     */
    fun onSerialFrame(data: NSData) {}

    /** 16 kHz mono PCM16 from the glasses' microphone stream ([VendorGlassesBridge.startVoiceStream]). */
    fun onVoicePcm(data: NSData) {}

    /** A whole 0xFD frame of the AI thumbnail while [VendorGlassesBridge.setThumbnailCapture] is active. */
    fun onThumbnailFrame(data: NSData) {}
}

/** Raw values of QCSDK's QCOperatorDeviceMode. */
object VendorGlassesMode {
    const val PHOTO = 0x01
    const val VIDEO = 0x02
    const val VIDEO_STOP = 0x03
    const val TRANSFER = 0x04
    const val OTA = 0x05
    const val AI_PHOTO = 0x06
    const val SPEECH_RECOGNITION = 0x07
    const val AUDIO = 0x08
    const val TRANSFER_STOP = 0x09
    /** Ends the glasses' AI voice/recognition mode (Android: glassesControl [02 01 0b]). */
    const val SPEECH_RECOGNITION_STOP = 0x0B
    const val AUDIO_STOP = 0x0C
}

/** Raw values of QCSDK's QGAISpeakMode. */
object VendorAiSpeakMode {
    const val START = 0x01
    const val STOP = 0x03
    const val THINKING_START = 0x04
    const val THINKING_STOP = 0x06
}

/** The Swift host registers its bridge here before creating the Compose controller. */
object VendorGlassesRegistry {
    var bridge: VendorGlassesBridge? = null
}

data class VendorVersionInfo(
    val hardware: String,
    val firmware: String,
    val wifiHardware: String,
    val wifiFirmware: String,
)

data class VendorMediaCounts(val photos: Int, val videos: Int, val audio: Int)

private const val VENDOR_COMMAND_TIMEOUT_MS = 8_000L

/** An update step that QCSDK never answers. Generous: QCSDK reports its own time limit first. */
private const val VENDOR_DFU_TIMEOUT_MS = 20_000L

/** One firmware update step; null when the glasses accepted it, else why not. Never repeated here. */
suspend fun VendorGlassesBridge.awaitDfuStep(call: VendorGlassesBridge.(VendorDfuCallback) -> Unit): String? {
    var answered = false
    val problem = withTimeoutOrNull(VENDOR_DFU_TIMEOUT_MS) {
        suspendCancellableCoroutine<String?> { continuation ->
            call(VendorDfuCallback { problem ->
                if (continuation.isActive) {
                    answered = true
                    continuation.resume(problem)
                }
            })
        }
    }
    return if (answered) problem else "no answer"
}

/**
 * Counts the refusals of glasses that are not activated yet (Android: HeyCyanAuthRawChannel's NAK). QCSDK takes that
 * one-byte reply for a success, so [unlessRefused] turns it into a failure. The host reports the frame before QCSDK
 * completes the command.
 */
internal object VendorCommandRefusals {
    var count = 0
        private set

    fun onRefused() {
        count++
    }
}

private suspend fun <T : Any> unlessRefused(command: suspend () -> T?): T? {
    val before = VendorCommandRefusals.count
    return command().takeIf { VendorCommandRefusals.count == before }
}

suspend fun VendorGlassesBridge.awaitModeAccepted(mode: Int): Boolean = unlessRefused {
    withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            setDeviceMode(mode) { success, _ ->
                if (continuation.isActive) continuation.resume(success)
            }
        }
    }
} ?: false

suspend fun VendorGlassesBridge.awaitBattery(): Pair<Int, Boolean>? = withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
        requestBattery { success, level, charging ->
            if (continuation.isActive) continuation.resume(if (success) level to charging else null)
        }
    }
}

suspend fun VendorGlassesBridge.awaitVersion(): VendorVersionInfo? = withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
        requestVersion { success, hardware, firmware, wifiHardware, wifiFirmware ->
            if (continuation.isActive) {
                continuation.resume(
                    if (success) VendorVersionInfo(hardware, firmware, wifiHardware, wifiFirmware) else null,
                )
            }
        }
    }
}

suspend fun VendorGlassesBridge.awaitMediaCounts(): VendorMediaCounts? = unlessRefused {
    withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            requestMediaCounts { success, photos, videos, audio ->
                if (continuation.isActive) continuation.resume(if (success) VendorMediaCounts(photos, videos, audio) else null)
            }
        }
    }
}

suspend fun VendorGlassesBridge.awaitSyncTime(): Boolean = withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
        syncTime { success -> if (continuation.isActive) continuation.resume(success) }
    }
} ?: false

suspend fun VendorGlassesBridge.awaitOpenClassicBluetooth(): Boolean = awaitResult { openClassicBluetooth(it) }

data class VendorWifiCredentials(val ssid: String, val passphrase: String)

data class VendorRecordingSettings(val angle: Int, val durationSeconds: Int)

data class VendorVolume(
    val musicCurrent: Int,
    val musicMax: Int,
    val callCurrent: Int,
    val callMax: Int,
    val systemCurrent: Int,
    val systemMax: Int,
)

suspend fun VendorGlassesBridge.awaitOpenWifi(mode: Int): VendorWifiCredentials? =
    withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS * 2) {
        suspendCancellableCoroutine { continuation ->
            openWifi(mode) { success, ssid, passphrase, _ ->
                if (continuation.isActive) {
                    continuation.resume(if (success && ssid.isNotBlank()) VendorWifiCredentials(ssid, passphrase) else null)
                }
            }
        }
    }

suspend fun VendorGlassesBridge.awaitWifiIp(): String? = withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
        requestWifiIp { success, value ->
            if (continuation.isActive) continuation.resume(value.takeIf { success && it.isNotBlank() })
        }
    }
}

/** The unit's classic Bluetooth address, `AA:BB:CC:DD:EE:FF`, or null when the glasses do not report a valid one. */
suspend fun VendorGlassesBridge.awaitClassicMac(): String? = withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
        requestClassicMac { success, value ->
            if (continuation.isActive) continuation.resume(if (success) UnitMac.fromHeyCyanSdk(value) else null)
        }
    }
}

suspend fun VendorGlassesBridge.awaitVolume(): VendorVolume? = withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
        requestVolume { success, musicCurrent, musicMax, callCurrent, callMax, systemCurrent, systemMax ->
            if (continuation.isActive) {
                continuation.resume(
                    if (success) VendorVolume(musicCurrent, musicMax, callCurrent, callMax, systemCurrent, systemMax) else null,
                )
            }
        }
    }
}

suspend fun VendorGlassesBridge.awaitWearingDetection(): Boolean? = withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
        requestWearingDetection { success, enabled ->
            if (continuation.isActive) continuation.resume(if (success) enabled else null)
        }
    }
}

suspend fun VendorGlassesBridge.awaitSetWearingDetection(enabled: Boolean): Boolean =
    awaitResult { setWearingDetection(enabled, it) }

suspend fun VendorGlassesBridge.awaitVideoSettings(): VendorRecordingSettings? =
    unlessRefused { awaitRecordingSettings { requestVideoSettings(it) } }

suspend fun VendorGlassesBridge.awaitAudioSettings(): VendorRecordingSettings? =
    unlessRefused { awaitRecordingSettings { requestAudioSettings(it) } }

suspend fun VendorGlassesBridge.awaitSetVideoSettings(angle: Int, durationSeconds: Int): Boolean =
    unlessRefused { awaitResult { setVideoSettings(angle, durationSeconds, it) } } ?: false

suspend fun VendorGlassesBridge.awaitSetAudioSettings(angle: Int, durationSeconds: Int): Boolean =
    unlessRefused { awaitResult { setAudioSettings(angle, durationSeconds, it) } } ?: false

private suspend fun awaitResult(call: (VendorResultCallback) -> Unit): Boolean =
    withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
        suspendCancellableCoroutine { continuation ->
            call(VendorResultCallback { success -> if (continuation.isActive) continuation.resume(success) })
        }
    } ?: false

private suspend fun awaitRecordingSettings(
    call: (VendorRecordingSettingsCallback) -> Unit,
): VendorRecordingSettings? = withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
        call(
            VendorRecordingSettingsCallback { success, angle, durationSeconds ->
                if (continuation.isActive) {
                    continuation.resume(if (success) VendorRecordingSettings(angle, durationSeconds) else null)
                }
            },
        )
    }
}

suspend fun VendorGlassesBridge.awaitAiSpeakMode(mode: Int): Boolean = awaitResult { setAiSpeakMode(mode, it) }

suspend fun VendorGlassesBridge.awaitThumbnail(pocket: Int): NSData? = withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS * 2) {
    suspendCancellableCoroutine { continuation ->
        requestThumbnail(pocket) { success, data, _, _ ->
            if (continuation.isActive) continuation.resume(data?.takeIf { success && it.length > 0u })
        }
    }
}

suspend fun VendorGlassesBridge.awaitThumbnailPacketRequest(index: Int): Boolean = withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
        requestThumbnailPacket(index) { success -> if (continuation.isActive) continuation.resume(success) }
    }
} ?: false

suspend fun VendorGlassesBridge.awaitGlassesControl(payload: ByteArray): Boolean = withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
        sendGlassesControl(payload.toNSData()) { success ->
            if (continuation.isActive) continuation.resume(success)
        }
    }
} ?: false

suspend fun VendorGlassesBridge.awaitFirmwareLink(url: String): Boolean = awaitResult { sendFirmwareLink(url, it) }

suspend fun VendorGlassesBridge.awaitSerialFrame(frame: ByteArray): Boolean = awaitResult { sendSerialFrame(frame.toNSData(), it) }

suspend fun VendorGlassesBridge.awaitVoiceWakeup(enabled: Boolean): Boolean = withTimeoutOrNull(VENDOR_COMMAND_TIMEOUT_MS) {
    suspendCancellableCoroutine { continuation ->
        setVoiceWakeup(enabled) { success -> if (continuation.isActive) continuation.resume(success) }
    }
} ?: false
