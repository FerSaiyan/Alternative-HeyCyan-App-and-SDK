package com.fersaiyan.cyanbridge.shared.ble

import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueDeviceInfo
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevuePhotoCapture
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueProtocol
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueSession
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueSessionState
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueWifiStart
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Eyevue glasses over plain BLE GATT: the shared [EyevueSession] on CoreBluetooth (Android: EyevueGattClient +
 * EyevueManager). Commands go to AA13; replies arrive on AA14 and AI photos on AA15. Main thread only.
 */
class IosEyevueSession(
    private val bleManager: IosBleManager,
    scope: CoroutineScope,
    private val onPhoto: (ByteArray) -> Unit,
    /** The glasses' AI wake word opened a voice stream (Android: EyevueManager.wakeWordEvents). */
    private val onWakeWord: () -> Unit,
) {
    private val commandNotify = BleDeviceClassifier.normalizeUuid(EyevueProtocol.COMMAND_NOTIFY_UUID)
    private val photoNotify = BleDeviceClassifier.normalizeUuid(EyevueProtocol.PHOTO_NOTIFY_UUID)

    private val session = EyevueSession(
        scope = scope,
        write = ::write,
        listener = object : EyevueSession.Listener {
            override fun onPhoto(jpeg: ByteArray) = this@IosEyevueSession.onPhoto(jpeg)

            override fun onWakeWord() = this@IosEyevueSession.onWakeWord()
        },
    )

    private val listener = object : BleNotificationListener {
        override fun onNotification(characteristicId: String, data: ByteArray) {
            when (BleDeviceClassifier.normalizeUuid(characteristicId)) {
                commandNotify -> session.onCommandBytes(data)
                photoNotify -> session.onPhotoBytes(data)
            }
        }
    }

    init {
        bleManager.addNotificationListener(listener)
    }

    val state: StateFlow<EyevueSessionState> get() = session.state

    /** An AI photo is requested or on its way over Bluetooth. */
    val photoTransferActive: StateFlow<Boolean> get() = session.photoTransferActive

    /**
     * The largest notification the glasses can send on this link; iOS agrees it by itself and apps cannot ask for
     * more. Below [EyevueSession.PHOTO_FRAME_BYTES] no AI photo can arrive.
     */
    val largestNotification: Int get() = bleManager.maximumWriteLength()

    val photosFitTheLink: Boolean get() = largestNotification >= EyevueSession.PHOTO_FRAME_BYTES

    suspend fun onConnected(recordingLimitSeconds: Int) {
        session.onLinkUp()
        // The answers to the first commands are lost unless the reply channel is on.
        val replies = bleManager.awaitCommandReady() && withTimeoutOrNull(NOTIFY_TIMEOUT_MS) {
            while (!bleManager.isNotifying(EyevueProtocol.COMMAND_NOTIFY_UUID)) delay(50L)
            true
        } == true
        session.startUp(recordingLimitSeconds)
        reportLink(replies)
    }

    fun onDisconnected() = session.onDisconnected()

    /** Once per connection: the message size decides whether AI photos can arrive at all. */
    private fun reportLink(replies: Boolean) {
        val fields = mapOf(
            "largest_message" to largestNotification.toString(),
            "photo_message" to EyevueSession.PHOTO_FRAME_BYTES.toString(),
            "replies_on" to replies.toString(),
            "photos_on" to bleManager.isNotifying(EyevueProtocol.PHOTO_NOTIFY_UUID).toString(),
        )
        if (photosFitTheLink && replies) {
            PlatformLogger.i(TAG, "Eyevue link: $fields")
            DiagnosticEvents.info(DiagnosticSubsystem.BLE, "eyevue link", fields)
        } else {
            PlatformLogger.w(TAG, "Eyevue link is limited (AI photos need ${EyevueSession.PHOTO_FRAME_BYTES} bytes per message): $fields")
            DiagnosticEvents.warn(DiagnosticSubsystem.BLE, "eyevue link limited: AI photos may not arrive", fields)
        }
    }

    /** The phone answers the wake: ends the recognition the glasses started on their own (Android stopVoiceRecognition). */
    suspend fun stopVoiceRecognition(): Boolean = session.stopVoiceRecognition()

    /** The shutter: stored on the glasses, nothing is sent to the phone. */
    suspend fun takeSavedPhoto(): Boolean = session.takeSavedPhoto()

    /** One AI photo, sent to the phone over Bluetooth ([EyevueSession.capturePhoto]). */
    suspend fun capturePhoto(attempts: Int = EyevueSession.PHOTO_ATTEMPTS, onAccepted: () -> Unit = {}): EyevuePhotoCapture =
        session.capturePhoto(attempts, onAccepted)

    suspend fun toggleVideoRecording(): Boolean = session.toggleVideoRecording()

    suspend fun toggleAudioRecording(): Boolean = session.toggleAudioRecording()

    suspend fun readBattery(): Int? = session.readBattery()

    suspend fun readMediaCount(): Int? = session.readMediaCount()

    suspend fun readDeviceInfo(): EyevueDeviceInfo? = session.readDeviceInfo()

    suspend fun project(): String? = session.project()

    suspend fun setWearingDetection(enabled: Boolean): Boolean = session.setWearingDetection(enabled)

    suspend fun setRecordingLimit(seconds: Int): Boolean = session.setRecordingLimit(seconds)

    suspend fun syncTime(): Boolean = session.setClock()

    /** The glasses' microphone (0x57): [onPacket] gets each 0x46 payload, whole 40-byte Opus packets (16 kHz, 20 ms). */
    suspend fun startBleMicrophone(onPacket: (ByteArray) -> Unit): Boolean = session.startMicrophone(onPacket)

    suspend fun stopBleMicrophone() = session.stopMicrophone()

    /** The glasses' own hotspot; use it through IosEyevueWifi, which always ends it again. */
    suspend fun startHotspot(live: Boolean): EyevueWifiStart = session.startHotspot(live)

    suspend fun endWifi(packet: ByteArray): Boolean = session.endWifi(packet)

    /** The camera chip's firmware update; only IosEyevueCameraUpdate uses it. */
    suspend fun startCameraUpdateHotspot(timeoutMs: Long): EyevueWifiStart = session.startCameraUpdateHotspot(timeoutMs)

    fun armCameraUpdateResult() = session.armCameraUpdateResult()

    suspend fun awaitCameraUpdateResult(timeoutMs: Long): Boolean? = session.awaitCameraUpdateResult(timeoutMs)

    suspend fun storeCameraVersion(version: String): Boolean = session.storeCameraVersion(version)

    private suspend fun write(packet: ByteArray): Boolean = try {
        check(bleManager.awaitCommandReady()) { "Eyevue command channel is not ready" }
        bleManager.sendCommand(packet)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        PlatformLogger.w(TAG, "Eyevue command failed: ${error.message}")
        false
    }

    private companion object {
        const val TAG = "IosEyevue"
        const val NOTIFY_TIMEOUT_MS = 5_000L
    }
}
