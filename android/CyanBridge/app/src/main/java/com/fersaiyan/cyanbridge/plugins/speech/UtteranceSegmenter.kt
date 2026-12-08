package com.fersaiyan.cyanbridge.plugins.speech

/**
 * Cuts a continuous 16 kHz stream into utterances by voice energy (frames marked voiced by the caller, the glasses
 * questions' threshold): an utterance starts after [startVoicedMs] of voice, keeps [preRollMs] before it, and ends after
 * [endSilenceMs] of silence or at [maxMs]. Shorter than [minVoicedMs] of voice is dropped (a cough, a click).
 */
class UtteranceSegmenter(
    private val sampleRate: Int = 16_000,
    private val startVoicedMs: Int = 60,
    private val endSilenceMs: Int = 700,
    private val maxMs: Int = 15_000,
    private val preRollMs: Int = 300,
    private val minVoicedMs: Int = 300,
) {
    private val preRoll = ArrayDeque<ShortArray>()
    private var preRollSamples = 0
    private val current = ArrayList<ShortArray>()
    private var currentSamples = 0
    private var inUtterance = false
    private var voicedRunMs = 0
    private var silenceMs = 0
    private var voicedMs = 0

    /** Feeds one frame; returns a finished utterance, or null. */
    fun feed(frame: ShortArray, voiced: Boolean): ShortArray? {
        val frameMs = frame.size * 1000 / sampleRate
        if (!inUtterance) {
            preRoll.addLast(frame); preRollSamples += frame.size
            while (preRollSamples - preRoll.first().size >= preRollMs * sampleRate / 1000) preRollSamples -= preRoll.removeFirst().size
            voicedRunMs = if (voiced) voicedRunMs + frameMs else 0
            if (voicedRunMs >= startVoicedMs) {
                inUtterance = true
                current.addAll(preRoll); currentSamples = preRollSamples
                preRoll.clear(); preRollSamples = 0
                voicedMs = voicedRunMs; silenceMs = 0
            }
            return null
        }
        current.add(frame); currentSamples += frame.size
        if (voiced) { voicedMs += frameMs; silenceMs = 0 } else silenceMs += frameMs
        val tooLong = currentSamples * 1000L / sampleRate >= maxMs
        if (silenceMs < endSilenceMs && !tooLong) return null
        val keep = voicedMs >= minVoicedMs
        val out = if (keep) join() else null
        reset()
        return out
    }

    private fun join(): ShortArray {
        val out = ShortArray(currentSamples)
        var at = 0
        for (f in current) { f.copyInto(out, at); at += f.size }
        return out
    }

    private fun reset() {
        current.clear(); currentSamples = 0
        inUtterance = false; voicedRunMs = 0; silenceMs = 0; voicedMs = 0
    }
}
