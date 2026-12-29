package com.fersaiyan.cyanbridge.devices.moyoung

import android.util.Log
import com.fersaiyan.cyanbridge.ai.questions.QuestionPhotoTransfers
import com.fersaiyan.cyanbridge.audio.VendorPcmMicrophone
import com.fersaiyan.cyanbridge.devices.memomind.MemoMindOpusDecoder
import com.fersaiyan.cyanbridge.shared.customization.GlassesMicFraming
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * The glasses' own microphone, open only after their wake word: they then stream blocks of four 40-byte Opus packets
 * (16 kHz mono, 20 ms each) until the phone ends the dialogue, at most 10 s past the phone's "start". One instance per recording.
 */
internal class MoyoungMicrophone(private val manager: MoyoungW620Manager) : VendorPcmMicrophone {
    override val sampleRateHz: Int = MemoMindOpusDecoder.SAMPLE_RATE

    /** The glasses have no echo cancellation: the spoken cue must not be recorded. */
    override val opensAfterCue: Boolean = true

    private val blocks = Channel<ByteArray>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private var opened = false

    /** The glasses send no audio while their photo transfers: the cue waits for it, or the first words are lost. */
    override suspend fun awaitQuietLink() {
        QuestionPhotoTransfers.awaitIdle(PHOTO_WAIT_CAP_MS)
    }

    override suspend fun open(owner: String, onPcm: (ByteArray) -> Unit) {
        // One dialogue, one recording: a meeting that reopens after silence moves to the phone's microphone.
        if (opened || !manager.isHearing) throw IOException("The glasses are not sending their microphone")
        opened = true
        val decoder = MemoMindOpusDecoder().apply { start() }
        CoroutineScope(Dispatchers.IO).launch {
            var count = 0
            try {
                for (block in blocks) {
                    count++
                    GlassesMicFraming.fixedPackets(block, PACKET_BYTES)
                        .forEach { packet -> decoder.decode(packet).takeIf { it.isNotEmpty() }?.let(onPcm) }
                }
            } finally {
                decoder.release()
                Log.i("MoyoungW620", "Glasses microphone closed after $count blocks")
            }
        }
        val first = CompletableDeferred<Unit>()
        manager.listenToVoice { if (blocks.trySend(it).isSuccess) first.complete(Unit) }
        // Just after the glasses stop on their own, another microphone records instead.
        if (withTimeoutOrNull(FIRST_BLOCK_MS) { first.await() } == null) {
            close(owner)
            throw IOException("The glasses are not sending their microphone")
        }
    }

    override fun close(owner: String) {
        manager.endVoice()
        blocks.close()
    }

    private companion object {
        const val PACKET_BYTES = 40

        /** The glasses stop 10 s after the wake word unless told to start, and recording starts it. */
        const val PHOTO_WAIT_CAP_MS = 6_000L

        /** Blocks arrive every 80 ms. */
        const val FIRST_BLOCK_MS = 1_000L
    }
}
