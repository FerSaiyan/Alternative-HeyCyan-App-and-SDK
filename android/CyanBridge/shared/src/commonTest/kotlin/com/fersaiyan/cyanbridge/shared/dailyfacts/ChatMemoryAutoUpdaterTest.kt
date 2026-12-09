package com.fersaiyan.cyanbridge.shared.dailyfacts

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Facts from normal chats feed the daily review, with Android's switches and throttle. */
class ChatMemoryAutoUpdaterTest {
    private val files = InMemoryAgentFiles()
    private val prefs = FakeDailyFactsPrefs()
    private val memory = memoryOf(files, prefs)
    private var clock = 100_000L
    private var answer = "```json\n{\"candidate_user_facts\": [\"Likes tea\", \" \"], \"candidate_daily_facts\": [\"Went to the gym\"]}\n```"
    private val prompts = mutableListOf<String>()
    private val updater = ChatMemoryAutoUpdater(
        memory = memory,
        extractor = ChatMemoryExtractor { prompt -> prompts += prompt; answer },
        prefs = prefs,
        now = { clock },
    )

    @Test
    fun storesCandidatesAndDraftsOfTheDay() = runTest {
        val applied = updater.extractAndStore("I went to the gym today, I love tea", "Nice!", date = DAY)
        assertEquals(ChatMemoryAutoUpdater.Applied(addedCandidateUserFacts = 1, addedDailyFacts = 1), applied)
        assertEquals(listOf("Likes tea"), CandidateUserFactsStorage(memory).load(DAY))
        assertEquals(listOf("Went to the gym"), DailyFactsStorage(memory).load(DAY).draft)
        assertEquals(clock, prefs.lastExtractAtMs)
        val prompt = prompts.single()
        assertTrue("TODAY: $DAY" in prompt)
        assertTrue("USER MESSAGE:\nI went to the gym today, I love tea" in prompt)
    }

    @Test
    fun throttledWithin25Seconds() = runTest {
        updater.extractAndStore("first", "ok", date = DAY)
        clock += 24_999L
        assertEquals(ChatMemoryAutoUpdater.Applied(), updater.extractAndStore("second", "ok", date = DAY))
        assertEquals(1, prompts.size)
        clock += 1L
        updater.extractAndStore("third", "ok", date = DAY)
        assertEquals(2, prompts.size)
    }

    @Test
    fun switchesLimitWhatIsStored() = runTest {
        prefs.extractUserFactCandidates = false
        updater.extractAndStore("hi", "ok", date = DAY)
        assertEquals(emptyList(), CandidateUserFactsStorage(memory).load(DAY))
        assertEquals(listOf("Went to the gym"), DailyFactsStorage(memory).load(DAY).draft)

        prefs.autoSaveDailyFacts = false
        clock += 60_000L
        assertEquals(ChatMemoryAutoUpdater.Applied(), updater.extractAndStore("hi", "ok", date = DAY))
        assertEquals(1, prompts.size)
    }

    @Test
    fun aReplyWithoutJsonStoresNothing() = runTest {
        answer = "I could not find any facts."
        assertEquals(ChatMemoryAutoUpdater.Applied(), updater.extractAndStore("hi", "ok", date = DAY))
        assertEquals(emptyList(), DailyFactsStorage(memory).load(DAY).draft)
    }

    @Test
    fun transcriptSentencesBecomeCandidateFacts() {
        val facts = TranscriptCandidateFacts(memory).transcriptToCandidateFacts(
            startedAtMs = 0L,
            transcript = "We agreed to ship the release on Friday. Short one. We agreed to ship the release on Friday!\nCall the supplier about the delayed parts",
            fromGlassesSync = false,
        )
        assertEquals(2, facts.size)
        assertTrue(facts[0].startsWith("Transcribed audio "))
        assertTrue(facts[0].endsWith(": We agreed to ship the release on Friday."))
        assertTrue(facts[1].endsWith(": Call the supplier about the delayed parts"))
    }
}
