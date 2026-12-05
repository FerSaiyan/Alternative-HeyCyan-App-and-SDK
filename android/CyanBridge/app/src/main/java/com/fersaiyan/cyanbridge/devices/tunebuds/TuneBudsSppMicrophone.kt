package com.fersaiyan.cyanbridge.devices.tunebuds

import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.audio.VendorPcmMicrophone
import com.fersaiyan.cyanbridge.devices.memomind.MemoMindOpusDecoder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Debug trial (`debug.cyanbridge.tunebuds_mic` = `glasses`): the glasses' microphone over the
 * command link instead of a headset (SCO) call, the way the official app records for AI
 * translation: AI record (0xB1), else AI chat in Opus mode (0xB0 [02]); audio arrives as 0xB2
 * notifications. Each payload is decoded as one Opus packet (16 kHz mono);
 * the first payloads are logged so the framing can be checked. No audio within
 * [FIRST_AUDIO_TIMEOUT_MS]: [open] throws and the question falls back to the headset route.
 */
internal class TuneBudsSppMicrophone(private val manager: TuneBudsManager) : VendorPcmMicrophone {
    override val sampleRateHz: Int = MemoMindOpusDecoder.SAMPLE_RATE
    override val opensAfterCue: Boolean = true
    override val startDiscardMs: Long = 300L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var decoderJob: Job? = null
    @Volatile private var owner: String? = null
    @Volatile private var activePath: String? = null

    override suspend fun open(owner: String, onPcm: (ByteArray) -> Unit) {
        if (!manager.isConnected()) throw IOException("TuneBuds is not connected")
        this.owner = owner
        val packets = Channel<ByteArray>(capacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val firstAudio = CompletableDeferred<Long>()
        val count = AtomicInteger()
        decoderJob = scope.launch {
            val decoder = MemoMindOpusDecoder().also { it.start() }
            var decoded = 0
            var empty = 0
            try {
                for (packet in packets) {
                    val pcm = runCatching { decoder.decode(packet) }.getOrDefault(ByteArray(0))
                    if (pcm.isNotEmpty()) { decoded++; onPcm(pcm) } else empty++
                    if ((decoded + empty) % 100 == 0) Log.i(TAG, "0xB2 decode: $decoded packets gave PCM, $empty gave none")
                }
            } finally {
                decoder.release()
            }
        }
        val sentAt = SystemClock.elapsedRealtime()
        val path = manager.startAiRecordMic { payload ->
            val n = count.incrementAndGet()
            if (!firstAudio.isCompleted) firstAudio.complete(SystemClock.elapsedRealtime())
            if (n <= 5 || n % 250 == 0) {
                Log.i(TAG, "0xB2 #$n size=${payload.size} head=${payload.take(12).joinToString("") { "%02x".format(it) }}")
            }
            // Raw Opus, 80-byte packets (20 ms, 32 kbps CBR); a notify may carry several.
            if (payload.size >= OPUS_PACKET_BYTES && payload.size % OPUS_PACKET_BYTES == 0) {
                for (i in payload.indices step OPUS_PACKET_BYTES) packets.trySend(payload.copyOfRange(i, i + OPUS_PACKET_BYTES))
            } else {
                packets.trySend(payload)
            }
        }
        activePath = path
        if (path == null) {
            close(owner)
            throw IOException("Could not send the TuneBuds microphone request")
        }
        val first = withTimeoutOrNull(FIRST_AUDIO_TIMEOUT_MS) { firstAudio.await() }
        if (first == null) {
            Log.w(TAG, "No TuneBuds 0xB2 audio within $FIRST_AUDIO_TIMEOUT_MS ms ($path); falling back to the headset (SCO) route")
            close(owner)
            throw IOException("TuneBuds sent no microphone audio within $FIRST_AUDIO_TIMEOUT_MS ms")
        }
        Log.i(TAG, "TuneBuds command-link microphone streaming via $path: first 0xB2 ${first - sentAt} ms after the request")
    }

    override fun close(owner: String) {
        if (this.owner != owner) return
        this.owner = null
        decoderJob?.cancel()
        val path = activePath
        scope.launch { runCatching { manager.stopAiRecordMic(path) } }
        Log.i(TAG, "TuneBuds command-link microphone closed")
    }

    private companion object {
        const val TAG = "TuneBudsSppMic"
        const val FIRST_AUDIO_TIMEOUT_MS = 3_500L
        const val OPUS_PACKET_BYTES = 80
    }
}
