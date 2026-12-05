package com.fersaiyan.cyanbridge.ai.router

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Re-encodes a recorded question (16-bit PCM WAV) as AAC-LC in M4A for the relay upload: about 7x
 * smaller than the WAV, which both the Gemini API and Vertex accept as `audio/mp4`. Any problem
 * (unexpected WAV layout, no encoder, timeout) returns null and the WAV is sent as before.
 */
object QuestionAudioEncoder {
    private const val TAG = "QuestionAudioEncoder"
    private const val MIME = MediaFormat.MIMETYPE_AUDIO_AAC
    private const val BIT_RATE = 32_000
    private const val TIMEOUT_US = 10_000L
    private const val MAX_ENCODE_MS = 3_000L

    private class Pcm(val sampleRate: Int, val channels: Int, val data: ByteBuffer)

    fun toM4a(wav: File): ByteArray? {
        val startedAt = SystemClock.elapsedRealtime()
        val pcm = runCatching { readPcm(wav.readBytes()) }.getOrNull() ?: return null
        val output = File.createTempFile("question", ".m4a", wav.parentFile)
        return try {
            encode(pcm, output, startedAt)
            output.readBytes().takeIf { it.isNotEmpty() }?.also {
                Log.i(TAG, "Question audio ${wav.length()} B WAV -> ${it.size} B M4A in ${SystemClock.elapsedRealtime() - startedAt} ms")
            }
        } catch (error: Exception) {
            Log.w(TAG, "AAC encoding failed; sending WAV", error)
            null
        } finally {
            output.delete()
        }
    }

    /** The PCM payload of a 16-bit WAV, found by walking its chunks; null for other layouts. */
    private fun readPcm(bytes: ByteArray): Pcm? {
        if (bytes.size < 44 || String(bytes, 0, 4, Charsets.US_ASCII) != "RIFF" || String(bytes, 8, 4, Charsets.US_ASCII) != "WAVE") return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var sampleRate = 0
        var channels = 0
        var bits = 0
        var format = 0
        while (offset + 8 <= bytes.size) {
            val id = String(bytes, offset, 4, Charsets.US_ASCII)
            val size = buffer.getInt(offset + 4)
            val body = offset + 8
            if (size < 0 || body + size > bytes.size && id != "data") return null
            when (id) {
                "fmt " -> {
                    format = buffer.getShort(body).toInt() and 0xffff
                    channels = buffer.getShort(body + 2).toInt()
                    sampleRate = buffer.getInt(body + 4)
                    bits = buffer.getShort(body + 14).toInt()
                }
                "data" -> {
                    if (format != 1 || bits != 16 || channels !in 1..2 || sampleRate <= 0) return null
                    val length = minOf(size, bytes.size - body)
                    if (length <= 0) return null
                    return Pcm(sampleRate, channels, ByteBuffer.wrap(bytes, body, length).slice())
                }
            }
            offset = body + size + (size and 1)
        }
        return null
    }

    private fun encode(pcm: Pcm, output: File, startedAt: Long) {
        val format = MediaFormat.createAudioFormat(MIME, pcm.sampleRate, pcm.channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16 * 1024)
        }
        val codec = MediaCodec.createEncoderByType(MIME)
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var track = -1
        var muxerStarted = false
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val bytesPerSecond = pcm.sampleRate * pcm.channels * 2
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var fed = 0L
            while (true) {
                check(SystemClock.elapsedRealtime() - startedAt < MAX_ENCODE_MS) { "AAC encoding timed out" }
                if (!inputDone) {
                    // No waiting while there is audio to feed: the encoder takes it as fast as it can.
                    val index = codec.dequeueInputBuffer(0)
                    if (index >= 0) {
                        val input = codec.getInputBuffer(index)!!
                        input.clear()
                        val chunk = minOf(input.remaining(), pcm.data.remaining()) and (pcm.channels * 2 - 1).inv()
                        val timeUs = fed * 1_000_000L / bytesPerSecond
                        if (chunk <= 0) {
                            codec.queueInputBuffer(index, 0, 0, timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val slice = pcm.data.duplicate()
                            slice.limit(slice.position() + chunk)
                            input.put(slice)
                            pcm.data.position(pcm.data.position() + chunk)
                            codec.queueInputBuffer(index, 0, chunk, timeUs, 0)
                            fed += chunk
                        }
                    }
                }
                // Drain without waiting until all input is in; then wait for the last frames.
                val outIndex = codec.dequeueOutputBuffer(info, if (inputDone) TIMEOUT_US else 0L)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIndex >= 0 -> {
                        val encoded = codec.getOutputBuffer(outIndex)!!
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!isConfig && info.size > 0 && muxerStarted) {
                            encoded.position(info.offset)
                            encoded.limit(info.offset + info.size)
                            muxer.writeSampleData(track, encoded, info)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            if (muxerStarted) runCatching { muxer.stop() }
            muxer.release()
        }
    }
}
