package com.fersaiyan.cyanbridge.shared.dailyfacts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Markdown facts files keep Android's paths, headers and de-duplication. */
class FactStoragesTest {
    private val files = InMemoryAgentFiles()
    private val prefs = FakeDailyFactsPrefs()
    private val memory = memoryOf(files, prefs)

    @Test
    fun seedFilesUseTheAndroidLayout() {
        memory.ensureSeedFiles()
        assertTrue(files.read("USER_FACTS.md").startsWith("# User Facts"))
        assertTrue(files.exists("AGENT_PERSONA.md"))
        assertTrue(files.exists("DAILY_FACTS.md"))
        val today = memory.today()
        assertEquals("# Daily facts ($today)\n\n- \n", files.read("daily_facts/$today.md"))
        assertTrue(files.exists("daily_facts_confirmed/$today.md"))
        assertTrue(files.exists("daily_summaries/$today.md"))
        assertTrue(files.exists("user_facts_candidates/$today.md"))
        // A second run keeps what the user wrote.
        files.write("USER_FACTS.md", "# User Facts\n\n- Name: Ana\n")
        memory.ensureSeedFiles()
        assertEquals("# User Facts\n\n- Name: Ana\n", files.read("USER_FACTS.md"))
    }

    @Test
    fun draftFactsAreDedupedRemovedAndConfirmed() {
        val storage = DailyFactsStorage(memory)
        storage.appendDraft(DAY, listOf("Went to the gym", "went to the GYM!", "- Read a book", "  "))
        assertEquals(listOf("Went to the gym", "Read a book"), storage.load(DAY).draft)
        assertEquals("# Daily facts ($DAY)\n\n- Went to the gym\n- Read a book\n", files.read("daily_facts/$DAY.md"))

        storage.removeFromDraft(DAY, listOf("went to the gym"))
        storage.appendConfirmed(DAY, listOf("Went to the gym", "Went to the gym"))
        val state = storage.load(DAY)
        assertEquals(listOf("Read a book"), state.draft)
        assertEquals(listOf("Went to the gym"), state.confirmed)
        assertEquals("# Confirmed daily facts ($DAY)\n\n- Went to the gym\n", files.read("daily_facts_confirmed/$DAY.md"))
    }

    @Test
    fun candidateUserFactsAreDedupedAndRemovedIgnoringCase() {
        val candidates = CandidateUserFactsStorage(memory)
        candidates.append(DAY, listOf("Likes tea", "Likes tea", "Works at ACME"))
        assertEquals(listOf("Likes tea", "Works at ACME"), candidates.load(DAY))
        candidates.remove(DAY, listOf("likes TEA"))
        assertEquals(listOf("Works at ACME"), candidates.load(DAY))
        assertEquals("# Candidate user facts ($DAY)\n\n- Works at ACME\n", files.read("user_facts_candidates/$DAY.md"))
    }

    @Test
    fun userFactsAppendSkipsKnownAndSensitiveFacts() {
        val userFacts = UserFactsStorage(memory)
        files.write("USER_FACTS.md", "# User Facts\n\n- Name: Ana\n")
        userFacts.appendUniqueFacts(listOf("name: ana", "Likes hiking", "My password is hunter2", "Card 12345678"))
        assertEquals("# User Facts\n\n- Name: Ana\n- Likes hiking\n", files.read("USER_FACTS.md"))
        assertTrue("likes hiking" in userFacts.normalizedFacts())
    }

    @Test
    fun aLockedVaultReadsEmptyAndSkipsWrites() {
        files.write("daily_facts/$DAY.md", "# Daily facts ($DAY)\n\n- Secret\n")
        prefs.vaultLocked = true
        val storage = DailyFactsStorage(memory)
        assertEquals(emptyList(), storage.load(DAY).draft)
        storage.appendDraft(DAY, listOf("New"))
        prefs.vaultLocked = false
        assertEquals(listOf("Secret"), storage.load(DAY).draft)
    }

    @Test
    fun reviewThreadsUseAndroidsJsonMap() {
        val store = DailyFactsReviewThreadStore(prefs)
        // As Android's JSONObject wrote it (it escapes '/').
        prefs.reviewThreadMapJson = "{\"android-chat\":{\"date\":\"2026-12-01\",\"lookback_days\":3},\"odd\\/id\":{\"date\":\"\"}}"
        assertEquals(DailyFactsReviewThreadStore.Config("2026-12-01", 3), store.load("android-chat"))
        assertNull(store.load("odd/id"))

        store.save("ios-1", DAY, 999)
        assertEquals(DailyFactsReviewThreadStore.Config(DAY, 365), store.load(" ios-1 "))
        assertEquals(DailyFactsReviewThreadStore.Config("2026-12-01", 3), store.load("android-chat"))
        assertTrue(prefs.reviewThreadMapJson.contains("\"ios-1\":{\"date\":\"$DAY\",\"lookback_days\":365}"))

        store.remove("android-chat")
        assertNull(store.load("android-chat"))
        assertFalse(prefs.reviewThreadMapJson.contains("android-chat"))
    }

    @Test
    fun aBrokenThreadMapStartsOver() {
        val store = DailyFactsReviewThreadStore(prefs)
        prefs.reviewThreadMapJson = "not json"
        assertNull(store.load("x"))
        store.save("x", DAY, 2)
        assertEquals(DailyFactsReviewThreadStore.Config(DAY, 2), store.load("x"))
    }
}
