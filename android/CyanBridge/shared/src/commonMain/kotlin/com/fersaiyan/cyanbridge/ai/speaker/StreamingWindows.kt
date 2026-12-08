package com.fersaiyan.cyanbridge.ai.speaker

import com.fersaiyan.cyanbridge.shared.audio.PcmEnergy

/**
 * Scoring while recording (Android StreamingSpeakerCheck, LatencyExperiments test flag): which 2 s windows of a question
 * can be scored before it ends, so that the check after the endpoint reuses them.
 *
 * The check ([SpeakerGatePolicy.scoringWindows]) trims the recording to its speech ([SpeakerMath.speechBounds]: 5
 * frames before the first voiced 20 ms frame, frames counted from the first sample) and cuts windows every second from
 * there ([SpeakerMath.windowStarts]). The start is known as soon as the first voiced frame is recorded, so every window
 * that starts there plus whole seconds can be scored once its samples are in. Only the end-aligned tail window, and the
 * single tiled window of speech shorter than one window, depend on where speech ends.
 */
class StreamingWindows(private val windowSamples: Int) {
    private var framesSeen = 0
    private var firstVoicedFrame = -1
    private var next = 0

    /** [recorded] holds the first [size] samples of the recording; returns the window starts that became complete. */
    fun feed(recorded: ShortArray, size: Int): List<Int> {
        while ((framesSeen + 1) * SpeakerMath.FRAME_SAMPLES <= size) {
            if (firstVoicedFrame < 0 &&
                PcmEnergy.rms(recorded, framesSeen * SpeakerMath.FRAME_SAMPLES, SpeakerMath.FRAME_SAMPLES) >= SpeakerMath.VOICED_RMS
            ) {
                firstVoicedFrame = framesSeen
            }
            framesSeen++
        }
        if (firstVoicedFrame < 0) return emptyList()
        val speechStart = (firstVoicedFrame - PAD_FRAMES).coerceAtLeast(0) * SpeakerMath.FRAME_SAMPLES
        val ready = mutableListOf<Int>()
        while (true) {
            val start = speechStart + next * SpeakerMath.SAMPLE_RATE
            if (start + windowSamples > size) break
            ready += start
            next++
        }
        return ready
    }

    companion object {
        /** SpeakerMath.trimToSpeech's default context before the first voiced frame. */
        const val PAD_FRAMES = 5

        /**
         * The windows the check of the finished [pcm] scores, by first sample in [pcm]; empty when it scores the tiled
         * window of short speech, or nothing.
         */
        fun picked(pcm: ShortArray, windowSamples: Int): List<Int> {
            val bounds = SpeakerMath.speechBounds(pcm) ?: return emptyList()
            val starts = SpeakerMath.windowStarts(bounds.last + 1 - bounds.first, windowSamples, minSamples = SpeakerGatePolicy.MIN_SCORED_SAMPLES)
                ?: return emptyList()
            return SpeakerGatePolicy.spread(starts).map { bounds.first + it }
        }
    }
}
