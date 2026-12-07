package com.fersaiyan.cyanbridge.shared.live

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Tiny local energy detector used only to schedule visual context around speech and to cancel the
 * idle timer. Gemini remains responsible for transcription and server-side VAD/turn taking. Port of
 * Android 2.6.0's `GeminiLiveSpeechActivityDetector` (app/.../ai/live/GeminiLiveSpeechActivityDetector.kt):
 * the threshold follows the tracked background level ([floorRatio] times it, between [minThreshold]
 * and [startThreshold]), and [lastChunkSpeechLike] tells the turn-tail hold which chunks are voiced.
 *
 * Not thread-safe: [LiveSessionEngine] calls it from its confined scope only.
 */
class LiveSpeechActivityDetector(
    // Android's conservative ceiling: 100 let processed Bluetooth noise latch the detector.
    private val startThreshold: Int = 900,
    private val activeChunksToStart: Int = 2,
    // 15 x 40 ms chunks: a tail longer than Gemini's 500 ms server-VAD window.
    private val silentChunksToStop: Int = 15,
    /**
     * Inputs differ a lot in level (HFP, the iPhone microphone), so speech counts once it is
     * [floorRatio] times the tracked background level, between [minThreshold] and [startThreshold].
     */
    var minThreshold: Int = 250,
    var floorRatio: Int = 4,
    private val onChanged: (Boolean) -> Unit,
) {
    private var active = false
    private var activeChunks = 0
    private var silentChunks = 0
    private var noiseFloor = -1

    /**
     * Whether the last offered chunk reached the current speech threshold on its own (no start or
     * stop hysteresis): the turn-tail hold streams such chunks and holds the others.
     */
    var lastChunkSpeechLike = false
        private set

    val isActive: Boolean get() = active

    /** The threshold the next chunk is compared with (the ceiling until a background level is known). */
    val currentThreshold: Int
        get() = if (noiseFloor < 0) startThreshold else (noiseFloor * floorRatio).coerceIn(minThreshold, startThreshold)

    fun reset() {
        val wasActive = active
        active = false
        activeChunks = 0
        silentChunks = 0
        if (wasActive) onChanged(false)
    }

    fun offerPcm16Le(bytes: ByteArray, length: Int = bytes.size): Boolean {
        if (length < 2) return active
        val meanAbs = meanAbsPcm16Le(bytes, length.coerceAtMost(bytes.size)) ?: return active
        val speechLike = meanAbs >= currentThreshold
        lastChunkSpeechLike = speechLike
        // Background level: follows quiet chunks quickly down and slowly up; speech never raises it.
        if (!active && !speechLike) {
            noiseFloor = when {
                noiseFloor < 0 -> meanAbs
                meanAbs < noiseFloor -> (noiseFloor + meanAbs) / 2
                else -> noiseFloor + maxOf(1, (meanAbs - noiseFloor) / 32)
            }
        }

        if (!active) {
            if (speechLike) {
                activeChunks++
                if (activeChunks >= activeChunksToStart) {
                    active = true
                    silentChunks = 0
                    onChanged(true)
                }
            } else {
                activeChunks = 0
            }
            return active
        }

        if (speechLike) {
            silentChunks = 0
        } else {
            silentChunks++
            if (silentChunks >= silentChunksToStop) {
                active = false
                activeChunks = 0
                silentChunks = 0
                onChanged(false)
            }
        }
        return active
    }

    companion object {
        /** Mean absolute sample value of little-endian PCM16; null for an empty buffer. */
        fun meanAbsPcm16Le(bytes: ByteArray, length: Int = bytes.size): Int? {
            var sum = 0L
            var samples = 0
            var index = 0
            while (index + 1 < length) {
                val lo = bytes[index].toInt() and 0xff
                val hi = bytes[index + 1].toInt()
                sum += abs(((hi shl 8) or lo).toShort().toInt()).toLong()
                samples++
                index += 2
            }
            return if (samples == 0) null else (sum / samples).toInt()
        }
    }
}

/**
 * Streaming mono resampler for microphone input: float samples at the hardware rate (48 kHz phone
 * mic, 16 or 8 kHz Bluetooth HFP) to PCM16 at [outputRate]. Linear interpolation like Android's
 * `PcmResampler.resampleMono16` (GeminiLiveState.kt), but stateful across buffers so the phase and
 * the last sample carry over (no click every tap buffer), with a moving-average low-pass before
 * decimation.
 */
