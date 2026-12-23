package com.fersaiyan.cyanbridge.shared.memorycontext

import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemory
import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemoryFiles
import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemoryLayout
import com.fersaiyan.cyanbridge.shared.settings.MemoryPrivacyMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class QuestionMemoryTest {
    private class Files : LocalAgentMemoryFiles {
        val texts = mutableMapOf<String, String>()
        override fun read(path: String) = texts[path].orEmpty()
        override fun write(path: String, text: String) { texts[path] = text }
        override fun exists(path: String) = path in texts
        override fun delete(path: String) { texts.remove(path) }
        override fun list(directory: String) =
            texts.keys.filter { it.startsWith("$directory/") }.map { it.substringAfterLast('/') }
    }

    private val files = Files()
    private var locked = false
    private var mode = MemoryPrivacyMode.PRIVATE_LOCAL
    private val memory = LocalAgentMemory(files, isVaultLocked = { locked })
    private val questions = QuestionMemory(memory, { mode }, summaryGeneratedAtMs = { 1L })

    private fun remember() {
        files.texts[LocalAgentMemoryLayout.USER_FACTS] = "# User Facts\n\n- Name: Rafael\n- Preferences: \n"
        files.texts[LocalAgentMemoryLayout.confirmedDailyFacts(memory.today())] = "# Confirmed\n\n- Dentist on Thursday at 3 pm.\n- Bought bread.\n"
    }

    @Test
    fun aRecordedQuestionCarriesTheShortCoreAndNothingWithoutMemory() {
        memory.ensureSeedFiles()
        assertEquals("", questions.spokenCore())
        remember()
        assertEquals(
            "${SpokenMemoryCore.HEADER}\n- Name: Rafael\n- Today: Dentist on Thursday at 3 pm.\n- Today: Bought bread.",
            questions.spokenCore(),
        )
    }

    @Test
    fun aTranscribedQuestionGetsTheFactsItAsksAbout() {
        remember()
        val prompt = questions.forTranscript("when is my dentist appointment?")
        assertTrue("- Name: Rafael" in prompt)
        assertTrue("## Relevant memory\n### Confirmed daily facts\n- Dentist on Thursday at 3 pm." in prompt)
        assertTrue(prompt.length <= 2_200)
    }

    @Test
    fun aLockedVaultAddsNothing() {
        remember()
        locked = true
        assertEquals("", questions.spokenCore())
        assertEquals("", questions.forTranscript("when is my dentist appointment?"))
    }

    @Test
    fun theCloudMemoryModesSearchNothing() {
        remember()
        mode = MemoryPrivacyMode.FAST_CLOUD_MEMORY
        assertFalse("## Relevant memory" in questions.forTranscript("when is my dentist appointment?"))
    }

    @Test
    fun lookbackCrossesMonthsAndLeapDays() {
        assertEquals(listOf("2028-03-01", "2028-02-29", "2028-02-28"), MemorySearch.lookbackDates("2028-03-01", 3))
        assertEquals(listOf("2027-01-01", "2026-12-31"), MemorySearch.lookbackDates("2027-01-01", 2))
    }

    @Test
    fun olderFactsShowTheirDayAndTheBestMatchComesFirst() {
        val facts = MemorySearch.factCandidates(listOf("Oven budget is 900"), "2026-12-20", "2026-12-22") +
            MemorySearch.factCandidates(listOf("Met Ana about the bakery oven budget"), "2026-12-22", "2026-12-22")
        val block = MemorySearch.relevantBlock("bakery oven budget", facts, emptyList(), topFacts = 2, topSummaryLines = 1, maxChars = 500)
        assertEquals(
            "## Relevant memory\n### Confirmed daily facts\n- Met Ana about the bakery oven budget\n- (2026-12-20) Oven budget is 900",
            block,
        )
    }
}
