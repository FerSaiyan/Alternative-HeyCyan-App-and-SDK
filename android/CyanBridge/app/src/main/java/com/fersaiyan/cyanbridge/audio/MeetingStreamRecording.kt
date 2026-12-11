package com.fersaiyan.cyanbridge.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.withTimeout

/**
 * 16 kHz mono PCM16 to AAC-LC in an MPEG-4 (.m4a) file at 48 kbit/s: the format MeetingCaptureService's MediaRecorder
 * writes, so meeting cards, MeetingTranscriber (AudioPcmDecoder) and Retry read both alike. Not thread-safe: one
 * writer thread, then [close].
 */
internal class AacM4aWriter(
    file: File,
    private val sampleRate: Int = 16_000,
    bitRate: Int = 48_000,
) : PcmSink, Closeable {
    private val codec = MediaCodec.createEncoderByType(MIME)
    private val muxer: MediaMuxer
    private val info = MediaCodec.BufferInfo()
    private var track = -1
    private var muxerStarted = false
    private var samples = 0L
    private var closed = false

    init {
        try {
            codec.configure(
                MediaFormat.createAudioFormat(MIME, sampleRate, 1).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
                },
                null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
            )
            codec.start()
            muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        } catch (error: Exception) {
            codec.release()
            throw error
        }
    }

    /** Recorded length so far, in samples. */
    val writtenSamples: Long get() = samples

    override fun write(samples: ShortArray, offset: Int, count: Int) {
        var index = offset
        val end = offset + count
        while (index < end) {
            val n = feed(minOf(end - index, MAX_CHUNK_SAMPLES)) { input, n ->
                for (k in 0 until n) input.putShort(samples[index + k])
            }
            index += n
        }
    }

    override fun writeSilence(count: Long) {
        var left = count
        while (left > 0) {
            left -= feed(minOf(left, MAX_CHUNK_SAMPLES.toLong()).toInt()) { input, n -> repeat(n) { input.putShort(0) } }
        }
    }

    /** Queues up to [wanted] samples into one encoder input buffer ([fill] writes them); returns how many. */
    private inline fun feed(wanted: Int, fill: (ByteBuffer, Int) -> Unit): Int {
        check(!closed) { "Writer is closed" }
        var waits = 0
        while (true) {
            val index = codec.dequeueInputBuffer(TIMEOUT_US)
            if (index >= 0) {
                val input = codec.getInputBuffer(index)!!.apply { clear(); order(ByteOrder.LITTLE_ENDIAN) }
                val n = minOf(wanted, input.remaining() / 2)
                fill(input, n)
                codec.queueInputBuffer(index, 0, n * 2, samples * 1_000_000L / sampleRate, 0)
                samples += n
                drain(endOfStream = false)
                return n
            }
            drain(endOfStream = false)
            check(++waits < MAX_WAITS) { "AAC encoder stopped taking audio" }
        }
    }

    private fun drain(endOfStream: Boolean) {
        var waits = 0
        while (true) {
            val index = codec.dequeueOutputBuffer(info, if (endOfStream) TIMEOUT_US else 0L)
            when {
                index == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    check(++waits < MAX_WAITS) { "AAC encoder did not finish" }
                }
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                }
                index >= 0 -> {
                    val encoded = codec.getOutputBuffer(index)!!
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!isConfig && info.size > 0 && muxerStarted) {
                        encoded.position(info.offset)
                        encoded.limit(info.offset + info.size)
                        muxer.writeSampleData(track, encoded, info)
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    /** Ends the stream and finishes the file (half a second of silence when nothing was recorded, so it is valid). */
    override fun close() {
        if (closed) return
        try {
            if (samples == 0L) writeSilence(sampleRate / 2L)
            var waits = 0
            while (true) {
                val index = codec.dequeueInputBuffer(TIMEOUT_US)
                if (index >= 0) {
                    codec.queueInputBuffer(index, 0, 0, samples * 1_000_000L / sampleRate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    break
                }
                drain(endOfStream = false)
                check(++waits < MAX_WAITS) { "AAC encoder stopped taking audio" }
            }
            drain(endOfStream = true)
        } finally {
            closed = true
            runCatching { codec.stop() }
            codec.release()
            if (muxerStarted) runCatching { muxer.stop() }
            muxer.release()
        }
    }

    private companion object {
        const val MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        const val TIMEOUT_US = 10_000L
        const val MAX_WAITS = 500
        const val MAX_CHUNK_SAMPLES = 4_096
    }
}

/** The glasses' SDK microphone stream as a meeting source (owner [OWNER]); PCM is queued until read. */
internal class GlassesStreamPcmSource(
    private val microphone: VendorPcmMicrophone,
    private val startTimeoutMs: Long,
) : MeetingPcmSource {
    private val chunks = ConcurrentLinkedQueue<ByteArray>()
    private var pending: ByteBuffer? = null

    override suspend fun open() {
        chunks.clear()
        pending = null
        microphone.awaitQuietLink()
        withTimeout(startTimeoutMs) {
            microphone.open(OWNER) { pcm -> if (chunks.size < MAX_QUEUED_CHUNKS) chunks.offer(pcm) }
        }
    }

    override fun read(into: ShortArray): Int {
        var count = 0
        while (count < into.size) {
            val buffer = pending?.takeIf { it.remaining() >= 2 }
                ?: chunks.poll()?.let { ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN) }?.also { pending = it }
                ?: break
            while (count < into.size && buffer.remaining() >= 2) into[count++] = buffer.short
        }
        return count
    }

    override fun close() = microphone.close(OWNER)

    companion object {
        const val OWNER = "MeetingCaptureService"
        /** About a minute of 20 ms packets; older audio would only pile up if the writer stalled. */
        private const val MAX_QUEUED_CHUNKS = 3_000
    }
}

/** The phone's microphone in the meeting's audio session (after the glasses' stream is gone). */
internal class PhonePcmSource(private val session: AudioSessionHandle, private val sampleRate: Int = 16_000) : MeetingPcmSource {
    private var recorder: PcmRecorder? = null

    override suspend fun open() {
        val opened = session.openRecorder(MediaRecorder.AudioSource.MIC, sampleRate, { maxOf(it * 2, 4096) })
        recorder = opened
        if (!opened.start()) {
            session.closeRecorder(opened)
            recorder = null
            error("Phone microphone could not start")
        }
    }

    override fun read(into: ShortArray): Int = recorder?.read(into, 0, into.size, blocking = false)?.coerceAtLeast(0) ?: 0

    override fun close() {
        recorder?.let(session::closeRecorder)
        recorder = null
    }
}