class LiveInputResampler(private val outputRate: Int = LiveProtocol.INPUT_SAMPLE_RATE_HZ) {
    private var inputRate = 0.0
    private var step = 1.0
    private var position = 0.0
    private var previous = 0f
    private var window = FloatArray(1)
    private var windowSum = 0f
    private var windowIndex = 0
    private var windowFill = 0

    fun reset() {
        inputRate = 0.0
        position = 0.0
        previous = 0f
        windowSum = 0f
        windowIndex = 0
        windowFill = 0
    }

    /** Resamples [count] samples of [input] recorded at [sampleRate] Hz. */
    fun process(input: FloatArray, count: Int = input.size, sampleRate: Double): ShortArray {
        if (count <= 0 || sampleRate <= 0.0) return ShortArray(0)
        if (sampleRate != inputRate) configure(sampleRate)
        val filtered = FloatArray(count)
        for (i in 0 until count) filtered[i] = lowPass(input[i])
        val out = ArrayList<Short>((count / step).toInt() + 2)
        while (true) {
            val left = floor(position).toInt()
            if (left + 1 >= count) break
            val fraction = (position - left).toFloat()
            val a = if (left < 0) previous else filtered[left]
            val b = filtered[left + 1]
            out += floatToPcm16(a + (b - a) * fraction)
            position += step
        }
        position -= count
        previous = filtered[count - 1]
        return out.toShortArray()
    }

    private fun configure(sampleRate: Double) {
        inputRate = sampleRate
        step = sampleRate / outputRate
        position = 0.0
        previous = 0f
        val taps = floor(step).toInt().coerceIn(1, 16)
        window = FloatArray(taps)
        windowSum = 0f
        windowIndex = 0
        windowFill = 0
    }

    private fun lowPass(sample: Float): Float {
        if (window.size == 1) return sample
        windowSum += sample - window[windowIndex]
        window[windowIndex] = sample
        windowIndex = (windowIndex + 1) % window.size
        if (windowFill < window.size) windowFill++
        return windowSum / windowFill
    }

    companion object {
        fun floatToPcm16(sample: Float): Short =
            (sample * 32767f).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}

/** Splits a PCM16 byte stream into fixed packets ([LiveProtocol.INPUT_CHUNK_BYTES], 40 ms at 16 kHz). */
class LivePcmChunker(private val chunkBytes: Int = LiveProtocol.INPUT_CHUNK_BYTES) {
    private val buffer = ByteArray(chunkBytes)
    private var filled = 0

    fun reset() {
        filled = 0
    }

    fun append(bytes: ByteArray, emit: (ByteArray) -> Unit) {
        var offset = 0
        while (offset < bytes.size) {
            val take = minOf(chunkBytes - filled, bytes.size - offset)
            bytes.copyInto(buffer, destinationOffset = filled, startIndex = offset, endIndex = offset + take)
            filled += take
            offset += take
            if (filled == chunkBytes) {
                emit(buffer.copyOf())
                filled = 0
            }
        }
    }
}

/** Little-endian PCM16 packing helpers shared by the platform audio code. */
object LivePcm {
    fun toLittleEndianBytes(samples: ShortArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val value = samples[i].toInt()
            bytes[i * 2] = (value and 0xff).toByte()
            bytes[i * 2 + 1] = ((value shr 8) and 0xff).toByte()
        }
        return bytes
    }

    /** PCM16 LE to floats in [-1, 1) (model speech for a Float32 player). */
    fun toFloats(pcm: ByteArray): FloatArray {
        val samples = pcm.size / 2
        return FloatArray(samples) { i ->
            val lo = pcm[i * 2].toInt() and 0xff
            val hi = pcm[i * 2 + 1].toInt()
            ((hi shl 8) or lo).toShort() / 32768f
        }
    }

    /** Duration of [bytes] of mono PCM16 at [sampleRate]. */
    fun durationMs(bytes: Int, sampleRate: Int): Long = bytes.toLong() * 1_000L / (sampleRate * 2L)
}

/**
 * Keeps Gemini's own voice out of a microphone that has no echo canceller (the glasses' HFP
 * microphone: iOS voice processing is never used on it). While the reply plays, and for [tailMs]
 * after (Bluetooth output latency plus room decay), microphone PCM is replaced by silence of the
 * same length, so the stream stays continuous for Gemini's VAD. Speech clearly louder than the echo
 * heard so far ([bargeInRatio] times its decaying peak, and at least [minBargeInRms]) passes, and
 * keeps passing for [hangoverMs]; [minBargeInRms] = MAX_VALUE (the headset setting) never lets it.
 * Port of Android 2.6.0's `PlaybackEchoGate` (app/.../ai/live/GeminiLiveInputRoute.kt).
 *
 * Not thread-safe: [LiveSessionEngine] calls it from its confined scope only.
 */
