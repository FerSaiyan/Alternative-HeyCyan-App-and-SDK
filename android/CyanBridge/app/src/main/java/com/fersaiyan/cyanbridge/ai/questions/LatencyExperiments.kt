package com.fersaiyan.cyanbridge.ai.questions

import android.content.Context
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

/**
 * Spoken-question latency features (branch perf/early-start). ON by default since 2026-12-07 (owner decision); the
 * `latency_experiments` pref is the kill switch. One flag turns on:
 * - early start: at a tentative end of speech ([tentativeSilenceMs] of silence) a local model starts the question's
 *   turn while the endpoint keeps listening for its full second; speech that resumes cancels that turn. Nothing is
 *   spoken before the endpoint and the voice check (SpokenQuestionFlow; only for models on the phone, see
 *   AndroidSpokenQuestionPorts.prefillBeforeVerdict);
 * - the "Answer only my voice" check scores each 2 s window while the question is recorded (StreamingSpeakerCheck),
 *   so after the endpoint at most the last window is left;
 * - after the load a voice question starts at the press, its system turn is primed in the background (smarter loading).
 *
 * Instrumentation can force it with [override]; [setEnabled] flips the kill switch (no Settings switch).
 */
object LatencyExperiments {
    /** Instrumentation: forces the flag on or off (null: the debug pref decides). */
    @Volatile var override: Boolean? = null

    /** Silence after speech that counts as a tentative end (the endpoint itself waits 1.0 s). */
    @Volatile var tentativeSilenceMs: Long = 500L

    fun enabled(context: Context): Boolean = override ?: QuestionRouting.latencyExperiments[context]

    /** Kill switch: false turns all three features off (stored, any build). */
    fun setEnabled(context: Context, enabled: Boolean) {
        QuestionRouting.latencyExperiments[context] = enabled
    }
}
