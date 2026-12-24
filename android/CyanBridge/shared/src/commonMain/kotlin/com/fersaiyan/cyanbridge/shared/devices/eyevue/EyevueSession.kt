package com.fersaiyan.cyanbridge.shared.devices.eyevue

import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** What the connected glasses reported so far; null: not reported on this connection. */
data class EyevueSessionState(
    val isConnected: Boolean = false,
    val batteryPercent: Int? = null,
    val isCharging: Boolean = false,
    val mediaCount: Int? = null,
    val project: String? = null,
    val customer: String? = null,
    val deviceInfo: EyevueDeviceInfo? = null,
    val isVideoRecording: Boolean = false,
    val isAudioRecording: Boolean = false,
    val wearingDetection: Boolean? = null,
    val recordingLimitSeconds: Int? = null,
) {
    val isRecording: Boolean get() = isVideoRecording || isAudioRecording
}

enum class EyevuePhotoProblem {
    /** The command could not be sent: no Bluetooth link. */
    NOT_SENT,

    /** The glasses never started the photo. */
    NO_ANSWER,

    /** The photo stopped arriving, or parts of it are missing and no usable image is left. */
    INCOMPLETE,
}

/** One AI photo. [jpeg] can still have a hole ([hasGap]) when no try brought the whole image. */
class EyevuePhotoCapture(
    val jpeg: ByteArray?,
    val problem: EyevuePhotoProblem?,
    val hasGap: Boolean = false,
    val attempts: Int = 1,
)

sealed interface EyevueWifiStart {
    data class Name(val ssid: String) : EyevueWifiStart

    /** Low battery, or the camera is in use. */
    data object Refused : EyevueWifiStart
    data object NoAnswer : EyevueWifiStart
    data object NotSent : EyevueWifiStart
}

/**
 * The EyeVue conversation over an open Bluetooth link, without the link itself: [write] sends one command, the host
 * feeds every AA14 notification to [onCommandBytes] and every AA15 one to [onPhotoBytes]. Used from one thread.
 */
