package com.fersaiyan.cyanbridge.localmodels.engine

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Saved system turns: a small LRU per model, so saving one variant keeps the questions' other variants. */
class PromptStateFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun state(name: String, ageMs: Long): File = File(tmp.root, "gemma.litertlm_${name}_4096${PromptStateFiles.SUFFIX}").apply {
        writeText(name)
        setLastModified(System.currentTimeMillis() - ageMs)
    }

    @Test fun keepsTheMostRecentlyUsedOthers() {
        val oldest = state("1", 50_000)
        val old = state("2", 40_000)
        val recent = state("3", 30_000)
        val newer = state("4", 20_000)
        val other = File(tmp.root, "other.litertlm_9_4096${PromptStateFiles.SUFFIX}").apply { writeText("x"); setLastModified(0) }
        val kept = state("5", 0)
        PromptStateFiles.deleteOthers(kept, "gemma.litertlm", keepCount = 4)
        assertEquals(setOf(kept, newer, recent, old).map { it.name }.toSet(),
            tmp.root.listFiles()!!.filter { it.name.startsWith("gemma") }.map { it.name }.toSet())
        assertEquals(false, oldest.exists())
        assertEquals(true, other.exists()) // another model's state is left alone
    }

    @Test fun aRestoredStateBecomesRecent() {
        val decision = state("decision", 60_000)
        state("a", 30_000); state("b", 20_000); state("c", 10_000)
        PromptStateFiles.touch(decision)
        PromptStateFiles.deleteOthers(state("d", 0), "gemma.litertlm", keepCount = 3)
        assertEquals(true, decision.exists())
    }
}
