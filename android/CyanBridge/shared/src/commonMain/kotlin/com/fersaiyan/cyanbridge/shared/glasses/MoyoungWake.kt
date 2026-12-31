package com.fersaiyan.cyanbridge.shared.glasses

/**
 * MoYoung glasses report no wake word: their own assistant starts to send speech, in many pieces, some of them still after
 * the phone ended it. Only the first piece after a pause is a wake.
 */
class MoyoungWake {
    private var lastAt: Long? = null

    /** A piece of speech, or the start of the dialogue, arrived at [now]; true when it is a new wake. */
    fun isNew(now: Long): Boolean {
        val previous = lastAt
        lastAt = now
        return previous == null || now - previous >= GAP_MS
    }

    companion object {
        const val GAP_MS = 3_000L
    }
}
