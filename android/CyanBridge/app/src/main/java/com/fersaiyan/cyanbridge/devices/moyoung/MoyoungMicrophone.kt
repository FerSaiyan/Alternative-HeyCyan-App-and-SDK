package com.fersaiyan.cyanbridge.devices.moyoung

import android.util.Log
import com.fersaiyan.cyanbridge.ai.image.AudioQuestionRecorder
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
 * The glasses' own microphone, sent as blocks of four 40-byte Opus packets (16 kHz mono, 20 ms each). After the wake
 * word it is the dialogue's stream, at most 10 s past the phone's "start"; otherwise, the SDK's "translation" stream,
 * which runs until closed. One instance per recording.
 */
internal class MoyoungMicrophone(private val manager: MoyoungW620Manager) : VendorPcmMicrophone {
    override val sampleRateHz: Int = MemoMindOpusDecoder.SAMPLE_RATE

    /** The glasses have no echo cancellation: the spoken cue must not be recorded. */
    override val opensAfterCue: Boolean = true

    /** One per [open]: a meeting reopens the same instance after a dropout. */
    private var blocks: Channel<ByteArray>? = null

    private var listener: ((ByteArray) -> Unit)? = null

    private var dialogue = false

    /** The glasses send no audio while their photo transfers: the cue waits for it, or the first words are lost. */
    override suspend fun awaitQuietLink() {
        QuestionPhotoTransfers.awaitIdle(PHOTO_WAIT_CAP_MS)
    }

    override suspend fun open(owner: String, onPcm: (ByteArray) -> Unit) {
        // Only a question records the wake word's dialogue: the glasses end it after 10 s.
        dialogue = owner == AudioQuestionRecorder.MICROPHONE_OWNER && manager.isHearing
        if (!dialogue && !manager.isConnected()) throw IOException("The glasses are not sending their microphone")
        val decoder = MemoMindOpusDecoder().apply { start() }
        val blocks = Channel<ByteArray>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        this.blocks = blocks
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
        val heard: (ByteArray) -> Unit = { if (blocks.trySend(it).isSuccess) first.complete(Unit) }
        listener = heard
        var started = false
        try {
            val sending = if (dialogue) {
                manager.listenToVoice(heard)
                true
            } else {
                // A dialogue nothing records is still open on the glasses.
                if (!manager.isVoiceRecorded) manager.endVoice()
                manager.openMicrophone(owner, heard)
            }
            // Without audio (the glasses stopped on their own, or refused), another microphone records instead.
            if (!sending || withTimeoutOrNull(FIRST_BLOCK_MS) { first.await() } == null) {
                throw IOException("The glasses are not sending their microphone")
            }
            started = true
        } finally {
            // Also when the caller is cancelled while the first block is awaited.
            if (!started) close(owner)
        }
    }

    override fun close(owner: String) {
        if (dialogue) manager.endVoice() else listener?.let { manager.closeMicrophone(owner, it) }
        dialogue = false
        listener = null
        blocks?.close()
    }

    private companion object {
        const val PACKET_BYTES = 40

        /** The glasses stop 10 s after the wake word unless told to start, and recording starts it. */
        const val PHOTO_WAIT_CAP_MS = 6_000L

        /** Blocks arrive every 80 ms; the first one about 0.6 s after the start command (BV300). */
        const val FIRST_BLOCK_MS = 2_000L
    }
}
