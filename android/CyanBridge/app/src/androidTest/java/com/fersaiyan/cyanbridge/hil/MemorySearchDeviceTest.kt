package com.fersaiyan.cyanbridge.hil

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.localagent.memory.LocalAgentMemoryRoomIndex
import com.fersaiyan.cyanbridge.localagent.memory.LocalAgentMemorySearch
import com.fersaiyan.cyanbridge.localagent.memory.LocalAgentMemoryStore
import com.fersaiyan.cyanbridge.memoryvault.MemorySearchOrchestrator
import com.fersaiyan.cyanbridge.ui.MyApplication
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Memory retrieval on a real phone: does the FTS5 search work, and does the chat memory block find a seeded line? */
@RunWith(AndroidJUnit4::class)
class MemorySearchDeviceTest {
    @Test fun memorySearchOnThisPhone() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        LocalAgentMemoryStore.writeText(
            LocalAgentMemoryStore.dailySummaryFileForDate(context, date),
            "- Met Ana at the bakery to agree the budget for the new oven\n",
        )
        val sqlite = runCatching {
            MyApplication.database.openHelper.readableDatabase.query("select sqlite_version()").use { c -> c.moveToFirst(); c.getString(0) }
        }.getOrElse { "error: $it" }
        val fts = runCatching {
            MyApplication.database.openHelper.readableDatabase.query(
                "select count(*) from sqlite_master where name = 'memory_chunks_fts'",
            ).use { c -> c.moveToFirst(); c.getInt(0) }
        }.getOrElse { -1 }
        println("MEM_TEST sqlite=$sqlite memory_chunks_fts_tables=$fts")
        val screen = runCatching { LocalAgentMemoryRoomIndex.searchScreenCaptures("bakery budget", 3, context) }
        println("MEM_TEST screenSearch=${screen.exceptionOrNull() ?: "ok ${screen.getOrNull()?.size} hits"}")
        val core = runCatching {
            MemorySearchOrchestrator.buildRelevantMemoryBlock(
                context, "bakery budget", date, MemorySearchOrchestrator.SearchParams(5, 4, 3, 3, 900),
            )
        }
        println("MEM_TEST orchestrator=${core.exceptionOrNull() ?: core.getOrNull()?.replace('\n', '|')}")
        val block = LocalAgentMemorySearch.buildRelevantMemoryBlock(context, "what was the bakery budget", date)
        println("MEM_TEST chatBlock='${block.replace('\n', '|')}'")
    }
}
