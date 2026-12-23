package com.fersaiyan.cyanbridge.localagent.context

import android.content.Context
import com.fersaiyan.cyanbridge.localagent.memory.LocalAgentMemoryStore
import com.fersaiyan.cyanbridge.shared.memorycontext.SpokenMemoryCore

/** [SpokenMemoryCore] (the memory a spoken question carries) over the Android memory files. */
object SpokenMemoryContext {
    fun build(context: Context, date: String): String = runCatching {
        SpokenMemoryCore.compact(
            userFacts = LocalAgentMemoryStore.readText(LocalAgentMemoryStore.userFactsFile(context)),
            confirmedDailyFacts = LocalAgentMemoryStore.readText(LocalAgentMemoryStore.confirmedDailyFactsFileForDate(context, date)),
            dailySummary = LocalAgentMemoryStore.readText(LocalAgentMemoryStore.dailySummaryFileForDate(context, date)),
        )
    }.getOrDefault("")

}
