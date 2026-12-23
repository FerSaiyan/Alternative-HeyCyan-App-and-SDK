package com.fersaiyan.cyanbridge.plugins.walkingaid

/**
 * Narration pace. Fast narration (RuthVision's "continuous modes speed boost" idea: less silence after each
 * sentence) caps the Explore pause at [FAST_PAUSE_MS], retries sooner after an interrupted sentence and says two
 * groups in one sentence. Two groups are also said together at 1.5x speech or faster, where the pause between short
 * sentences takes longer than the words. The speech-rate maximum (2x) is unchanged: raising it needs a listening test.
 */
object WalkingAidPacing {
    const val FAST_PAUSE_MS = 300L
    const val TWO_GROUP_SPEECH_RATE = 1.5f

    fun pauseAfterSpeechMs(userPauseMs: Long, fast: Boolean): Long = if (fast) minOf(userPauseMs, FAST_PAUSE_MS) else userPauseMs

    /** Wait after a sentence that was cut off or failed, before looking for the next one. */
    fun retryDelayMs(fast: Boolean): Long = if (fast) 150L else 500L

    fun groupsPerUtterance(fast: Boolean, speechRate: Float): Int = if (fast || speechRate >= TWO_GROUP_SPEECH_RATE) 2 else 1

    /** Typical TTS pace at 1.0x (about 150 words a minute, plus the sentence's own pause). */
    private const val MS_PER_WORD_AT_1X = 400L
    private const val SENTENCE_PAUSE_MS = 250L

    /**
     * How many of [sentences] were already heard when the utterance was cut off after [elapsedMs]: each sentence counts
     * once its estimated end (words at [speechRate], plus a sentence pause) has passed. Without this, a cut-off pair
     * ("3 cars ahead. Car on your left.") counted as unheard and came back moments later with fresh counts
     * ("2 cars ahead. Car on your right."), which the listener hears as a repeat.
     */
    fun sentencesHeard(sentences: List<String>, elapsedMs: Long, speechRate: Float): Int {
        val rate = speechRate.coerceIn(0.5f, 4f)
        var endMs = 0L
        sentences.forEachIndexed { index, sentence ->
            val words = sentence.trim().split(Regex("\\s+")).count { it.isNotBlank() }.coerceAtLeast(1)
            endMs += (words * MS_PER_WORD_AT_1X / rate).toLong() + SENTENCE_PAUSE_MS
            if (elapsedMs < endMs) return index
        }
        return sentences.size
    }
}
