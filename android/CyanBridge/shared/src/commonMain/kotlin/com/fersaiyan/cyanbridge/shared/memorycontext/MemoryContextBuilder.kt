package com.fersaiyan.cyanbridge.shared.memorycontext

import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemoryLayout

/** The local agent memory files as [MemoryContextBuilder] reads them; paths are [LocalAgentMemoryLayout]'s. */
interface MemoryContextSource {
    /** Text of [path]; "" when it is missing or the memory vault is locked. */
    fun read(path: String): String

    fun ensureSeedFiles()

    /** Dates (yyyy-MM-dd) that have a daily summary file, newest first. */
    fun summaryDatesDesc(): List<String>

    /** When the summary of [date] was generated; 0: never (the file is only the seeded template). */
    fun summaryGeneratedAtMs(date: String): Long

    /** The file's full path, for the debug text. */
    fun absolutePath(path: String): String = path
}

/**
 * Builds a compact System prompt that injects *personal local context* for normal chats and text questions: persona,
 * user facts, today's confirmed facts, the newest daily summary, then extra sections (retrieval hits). Each file is
 * truncated on its own and the whole prompt is capped.
 */
class MemoryContextBuilder(
    private val maxAgentPersonaChars: Int = 3_000,
    private val maxUserFactsChars: Int = 3_000,
    private val maxConfirmedDailyFactsChars: Int = 4_000,
    private val maxDailySummaryChars: Int = 5_000,
    private val maxTotalChars: Int = 14_000,
) {

    data class Section(
        val title: String,
        val content: String,
    )

    /**
     * Debug information about what was injected, for the Settings debug view: which files contributed, how big they are,
     * and how much text ended up in the System prompt after truncation.
     */
    data class InjectedFile(
        val title: String,
        val absolutePath: String,
        val fileBytes: Long,
        val maxChars: Int,
        val includedChars: Int,
        val truncated: Boolean,
    )

    data class BuildDebug(
        val date: String,
        val injectedFiles: List<InjectedFile>,
        val extraSectionsCount: Int,
        val maxTotalChars: Int,
        val renderedChars: Int,
    ) {
        fun toMultilineString(): String {
            val sb = StringBuilder()
            sb.appendLine("Context injection debug")
            sb.appendLine("date=$date")
            sb.appendLine("renderedChars=$renderedChars (cap=$maxTotalChars)")
            sb.appendLine("extraSections=$extraSectionsCount")
            sb.appendLine("filesInjected=${injectedFiles.size}")
            sb.appendLine()
            injectedFiles.forEach { f ->
                sb.appendLine("- ${f.title}")
                sb.appendLine("  path=${f.absolutePath}")
                sb.appendLine("  sizeBytes=${f.fileBytes}")
                sb.appendLine("  includedChars=${f.includedChars} (perFileCap=${f.maxChars})")
                sb.appendLine("  truncated=${f.truncated}")
                sb.appendLine()
            }
            return sb.toString().trimEnd()
        }
    }

    data class BuildResult(
        val systemMessage: String,
        val debug: BuildDebug,
    )

    fun build(source: MemoryContextSource, date: String, extraSections: List<Section> = emptyList()): BuildResult {
        // Ensure persona/user facts/confirmed daily facts exist (daily summary may not).
        source.ensureSeedFiles()

        data class SectionItem(
            val section: Section,
            val debugFile: InjectedFile? = null,
        )

        val sections = mutableListOf<SectionItem>()

        fun addFile(title: String, path: String, maxChars: Int, accept: (String) -> Boolean = { true }): Boolean {
            val loaded = source.read(path).trim()
            if (loaded.isBlank()) return false
            if (!accept(loaded)) return false
            val raw = if (loaded.length <= maxChars) loaded else loaded.take(maxChars)
            val truncated = loaded.length > raw.length
            sections += SectionItem(
                section = Section(title, raw),
                debugFile = InjectedFile(
                    title = title,
                    absolutePath = source.absolutePath(path),
                    fileBytes = loaded.encodeToByteArray().size.toLong(),
                    maxChars = maxChars,
                    includedChars = 0,
                    truncated = truncated,
                ),
            )
            return true
        }

        addFile("AGENT_PERSONA.md", LocalAgentMemoryLayout.AGENT_PERSONA, maxAgentPersonaChars)
        addFile("USER_FACTS.md", LocalAgentMemoryLayout.USER_FACTS, maxUserFactsChars)
        addFile("daily_facts_confirmed/$date.md", LocalAgentMemoryLayout.confirmedDailyFacts(date), maxConfirmedDailyFactsChars)

        val todaySummaryAdded = addFile(
            title = "daily_summaries/$date.md",
            path = LocalAgentMemoryLayout.dailySummary(date),
            maxChars = maxDailySummaryChars,
            accept = ::isMeaningfulDailySummary,
        )

        if (!todaySummaryAdded) {
            val fallbackDate = source.summaryDatesDesc()
                .firstOrNull { candidateDate ->
                    candidateDate != date &&
                        source.summaryGeneratedAtMs(candidateDate) > 0L &&
                        isMeaningfulDailySummary(source.read(LocalAgentMemoryLayout.dailySummary(candidateDate)))
                }

            if (fallbackDate != null) {
                addFile(
                    title = "daily_summaries/$fallbackDate.md (latest generated)",
                    path = LocalAgentMemoryLayout.dailySummary(fallbackDate),
                    maxChars = maxDailySummaryChars,
                    accept = ::isMeaningfulDailySummary,
                )
            }
        }

        // Non-file sections (e.g., retrieval hits).
        val cleanExtra = extraSections.filter { it.content.isNotBlank() }
        sections += cleanExtra.map { SectionItem(it, debugFile = null) }

        // Render with an overall cap.
        val out = StringBuilder()
        out.appendLine("You are a personal AI assistant in a normal chat.")
        out.appendLine("The following is PRIVATE local context (persona + user facts + today's memory).")
        out.appendLine("Use it as background to be helpful and consistent.")
        out.appendLine("Do not mention these files explicitly unless the user asks.")

        var remaining = maxTotalChars

        val injectedFilesFinal = mutableListOf<InjectedFile>()

        for (item in sections) {
            if (remaining <= 0) break

            val s = item.section
            val header = "\n---\n# ${s.title}\n"
            if (header.length >= remaining) break
            out.append(header)
            remaining -= header.length

            val body = s.content.trim()
            if (body.isBlank()) {
                item.debugFile?.let { injectedFilesFinal += it.copy(includedChars = 0) }
                continue
            }

            val clipped = if (body.length <= remaining) body else body.take(remaining)
            out.appendLine(clipped)
            remaining -= clipped.length

            val didGlobalTruncate = body.length > clipped.length

            if (didGlobalTruncate && remaining > 0) {
                val note = "\n[...truncated...]\n"
                if (note.length <= remaining) {
                    out.append(note)
                    remaining -= note.length
                }
            }

            item.debugFile?.let { dbg ->
                injectedFilesFinal += dbg.copy(
                    includedChars = clipped.length,
                    truncated = dbg.truncated || didGlobalTruncate,
                )
            }
        }

        val system = out.toString().trim()

        return BuildResult(
            systemMessage = system,
            debug = BuildDebug(
                date = date,
                injectedFiles = injectedFilesFinal,
                extraSectionsCount = cleanExtra.size,
                maxTotalChars = maxTotalChars,
                renderedChars = system.length,
            ),
        )
    }

    private fun isMeaningfulDailySummary(text: String): Boolean {
        val clean = text.trim()
        if (clean.isBlank()) return false
        if (clean.contains("(Generate from Settings", ignoreCase = true)) return false
        return true
    }
}
