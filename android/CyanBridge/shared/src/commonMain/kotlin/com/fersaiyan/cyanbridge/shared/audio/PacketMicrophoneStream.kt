package com.fersaiyan.cyanbridge.shared.audio

import com.fersaiyan.cyanbridge.shared.customization.GlassesMicFraming
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Glasses that send their microphone as raw 40-byte Opus packets on their own Bluetooth link (EyeVue). */
interface PacketMicrophone {
    /** The glasses are the selected ones and linked, so [startBleMicrophone] can work. */
    val isAvailable: Boolean

    /** A requested photo has neither arrived nor failed yet: the microphone waits a moment for it. */
    val isPhotoPending: Boolean get() = false

    /** Asks for the stream (again, when it is already open); [onPacket] gets each notification's packets. */
    suspend fun startBleMicrophone(onPacket: (ByteArray) -> Unit): Boolean

    suspend fun stopBleMicrophone()
}

/**
 * One open [PacketMicrophone] stream decoded to 16 kHz PCM16 for [onPcm], with Android's EyevueBleMicrophone rules: no
 * audio within [FIRST_FRAME_TIMEOUT_MS] of the start means the glasses do not stream; while open, a stream quiet for
 * [STREAM_GAP_RESTART_MS] (the glasses stop it on their own) is asked to start again, at most every
 * [RESTART_SPACING_MS]. Single-threaded: used from the thread [scope] runs on.
 */
class PacketMicrophoneStream(
    private val microphone: PacketMicrophone,
    private val decoder: OpusPacketDecoder,
    private val scope: CoroutineScope,
    private val onPcm: (ByteArray) -> Unit,
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
) {
    private val firstPacket = CompletableDeferred<Unit>()
    private var lastPacketAt = 0L
    private var keeper: Job? = null
    private var closed = false
    private var decoding = false

    var packets = 0
        private set
    private var undecoded = 0
    var restarts = 0
        private set

    /** Asks the glasses to stream; true once the first audio arrived. After false the stream is closed. */
    suspend fun open(): Boolean {
        val sentAt = clock()
        decoder.start()
        decoding = true
        if (!microphone.startBleMicrophone(::onPackets)) {
            PlatformLogger.w(TAG, "The glasses microphone start could not be sent")
            close()
            return false
        }
        if (withTimeoutOrNull(FIRST_FRAME_TIMEOUT_MS) { firstPacket.await() } == null) {
            PlatformLogger.w(TAG, "No glasses microphone audio within $FIRST_FRAME_TIMEOUT_MS ms")
            close()
            return false
        }
        PlatformLogger.i(TAG, "Glasses microphone streaming: first audio after ${clock() - sentAt} ms")
        if (!closed) keeper = scope.launch { keepStreaming() }
        return !closed
    }

    private fun onPackets(payload: ByteArray) {
        if (closed) return
        for (packet in GlassesMicFraming.eyevuePackets(payload)) {
            packets++
            lastPacketAt = clock()
            firstPacket.complete(Unit)
            val pcm = decoder.decode(packet)
            if (pcm.isEmpty()) undecoded++ else onPcm(pcm)
        }
    }

    private suspend fun keepStreaming() {
        var lastRestartAt = Long.MIN_VALUE / 2
        while (!closed) {
            delay(KEEPALIVE_CHECK_MS)
            val now = clock()
            if (closed || now - lastPacketAt < STREAM_GAP_RESTART_MS || now - lastRestartAt < RESTART_SPACING_MS) continue
            lastRestartAt = now
            restarts++
            PlatformLogger.w(TAG, "No glasses microphone audio for ${now - lastPacketAt} ms; starting the stream again")
            microphone.startBleMicrophone(::onPackets)
            // Closed while the restart was being written: the glasses must not keep streaming.
            if (closed) microphone.stopBleMicrophone()
        }
    }

    private var stopping: Job? = null

    /** Stops the stream; the returned job ends once the stop was sent (a new stream waits for it). Idempotent. */
    fun close(): Job {
        stopping?.let { return it }
        closed = true
        // The keeper ends by itself: cancelling it could cut a restart command in half and skip its stop.
        if (decoding) decoder.release()
        PlatformLogger.i(TAG, "Glasses microphone closed: $packets packets, $undecoded without audio, $restarts restarts")
        return scope.launch { microphone.stopBleMicrophone() }.also { stopping = it }
    }

    companion object {
        private const val TAG = "PacketMicrophone"
        const val FIRST_FRAME_TIMEOUT_MS = 3_500L
        const val STREAM_GAP_RESTART_MS = 1_500L
        const val RESTART_SPACING_MS = 3_000L
        const val KEEPALIVE_CHECK_MS = 500L
    }
}
