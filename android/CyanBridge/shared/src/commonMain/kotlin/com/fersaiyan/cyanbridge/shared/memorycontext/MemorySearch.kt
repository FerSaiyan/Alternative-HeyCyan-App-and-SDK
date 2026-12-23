package com.fersaiyan.cyanbridge.shared.memorycontext

import kotlin.math.sqrt

/** The local 64-bucket word-hash vector memory search ranks with (Android stores the same vectors per chunk). */
object LocalTextEmbedding {
    const val DIM = 64

    fun embed(text: String): FloatArray {
        val out = FloatArray(DIM)
        val tokens = text
            .lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .map { it.trim() }
            .filter { it.length >= 2 }
            .take(2048)

        if (tokens.isEmpty()) return out

        for (token in tokens) {
            val idx = (token.hashCode().toLong() and 0x7fffffffL).toInt() % DIM
            out[idx] += 1f
        }

        var norm = 0f
        for (v in out) norm += v * v
        norm = sqrt(norm)
        if (norm > 0f) {
            for (i in out.indices) out[i] = out[i] / norm
        }
        return out
    }

    fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || b.isEmpty()) return 0f
        val n = minOf(a.size, b.size)
        var dot = 0f
        for (i in 0 until n) dot += a[i] * b[i]
        return dot
    }
}

/**
 * The memory lines relevant to a question: confirmed daily facts, today's summary and (Android) screen text, ranked by
 * shared words plus [LocalTextEmbedding] similarity. The caller reads the lines and drops what its privacy mode does
 * not allow before they come here.
 */
object MemorySearch {
    /** One line: [raw] is what is searched, [display] what the prompt shows. */
    class Candidate(val raw: String, val display: String, val date: String)

    /** The "## Relevant memory" block, or "" when nothing matches. */
    fun relevantBlock(
        queryText: String,
        facts: List<Candidate>,
        summary: List<Candidate>,
        screen: List<Candidate> = emptyList(),
        topFacts: Int,
        topSummaryLines: Int,
        topScreenHits: Int = 3,
        maxChars: Int,
    ): String {
        val tokens = tokenizeQuery(queryText)
        if (tokens.isEmpty()) return ""
        val factHits = scoreAndSelect(facts, tokens, topFacts)
        val summaryHits = scoreAndSelect(summary, tokens, topSummaryLines)
        val screenHits = scoreAndSelect(screen, tokens, topScreenHits)
        if (factHits.isEmpty() && summaryHits.isEmpty() && screenHits.isEmpty()) return ""

        val block = buildString {
            appendLine("## Relevant memory")

            if (factHits.isNotEmpty()) {
                appendLine("### Confirmed daily facts")
                factHits.forEach { appendLine("- ${it.display}") }
                appendLine()
            }

            if (summaryHits.isNotEmpty()) {
                appendLine("### Daily summary")
                summaryHits.forEach { appendLine("- ${it.display}") }
                appendLine()
            }

            if (screenHits.isNotEmpty()) {
                appendLine("### Screen OCR")
                screenHits.forEach { appendLine("- ${it.display}") }
            }
        }.trim()

        return if (block.length <= maxChars) block else block.take(maxChars).trimEnd() + "..."
    }

    /** The confirmed facts of [day] as candidates; other days than [today] show their date. */
    fun factCandidates(facts: List<String>, day: String, today: String): List<Candidate> = facts.mapNotNull { fact ->
        val clean = fact.trim()
        if (clean.isBlank()) null else Candidate(raw = clean, display = if (day == today) clean else "($day) $clean", date = day)
    }

    fun summaryCandidates(markdown: String, date: String): List<Candidate> =
        parseMarkdownLines(markdown).map { Candidate(raw = it, display = it, date = date) }

    fun tokenizeQuery(text: String): List<String> =
        text.lowercase()
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .map { it.trim() }
            .filter { it.length >= 3 }
            .filterNot { it in STOPWORDS }
            .distinct()

    /** [date] and the days before it ([days] in all, 1 to 31), newest first; just [date] when it is not yyyy-MM-dd. */
    fun lookbackDates(date: String, days: Int): List<String> {
        val parts = date.split("-").map { it.toIntOrNull() }
        val (y, m, d) = parts.takeIf { it.size == 3 && it.all { part -> part != null } }?.map { it!! } ?: return listOf(date)
        var year = y
        var month = m
        var day = d
        return List(days.coerceIn(1, 31)) {
            val text = "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
            day--
            if (day == 0) {
                month--
                if (month == 0) {
                    month = 12
                    year--
                }
                day = daysInMonth(year, month)
            }
            text
        }
    }

    private fun daysInMonth(year: Int, month: Int): Int = when (month) {
        2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
        4, 6, 9, 11 -> 30
        else -> 31
    }

    private fun scoreAndSelect(candidates: List<Candidate>, tokens: List<String>, topK: Int): List<Candidate> {
        if (candidates.isEmpty()) return emptyList()
        val queryVector = LocalTextEmbedding.embed(tokens.joinToString(" "))

        val scored = candidates.mapNotNull { c ->
            val hay = c.raw.lowercase()
            val lexical = tokens.count { hay.contains(it) }
            val semantic = LocalTextEmbedding.cosine(LocalTextEmbedding.embed(c.raw), queryVector)
            val score = lexical.toDouble() + semantic.toDouble()
            if (score > 0.0) c to score else null
        }

        return scored
            .sortedWith(
                compareByDescending<Pair<Candidate, Double>> { it.second }
                    .thenByDescending { it.first.date }
                    .thenBy { it.first.display.length },
            )
            .map { it.first }
            .distinctBy { it.display.lowercase() }
            .take(topK)
    }

    private fun parseMarkdownLines(md: String): List<String> =
        md.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .filterNot { it.startsWith("#") }
            .map {
                when {
                    it.startsWith("- ") -> it.removePrefix("- ").trim()
                    it.startsWith("* ") -> it.removePrefix("* ").trim()
                    else -> it
                }
            }
            .filter { it.isNotBlank() && it != "-" }
            .toList()

    private val STOPWORDS: Set<String> = setOf(
        "the", "and", "for", "with", "that", "this", "from", "into", "what", "when",
        "how", "who", "why", "are", "was", "were", "can", "could", "should", "would",
        "will", "just", "like", "your", "you", "about", "have", "has", "had", "then",
        "que", "para", "com", "uma", "nao", "isso", "essa", "esse", "foi", "tem",
        "tinha", "como", "porque", "por", "das", "dos", "uns", "umas",
    )
}
