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
 */
internal class HeyCyanBleMicrophone : VendorPcmMicrophone {
    override val sampleRateHz: Int = MemoMindOpusDecoder.SAMPLE_RATE
    override val opensAfterCue: Boolean = true
    // HeyCyan plays its own "listening" sound when the AI microphone starts.
    override val startDiscardMs: Long = 500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var decoderJob: Job? = null
    private var heartbeat: Job? = null
    @Volatile private var owner: String? = null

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
        sdk.glassesControl(START) { _, _ -> }
        heartbeat = scope.launch {
            var sessionStarted = SystemClock.elapsedRealtime()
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
        Log.i(TAG, "HeyCyan BLE Opus microphone streaming: first 0x59 frame ${first - sentAt} ms after 02 01 07")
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

    private companion object {
        const val TAG = "HeyCyanBleMic"
        const val CMD_AI_AUDIO = 0x59
        const val HEARTBEAT_MS = 3_000L
        const val SESSION_RESTART_MS = 54_000L
        const val FIRST_AUDIO_TIMEOUT_MS = 3_500L
        const val LATE_EVENT_GUARD_MS = 600L
        val START = byteArrayOf(0x02, 0x01, 0x07)
        val STOP = byteArrayOf(0x02, 0x01, 0x0B)
    }
}
