package com.fersaiyan.cyanbridge.shared.plugins

/**
 * Listening plugins pause during a glasses question and resume on their own afterwards (owner 2026-12-08). Replaces
 * the rule that dropped plugin phrases during a question and for 15 s after it.
 *
 * Pure state machine: no clock and no threads of its own. The app drives it (app plugins/PluginQuestionPause) and
 * runs the actions it returns.
 *
 * - **Holds** are what keeps the plugins paused, by key: the question flow (wake word, AI button, photo button,
 *   `[camera]`, its follow-ups: one fixed key from its start to its end), the question's speech (one key per
 *   utterance, and the answer's playback) and an image question's follow-up listening window. The first hold pauses
 *   every running plugin ([Action.Pause]); acquiring a key again only refreshes it.
 * - **Resume**: once the last hold is released, the plugins that were paused resume [settleMs] later
 *   ([Action.Resume]), so the short gaps inside one question (answer spoken -> follow-up window opens) do not resume
 *   and pause them again. A hold acquired meanwhile cancels the resume. The 3-minute conversation window of the
 *   spoken questions is not a hold: plugins do not wait for it.
 * - A plugin that starts while the plugins are paused starts paused ([started] returns false) and resumes with the
 *   others. A plugin stopped meanwhile ([stopped]) never comes back. A plugin that was not running is never started.
 * - Safety: a hold older than [maxHoldMs] is dropped ([tick]), so a lost end signal cannot keep plugins paused.
 */
class QuestionPluginPause(
    val settleMs: Long = SETTLE_MS,
    val maxHoldMs: Long = MAX_HOLD_MS,
) {
    sealed interface Action {
        val pluginId: String

        /** Stop capturing and release the microphone and its route; no new model turn; stop the running one. */
        data class Pause(override val pluginId: String) : Action

        /** Capture again and process what was kept. */
        data class Resume(override val pluginId: String) : Action
    }

    enum class PluginState { RUNNING, PAUSED, STOPPED }

    /** Hold key -> when it was (last) acquired. */
    private val holds = LinkedHashMap<String, Long>()
    private var resumeAtMs: Long? = null
    private val running = LinkedHashSet<String>()
    private val paused = LinkedHashSet<String>()

    /** True from the first hold until the resume (no plugin model turn starts meanwhile). */
    val isPaused: Boolean get() = holds.isNotEmpty() || resumeAtMs != null

    val heldKeys: Set<String> get() = holds.keys.toSet()

    fun isHeld(key: String): Boolean = key in holds

    fun state(pluginId: String): PluginState = when (pluginId) {
        in running -> PluginState.RUNNING
        in paused -> PluginState.PAUSED
        else -> PluginState.STOPPED
    }

    /** A hold starts (or is refreshed): every running plugin pauses. */
    fun acquire(key: String, nowMs: Long): List<Action> {
        holds[key] = nowMs
        resumeAtMs = null
        if (running.isEmpty()) return emptyList()
        val actions = running.map { Action.Pause(it) }
        paused += running
        running.clear()
        return actions
    }

    /** A held key counts from [nowMs] again (a long question goes on); a key not held stays released. */
    fun refresh(key: String, nowMs: Long) {
        if (key in holds) holds[key] = nowMs
    }

    /** A hold ends; with none left the paused plugins resume [settleMs] later (at once with 0). Unknown keys: nothing. */
    fun release(key: String, nowMs: Long): List<Action> {
        if (holds.remove(key) == null) return emptyList()
        if (holds.isEmpty()) resumeAtMs = nowMs + settleMs
        return tick(nowMs)
    }

    /** Drops holds older than [maxHoldMs] and resumes the paused plugins when the settle time is over. */
    fun tick(nowMs: Long): List<Action> {
        if (holds.isNotEmpty()) {
            val expired = holds.filterValues { nowMs - it >= maxHoldMs }.keys
            if (expired.isNotEmpty()) {
                holds.keys.removeAll(expired)
                if (holds.isEmpty()) resumeAtMs = nowMs
            }
        }
        val at = resumeAtMs ?: return emptyList()
        if (holds.isNotEmpty() || nowMs < at) return emptyList()
        resumeAtMs = null
        if (paused.isEmpty()) return emptyList()
        val actions = paused.map { Action.Resume(it) }
        running += paused
        paused.clear()
        return actions
    }

    /** When [tick] has something to do next (the resume, or the oldest hold's expiry); null: nothing pending. */
    fun nextDeadlineMs(): Long? {
        val expiry = holds.values.minOrNull()?.plus(maxHoldMs)
        return listOfNotNull(resumeAtMs, expiry).minOrNull()
    }

    /**
     * A plugin starts listening. True: it may capture now. False: a question holds the plugins, it starts paused and
     * resumes with the others. Starting a plugin that is already known changes nothing.
     */
    fun started(pluginId: String): Boolean {
        if (pluginId in running) return true
        if (pluginId in paused) return false
        return if (isPaused) {
            paused += pluginId
            false
        } else {
            running += pluginId
            true
        }
    }

    /** The plugin was stopped (by the user, a voice command or its own error): it is never resumed. */
    fun stopped(pluginId: String) {
        running -= pluginId
        paused -= pluginId
    }

    companion object {
        /** After the last hold: covers the 0.5 s between an answer and the image question's follow-up window. */
        const val SETTLE_MS = 1_500L

        /** The longest a hold counts (SpokenQuestionSettings.answerSpeechTimeoutMs, 3 min). */
        const val MAX_HOLD_MS = 180_000L

        /** The question flow's hold, from its start to its end (follow-ups included). */
        const val QUESTION = "question"

        /** The question's answer while it plays. */
        const val ANSWER = "answer"

        fun speechKey(utteranceId: String): String = "speech:$utteranceId"

        fun followUpKey(id: Long): String = "follow_up:$id"
    }
}