class PlaybackEchoGate(
    private val clock: () -> Long,
    var tailMs: Long = 500,
    private val bargeInRatio: Double = 4.0,
    /** Speech this loud (and [bargeInRatio] times the echo) passes as an interruption; MAX_VALUE = never. */
    var minBargeInRms: Double = 2_000.0,
    private val hangoverMs: Long = 600,
) {
    private var playbackEndsAt = Long.MIN_VALUE / 2
    private var echoPeak = 0.0
    private var openUntil = 0L

    /** [durationMs] of reply audio was queued for playback now. */
    fun onPlayback(durationMs: Long) {
        val now = clock()
        playbackEndsAt = maxOf(playbackEndsAt, now) + durationMs
    }

    /** Queued reply audio was dropped (interruption, end). */
    fun onPlaybackFlushed() {
        playbackEndsAt = minOf(playbackEndsAt, clock())
    }

    /** When the queued reply audio has played out (the [clock] time base). */
    fun playbackEndsAt(): Long = playbackEndsAt

    /** True while [filter] would silence quiet input (reply playing, or within its tail). */
    fun gating(playingNow: Boolean = false): Boolean = playingNow || clock() < playbackEndsAt + tailMs

    /**
     * PCM16LE mono in; the same array, or silence of the same length. [playingNow]: the platform
     * says its player still plays (e.g. it started late), which also gates.
     */
    fun filter(pcm: ByteArray, playingNow: Boolean = false): ByteArray {
        val now = clock()
        if (!playingNow && now >= playbackEndsAt + tailMs) {
            echoPeak = 0.0
            return pcm
        }
        if (now < openUntil) return pcm
        val level = rms(pcm)
        if (level >= minBargeInRms && level >= echoPeak * bargeInRatio && echoPeak > 0.0) {
            openUntil = now + hangoverMs
            return pcm
        }
        echoPeak = maxOf(level, echoPeak * ECHO_PEAK_DECAY)
        return ByteArray(pcm.size)
    }

    /** Forgets the reply and the echo estimate (a new session). */
    fun reset() {
        playbackEndsAt = Long.MIN_VALUE / 2
        echoPeak = 0.0
        openUntil = 0L
    }

    private fun rms(pcm: ByteArray): Double {
        val samples = pcm.size / 2
        if (samples == 0) return 0.0
        var sum = 0.0
        for (i in 0 until samples) {
            val sample = ((pcm[i * 2 + 1].toInt() shl 8) or (pcm[i * 2].toInt() and 0xFF)).toShort().toDouble()
            sum += sample * sample
        }
        return sqrt(sum / samples)
    }

    private companion object {
        /** Per 20 ms frame: the echo estimate halves in about 0.3 s. */
        const val ECHO_PEAK_DECAY = 0.955
    }
}

/**
 * Microphone packets captured before Gemini's `setupComplete` (while the token and the socket are
 * being set up, or while a window rotates), kept in order and capped at [maxBytes] (the oldest
 * packets are dropped). Port of Android 2.6.0's `GeminiLivePreSetupAudio`. Not thread-safe:
 * [LiveSessionEngine] uses it from its confined scope only.
 */
class LivePreSetupAudio(private val maxBytes: Int = MAX_BYTES) {
    private val packets = ArrayDeque<ByteArray>()
    private var bytes = 0

    val isEmpty: Boolean get() = packets.isEmpty()
    val size: Int get() = packets.size

    /** Copies [packet] (capture buffers may be reused) and drops the oldest packets over the cap. */
    fun add(packet: ByteArray) {
        if (packet.isEmpty()) return
        packets.addLast(packet.copyOf())
        bytes += packet.size
        while (bytes > maxBytes && packets.isNotEmpty()) bytes -= packets.removeFirst().size
    }

    /** Hands every packet to [send] in capture order and empties the buffer. */
    fun drain(send: (ByteArray) -> Unit) {
        while (packets.isNotEmpty()) {
            val packet = packets.removeFirst()
            bytes -= packet.size
            send(packet)
        }
    }

    fun clear() {
        packets.clear()
        bytes = 0
    }

    companion object {
        /** About 5 s of 16 kHz mono PCM16. */
        const val MAX_BYTES = 5 * LiveProtocol.INPUT_SAMPLE_RATE_HZ * 2
    }
}
