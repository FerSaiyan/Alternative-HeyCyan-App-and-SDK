package com.fersaiyan.cyanbridge.localagent.userfacts

import android.content.Context
import com.fersaiyan.cyanbridge.ai.router.BackgroundTextReply
import org.json.JSONArray
import org.json.JSONObject

object ChatMemoryExtractor {

    data class Extracted(
        val candidateUserFacts: List<String> = emptyList(),
        val candidateDailyFacts: List<String> = emptyList(),
    )

    /**
     * Candidate facts from chat [turns] (user message to assistant reply), one request for all of them. With
     * [localOnly] (queued local model turns) the request never goes to the cloud: it is skipped instead.
     */
    suspend fun extract(
        context: Context,
        turns: List<Pair<String, String>>,
        date: String,
        localOnly: Boolean = false,
    ): Result<Extracted> {
        return runCatching {
            val prompt = buildPrompt(date = date, turns = turns)

            // LOW, so a glasses question stops it (and a chat message too, for a queued job).
            val raw = BackgroundTextReply.reply(context, prompt, localOnly = localOnly).getOrThrow()
            val obj = JSONObject(extractJsonObject(raw))

            fun arr(key: String): List<String> {
                val a = obj.optJSONArray(key) ?: JSONArray()
                return (0 until a.length()).mapNotNull { i ->
                    a.optString(i)?.trim()?.takeIf { it.isNotBlank() }
                }
            }

            Extracted(
                candidateUserFacts = arr("candidate_user_facts"),
                candidateDailyFacts = arr("candidate_daily_facts"),
            )
        }
    }

    private fun buildPrompt(
        date: String,
        turns: List<Pair<String, String>>,
    ): String {
        val single = turns.size == 1
        // A batch shares the room one exchange had.
        val userChars = if (single) 2500 else 800
        val replyChars = if (single) 1500 else 400
        return buildString {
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
            turns.forEachIndexed { index, (userMessage, assistantReply) ->
                val n = if (single) "" else " ${index + 1}"
                if (index > 0) appendLine()
                appendLine("USER MESSAGE$n:")
                appendLine(userMessage.trim().take(userChars))
                appendLine()
                appendLine("ASSISTANT REPLY$n (context only; do NOT extract facts from it):")
                appendLine(assistantReply.trim().take(replyChars))
            }
        }
    }

    private fun extractJsonObject(text: String): String {
        val s = text.trim()
        if (s.startsWith("{") && s.endsWith("}")) return s

        // Strip ``` fences if present
        val fenceStart = s.indexOf("```")
        if (fenceStart >= 0) {
            val fenceEnd = s.indexOf("```", fenceStart + 3)
            if (fenceEnd > fenceStart) {
                val inner = s.substring(fenceStart + 3, fenceEnd)
                    .replaceFirst("json", "")
                    .trim()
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
                if (depth == 0 && start >= 0) {
                    return s.substring(start, i + 1)
                }
            }
        }

        throw IllegalArgumentException("Could not extract JSON object")
    }
}
