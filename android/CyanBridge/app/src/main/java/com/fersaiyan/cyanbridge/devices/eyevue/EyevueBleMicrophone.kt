package com.fersaiyan.cyanbridge.devices.eyevue

import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.audio.GlassesOpusStream
import com.fersaiyan.cyanbridge.audio.VendorPcmMicrophone
import com.fersaiyan.cyanbridge.devices.memomind.MemoMindOpusDecoder
import com.fersaiyan.cyanbridge.shared.audio.OpusPacketDecoder
import com.fersaiyan.cyanbridge.shared.customization.GlassesMicFraming
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * EyeVue's own microphone for spoken questions and Gemini Live (still-image modes): 0x57 opens the
 * glasses' BLE Opus stream (AA14 notify 0x46, each payload N x 40-byte raw Opus packets, 16 kHz
 * mono, 20 ms each; the frame checksum is checked by [com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueFrameDecoder]),
 * decoded here to 16 kHz PCM16LE, and 0x56 closes it. No HFP call link is opened, so the radio
 * stays free for an AI photo arriving at the same time. When no 0x46 frame arrives within
 * [FIRST_FRAME_TIMEOUT_MS] of 0x57, [open] throws and the caller falls back to the headset route.
 * While open, a stream that goes quiet for [STREAM_GAP_RESTART_MS] is asked to start again.
 *
 * MoYoung glasses send the same packets (their start is command 3/0, frames 3/6), so they use this class too.
 */
internal class EyevueBleMicrophone(
    private val manager: GlassesOpusStream,
    private val glasses: String = "EyeVue",
    private val newDecoder: () -> OpusPacketDecoder = ::MemoMindOpusDecoder,
) : VendorPcmMicrophone {
    override val sampleRateHz: Int = MemoMindOpusDecoder.SAMPLE_RATE
    override val opensAfterCue: Boolean = true

    private inner class Stream(val owner: String) {
        val packets = Channel<ByteArray>(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val firstFrameAt = CompletableDeferred<Long>()
        @Volatile var lastFrameAt = 0L
        var keeper: Job? = null
        val listener: (ByteArray) -> Unit = { payload ->
            lastFrameAt = SystemClock.elapsedRealtime()
            if (!firstFrameAt.isCompleted) firstFrameAt.complete(lastFrameAt)
            GlassesMicFraming.eyevuePackets(payload).forEach { packets.trySend(it) }
        }
    }

    private val lock = Any()
    private var stream: Stream? = null

    /**
     * Holds the beep, the spoken cue and the stream start while an AI photo streams over BLE: the
     * cue would play over A2DP and the Opus frames share the photo's send buffer on the glasses.
     */
    override suspend fun awaitQuietLink() {
        if (!manager.photoTransferActive.value) return
        val begin = SystemClock.elapsedRealtime()
        val done = withTimeoutOrNull(PHOTO_WAIT_CAP_MS) { manager.photoTransferActive.first { !it } } != null
        Log.i(TAG, "Question cue held ${SystemClock.elapsedRealtime() - begin} ms for the photo transfer (finished=$done)")
    }

    override suspend fun open(owner: String, onPcm: (ByteArray) -> Unit) {
        close(owner)
        val current = Stream(owner)
        val decoder = newDecoder()
        decoder.start()
        scope.launch {
            try {
                for (packet in current.packets) decoder.decode(packet).takeIf { it.isNotEmpty() }?.let(onPcm)
            } finally {
                decoder.release()
            }
        }
        synchronized(lock) { stream = current }
        val sentAt = SystemClock.elapsedRealtime()
        if (!manager.startMicStream(background = owner == com.fersaiyan.cyanbridge.audio.GlassesStreamPcmSource.OWNER, listener = current.listener)) {
            shutdown(current, sendStop = false)
            throw IOException("Could not send the $glasses microphone start")
        }
        val firstAt = withTimeoutOrNull(FIRST_FRAME_TIMEOUT_MS) { current.firstFrameAt.await() }
        if (firstAt == null) {
            Log.w(TAG, "No $glasses microphone frame within $FIRST_FRAME_TIMEOUT_MS ms of the start; the question falls back to the headset (SCO) route")
            shutdown(current, sendStop = true)
            throw IOException("$glasses sent no microphone audio within $FIRST_FRAME_TIMEOUT_MS ms")
        }
        Log.i(TAG, "$glasses BLE Opus microphone streaming: first frame ${firstAt - sentAt} ms after the start")
        current.keeper = scope.launch { keepStreaming(current) }
    }

    /** Re-sends 0x57 when the glasses stop streaming on their own (at most every [RESTART_SPACING_MS]). */
    private suspend fun keepStreaming(current: Stream) {
        var lastRestartAt = 0L
        while (synchronized(lock) { stream === current }) {
            delay(KEEPALIVE_CHECK_MS)
            val now = SystemClock.elapsedRealtime()
            if (now - current.lastFrameAt < STREAM_GAP_RESTART_MS || now - lastRestartAt < RESTART_SPACING_MS) continue
            lastRestartAt = now
            Log.w(TAG, "No $glasses microphone frame for ${now - current.lastFrameAt} ms; starting it again")
            runCatching { manager.restartMicStream(current.listener) }
        }
    }

    override fun close(owner: String) {
        val current = synchronized(lock) { stream?.takeIf { it.owner == owner }?.also { stream = null } } ?: return
        shutdown(current, sendStop = true)
    }

    private fun shutdown(current: Stream, sendStop: Boolean) {
        synchronized(lock) { if (stream === current) stream = null }
        current.keeper?.cancel()
        current.packets.close()
        if (sendStop) scope.launch { runCatching { manager.stopMicStream(current.listener) } }
    }

    private companion object {
        const val TAG = "EyevueBleMic"
        const val FIRST_FRAME_TIMEOUT_MS = 3_500L
        const val STREAM_GAP_RESTART_MS = 1_500L
        const val RESTART_SPACING_MS = 3_000L
        const val KEEPALIVE_CHECK_MS = 500L

        /** From the ask window: a clean link finishes a photo in about a second after its start frame. */
        const val PHOTO_WAIT_CAP_MS = 3_000L

        /** Decodes off the GATT thread; outlives a question so a stop can still be written. */
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    }
}