class EyevueSession(
    private val scope: CoroutineScope,
    private val write: suspend (ByteArray) -> Boolean,
    private val listener: Listener,
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
) {
    interface Listener {
        /** A photo nobody waited for: the user took an AI photo with the glasses' button. */
        fun onPhoto(jpeg: ByteArray)

        /** The glasses' own wake word started a voice stream. */
        fun onWakeWord()
    }

    private val _state = MutableStateFlow(EyevueSessionState())
    val state: StateFlow<EyevueSessionState> = _state.asStateFlow()

    private val decoder = EyevueFrameDecoder()
    private val photos = EyevuePhotoReceiver(scope, clock) { result -> onPhotoFinished(result) }
    private val photoMutex = Mutex()
    private var photoWaiter: CompletableDeferred<EyevuePhotoResult?>? = null

    /** Until then, photo parts without a start belong to a capture that already gave up on them. */
    private var latePhotoUntil = Long.MIN_VALUE

    private val micMutex = Mutex()
    private var micListener: ((ByteArray) -> Unit)? = null

    /** The glasses announce the stream the phone asked for exactly like their wake word. */
    private var ownStreamUntil = Long.MIN_VALUE

    private var wifiWaiter: CompletableDeferred<EyevueWifiStart>? = null
    private var wifiForLive = false

    /** An AI photo is requested or on its way over Bluetooth. */
    val photoTransferActive: StateFlow<Boolean> get() = photos.transferActive

    // ── Link ──

    /** The link is up. What already arrived on it (a wake word that started the app) goes on. */
    fun onLinkUp() {
        // Still connected here means that a short disconnect was missed.
        if (_state.value.isConnected) resetLink()
        _state.value = EyevueSessionState(isConnected = true)
    }

    /** Android's startup reads, the clock, and the recording limit the user wants; once per connection. */
    suspend fun startUp(recordingLimitSeconds: Int) {
        send(EyevueProtocol.buildSetTimePacket(), "set clock")
        send(EyevueProtocol.buildGetCustomerPacket(), "get model")
        send(EyevueProtocol.buildGetBatteryPacket(), "get battery")
        send(EyevueProtocol.buildGetCapacityPacket(), "get capacity")
        // The wake word must be on for "Hey …" to reach the phone.
        send(EyevueProtocol.buildGetVoiceAssistantStatusPacket(), "get wake-word status")
        setRecordingLimit(recordingLimitSeconds)
        send(EyevueProtocol.buildGetDeviceInfoPacket(), "get device info")
        send(EyevueProtocol.buildGetMediaCountPacket(), "get media count")
    }

    fun onDisconnected() {
        resetLink()
        _state.value = EyevueSessionState()
    }

    private fun resetLink() {
        decoder.reset()
        photos.reset()
        photoWaiter?.complete(null)
        wifiWaiter?.complete(EyevueWifiStart.NotSent)
        micListener = null
    }

    private suspend fun send(packet: ByteArray, what: String): Boolean {
        val sent = write(packet)
        if (!sent) PlatformLogger.w(TAG, "EyeVue command not sent: $what")
        return sent
    }

    // ── Notifications ──

    fun onCommandBytes(data: ByteArray) = decoder.append(data).forEach(::handleFrame)

    fun onPhotoBytes(data: ByteArray) = photos.append(data)

    private fun handleFrame(frame: EyevueFrame) {
        EyevueProtocol.parseBattery(frame)?.let { battery ->
            _state.update { it.copy(batteryPercent = battery.percent.coerceIn(0, 100), isCharging = battery.isCharging) }
        }
        EyevueProtocol.parseMediaCount(frame)?.let { count -> _state.update { it.copy(mediaCount = count) } }
        EyevueProtocol.parseCustomer(frame)?.let { model ->
            _state.update { it.copy(project = model.project, customer = model.customer) }
        }
        EyevueProtocol.parseDeviceInfo(frame)?.let { info -> _state.update { it.copy(deviceInfo = info) } }
        EyevueProtocol.parseRecordingState(frame)?.let { recording ->
            _state.update { it.copy(isVideoRecording = recording.video, isAudioRecording = recording.audio) }
        }
        EyevueProtocol.parseWearDetection(frame)?.let { on -> _state.update { it.copy(wearingDetection = on) } }
        EyevueProtocol.parseRecordDuration(frame)?.let { seconds -> _state.update { it.copy(recordingLimitSeconds = seconds) } }
        EyevueProtocol.parseVoiceAssistantStatus(frame)?.let(::keepWakeWordOn)
        cameraUpdateResult.onFrame(frame)
        EyevueProtocol.parseWifiSsid(frame)?.let { ssid -> wifiWaiter?.complete(EyevueWifiStart.Name(ssid)) }
        if (EyevueProtocol.isWifiRefusal(frame, wifiForLive)) onWifiRefused()
        // Before the image is sent, "failed" means that they do not start the update.
        if (EyevueCameraUpdateProtocol.parseCameraUpdateResult(frame) == false) onWifiRefused()
        when (frame.commandId) {
            EyevueProtocol.CMD_RECEIVE_VOICE_DATA -> micListener?.invoke(frame.payload)
            EyevueProtocol.CMD_RECEIVE_VOICE_DATA_START ->
                if (micListener == null && clock() >= ownStreamUntil) {
                    PlatformLogger.i(TAG, "EyeVue wake word started a voice stream")
                    listener.onWakeWord()
                }
        }
    }

    /** Turns the AI wake word on when the glasses report it off (Android EyevueManager). */
    private fun keepWakeWordOn(status: EyevueVoiceAssistantStatus) {
        if (status.aiWakeWordEnabled) return
        val packet = EyevueProtocol.buildSetVoiceAssistantStatusPacket(
            localOfflineSpeechEnabled = status.localOfflineSpeechEnabled,
            aiWakeWordEnabled = true,
        )
        scope.launch { send(packet, "turn the wake word on") }
    }

    // ── Commands ──

    /** The shutter: the photo is stored on the glasses. */
    suspend fun takeSavedPhoto(): Boolean = send(EyevueProtocol.buildManualPhotoPacket(), "take photo")

    suspend fun toggleVideoRecording(): Boolean {
        val start = !state.value.isVideoRecording
        val packet = if (start) EyevueProtocol.buildStartVideoPacket() else EyevueProtocol.buildStopVideoPacket()
        // The glasses report the real state afterwards, also when a button on them changed it.
        return send(packet, "toggle video").also { sent -> if (sent) _state.update { it.copy(isVideoRecording = start) } }
    }

    suspend fun toggleAudioRecording(): Boolean {
        val start = !state.value.isAudioRecording
        return send(EyevueProtocol.buildAudioPacket(start), "toggle audio")
            .also { sent -> if (sent) _state.update { it.copy(isAudioRecording = start) } }
    }

    suspend fun setClock(): Boolean = send(EyevueProtocol.buildSetTimePacket(), "set clock")

    suspend fun setWearingDetection(enabled: Boolean): Boolean =
        send(EyevueProtocol.buildWearDetectionPacket(enabled), "set wearing detection")
            .also { sent -> if (sent) _state.update { it.copy(wearingDetection = enabled) } }

    suspend fun setRecordingLimit(seconds: Int): Boolean =
        send(EyevueProtocol.buildRecordDurationPacket(seconds), "set recording limit")
            .also { sent -> if (sent) _state.update { it.copy(recordingLimitSeconds = seconds) } }

    /** Asks again and waits for the answer; null when none came in time. */
    suspend fun readBattery(timeoutMs: Long = ANSWER_TIMEOUT_MS): Int? {
        _state.update { it.copy(batteryPercent = null) }
        return ask(EyevueProtocol.buildGetBatteryPacket(), "get battery", timeoutMs) { it.batteryPercent }
    }

    suspend fun readMediaCount(timeoutMs: Long = ANSWER_TIMEOUT_MS): Int? {
        _state.update { it.copy(mediaCount = null) }
        return ask(EyevueProtocol.buildGetMediaCountPacket(), "get media count", timeoutMs) { it.mediaCount }
    }

    suspend fun readDeviceInfo(timeoutMs: Long = ANSWER_TIMEOUT_MS): EyevueDeviceInfo? {
        _state.update { it.copy(deviceInfo = null) }
        return ask(EyevueProtocol.buildGetDeviceInfoPacket(), "get device info", timeoutMs) { it.deviceInfo }
    }

    /** The model code family ("S3", "SK…", "T…"); asked for again only when it is not known yet. */
    suspend fun project(timeoutMs: Long = ANSWER_TIMEOUT_MS): String? =
        state.value.project?.takeIf { it.isNotBlank() }
            ?: ask(EyevueProtocol.buildGetCustomerPacket(), "get model", timeoutMs) { it.project?.takeIf(String::isNotBlank) }

    private suspend fun <T : Any> ask(packet: ByteArray, what: String, timeoutMs: Long, answer: (EyevueSessionState) -> T?): T? {
        if (!send(packet, what)) return null
        return withTimeoutOrNull(timeoutMs) { answer(state.first { answer(it) != null || !it.isConnected }) }
    }

    // ── AI photo (AA15) ──

    /**
     * One AI photo sent to the phone, asked for again (up to [attempts] times) when the glasses do not start it or parts
     * get lost. Always ends: each try has the receiver's deadlines. [onAccepted] runs once the first command is sent.
     */
    suspend fun capturePhoto(attempts: Int = PHOTO_ATTEMPTS, onAccepted: () -> Unit = {}): EyevuePhotoCapture =
        photoMutex.withLock {
            var best: EyevuePhotoResult? = null
            var problem = EyevuePhotoProblem.NOT_SENT
            var tries = 0
            while (tries < attempts) {
                if (tries > 0) delay(PHOTO_RETRY_PAUSE_MS)
                tries++
                var sent = false
                val result = photoAttempt {
                    sent = true
                    if (tries == 1) onAccepted()
                }
                if (result == null) {
                    // Not sent, or the link broke: another try cannot work either.
                    problem = if (sent && state.value.isConnected) EyevuePhotoProblem.INCOMPLETE else EyevuePhotoProblem.NOT_SENT
                    break
                }
                report(result, tries)
                if (result.isWhole) return@withLock EyevuePhotoCapture(result.jpeg, null, attempts = tries)
                problem = if (result.reason == EyevuePhotoResult.EndReason.NO_START) {
                    EyevuePhotoProblem.NO_ANSWER
                } else {
                    EyevuePhotoProblem.INCOMPLETE
                }
                if (result.jpeg != null && (best == null || result.missingBytes < best.missingBytes)) best = result
            }
            // As on Android, an image with a hole is still better than none, unless most of it is missing.
            val usable = best?.takeIf { it.receivedBytes * 2 >= it.size }
            EyevuePhotoCapture(usable?.jpeg, if (usable == null) problem else null, hasGap = usable != null, attempts = tries)
        }

    private suspend fun photoAttempt(onSent: () -> Unit): EyevuePhotoResult? {
        val waiter = CompletableDeferred<EyevuePhotoResult?>()
        photoWaiter = waiter
        var finished = false
        try {
            // A photo from the glasses' button is already arriving: it shows what the user sees right now.
            if (!photos.receiving) {
                photos.arm()
                if (!send(EyevueProtocol.buildAiPhotoPacket(), "take AI photo")) return null
            }
            onSent()
            val result = withTimeoutOrNull(PHOTO_SAFETY_TIMEOUT_MS) { waiter.await() }
            finished = result != null && result.isWhole
            return result
        } finally {
            if (photoWaiter === waiter) photoWaiter = null
            if (!finished) {
                photos.reset()
                latePhotoUntil = clock() + LATE_PHOTO_MS
            }
        }
    }

    private fun onPhotoFinished(result: EyevuePhotoResult) {
        val waiter = photoWaiter
        if (waiter != null && waiter.complete(result)) return
        val jpeg = result.jpeg
        val leftover = result.announcedSize == null && clock() < latePhotoUntil
        report(result, attempt = 0, unasked = true)
        if (jpeg != null && !leftover) listener.onPhoto(jpeg)
    }

    private fun report(result: EyevuePhotoResult, attempt: Int, unasked: Boolean = false) {
        val line = "EyeVue photo ${if (unasked) "from the glasses" else "try $attempt"}: ${result.summary()}"
        if (result.isWhole) {
            PlatformLogger.i(TAG, line)
            return
        }
        PlatformLogger.w(TAG, line)
        DiagnosticEvents.warn(
            DiagnosticSubsystem.BLE,
            "eyevue photo incomplete",
            mapOf(
                "ended" to result.reason.name,
                "size" to result.size.toString(),
                "received" to result.receivedBytes.toString(),
                "missing_parts" to result.missingAddresses.size.toString(),
                "attempt" to attempt.toString(),
                "ms" to result.durationMs.toString(),
            ),
        )
    }

    // ── Microphone (0x57 / 0x56, frames 0x46) ──

    /**
     * Asks the glasses to stream their microphone (again, when it is already open); [onPacket] gets each notification's
     * payload, whole 40-byte Opus packets. False when the command could not be sent.
     */
    suspend fun startMicrophone(onPacket: (ByteArray) -> Unit): Boolean = micMutex.withLock {
        micListener = onPacket
        ownStreamUntil = clock() + OWN_STREAM_MS
        send(EyevueProtocol.buildStartVoiceStreamPacket(), "start microphone").also { sent ->
            if (!sent && micListener === onPacket) micListener = null
        }
    }

    suspend fun stopMicrophone() = micMutex.withLock {
        micListener = null
        ownStreamUntil = clock() + OWN_STREAM_MS
        send(EyevueProtocol.buildStopVoiceRecognitionPacket(), "stop microphone")
        Unit
    }

    /** The phone answers the wake word: ends the voice stream the glasses started on their own. */
    suspend fun stopVoiceRecognition(): Boolean = micMutex.withLock {
        send(EyevueProtocol.buildStopVoiceRecognitionPacket(), "stop voice recognition")
    }

    // ── Wi-Fi ──

    /**
     * Turns on the glasses' own hotspot for media (0x39) or live video (0x67) and waits for its name (0x25). The same
     * packets with the other parameter would start Wi-Fi Direct, which iPhones cannot join.
     */
    suspend fun startHotspot(live: Boolean, timeoutMs: Long = WIFI_NAME_TIMEOUT_MS): EyevueWifiStart {
        val waiter = CompletableDeferred<EyevueWifiStart>()
        wifiWaiter = waiter
        wifiForLive = live
        try {
            val packet = if (live) EyevueProtocol.buildStartLiveApPacket() else EyevueProtocol.buildGetWifiInfoPacket(p2p = false)
            if (!send(packet, if (live) "start live" else "start media Wi-Fi")) return EyevueWifiStart.NotSent
            return withTimeoutOrNull(timeoutMs) { waiter.await() } ?: EyevueWifiStart.NoAnswer
        } finally {
            if (wifiWaiter === waiter) wifiWaiter = null
        }
    }

    // ── Camera firmware (iPhone; Android: EyevueManager) ──

    private val cameraUpdateResult = EyevueCameraResultLatch()

    /** Starts the camera chip's update mode on the glasses' own hotspot. They refuse it below half a battery. */
    suspend fun startCameraUpdateHotspot(timeoutMs: Long): EyevueWifiStart {
        cameraUpdateResult.disarm()
        val waiter = CompletableDeferred<EyevueWifiStart>()
        wifiWaiter = waiter
        wifiForLive = false
        try {
            if (!send(EyevueCameraUpdateProtocol.buildEnterCameraUpdateHotspotPacket(), "start the camera update")) return EyevueWifiStart.NotSent
            return withTimeoutOrNull(timeoutMs) { waiter.await() } ?: EyevueWifiStart.NoAnswer
        } finally {
            if (wifiWaiter === waiter) wifiWaiter = null
        }
    }

    /** Forgets earlier camera-update notices; right before the image is sent. */
    fun armCameraUpdateResult() = cameraUpdateResult.arm()

    /** The result since [armCameraUpdateResult]; null when none came in time. */
    suspend fun awaitCameraUpdateResult(timeoutMs: Long): Boolean? = cameraUpdateResult.await(timeoutMs)

    suspend fun storeCameraVersion(version: String): Boolean =
        EyevueCameraUpdateProtocol.buildCameraVersionPacket(version)?.let { send(it, "store the camera version") } ?: false

    private fun onWifiRefused() {
        val waiter = wifiWaiter ?: return
        scope.launch {
            // A network name right behind it wins: the hotspot is up after all.
            delay(REFUSAL_SETTLE_MS)
            waiter.complete(EyevueWifiStart.Refused)
        }
    }

    /** Ends media or live Wi-Fi mode with one of the 0x44 packets. */
    suspend fun endWifi(packet: ByteArray = EyevueProtocol.buildFinishTransferPacket()): Boolean = send(packet, "end Wi-Fi mode")

    companion object {
        private const val TAG = "Eyevue"

        /** An AI photo arrives in notifications of this size; a smaller Bluetooth message size loses every one. */
        const val PHOTO_FRAME_BYTES = 508
        const val PHOTO_ATTEMPTS = 2
        const val PHOTO_RETRY_PAUSE_MS = 700L

        /** The receiver's own deadlines end a photo first. */
        private const val PHOTO_SAFETY_TIMEOUT_MS = 30_000L
        const val LATE_PHOTO_MS = 3_000L
        const val OWN_STREAM_MS = 1_000L
        const val ANSWER_TIMEOUT_MS = 8_000L
        const val WIFI_NAME_TIMEOUT_MS = 15_000L
        const val REFUSAL_SETTLE_MS = 1_500L
    }
}

private val EyevuePhotoResult.isWhole: Boolean get() = jpeg != null && !hasGap && endMarker

private val EyevuePhotoResult.missingBytes: Int get() = size - receivedBytes
