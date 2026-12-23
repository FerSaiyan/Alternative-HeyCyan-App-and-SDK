package com.fersaiyan.cyanbridge.shared.ble

import com.fersaiyan.cyanbridge.shared.devices.BleDeviceClassifier
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsAiPhoto
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsPhotoCapture
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsPhotoProblem
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsProtocol
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsSession
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsSessionState
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsTransport
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * TuneBuds / AB Mate glasses over BLE. Android talks to them over RFCOMM, which iOS does not
 * allow; the AB Mate iOS app uses the BLE companion service instead (FDB3: write FF17,
 * notify FF18) with the same frames, so the shared [TuneBudsSession] runs on top of it.
 */
class IosTuneBudsSession(
    private val bleManager: IosBleManager,
    private val scope: CoroutineScope,
    /** A photo the glasses took on their own (their AI button), and one of those that did not arrive. */
    onPhoto: (ByteArray) -> Unit,
    onPhotoFailed: () -> Unit = {},
    /** The glasses opened an AI chat on their own: their wake word or AI gesture (Android: TuneBudsManager.wakeWordEvents). */
    private val onWake: () -> Unit = {},
) {
    private val notifyUuid = BleDeviceClassifier.normalizeUuid(NOTIFY_UUID)

    private val transport = object : TuneBudsTransport {
        override val isConnected: Boolean get() = bleManager.isConnected()
        override val maxWriteLength: Int get() = bleManager.maximumWriteLength()

        override suspend fun write(packet: ByteArray) {
            check(bleManager.awaitCommandReady()) { "TuneBuds BLE channel is not ready" }
            bleManager.sendCommand(packet)
        }
    }

    val session = TuneBudsSession(transport)
    val state: StateFlow<TuneBudsSessionState> = session.state

    private val photos = TuneBudsPhotoCapture(
        session = session,
        isConnected = bleManager::isConnected,
        onPushedPhoto = onPhoto,
        onPushedPhotoFailed = onPhotoFailed,
    )

    /** Held while a command uses the glasses' camera. */
    private val camera = Mutex()
    val isCameraBusy: Boolean get() = camera.isLocked

    init {
        bleManager.addNotificationListener(object : BleNotificationListener {
            override fun onNotification(characteristicId: String, data: ByteArray) {
                if (BleDeviceClassifier.normalizeUuid(characteristicId) == notifyUuid) session.onBytesReceived(data)
            }
        })
        scope.launch {
            session.wakeEvents.collect { mode ->
                PlatformLogger.i(TAG, "TuneBuds wake (AI chat mode $mode)")
                onWake()
            }
        }
    }

    /** Closes an AI chat the glasses opened (request 0xB0 [00]; Android TuneBudsManager.closeAiChat). */
    suspend fun closeAiChat() {
        if (!bleManager.isConnected()) return
        runCatching {
            session.sendWithoutResponse(TuneBudsProtocol.CMD_AI_CHAT_STATE, byteArrayOf(TuneBudsProtocol.AI_CHAT_CLOSE.toByte()))
        }.onFailure { PlatformLogger.w(TAG, "Could not close the TuneBuds AI chat: ${it.message}") }
    }

    /** False only when the glasses did not answer at all; a query they refused is logged. */
    suspend fun onConnected(readStatus: Boolean = true): Boolean {
        session.reset()
        var failed = emptyList<String>()
        val error = attempt {
            check(bleManager.awaitCommandReady()) { "TuneBuds BLE channel is not ready" }
            failed = session.setUp(readStatus)
        }
        val now = state.value
        val fields = mapOf(
            "answered" to (error == null).toString(),
            "error" to (error?.message ?: "-"),
            "not_answered" to failed.joinToString("; ").ifEmpty { "-" },
            "write_limit" to bleManager.maximumWriteLength().toString(),
            "packet_size" to now.protocolPacketSize.toString(),
            "firmware" to now.firmwareVersion.toString(),
            "camera" to "${now.cameraCoprocessorType} ${now.coprocessorVersion}",
            "wifi_support" to now.wifiSupportMask.toString(),
        )
        if (error == null && failed.isEmpty()) {
            DiagnosticEvents.info(DiagnosticSubsystem.BLE, "tunebuds link", fields)
        } else {
            DiagnosticEvents.warn(DiagnosticSubsystem.BLE, "tunebuds link", fields)
        }
        return error == null
    }

    /** Runs [block]; returns why it failed, or null. */
    suspend fun run(label: String, block: suspend TuneBudsSession.() -> Unit): Throwable? =
        attempt { session.block() }?.also { error ->
            PlatformLogger.w(TAG, "$label failed: ${error.message}")
            DiagnosticEvents.warn(DiagnosticSubsystem.BLE, "tunebuds command failed", mapOf("command" to label, "error" to error.message.orEmpty()))
        }

    /** [run] for what uses the glasses' camera: one at a time (Android: TuneBudsManager.operationMutex). */
    suspend fun runCamera(label: String, block: suspend TuneBudsSession.() -> Unit): Throwable? =
        camera.withLock { run(label, block) }

    /**
     * One AI photo ([TuneBudsPhotoCapture.capture]). After one that never came the camera may still be open, so it is
     * closed, without holding up the answer.
     */
    suspend fun captureAiPhoto(attempts: Int, onAccepted: () -> Unit): TuneBudsAiPhoto {
        withTimeoutOrNull(CAMERA_WAIT_MS) { camera.lock(this@IosTuneBudsSession) }
            ?: return TuneBudsAiPhoto(null, TuneBudsPhotoProblem.BUSY, "another camera command runs")
        val photo = try {
            photos.capture(attempts, onAccepted)
        } finally {
            camera.unlock(this)
        }
        val unfinished = photo.problem == TuneBudsPhotoProblem.NO_ANSWER || photo.problem == TuneBudsPhotoProblem.INCOMPLETE
        if (unfinished && !state.value.isVideoRecording && !state.value.isAudioRecording) {
            scope.launch { runCamera("Close the camera after a failed photo") { closeCamera() } }
        }
        return photo
    }

    /** Null when [block] succeeded. A request without a reply is a failure too, not a cancellation. */
    private suspend fun attempt(block: suspend () -> Unit): Throwable? = try {
        block()
        null
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        timeout
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        error
    }

    companion object {
        private const val TAG = "IosTuneBuds"
        const val WRITE_UUID = "FF17"
        const val NOTIFY_UUID = "FF18"

        /** A saved photo needs about this long to be written and closed. */
        private const val CAMERA_WAIT_MS = 6_000L
    }
}
