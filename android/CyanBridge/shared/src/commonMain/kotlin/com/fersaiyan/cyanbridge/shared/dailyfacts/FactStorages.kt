package com.fersaiyan.cyanbridge.shared.dailyfacts

/** Port of Android DailyFactsStorage: the day's draft facts and the confirmed ones, as Markdown bullet lists. */
class DailyFactsStorage(private val memory: LocalAgentMemory) {
    data class State(
        val date: String,
        val draft: List<String>,
        val confirmed: List<String>,
    )

    fun load(date: String): State {
        memory.ensureSeedFiles()
        val draftFacts = parseMarkdownFacts(memory.readText(LocalAgentMemoryLayout.dailyFacts(date)))
        val confirmedFacts = parseMarkdownFacts(memory.readText(LocalAgentMemoryLayout.confirmedDailyFacts(date)))
        return State(date = date, draft = draftFacts, confirmed = confirmedFacts)
    }

    fun writeDraft(date: String, facts: List<String>) {
        val uniq = uniqueClean(facts)
        memory.writeText(
            LocalAgentMemoryLayout.dailyFacts(date),
            "# Daily facts ($date)\n\n" + uniq.joinToString("\n") { "- $it" } + "\n",
        )
    }

    fun appendDraft(date: String, facts: List<String>) {
        if (facts.isEmpty()) return
        val current = parseMarkdownFacts(memory.readText(LocalAgentMemoryLayout.dailyFacts(date)))
        writeDraft(date, current + facts)
    }

    fun appendConfirmed(date: String, facts: List<String>) {
        val existing = parseMarkdownFacts(memory.readText(LocalAgentMemoryLayout.confirmedDailyFacts(date)))
        val merged = uniqueClean(existing + facts)
        memory.writeText(
            LocalAgentMemoryLayout.confirmedDailyFacts(date),
            "# Confirmed daily facts ($date)\n\n" + merged.joinToString("\n") { "- $it" } + "\n",
        )
    }

    fun removeFromDraft(date: String, facts: List<String>) {
        val current = parseMarkdownFacts(memory.readText(LocalAgentMemoryLayout.dailyFacts(date)))
        val removeSet = uniqueClean(facts)
            .map(::normalizeFactForMatching)
            .filter { it.isNotBlank() }
            .toSet()
        val remaining = current.filterNot { removeSet.contains(normalizeFactForMatching(it)) }
        writeDraft(date, remaining)
    }

    private fun uniqueClean(items: List<String>): List<String> {
        val byNorm = LinkedHashSet<String>()
        val out = ArrayList<String>()
        for (item in items) {
            val c = item.trim().removePrefix("- ").removePrefix("* ").trim()
            if (c.isBlank()) continue
            val norm = normalizeFactForMatching(c)
            if (norm.isBlank()) continue
            if (byNorm.add(norm)) out.add(c)
        }
        return out
    }

    private fun normalizeFactForMatching(value: String): String = value
        .lowercase()
        .replace(Regex("[^a-z0-9\\s]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(260)
}

/** Port of Android CandidateUserFactsStorage: user facts found in chats, waiting for the user's approval. */
class CandidateUserFactsStorage(private val memory: LocalAgentMemory) {
    fun load(date: String): List<String> {
        memory.ensureSeedFiles()
        return parseMarkdownFacts(memory.readText(LocalAgentMemoryLayout.userFactsCandidates(date)))
    }

    fun append(date: String, facts: List<String>) {
        if (facts.isEmpty()) return
        memory.ensureSeedFiles()
        val merged = uniqueClean(load(date) + facts)
        memory.writeText(
            LocalAgentMemoryLayout.userFactsCandidates(date),
            "# Candidate user facts ($date)\n\n" + merged.joinToString("\n") { "- $it" } + "\n",
        )
    }

    fun remove(date: String, facts: List<String>) {
        if (facts.isEmpty()) return
        memory.ensureSeedFiles()
        val current = load(date)
        val removeSet = uniqueClean(facts).map { it.lowercase() }.toSet()
        val remaining = current.filterNot { removeSet.contains(it.lowercase()) }
        memory.writeText(
            LocalAgentMemoryLayout.userFactsCandidates(date),
            "# Candidate user facts ($date)\n\n" + remaining.joinToString("\n") { "- $it" } + "\n",
        )
    }

    private fun uniqueClean(items: List<String>): List<String> {
        val set = LinkedHashSet<String>()
        for (item in items) {
            val c = item.trim().removePrefix("- ").removePrefix("* ").trim()
            if (c.isNotBlank()) set.add(c)
        }
        return set.toList()
    }
}

/** Port of Android UserFactsStorage: USER_FACTS.md, appended to without rewriting manual edits. */
class UserFactsStorage(private val memory: LocalAgentMemory) {
    fun normalizedFacts(): Set<String> {
        memory.ensureSeedFiles()
        return parseExistingFacts(memory.readText(LocalAgentMemoryLayout.USER_FACTS)).toSet()
    }

    fun appendUniqueFacts(facts: List<String>) {
        val clean = facts.map { it.trim() }.filter { it.isNotBlank() }
        if (clean.isEmpty()) return

        memory.ensureSeedFiles()
        val cur = memory.readText(LocalAgentMemoryLayout.USER_FACTS)
        val existing = parseExistingFacts(cur)

        val sb = StringBuilder(cur.ifBlank { "# User Facts\n\n" }.trimEnd())
        var added = 0
        for (fact in clean) {
            val key = normalize(fact)
            if (key.isBlank()) continue
            if (existing.contains(key)) continue
            // Avoid accidentally storing secrets / passwords.
            if (looksSensitive(fact)) continue
            sb.append("\n- ").append(fact.trim())
            existing.add(key)
            added++
        }
        if (added > 0) {
            sb.append("\n")
            memory.writeText(LocalAgentMemoryLayout.USER_FACTS, sb.toString())
        }
    }

    private fun parseExistingFacts(md: String): MutableSet<String> {
        val set = linkedSetOf<String>()
        md.lineSequence()
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .filterNot { it.startsWith("#") }
            .forEach { line ->
                val key = normalize(line.removePrefix("- ").removePrefix("* ").trim())
                if (key.isNotBlank()) set.add(key)
            }
        return set
    }

    private fun normalize(s: String): String = s.trim().lowercase()
        .replace(Regex("[^a-z0-9\\s]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun looksSensitive(s: String): Boolean {
        val t = s.lowercase()
        if (t.contains("password") || t.contains("passwd") || t.contains("token") || t.contains("apikey") || t.contains("api key")) return true
        // crude: long digit sequences often indicate codes/ids
        return Regex("\\d{6,}").containsMatchIn(s)
    }
}

/** Bullet lines of a facts file (Android parseMarkdownFacts / parseMarkdownBullets, which are the same). */
internal fun parseMarkdownFacts(md: String): List<String> = md.lineSequence()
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
