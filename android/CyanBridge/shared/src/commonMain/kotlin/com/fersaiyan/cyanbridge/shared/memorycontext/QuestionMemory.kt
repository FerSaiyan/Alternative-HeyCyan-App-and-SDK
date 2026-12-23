package com.fersaiyan.cyanbridge.shared.memorycontext

import com.fersaiyan.cyanbridge.shared.assistant.AssistantMemorySelection
import com.fersaiyan.cyanbridge.shared.dailyfacts.CandidateUserFactsStorage
import com.fersaiyan.cyanbridge.shared.dailyfacts.DailyFactsStorage
import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemory
import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemoryLayout
import com.fersaiyan.cyanbridge.shared.settings.MemoryPrivacyMode

/** The memory system turn of a question that has text (the transcript path): files, search hits and pending facts. */
object QuestionMemoryPrompt {
    /** How much memory goes along: [light] for the latency-sensitive voice questions, else the full bounded context. */
    fun build(
        source: MemoryContextSource,
        queryText: String,
        date: String,
        light: Boolean,
        /** [MemorySearch.relevantBlock] and other search hits, already joined. */
        retrieval: String,
        draftFacts: List<String>,
        candidateFacts: List<String>,
    ): String {
        val extraSections = mutableListOf<MemoryContextBuilder.Section>()
        if (retrieval.isNotBlank()) {
            extraSections += MemoryContextBuilder.Section(title = "Relevant memory (search hits)", content = retrieval)
        }

        val relevantDraft = AssistantMemorySelection.selectRelevant(draftFacts, queryText, maxItems = if (light) 1 else 4)
        if (relevantDraft.isNotEmpty()) {
            extraSections += MemoryContextBuilder.Section(
                title = "Today's draft daily facts (unconfirmed)",
                content = relevantDraft.joinToString("\n") { "- $it" },
            )
        }

        val relevantCandidates = AssistantMemorySelection.selectRelevant(candidateFacts, queryText, maxItems = if (light) 1 else 3)
        if (relevantCandidates.isNotEmpty()) {
            extraSections += MemoryContextBuilder.Section(
                title = "Candidate user facts (pending review)",
                content = relevantCandidates.joinToString("\n") { "- $it" },
            )
        }

        val builder = MemoryContextBuilder(
            maxAgentPersonaChars = if (light) 300 else 1_200,
            maxUserFactsChars = if (light) 400 else 1_400,
            maxConfirmedDailyFactsChars = if (light) 350 else 1_800,
            maxDailySummaryChars = if (light) 300 else 2_200,
            maxTotalChars = if (light) 1_800 else 6_500,
        )
        return builder.build(source, date, extraSections).systemMessage
    }
}

/**
 * Memory for questions on a host whose memory is the Markdown folder ([LocalAgentMemory]: iOS). Android builds the same
 * texts over its encrypted vault. A locked vault reads as empty, so nothing is added then.
 */
class QuestionMemory(
    private val memory: LocalAgentMemory,
    private val privacyMode: () -> MemoryPrivacyMode,
    private val summaryGeneratedAtMs: (String) -> Long,
) {
    private val source = object : MemoryContextSource {
        override fun read(path: String): String = memory.readText(path)

        override fun ensureSeedFiles() = memory.ensureSeedFiles()

        override fun summaryDatesDesc(): List<String> =
            memory.files.list(LocalAgentMemoryLayout.DAILY_SUMMARIES_DIR)
                .map { it.removeSuffix(".md") }
                .filter { DATE.matches(it) }
                .distinct()
                .sortedDescending()
                .take(30)

        override fun summaryGeneratedAtMs(date: String): Long = this@QuestionMemory.summaryGeneratedAtMs(date)
    }

    /**
     * Android MemoryPolicyService.isEligibleForRetrieval for these files: they are never marked for a cloud index, so
     * the two (not yet available) cloud memory modes search nothing.
     */
    private val searchable: Boolean
        get() = when (privacyMode()) {
            MemoryPrivacyMode.PRIVATE_LOCAL, MemoryPrivacyMode.ENCRYPTED_SYNC -> true
            MemoryPrivacyMode.FAST_CLOUD_MEMORY, MemoryPrivacyMode.CONFIDENTIAL_CLOUD_BETA -> false
        }

    /** The query-free core for a question sent as its recording ([SpokenMemoryCore]). */
    fun spokenCore(): String = safely {
        val date = memory.today()
        SpokenMemoryCore.compact(
            userFacts = memory.readText(LocalAgentMemoryLayout.USER_FACTS),
            confirmedDailyFacts = memory.readText(LocalAgentMemoryLayout.confirmedDailyFacts(date)),
            dailySummary = memory.readText(LocalAgentMemoryLayout.dailySummary(date)),
        )
    }

    /** The memory system turn for a transcribed question (Android RagProfile.LIGHT). */
    fun forTranscript(queryText: String): String = safely {
        val date = memory.today()
        // A locked vault adds nothing at all, not even the prompt's frame.
        if (memory.readText(LocalAgentMemoryLayout.AGENT_PERSONA).isBlank()) memory.ensureSeedFiles()
        if (memory.readText(LocalAgentMemoryLayout.AGENT_PERSONA).isBlank()) return@safely ""
        val storage = DailyFactsStorage(memory)
        QuestionMemoryPrompt.build(
            source = source,
            queryText = queryText,
            date = date,
            light = true,
            retrieval = search(queryText, date, storage),
            draftFacts = if (searchable) storage.load(date).draft else emptyList(),
            candidateFacts = if (searchable) CandidateUserFactsStorage(memory).load(date) else emptyList(),
        )
    }

    private fun search(queryText: String, date: String, storage: DailyFactsStorage): String {
        if (!searchable) return ""
        return MemorySearch.relevantBlock(
            queryText = queryText,
            facts = MemorySearch.lookbackDates(date, LOOKBACK_DAYS)
                .flatMap { day -> MemorySearch.factCandidates(storage.load(day).confirmed, day, date) },
            summary = MemorySearch.summaryCandidates(memory.readText(LocalAgentMemoryLayout.dailySummary(date)), date),
            topFacts = 2,
            topSummaryLines = 1,
            maxChars = 500,
        )
    }

    private fun safely(block: () -> String): String = runCatching(block).getOrDefault("")

    private companion object {
        const val LOOKBACK_DAYS = 3
        val DATE = Regex("\\d{4}-\\d{2}-\\d{2}")
    }
}
