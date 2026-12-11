package com.fersaiyan.cyanbridge.audio

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Where a meeting's 16 kHz mono PCM16 goes (the AAC/M4A file). */
internal interface PcmSink {
    fun write(samples: ShortArray, offset: Int, count: Int)

    /** [count] samples of silence, so the recording keeps the meeting's timeline across a gap. */
    fun writeSilence(count: Long)
}

/** A meeting's microphone: the glasses' SDK stream or the phone's microphone, 16 kHz mono PCM16. */
internal interface MeetingPcmSource {
    /** Starts the source; throws when it cannot (the glasses stream did not start in time). */
    suspend fun open()

    /** Fills [into] with what is available, without blocking; 0 when nothing is yet. */
    fun read(into: ShortArray): Int

    fun close()
}

/**
 * Copies a meeting's audio from the glasses' SDK stream into [sink] until cancelled. The glasses' streams send audio
 * continuously, so [dropAfterMs] without any means the stream dropped: it is reopened (up to [reopenAttempts] times),
 * else the meeting goes on from the phone's microphone ([phone]) in the same recording; the gap is written as silence
 * so the recording keeps the meeting's timeline. When the phone's microphone cannot open either, [run] returns and
 * the meeting is finished with what was recorded. [onPhone] is called once the phone's microphone takes over.
 */
internal class MeetingPcmPump(
    private val sink: PcmSink,
    private val glasses: MeetingPcmSource,
    private val phone: () -> MeetingPcmSource,
    private val clock: () -> Long,
    private val onPhone: () -> Unit = {},
    private val log: (String) -> Unit = {},
    private val sampleRate: Int = 16_000,
    private val dropAfterMs: Long = 3_000,
    private val reopenAttempts: Int = 2,
) {
    /** True once the phone's microphone records instead of the glasses. */
    @Volatile var onPhoneMicrophone: Boolean = false
        private set

    /** Runs with [glasses] already open; closes whichever source is current when it ends or is cancelled. */
    suspend fun run() {
        var source = glasses
        val frame = ShortArray(FRAME_SAMPLES)
        var lastAudioAt = clock()
        /** Set after a drop: the silence to write when audio comes back. */
        var gapFrom: Long? = null
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = source.read(frame)
                val now = clock()
                if (count > 0) {
                    gapFrom?.let { from -> sink.writeSilence((now - from).coerceIn(0, MAX_GAP_MS) * sampleRate / 1000) }
                    gapFrom = null
                    sink.write(frame, 0, count)
                    lastAudioAt = now
                    continue
                }
                if (source === glasses && now - lastAudioAt >= dropAfterMs) {
                    log("Glasses stream silent for ${now - lastAudioAt} ms; reopening")
                    gapFrom = lastAudioAt
                    glasses.close()
                    source = if (reopen()) glasses else switchToPhone() ?: return
                    lastAudioAt = clock()
                    continue
                }
                delay(POLL_MS)
            }
        } finally {
            source.close()
        }
    }

    private suspend fun reopen(): Boolean {
        repeat(reopenAttempts) { attempt ->
            try {
                glasses.open()
                log("Glasses stream reopened (attempt ${attempt + 1})")
                return true
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) currentCoroutineContext().ensureActive()
                log("Glasses stream reopen failed: ${error.javaClass.simpleName}")
                glasses.close()
            }
        }
        return false
    }

    private suspend fun switchToPhone(): MeetingPcmSource? {
        val microphone = phone()
        return try {
            microphone.open()
            onPhoneMicrophone = true
            log("Glasses stream gone; the meeting continues from the phone microphone")
            onPhone()
            microphone
        } catch (error: Exception) {
            if (error is kotlinx.coroutines.CancellationException) currentCoroutineContext().ensureActive()
            log("Phone microphone failed too (${error.javaClass.simpleName}); finishing the recording")
            microphone.close()
            null
        }
    }

    private companion object {
        /** 20 ms at 16 kHz. */
        const val FRAME_SAMPLES = 320
        const val POLL_MS = 10L
        /** A longer gap is not padded beyond this (the file would only grow with silence). */
        const val MAX_GAP_MS = 10 * 60_000L
    }
}
