package com.fersaiyan.cyanbridge.ai.search

/**
 * Removes the source chips Google renders inline after an AI Overview's last sentence
 * ("… nos Estados Unidos. InfoMoney +", "… in 2026. Wikipedia +3") so they are not read out.
 *
 * Only a tail that looks like a chip goes: one ending in the chip's "+"/"+N" marker, or a single
 * word after a real sentence end. A period inside an abbreviation ("U.S.", "Dr.", "e.g.") is not a
 * sentence end, so "The next U.S. federal holiday is Christmas Day" is kept whole (it used to be
 * cut to "The next U.S." when the lead line had no final period).
 */
internal object AiOverviewChips {
    private const val MAX_MARKED_CHIP_CHARS = 60
    private const val MAX_BARE_CHIP_CHARS = 30
    private val MARKED_CHIP = Regex("""^.{1,$MAX_MARKED_CHIP_CHARS}?\s*\+\s*\d*$""")
    private val BARE_CHIP = Regex("""^\S{1,$MAX_BARE_CHIP_CHARS}$""")
    private val ABBREVIATIONS = setOf(
        "mr", "mrs", "ms", "dr", "st", "jr", "sr", "sra", "srs", "vs", "etc", "inc", "co", "no", "nº", "av", "prof", "dra",
    )

    fun strip(lead: String): String {
        val text = lead.trim()
        // Sentence ends from the last one backwards; the first that leaves a chip-like tail wins, and a
        // tail that is not chip-like stops the search (an earlier cut would drop real text).
        for (index in text.indices.reversed()) {
            val char = text[index]
            if (char !in ".!?…" || index == text.lastIndex || !text[index + 1].isWhitespace()) continue
            val tail = text.substring(index + 1).trim()
            if (MARKED_CHIP.matches(tail)) return text.substring(0, index + 1)
            if (char == '.' && isAbbreviation(text, index)) continue
            return if (BARE_CHIP.matches(tail)) text.substring(0, index + 1) else text
        }
        return text
    }

    /** True when the period at [index] ends an abbreviation such as "U.S.", "e.g." or "Dr.". */
    internal fun isAbbreviation(text: String, index: Int): Boolean {
        val start = text.lastIndexOfAny(charArrayOf(' ', '\t', '\n', '(', '"'), index - 1) + 1
        val word = text.substring(start, index)
        if (word.isEmpty()) return false
        // Initials: a single letter, optionally after earlier "X." parts ("U.S", "e.g", "D.C").
        if (word.split('.').all { it.length == 1 && it[0].isLetter() }) return true
        return word.lowercase() in ABBREVIATIONS
    }
}

/**
 * The lead of a Google AI Overview from the overview's rendered text (`innerText`). The lead is its first paragraph,
 * but Google splits it over several lines: the highlighted answer sits between accessibility markers on lines of its
 * own ("The U.S. federal minimum wage is ⏎ [Highlight start] ⏎ $7.25 per hour ⏎ [Highlight end] ⏎ for covered …"),
 * and a final period can be a line by itself. Lines are joined (markers dropped) up to the first real sentence end;
 * a source chip on its own lines ("U.S. Department of Labor (.gov) ⏎ +2") is not part of it. Reading only the first
 * line spoke "The U.S. federal minimum wage is" (emulator against live Google, 2026-12-02).
 */
internal object AiOverviewLead {
    private const val MAX_CHARS = 600
    private const val MAX_LINES = 12
    /** "[Highlight start]", "[Highlight end]" and their translations. */
    private val MARKER = Regex("""^\[[^\[\]]{2,40}]$""")
    private val NOT_TEXT = Regex("""^(AI Mode replied|function\s*\()""")
    /** A source chip's count line ("+", "+2"); the line before it is the source's name. */
    private val CHIP_COUNT = Regex("""^\+\s*\d*$""")

    fun from(overviewText: String): String {
        val lines = overviewText.split('\n').map { it.trim() }.filter { it.isNotEmpty() && !MARKER.matches(it) }
        val start = lines.indexOfFirst { line -> !NOT_TEXT.containsMatchIn(line) && line.any(Char::isLetterOrDigit) }
        if (start < 0) return ""
        val parts = mutableListOf<String>()
        for (line in lines.drop(start).take(MAX_LINES)) {
            if (CHIP_COUNT.matches(line)) {
                // The chip's source name went in just before: drop it and end the lead there.
                if (parts.size > 1) parts.removeAt(parts.lastIndex)
                break
            }
            parts += line
            val text = AiOverviewChips.strip(join(parts))
            if (endsSentence(text) || text.endsWith(':') || text.length >= MAX_CHARS) break
        }
        return AiOverviewChips.strip(join(parts))
    }

    /** True when [text] ends a sentence (a period that ends an abbreviation such as "U.S." does not). */
    fun endsSentence(text: String): Boolean {
        val trimmed = text.trimEnd().trimEnd('"', '”', ')')
        val last = trimmed.lastOrNull() ?: return false
        if (last !in ".!?…") return false
        return last != '.' || !AiOverviewChips.isAbbreviation(trimmed, trimmed.lastIndex)
    }

    /** Joins the lead's lines: a space between words, none before punctuation that starts a line ("."). */
    private fun join(parts: List<String>): String = buildString {
        for (part in parts) {
            if (isNotEmpty() && part.first() !in ".,;:!?)…") append(' ')
            append(part)
        }
    }
}
