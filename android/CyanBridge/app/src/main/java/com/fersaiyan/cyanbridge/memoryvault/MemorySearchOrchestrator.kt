package com.fersaiyan.cyanbridge.memoryvault

import android.content.Context
import com.fersaiyan.cyanbridge.localagent.dailyfacts.DailyFactsStorage
import com.fersaiyan.cyanbridge.localagent.memory.LocalAgentMemoryRoomIndex
import com.fersaiyan.cyanbridge.localagent.memory.LocalAgentMemoryStore
import com.fersaiyan.cyanbridge.shared.memorycontext.MemorySearch
import com.fersaiyan.cyanbridge.shared.settings.MemoryPrivacyMode
import java.io.File
import java.util.Locale

object MemorySearchOrchestrator {
    data class SearchParams(
        val lookbackDaysFacts: Int,
        val topFacts: Int,
        val topSummaryLines: Int,
        val topScreenHits: Int,
        val maxChars: Int,
    )

    suspend fun buildRelevantMemoryBlock(
        context: Context,
        queryText: String,
        date: String,
        params: SearchParams,
    ): String {
        if (MemorySearch.tokenizeQuery(queryText).isEmpty()) return ""

        val mode = MemoryModeManager.getSelectedMode(context)

        val factCandidates = buildFactCandidates(context, mode, date, params.lookbackDaysFacts)
        val summaryFile = LocalAgentMemoryStore.dailySummaryFileForDate(context, date)
        val summaryCandidates = if (isEligible(context, mode, summaryFile)) {
            MemorySearch.summaryCandidates(LocalAgentMemoryStore.readText(summaryFile), date)
        } else {
            emptyList()
        }

        // Each source on its own: a failing full-text search must not drop the facts and summaries.
        val screenHits = runCatching {
            LocalAgentMemoryRoomIndex.searchScreenCaptures(
                query = queryText,
                limit = params.topScreenHits,
                context = context,
            )
        }.onFailure { android.util.Log.w("MemorySearch", "screen text search failed: ${it.message}") }
            .getOrDefault(emptyList())
            .mapNotNull { hit ->
            val line = hit.snippet.trim().replace("[", "").replace("]", "").ifBlank { hit.text.trim() }
            if (line.isBlank()) return@mapNotNull null
            MemorySearch.Candidate(
                raw = line,
                display = "(${formatTime(hit.tsMs)}) ${hit.packageName.orEmpty()}: ${line.take(220)}",
                date = formatDate(hit.tsMs),
            )
        }

        return MemorySearch.relevantBlock(
            queryText = queryText,
            facts = factCandidates,
            summary = summaryCandidates,
            screen = screenHits,
            topFacts = params.topFacts,
            topSummaryLines = params.topSummaryLines,
            topScreenHits = params.topScreenHits,
            maxChars = params.maxChars,
        )
    }

    private fun isEligible(context: Context, mode: MemoryPrivacyMode, file: File): Boolean {
        val memoryRef = MemoryRefMapper.forFile(context, file)
        val policy = MemoryPolicyService.getPolicyBlocking(memoryRef)
            ?: MemoryPolicyService.classifyForMemoryRef(context, memoryRef = memoryRef, text = "")
        return MemoryPolicyService.isEligibleForRetrieval(mode, policy)
    }

    private fun buildFactCandidates(
        context: Context,
        mode: MemoryPrivacyMode,
        date: String,
        lookbackDays: Int,
    ): List<MemorySearch.Candidate> =
        MemorySearch.lookbackDates(date, lookbackDays)
            .filter { day -> isEligible(context, mode, LocalAgentMemoryStore.confirmedDailyFactsFileForDate(context, day)) }
            .flatMap { day ->
                val facts = runCatching { DailyFactsStorage.load(context, day).confirmed }.getOrDefault(emptyList())
                MemorySearch.factCandidates(facts, day, date)
            }

    private fun formatDate(tsMs: Long): String {
        return java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date(tsMs))
    }

    private fun formatTime(tsMs: Long): String {
        return java.text.SimpleDateFormat("HH:mm", Locale.US).format(java.util.Date(tsMs))
    }

}
