package com.fersaiyan.cyanbridge.ai.live

import kotlin.math.abs

/**
 * Tiny local energy detector used only to schedule visual context around speech.
 * Gemini remains responsible for transcription and server-side VAD/turn taking.
 */
class GeminiLiveSpeechActivityDetector(
    // Keep the original conservative threshold used by the vision scheduler. A value of 100
    // caused processed Bluetooth/VOICE_COMMUNICATION noise to latch the detector active,
    // producing silent captures and preventing the next real utterance from creating a new edge.
    // Gemini audio itself is never gated by this detector.
    private val startThreshold: Int = 900,
    private val activeChunksToStart: Int = 2,
    // 15 x 40 ms chunks identifies a tail longer than Gemini's 500 ms server-VAD window.
    private val silentChunksToStop: Int = 15,
    /**
     * Inputs differ a lot in level (SCO, SCO while Wi-Fi Direct streams video, a glasses' own
     * stream), so speech counts once it is [floorRatio] times the tracked background level, between
     * [minThreshold] and [startThreshold].
     */
    @Volatile var minThreshold: Int = 250,
    @Volatile var floorRatio: Int = 4,
    private val levelLog: ((meanAbs: Int, floor: Int, threshold: Int) -> Unit)? = null,
    private val onChanged: (Boolean) -> Unit,
) {
    private var active = false

    /**
     * Whether the last offered chunk reached the current speech threshold on its own (no start or
     * stop hysteresis): the turn-tail hold streams such chunks and holds the others.
     */
    @Volatile var lastChunkSpeechLike = false
        private set
    private var activeChunks = 0
    private var silentChunks = 0
    private var noiseFloor = -1
    private var logChunks = 0
    private var logSum = 0L

    private fun threshold(): Int =
        if (noiseFloor < 0) startThreshold else (noiseFloor * floorRatio).coerceIn(minThreshold, startThreshold)

    fun reset() {
        val wasActive = active
        active = false
        activeChunks = 0
        silentChunks = 0
        if (wasActive) onChanged(false)
    }

    fun offerPcm16Le(bytes: ByteArray, length: Int = bytes.size): Boolean {
        if (length < 2) return active
        var sum = 0L
        var samples = 0
        var index = 0
        val boundedLength = length.coerceAtMost(bytes.size)
        while (index + 1 < boundedLength) {
            val lo = bytes[index].toInt() and 0xff
            val hi = bytes[index + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toInt()
            sum += abs(sample).toLong()
            samples++
            index += 2
        }
        if (samples == 0) return active
        val meanAbs = (sum / samples).toInt()
        val threshold = threshold()
        val speechLike = meanAbs >= threshold
        lastChunkSpeechLike = speechLike
        // Background level: follows quiet chunks quickly down and slowly up; speech never raises it.
        if (!active && !speechLike) {
            noiseFloor = when {
                noiseFloor < 0 -> meanAbs
                meanAbs < noiseFloor -> (noiseFloor + meanAbs) / 2
                else -> noiseFloor + maxOf(1, (meanAbs - noiseFloor) / 32)
            }
        }
        levelLog?.let { log ->
            logSum += meanAbs
            if (++logChunks >= 25) {
                log((logSum / logChunks).toInt(), noiseFloor, threshold)
                logChunks = 0
                logSum = 0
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
}
