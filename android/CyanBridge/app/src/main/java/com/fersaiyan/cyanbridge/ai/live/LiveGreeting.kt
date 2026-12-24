package com.fersaiyan.cyanbridge.ai.live

/**
 * Gemini's own first words in a session that starts without a question, so the user hears that Live is ready.
 * Whatever comes first from the user drops them. Local speech energy alone only delays them: it may be noise.
 */
internal class LiveGreeting(private val clockMs: () -> Long) {
    private var pending = false
    private var speaking = false
    private var quietSinceMs = 0L

    val isPending: Boolean @Synchronized get() = pending

    @Synchronized
    fun arm() {
        pending = true
        speaking = false
        quietSinceMs = 0L
    }

    /** The user asked something, Gemini already talks, or the session ended. */
    @Synchronized
    fun drop() {
        pending = false
    }

    @Synchronized
    fun onSpeechActivity(active: Boolean) {
        if (speaking && !active) quietSinceMs = clockMs() + TRANSCRIPT_WAIT_MS
        speaking = active
    }

    /** How long to wait before asking again; 0: greet now (once); null: dropped. */
    @Synchronized
    fun waitMs(): Long? = when {
        !pending -> null
        speaking -> POLL_MS
        else -> (quietSinceMs - clockMs()).coerceIn(0L, POLL_MS).also { if (it == 0L) pending = false }
    }

    companion object {
        private const val POLL_MS = 200L
        /** Real speech has reached Gemini's transcription by then. */
        private const val TRANSCRIPT_WAIT_MS = 1_500L

        const val PROMPT = "The user just started a live conversation and has not spoken yet. Greet them briefly and listen."
        const val PROMPT_WITH_VIEW =
            "The user just started a live conversation and has not spoken yet. The image is what their glasses see now. " +
                "Greet them briefly, say in one short sentence what you see, and listen."
    }
}
