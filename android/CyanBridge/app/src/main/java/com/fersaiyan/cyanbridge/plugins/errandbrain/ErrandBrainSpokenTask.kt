package com.fersaiyan.cyanbridge.plugins.errandbrain

/**
 * The task of a SMART `[remind]` reply ("Call Ana in 1 hour", "Pagar a conta de luz"), which the decision model already
 * wrote in a few words: a reminder when it names a relative time ("in N minutes/hours" in the app's languages), else a
 * plain task. No cloud call, unlike the listening service's notes.
 */
internal object ErrandBrainSpokenTask {
    data class Reminder(val title: String, val atMs: Long)

    private const val MINUTE_MS = 60_000L
    private const val HOUR_MS = 60 * MINUTE_MS

    // "in 20 minutes", "em 1 hora", "en 2 horas", "in 5 Minuten", "dans 10 minutes", "tra 3 ore", "fra 1 ora", "через 5 минут".
    private val RELATIVE_TIME = Regex(
        // Letter lookarounds instead of \b: JVM and Android disagree on \b for Cyrillic.
        """(?iu)(?<![\p{L}\d])(?:in|em|en|dans|tra|fra|через)\s+(\d{1,4})\s*""" +
            """(min(?:s|ute|utes|uten|uto|utos|uti)?|минут\p{L}*|h|hrs?|hours?|horas?|stunden?|heures?|or[ae]|час\p{L}*)(?![\p{L}\d])""",
    )

    /** A reminder when [task] names a relative time, else null (a plain task). */
    fun reminderOf(task: String, nowMs: Long): Reminder? {
        val match = RELATIVE_TIME.find(task) ?: return null
        val quantity = match.groupValues[1].toLongOrNull()?.takeIf { it > 0 } ?: return null
        val unit = match.groupValues[2].lowercase()
        val hours = unit.startsWith("h") || unit.startsWith("stund") || unit.startsWith("heure") ||
            unit.startsWith("or") || unit.startsWith("час")
        val title = cleanTitle(task.removeRange(match.range)) ?: return null
        return Reminder(title, nowMs + quantity * if (hours) HOUR_MS else MINUTE_MS)
    }

    /**
     * The task's title: its words without a leading request phrase ("Remind me to…", "Add a reminder to…": the model
     * copied one into 7 of 16 host payloads, 2026-12-06), trailing punctuation and doubled spaces; null when nothing is left.
     */
    fun cleanTitle(task: String): String? =
        task.replace(Regex("\\s{2,}"), " ").trim().replace(REQUEST_PREFIX, "").trim('.', ',', ';', ':', '!').trim().take(MAX_TITLE)
            .replaceFirstChar { it.uppercaseChar() }.takeIf { it.isNotBlank() }

    private const val MAX_TITLE = 100

    // Request words in front of the task, in the app's languages (only at the start; the rest is the task).
    private val REQUEST_PREFIX = Regex(
        "(?iu)^(?:please\\s+)?(?:remind me(?: to)?|add (?:a )?reminder(?: to)?|add to my list:?|remember to|don'?t let me forget(?: to)?|" +
            "(?:me )?lembre(?:-me)?(?: de)?|lembrar de|adicione(?: à lista)?:?|recuérdame(?: que)?|erinnere mich(?: daran)?(?:,)?|" +
            "rappelle-moi(?: de)?|ricordami(?: di)?|напомни(?: мне)?|提醒我)\\s+",
    )
}
