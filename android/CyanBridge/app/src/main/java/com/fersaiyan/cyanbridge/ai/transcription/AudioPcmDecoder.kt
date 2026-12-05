package com.fersaiyan.cyanbridge.ai.transcription

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Decodes an audio file (any format MediaExtractor reads; 16-bit PCM WAV directly) to mono 16-bit PCM. */
object AudioPcmDecoder {
    class Pcm(val samples: ShortArray, val sampleRate: Int)

    fun decodeMono(input: File): Pcm =
        readPcmWav(input) ?: decodeWithMediaCodec(input)

    /** Mono float samples in [-1, 1] at [rate] Hz (linear resampling when the file has another rate). */
    fun decodeMonoFloat(input: File, rate: Int): FloatArray {
        val pcm = decodeMono(input)
        val samples = if (pcm.sampleRate == rate) pcm.samples else resampleLinear(pcm.samples, pcm.sampleRate, rate)
        return FloatArray(samples.size) { samples[it] / 32768f }
    }

    internal fun resampleLinear(input: ShortArray, inputRate: Int, outputRate: Int): ShortArray {
        require(inputRate > 0 && outputRate > 0)
        if (input.isEmpty() || inputRate == outputRate) return input.copyOf()
        val outputSize = ((input.size.toLong() * outputRate) / inputRate).toInt().coerceAtLeast(1)
        return ShortArray(outputSize) { index ->
            val source = index.toDouble() * inputRate / outputRate
            val before = source.toInt().coerceIn(0, input.lastIndex)
            val after = (before + 1).coerceAtMost(input.lastIndex)
            val fraction = source - before
            (input[before] + (input[after] - input[before]) * fraction).toInt()
                .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    /** 16-bit PCM WAV (any channel count, downmixed); null for anything else. */
    private fun readPcmWav(input: File): Pcm? {
        if (!input.name.endsWith(".wav", ignoreCase = true)) return null
        RandomAccessFile(input, "r").use { f ->
            val header = ByteArray(12)
            if (f.read(header) != 12 || String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(header, 8, 4, Charsets.US_ASCII) != "WAVE"
            ) return null
            var channels = 0; var rate = 0; var bits = 0; var format = 0
            val chunk = ByteArray(8)
            while (f.read(chunk) == 8) {
                val id = String(chunk, 0, 4, Charsets.US_ASCII)
                val size = ByteBuffer.wrap(chunk, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                when (id) {
                    "fmt " -> {
                        val fmt = ByteArray(size.toInt()); f.readFully(fmt)
                        val b = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                        format = b.short.toInt(); channels = b.short.toInt(); rate = b.int; b.int; b.short; bits = b.short.toInt()
                    }
                    "data" -> {
                        if (format != 1 || bits != 16 || channels < 1 || rate <= 0) return null
                        val bytes = ByteArray(minOf(size, f.length() - f.filePointer).toInt()); f.readFully(bytes)
                        val shorts = ShortArray(bytes.size / 2)
                        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
                        return Pcm(downmixToMono(shorts, channels), rate)
                    }
                    else -> f.seek(f.filePointer + size + (size and 1))
                }
            }
        }
        return null
    }

    private fun decodeWithMediaCodec(input: File): Pcm {
        val extractor = MediaExtractor()
        extractor.setDataSource(input.absolutePath)
        var trackIndex = -1
        var inputFormat: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")) {
                trackIndex = i; inputFormat = f; break
            }
        }
        if (trackIndex < 0 || inputFormat == null) {
            extractor.release()
            throw IllegalStateException("No audio track found in ${input.name}")
        }
        extractor.selectTrack(trackIndex)
        val decoder = MediaCodec.createDecoderByType(inputFormat.getString(MediaFormat.KEY_MIME) ?: "audio/mp4a-latm")
        decoder.configure(inputFormat, null, null, 0)
        decoder.start()
        var sampleRate = runCatching { inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(16_000)
        var channels = runCatching { inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(1)
        var encoding = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && inputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            inputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            2
        }
        val pcm = ByteArrayOutputStream(256 * 1024)
        val info = MediaCodec.BufferInfo()
        var inputDone = false
        var outputDone = false
        try {
            while (!outputDone) {
                // Feed every free input buffer, then drain every ready output, without waiting while there is work
                // (one buffer per pass with 10 ms waits made a 5-minute AAC chunk take ~30 s on a mid-range phone).
                while (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(0)
                    if (inIndex < 0) break
                    val inBuffer = decoder.getInputBuffer(inIndex) ?: break
                    val size = extractor.readSampleData(inBuffer, 0)
                    if (size < 0) {
                        decoder.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
                when (val outIndex = decoder.dequeueOutputBuffer(info, 2_000)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = decoder.outputFormat
                        if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE)) sampleRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && f.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                            encoding = f.getInteger(MediaFormat.KEY_PCM_ENCODING)
                        }
                    }
                    else -> if (outIndex >= 0) {
                        val out = decoder.getOutputBuffer(outIndex)
                        if (out != null && info.size > 0) {
                            out.position(info.offset); out.limit(info.offset + info.size)
                            val shorts = if (encoding == 4) floatBufferToShorts(out) else bufferToShortsLE(out)
                            pcm.write(shortsToBytesLE(downmixToMono(shorts, channels)))
                        }
                        decoder.releaseOutputBuffer(outIndex, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }
        } finally {
            runCatching { decoder.stop() }
            runCatching { decoder.release() }
            runCatching { extractor.release() }
        }
        return Pcm(bytesToShortsLE(pcm.toByteArray()), sampleRate.coerceAtLeast(8_000))
    }

    internal fun bufferToShortsLE(buf: ByteBuffer): ShortArray {
        val bytes = ByteArray(buf.remaining()); buf.get(bytes)
        return bytesToShortsLE(bytes)
    }

    internal fun bytesToShortsLE(bytes: ByteArray): ShortArray {
        val out = ShortArray(bytes.size / 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(out)
        return out
    }

    internal fun floatBufferToShorts(buf: ByteBuffer): ShortArray {
        val bytes = ByteArray(buf.remaining()); buf.get(bytes)
        val floats = FloatArray(bytes.size / 4)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats)
        return ShortArray(floats.size) {
            (floats[it].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }

    internal fun downmixToMono(interleaved: ShortArray, channels: Int): ShortArray {
        if (channels <= 1) return interleaved
        val frames = interleaved.size / channels
        if (frames <= 0) return shortArrayOf()
        val out = ShortArray(frames)
        var read = 0
        for (f in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) sum += interleaved[read++].toInt()
            out[f] = (sum / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    internal fun shortsToBytesLE(samples: ShortArray): ByteArray {
        val bb = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bb.asShortBuffer().put(samples)
        return bb.array()
    }
}
