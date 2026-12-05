package com.fersaiyan.cyanbridge.plugins.meetingsparknotes

import android.content.Context
import com.fersaiyan.cyanbridge.ai.router.CliRelayClient
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelRequestPriority
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType

/**
 * Meeting summary from a (possibly speaker-labelled) transcript, with Spark Meetings' settings: style, action items,
 * participants and custom instructions. Local Agent: the on-device model only (a meeting transcribed on the phone does
 * not leave it); long transcripts are summarized in parts first, then the parts' notes are combined. Pro: the relay
 * with the Pro tasks model. Tasker: the relay.
 */
internal object MeetingSummarizer {
    data class Options(
        val style: String = "concise",
        val actionItems: Boolean = true,
        val participants: Boolean = true,
        val customPrompt: String = "",
        val labelledSpeakers: Boolean = false,
    )

    data class Summary(val title: String, val markdown: String)

    /** Transcript characters per on-device request (~1.5k tokens, leaving room in a 4k context for the reply). */
    const val LOCAL_PART_CHARS = 6_000
    /** Per relay request; longer transcripts are summarized in parts first. */
    const val RELAY_PART_CHARS = 120_000

    suspend fun summarize(
        context: Context,
        route: AgentProviderType,
        transcript: String,
        options: Options,
        onProgress: (String) -> Unit = {},
    ): Summary {
        val partChars = if (route == AgentProviderType.LOCAL_AGENT) LOCAL_PART_CHARS else RELAY_PART_CHARS
        val parts = splitTranscript(transcript, partChars)
        val input = if (parts.size == 1) {
            transcript
        } else {
            val notes = parts.mapIndexed { i, part ->
                onProgress("Summarizing part ${i + 1} of ${parts.size}")
                ask(context, route, partPrompt(part, i + 1, parts.size, options), maxTokens = 400)
            }
            notes.joinToString("\n\n") { it.trim() }
        }
        onProgress("Writing the meeting notes")
        val reply = ask(context, route, finalPrompt(input, fromPartNotes = parts.size > 1, options), maxTokens = 900)
        return parse(reply)
    }

    private suspend fun ask(context: Context, route: AgentProviderType, prompt: String, maxTokens: Int): String {
        val reply = when (route) {
            AgentProviderType.LOCAL_AGENT -> LocalModelsProvider().streamChat(
                context = context,
                messages = listOf(mapOf("role" to "user", "content" to prompt)),
                requestPriority = LocalModelRequestPriority.LOW,
                maxTokens = maxTokens,
            )
            AgentProviderType.PRO_SUBSCRIPTION -> CliRelayClient.chat(
                context = context,
                chatId = "meeting_notes_${System.currentTimeMillis()}",
                prompt = prompt,
                messages = listOf(mapOf("role" to "user", "content" to prompt)),
                modelOverride = ProSubscriptionAiPrefs.getTasksModel(context).takeIf { it.isNotBlank() },
            ).getOrThrow()
            AgentProviderType.TASKER -> CliRelayClient.chat(
                context = context,
                chatId = "meeting_notes_${System.currentTimeMillis()}",
                prompt = prompt,
                messages = listOf(mapOf("role" to "user", "content" to prompt)),
            ).getOrThrow()
        }
        return reply.trim().also { check(it.isNotBlank()) { "The model returned an empty summary" } }
    }

    /** Splits at turn or paragraph boundaries into parts of at most [maxChars] (a longer single paragraph is cut). */
    fun splitTranscript(transcript: String, maxChars: Int): List<String> {
        if (transcript.length <= maxChars) return listOf(transcript)
        val parts = ArrayList<String>()
        val current = StringBuilder()
        for (block in transcript.split(Regex("\n\\s*\n"))) {
            var rest = block.trim()
            while (rest.length > maxChars) {
                if (current.isNotEmpty()) { parts += current.toString(); current.clear() }
                val cut = rest.lastIndexOf(' ', maxChars).takeIf { it > maxChars / 2 } ?: maxChars
                parts += rest.substring(0, cut).trim()
                rest = rest.substring(cut).trim()
            }
            if (rest.isEmpty()) continue
            if (current.isNotEmpty() && current.length + rest.length + 2 > maxChars) { parts += current.toString(); current.clear() }
            if (current.isNotEmpty()) current.append("\n\n")
            current.append(rest)
        }
        if (current.isNotEmpty()) parts += current.toString()
        return parts
    }

    fun partPrompt(part: String, index: Int, count: Int, options: Options): String = buildString {
        append("This is part $index of $count of a meeting transcript. ")
        append("Write at most 12 short bullet points of what was said, decided and assigned in this part, ")
        append("in the language of the transcript. Use only what the transcript says. ")
        if (options.labelledSpeakers) append("Keep the speaker labels (for example \"Speaker 2\" or \"You\") when you say who said or will do something. ")
        append("Reply with the bullet points only.\n\nTranscript part:\n")
        append(part.trim())
    }

    fun finalPrompt(input: String, fromPartNotes: Boolean, options: Options): String = buildString {
        append("Write meeting notes from the ")
        append(if (fromPartNotes) "notes below, taken from consecutive parts of one meeting. " else "meeting transcript below. ")
        append(
            when (options.style) {
                "detailed" -> "Be detailed: cover every topic discussed, with the reasons given. "
                "action_focused" -> "Focus on decisions, next steps and who does what; keep the summary to a few lines. "
                else -> "Be concise: a short summary of the main points. "
            },
        )
        append("Write in the language of the transcript. Use only what it says; do not invent names, decisions, dates or tasks. ")
        if (options.labelledSpeakers) {
            append(
                if (options.participants) {
                    "Speakers are labelled (\"Speaker 1\", \"Speaker 2\", \"You\" is the person who recorded); say who said or owns what when it matters. "
                } else {
                    "Do not attribute points to speakers. "
                },
            )
        } else if (options.participants) {
            append("Name participants only where the transcript names them. ")
        }
        append("\nUse exactly this format:\nTitle: <a short title, at most 8 words>\n## Summary\n<the summary>\n")
        append("## Decisions\n<bullet points; leave this section out if nothing was decided>\n")
        if (options.actionItems) append("## Action items\n<\"- [ ] who: task\" bullet points; leave this section out if there are none>\n")
        if (options.customPrompt.isNotBlank()) append("\nAlso follow these instructions from the user: ${options.customPrompt.trim()}\n")
        append(if (fromPartNotes) "\nNotes:\n" else "\nTranscript:\n")
        append(input.trim())
    }

    /** Title from a "Title:" line (else the first line), the rest as Markdown. */
    fun parse(reply: String): Summary {
        val lines = reply.trim().removePrefix("```markdown").removePrefix("```").removeSuffix("```").trim().lines()
        val titleIndex = lines.indexOfFirst { it.trim().startsWith("title:", ignoreCase = true) }
        val (title, body) = if (titleIndex >= 0) {
            lines[titleIndex].trim().substringAfter(':').trim() to lines.filterIndexed { i, _ -> i != titleIndex }
        } else {
            val first = lines.firstOrNull { it.isNotBlank() }.orEmpty()
            first.trim().trimStart('#', ' ') to lines.drop(lines.indexOf(first) + 1)
        }
        return Summary(
            title = title.trim().trim('*', '"', ' ').take(100).ifBlank { "Meeting notes" },
            markdown = body.joinToString("\n").trim(),
        )
    }
}
