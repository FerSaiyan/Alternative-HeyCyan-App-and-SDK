package com.fersaiyan.cyanbridge.plugins.visualdiary

import com.fersaiyan.cyanbridge.shared.format.formatLocalDateTime

/** What a glasses picture becomes in the day's memory: one sentence, kept as a candidate fact until the user reviews it. */
object VisualDiaryNotes {
    private const val DEFAULT_PROMPT =
        "Describe this scene in one concise sentence focusing on meaningful context (people, activity, location, tools, text on screen)."

    /** A smaller file is no picture. */
    const val MIN_PHOTO_BYTES = 1024
    private const val MAX_FACT_CHARS = 190

    fun prompt(custom: String?): String = custom?.takeIf { it.isNotBlank() } ?: DEFAULT_PROMPT

    /** The first line of the model's reply; null when it said nothing. */
    fun sentence(reply: String): String? = reply.trim()
        .lineSequence()
        .map { it.trim() }
        .firstOrNull { it.isNotBlank() }
        ?.removePrefix("- ")
        ?.removePrefix("* ")
        ?.trim()
        ?.takeIf { it.isNotBlank() }

    fun fact(description: String, takenAtMs: Long): String {
        val cleaned = description
            .trim()
            .removePrefix("- ")
            .removePrefix("* ")
            .replace(Regex("\\s+"), " ")
            .trim()
        val clipped = if (cleaned.length > MAX_FACT_CHARS) cleaned.take(MAX_FACT_CHARS - 3).trimEnd() + "..." else cleaned
        return "Glasses scene ${formatLocalDateTime(takenAtMs).takeLast(5)}: $clipped"
    }
}
