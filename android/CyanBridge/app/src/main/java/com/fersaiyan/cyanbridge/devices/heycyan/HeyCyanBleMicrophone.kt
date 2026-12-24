package com.fersaiyan.cyanbridge.devices.heycyan

import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.audio.VendorPcmMicrophone
import com.fersaiyan.cyanbridge.customization.HeyCyanMicCapture
import com.fersaiyan.cyanbridge.devices.memomind.MemoMindOpusDecoder
import com.fersaiyan.cyanbridge.shared.customization.GlassesMicFraming
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.communication.ILargeDataResponse
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.bigData.resp.AiChatResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * HeyCyan's own microphone for spoken questions, opened after the AI photo is in (the glasses drop
 * microphone audio while a thumbnail transfers): work mode 7 (`02 01 07`) starts the AI audio
 * stream, a heartbeat every 3 s keeps it open, `02 01 0B` stops it. Audio arrives on BigData 0x59
 * as 40-byte raw Opus packets (16 kHz mono) after a 6-byte header, decoded here to PCM16LE. No HFP
 * call link is opened. When no audio arrives within [FIRST_AUDIO_TIMEOUT_MS], [open] throws and the
 * question falls back to the headset (SCO) route.
 *
 * The glasses' button and wake word open the same stream by themselves. A question they started goes on with it
 * ([onGlassesOpened]) instead of closing and opening it, which would play their sound a second time.
 */
internal class HeyCyanBleMicrophone : VendorPcmMicrophone {
    override val sampleRateHz: Int = MemoMindOpusDecoder.SAMPLE_RATE
    override val opensAfterCue: Boolean = true
    // The start of HeyCyan's own "listening" sound, or the end of the cue on a microphone the glasses had opened.
    override val startDiscardMs: Long = com.fersaiyan.cyanbridge.shared.glasses.HeyCyanQuestionTiming.CUE_TAIL_MS
    // That sound lasts about 0.9 s and may start 0.3 s late (the guard lets it end): taken as speech, it answered itself
    // without end.
    override val followUpGuardMs: Long = 1_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var decoderJob: Job? = null
    private var heartbeat: Job? = null
    @Volatile private var owner: String? = null
    @Volatile private var reused = false

    override suspend fun open(owner: String, onPcm: (ByteArray) -> Unit) {
        if (!BleOperateManager.getInstance().isConnected) throw IOException("HeyCyan is not connected")
        if (!HeyCyanMicCapture.isCapturing.compareAndSet(false, true)) throw IOException("The HeyCyan microphone is busy")
        this.owner = owner
        val packets = Channel<ByteArray>(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val firstAudio = CompletableDeferred<Long>()
        val sdk = LargeDataHandler.getInstance()
        sdk.initPackageNotify(
            ILargeDataResponse<AiChatResponse> { cmdType, response ->
                if (cmdType != CMD_AI_AUDIO) return@ILargeDataResponse
                val frame = response?.subData ?: return@ILargeDataResponse
                if (!firstAudio.isCompleted) firstAudio.complete(SystemClock.elapsedRealtime())
                GlassesMicFraming.heyCyanPackets(frame).forEach { packets.trySend(it) }
            },
        )
        // MediaCodec is not thread-safe: one coroutine owns the decoder.
        decoderJob = scope.launch {
            val decoder = MemoMindOpusDecoder().also { it.start() }
            try {
                for (packet in packets) {
                    val pcm = decoder.decode(packet)
                    if (pcm.isNotEmpty()) onPcm(pcm)
                }
            } finally {
                decoder.release()
            }
        }
        val sentAt = SystemClock.elapsedRealtime()
        val openedAt = glassesOpenedAt.getAndSet(NOT_OPENED)
        reused = openedAt != NOT_OPENED && sentAt - openedAt < REUSE_LIMIT_MS &&
            withTimeoutOrNull(REUSED_AUDIO_TIMEOUT_MS) { firstAudio.await() } != null
        if (!reused) sdk.glassesControl(START) { _, _ -> }
        heartbeat = scope.launch {
            var sessionStarted = if (reused) openedAt else SystemClock.elapsedRealtime()
            // The glasses' own watchdog runs since their button was pressed.
            if (reused) runCatching { LargeDataHandler.getInstance().syncHeartBeat(7) }
            while (true) {
                delay(HEARTBEAT_MS)
                // The glasses end every mic session after 60 s (the heartbeat does not extend it):
                // restart it shortly before, for long Live sessions.
                if (SystemClock.elapsedRealtime() - sessionStarted >= SESSION_RESTART_MS) {
                    Log.i(TAG, "Restarting the HeyCyan mic session before the glasses' 60 s limit")
                    runCatching { LargeDataHandler.getInstance().glassesControl(STOP) { _, _ -> } }
                    delay(150)
                    runCatching { LargeDataHandler.getInstance().glassesControl(START) { _, _ -> } }
                    sessionStarted = SystemClock.elapsedRealtime()
                } else {
                    runCatching { LargeDataHandler.getInstance().syncHeartBeat(7) }
                }
            }
        }
        val first = withTimeoutOrNull(FIRST_AUDIO_TIMEOUT_MS) { firstAudio.await() }
        if (first == null) {
            Log.w(TAG, "No HeyCyan 0x59 audio within $FIRST_AUDIO_TIMEOUT_MS ms of 02 01 07; falling back to the headset (SCO) route")
            close(owner)
            throw IOException("HeyCyan sent no microphone audio within $FIRST_AUDIO_TIMEOUT_MS ms")
        }
        Log.i(TAG, "HeyCyan BLE Opus microphone streaming: first 0x59 frame ${first - sentAt} ms after ${if (reused) "taking over the glasses' own session" else "02 01 07"}")
    }

    override fun close(owner: String) {
        if (this.owner != owner) return
        this.owner = null
        heartbeat?.cancel()
        decoderJob?.cancel()
        scope.launch {
            try {
                val sdk = LargeDataHandler.getInstance()
                runCatching { sdk.glassesControl(STOP) { _, _ -> } }
                runCatching { sdk.removeGptNotify() }
                delay(LATE_EVENT_GUARD_MS)
            } finally {
                HeyCyanMicCapture.isCapturing.set(false)
            }
        }
        Log.i(TAG, "HeyCyan BLE microphone closed")
    }

    companion object {
        /** The glasses' button or wake word just opened their microphone stream, and nobody closes it before the question. */
        fun onGlassesOpened() {
            glassesOpenedAt.set(SystemClock.elapsedRealtime())
        }

        private val glassesOpenedAt = java.util.concurrent.atomic.AtomicLong(NOT_OPENED)
        private const val NOT_OPENED = Long.MIN_VALUE

        /** The glasses close a stream without a heartbeat after 10 s. */
        private const val REUSE_LIMIT_MS = 8_000L

        /** A stream that is open sends a frame every 20 ms. */
        private const val REUSED_AUDIO_TIMEOUT_MS = 400L
        private const val TAG = "HeyCyanBleMic"
        private const val CMD_AI_AUDIO = 0x59
        private const val HEARTBEAT_MS = 3_000L
        private const val SESSION_RESTART_MS = 54_000L
        private const val FIRST_AUDIO_TIMEOUT_MS = 3_500L
        private const val LATE_EVENT_GUARD_MS = 600L
        private val START = byteArrayOf(0x02, 0x01, 0x07)
        private val STOP = byteArrayOf(0x02, 0x01, 0x0B)
    }
}
