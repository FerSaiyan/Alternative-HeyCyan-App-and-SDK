package com.fersaiyan.cyanbridge.ai.image

import android.os.SystemClock
import android.util.Log

/**
 * The delay a person feels: from the end of their spoken question (last voiced audio, not the end of
 * the trailing silence that closes the recording) to the first answer audio. Log only.
 */
internal object QuestionLatency {
    private const val TAG = "QuestionLatency"
    private const val STALE_MS = 60_000L

    @Volatile private var speechEndedAt = 0L

    fun onSpeechEnded(elapsedRealtimeMs: Long) {
        speechEndedAt = elapsedRealtimeMs
    }

    fun onAnswerAudioStarted() {
        val ended = speechEndedAt
        if (ended == 0L) return
        speechEndedAt = 0L
        val delay = SystemClock.elapsedRealtime() - ended
        if (delay in 0..STALE_MS) Log.i(TAG, "Answer audio started $delay ms after the question's speech ended")
    }
}
