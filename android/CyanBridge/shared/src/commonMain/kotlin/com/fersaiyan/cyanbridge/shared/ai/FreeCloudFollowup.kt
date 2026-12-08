package com.fersaiyan.cyanbridge.shared.ai

import kotlin.concurrent.Volatile

/**
 * Free cloud follow-ups (owner 2026-12-08): only the first question of a conversation uses up one of the day's free
 * cloud questions. The relay's reply to a free answer carries a follow-up token (`free_cloud_followup`, website
 * lib/relay-free-cloud.ts); the app sends it back as [HEADER] on continued turns only, and the relay then does not
 * count the request (at most 5 follow-ups per counted question, the token lives 3.5 min after each answer). Without
 * the token, or with an invalid or expired one, the relay counts the request as a new question.
 *
 * A continued turn is a question inside the open conversation's window (SpokenConversation.CONTINUE_WITHIN_MS: the
 * relay request then carries the earlier turns as `history`), or a request [markNextContinues] flagged: the second
 * request of the same question (a `[camera]` photo answer) and the classic photo flow's follow-up.
 */
object FreeCloudFollowup {
    const val HEADER = "X-Free-Cloud-Followup"

    /** A [markNextContinues] mark is used by the next relay request within this time, else dropped. */
    const val MARK_VALID_MS = 60_000L

    @Volatile private var token: RelayTicket? = null
    @Volatile private var markedUntilMs = 0L

    /** A reply carried a follow-up token ([RelayEventStream.freeCloudFollowup]); it replaces the previous one. */
    fun offer(followup: RelayTicket) {
        token = followup
    }

    /** The next relay question request continues the open conversation, though it sends no history. */
    fun markNextContinues(nowMs: Long) {
        markedUntilMs = nowMs + MARK_VALID_MS
    }

    /**
     * Headers for a relay question request: the follow-up token when the request continues the conversation
     * ([continued], or a pending [markNextContinues]) and the token is still valid; none otherwise. A mark is used once.
     */
    fun headers(continued: Boolean, nowMs: Long): Map<String, String> {
        val marked = markedUntilMs > nowMs
        markedUntilMs = 0L
        if (!continued && !marked) return emptyMap()
        val current = token?.takeIf { it.expiresAtMs > nowMs && it.value.isNotBlank() } ?: return emptyMap()
        return mapOf(HEADER to current.value)
    }

    /** Tests, and an account change: forget the token and any mark. */
    fun reset() {
        token = null
        markedUntilMs = 0L
    }
}
