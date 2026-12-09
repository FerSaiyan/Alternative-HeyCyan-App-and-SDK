package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs

/**
 * The spoken-question latency features of Android's LatencyExperiments, on by default since 2026-12-07 (owner
 * decision): early start (a model on the phone starts the question's turn at a tentative end of speech,
 * [SpokenQuestionSettings.earlyStart]) and the "Answer only my voice" check scoring the question while it is
 * recorded. One stored kill switch for both apps (AssistantPrefs.QuestionRouting.latencyExperiments); Android reads it
 * through LatencyExperiments, iOS here.
 */
object SpokenLatencyFeatures {
    /** Silence after speech that counts as a tentative end (Android LatencyExperiments.tentativeSilenceMs; the endpoint waits longer). */
    const val TENTATIVE_SILENCE_MS = 500L

    fun enabled(): Boolean = AssistantPrefs.QuestionRouting.latencyExperiments.get()
}
