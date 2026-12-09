package com.fersaiyan.cyanbridge.shared.dailyfacts

import com.fersaiyan.cyanbridge.shared.format.formatLocalDate
import com.fersaiyan.cyanbridge.shared.format.formatLocalDateTime
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import kotlin.coroutines.cancellation.CancellationException

/**
 * Port of Android ChatMemoryExtractor: asks the chat model for the facts the user stated in one chat turn.
 * [textReply] is the provider's one-off completion (Android: AiAssistantRouter.textReply at background priority).
 */
class ChatMemoryExtractor(private val textReply: suspend (String) -> String) {
    data class Extracted(
        val candidateUserFacts: List<String> = emptyList(),
        val candidateDailyFacts: List<String> = emptyList(),
    )

    suspend fun extract(userMessage: String, assistantReply: String, date: String): Result<Extracted> = runCatching {
        val raw = textReply(buildPrompt(date = date, userMessage = userMessage, assistantReply = assistantReply))
        val obj = AndroidJson.parseObject(extractJsonObject(raw))

        fun arr(key: String): List<String> {
            val a = obj.optArray(key) ?: AndroidJsonArray(emptyList())
            return (0 until a.length).mapNotNull { i -> a.optString(i).trim().takeIf { it.isNotBlank() } }
        }

        Extracted(
            candidateUserFacts = arr("candidate_user_facts"),
            candidateDailyFacts = arr("candidate_daily_facts"),
        )
    }

    internal fun buildPrompt(date: String, userMessage: String, assistantReply: String): String = buildString {
        appendLine("You are a memory extraction module for a personal assistant app.")
        appendLine("Your job: extract CANDIDATE facts that were EXPLICITLY stated by the user.")
        appendLine()
        appendLine("OUTPUT FORMAT:")
        appendLine("- Return ONLY one JSON object. No markdown. No extra text.")
        appendLine("- Schema: {\"candidate_user_facts\": string[], \"candidate_daily_facts\": string[]}")
        appendLine()
        appendLine("RULES:")
        appendLine("- Only extract facts that the USER clearly stated. Do NOT infer.")
        appendLine("- Do NOT include secrets: passwords, tokens, API keys, private identifiers.")
        appendLine("- Keep each fact short (1 line).")
        appendLine("- candidate_user_facts = durable/stable facts about the user (preferences, identity, recurring projects).")
        appendLine("- candidate_daily_facts = events/tasks the user did TODAY ($date).")
        appendLine("- If none, return empty arrays.")
        appendLine()
        appendLine("TODAY: $date")
        appendLine("USER MESSAGE:")
        appendLine(userMessage.trim().take(2500))
        appendLine()
        appendLine("ASSISTANT REPLY (context only; do NOT extract facts from it):")
        appendLine(assistantReply.trim().take(1500))
    }

    private fun extractJsonObject(text: String): String {
        val s = text.trim()
        if (s.startsWith("{") && s.endsWith("}")) return s

        // Strip ``` fences if present
        val fenceStart = s.indexOf("```")
        if (fenceStart >= 0) {
            val fenceEnd = s.indexOf("```", fenceStart + 3)
            if (fenceEnd > fenceStart) {
                val inner = s.substring(fenceStart + 3, fenceEnd).replaceFirst("json", "").trim()
                if (inner.startsWith("{") && inner.endsWith("}")) return inner
            }
        }

        // Balanced brace scan
        var depth = 0
        var start = -1
        for (i in s.indices) {
            val c = s[i]
            if (c == '{') {
                if (depth == 0) start = i
                depth++
            } else if (c == '}') {
                if (depth > 0) depth--
                if (depth == 0 && start >= 0) return s.substring(start, i + 1)
            }
        }
        throw IllegalArgumentException("Could not extract JSON object")
    }
}

/**
 * Port of Android ChatMemoryAutoUpdater, run after each normal chat reply (ChatThreadBackend.onReplyStored):
 * candidate USER facts go to user_facts_candidates/YYYY-MM-DD.md (reviewed later), candidate DAILY facts to
 * daily_facts/YYYY-MM-DD.md as drafts. Same switches (chat_memory_prefs) and the same 25 s throttle.
 */
