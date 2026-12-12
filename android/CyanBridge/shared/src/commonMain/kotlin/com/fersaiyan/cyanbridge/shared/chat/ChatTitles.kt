package com.fersaiyan.cyanbridge.shared.chat

import com.fersaiyan.cyanbridge.shared.ai.ErrorReplyText

/** Chat thread titles made from the user's first question; error texts must never be one. */
object ChatTitles {
    /** The stores' title for a chat without one (and for a chat started with only a photo or voice note). */
    const val NEW_CHAT = "New chat"

    /** Longest title, ellipsis included: the length cloud titles were already cut to. */
    const val MAX_LENGTH = 48

    private val WHITESPACE = Regex("\\s+")

    /**
     * The first line of [question], whitespace collapsed, cut at a word boundary to [MAX_LENGTH] with "…".
     * [NEW_CHAT] when there is no text (only a photo or voice note was sent).
     */
    fun fromQuestion(question: String): String {
        val text = ChatImageMarkup.stripImage(question.trim())
            .lineSequence()
            .map { it.replace(WHITESPACE, " ").trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: return NEW_CHAT
        if (text.length <= MAX_LENGTH) return text
        var cut = text.substring(0, MAX_LENGTH - 1)
        if (cut.last().isHighSurrogate()) cut = cut.dropLast(1)
        val space = cut.lastIndexOf(' ')
        // Cut at the last word boundary unless that drops more than half the room (one very long word).
        if (space >= MAX_LENGTH / 2) cut = cut.substring(0, space)
        return cut.trimEnd(' ', ',', ';', ':', '.', '-') + "…"
    }

    /** True when [title] is a failure message ([ErrorReplyText]) rather than a title. */
    fun looksLikeError(title: String): Boolean = ErrorReplyText.looksLikeError(title)

    /** The title to show: a stored error text is replaced by the chat's first question (nothing is rewritten). */
    inline fun forDisplay(title: String, firstUserMessage: () -> String?): String {
        if (!looksLikeError(title)) return title
        return firstUserMessage()?.let(::fromQuestion) ?: NEW_CHAT
    }
}
