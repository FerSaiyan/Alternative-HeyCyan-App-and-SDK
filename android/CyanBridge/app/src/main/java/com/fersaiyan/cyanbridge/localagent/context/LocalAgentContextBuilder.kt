package com.fersaiyan.cyanbridge.localagent.context

import android.content.Context
import com.fersaiyan.cyanbridge.localagent.dailysummary.DailySummaryPrefs
import com.fersaiyan.cyanbridge.localagent.memory.LocalAgentMemoryStore
import com.fersaiyan.cyanbridge.shared.memorycontext.MemoryContextBuilder
import com.fersaiyan.cyanbridge.shared.memorycontext.MemoryContextSource
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Builds a compact System prompt that injects *personal local context* for normal chats.
 *
 * Context timing (normal chats):
 * - [com.fersaiyan.cyanbridge.ui.ChatThreadDestination.buildRelayMessages] will:
 *   1) optionally queue daily-summary regeneration in background
 *   2) optionally add retrieval hits (LocalAgentMemorySearch)
 *   3) call [buildSystemMessageWithDebug] to inject a System prompt on every send
 *
 * The text itself is built by the shared [MemoryContextBuilder] (also used on iOS); this class reads the Android files.
 *
 * Notes:
 * - Keeps prompts small by truncating each file.
 * - Designed to be reusable later (e.g., for retrieval hits / screen captures).
 */
class LocalAgentContextBuilder(
    maxAgentPersonaChars: Int = 3_000,
    maxUserFactsChars: Int = 3_000,
    maxConfirmedDailyFactsChars: Int = 4_000,
    maxDailySummaryChars: Int = 5_000,
    maxTotalChars: Int = 14_000,
) {

    private val builder = MemoryContextBuilder(
        maxAgentPersonaChars = maxAgentPersonaChars,
        maxUserFactsChars = maxUserFactsChars,
        maxConfirmedDailyFactsChars = maxConfirmedDailyFactsChars,
        maxDailySummaryChars = maxDailySummaryChars,
        maxTotalChars = maxTotalChars,
    )

    fun buildSystemMessageWithDebug(
        context: Context,
        date: String = todayDateString(),
        extraSections: List<MemoryContextBuilder.Section> = emptyList(),
    ): MemoryContextBuilder.BuildResult = builder.build(AndroidMemoryContextSource(context), date, extraSections)

    private fun todayDateString(tsMs: Long = System.currentTimeMillis()): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        return fmt.format(Date(tsMs))
    }

}

/** The vault-backed memory files (LocalAgentMemoryStore) as the shared builder reads them. */
class AndroidMemoryContextSource(private val context: Context) : MemoryContextSource {
    private fun file(path: String) = File(LocalAgentMemoryStore.userFactsFile(context).parentFile, path)

    override fun read(path: String): String = LocalAgentMemoryStore.readText(file(path))

    override fun ensureSeedFiles() = LocalAgentMemoryStore.ensureSeedFiles(context)

    override fun summaryDatesDesc(): List<String> = LocalAgentMemoryStore.listDailySummaryDatesDesc(context)

    override fun summaryGeneratedAtMs(date: String): Long = DailySummaryPrefs.getLastGeneratedAtMs(date)

    override fun absolutePath(path: String): String = file(path).absolutePath
}