class ChatMemoryAutoUpdater(
    private val memory: LocalAgentMemory,
    private val extractor: ChatMemoryExtractor,
    private val prefs: DailyFactsPrefs = MemoryPrefsDailyFacts,
    private val now: () -> Long = ::platformCurrentTimeMillis,
) {
    data class Applied(
        val addedCandidateUserFacts: Int = 0,
        val addedDailyFacts: Int = 0,
    )

    private val dailyFacts = DailyFactsStorage(memory)
    private val candidates = CandidateUserFactsStorage(memory)

    suspend fun extractAndStore(
        userMessage: String,
        assistantReply: String,
        date: String = formatLocalDate(now()),
        throttleMs: Long = 25_000L,
    ): Applied {
        try {
            val current = now()
            if (current - prefs.lastExtractAtMs < throttleMs) return Applied()
            if (!prefs.autoSaveDailyFacts && !prefs.extractUserFactCandidates) return Applied()
            prefs.lastExtractAtMs = current

            val extracted = extractor.extract(userMessage = userMessage, assistantReply = assistantReply, date = date)
                .getOrElse {
                    if (it is CancellationException) throw it
                    PlatformLogger.w(TAG, "Extraction failed: ${it.message}")
                    return Applied()
                }

            var addedCand = 0
            var addedDaily = 0
            if (prefs.extractUserFactCandidates && extracted.candidateUserFacts.isNotEmpty()) {
                val before = candidates.load(date).size
                candidates.append(date, extracted.candidateUserFacts)
                addedCand = (candidates.load(date).size - before).coerceAtLeast(0)
            }
            if (prefs.autoSaveDailyFacts && extracted.candidateDailyFacts.isNotEmpty()) {
                val before = dailyFacts.load(date).draft.size
                dailyFacts.appendDraft(date, extracted.candidateDailyFacts)
                addedDaily = (dailyFacts.load(date).draft.size - before).coerceAtLeast(0)
            }
            return Applied(addedCandidateUserFacts = addedCand, addedDailyFacts = addedDaily)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            PlatformLogger.w(TAG, "extractAndStore failed: ${t.message}")
            return Applied()
        }
    }

    private companion object {
        const val TAG = "ChatMemoryAuto"
    }
}

/**
 * Port of Android TranscriptCandidateFactsAppender: up to eight sentences of a transcribed recording become candidate
 * user facts of the recording's day ("Transcribed audio 14:05: …"), reviewed in a daily review chat.
 */
class TranscriptCandidateFacts(memory: LocalAgentMemory) {
    private val candidates = CandidateUserFactsStorage(memory)

    /** [fromGlassesSync] is Android's GLASSES_SYNC_P2P capture source ("Glasses audio" instead of "Transcribed audio"). */
    fun appendFromTranscript(startedAtMs: Long, transcript: String, fromGlassesSync: Boolean = false): Int {
        val facts = transcriptToCandidateFacts(startedAtMs, transcript, fromGlassesSync)
        if (facts.isEmpty()) return 0
        candidates.append(formatLocalDate(startedAtMs), facts)
        return facts.size
    }

    internal fun transcriptToCandidateFacts(startedAtMs: Long, transcript: String, fromGlassesSync: Boolean): List<String> {
        val cleaned = transcript
            .replace('\r', '\n')
            .replace(Regex("[\\t ]+"), " ")
            .trim()
        if (cleaned.isBlank()) return emptyList()

        val timeLabel = formatLocalDateTime(startedAtMs).substringAfter(' ')
        val prefix = if (fromGlassesSync) "Glasses audio" else "Transcribed audio"

        val out = ArrayList<String>()
        val seen = LinkedHashSet<String>()
        val segments = cleaned
            .split(Regex("\\n+|(?<=[.!?])\\s+"))
            .map { it.trim() }
            .filter { it.length >= 14 }
        for (segment in segments) {
            val normalized = segment
                .lowercase()
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            if (normalized.length < 10 || !seen.add(normalized)) continue
            val clipped = if (segment.length > 190) segment.take(187).trimEnd() + "..." else segment
            out += "$prefix $timeLabel: $clipped"
            if (out.size >= 8) break
        }
        return out
    }
}
