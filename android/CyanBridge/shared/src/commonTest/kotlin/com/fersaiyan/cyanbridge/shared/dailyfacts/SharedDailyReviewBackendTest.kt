package com.fersaiyan.cyanbridge.shared.dailyfacts

import com.fersaiyan.cyanbridge.shared.ai.ChatMessage as AiChatMessage
import com.fersaiyan.cyanbridge.shared.chat.ChatRole
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatThreadViewModel
import com.fersaiyan.cyanbridge.shared.ui.chat.DailyReviewConfig
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Android DailyFactsReviewChat behaviour, on the shared port. */
class SharedDailyReviewBackendTest {
    private val files = InMemoryAgentFiles()
    private val prefs = FakeDailyFactsPrefs()
    private val memory = memoryOf(files, prefs)
    private val chats = FakeReviewChats()
    private val review = DailyReviewConfig(DAY, 1)
    private var local = false
    private val textPrompts = mutableListOf<String>()
    private var textAnswer = ""
    private val localPrompts = mutableListOf<String>()
    private var localAnswer = ""
    private val chatRequests = mutableListOf<List<AiChatMessage>>()

    private val backend = SharedDailyReviewBackend(
        memory = memory,
        chats = chats,
        textReply = { prompt -> textPrompts += prompt; textAnswer },
        chatReply = { messages, _ -> chatRequests += messages; "Hi! Did you go to the gym (D1)?" },
        usesLocalModels = { local },
        localTextReply = { prompt -> localPrompts += prompt; localAnswer },
        prefs = prefs,
        now = { 1_000L },
    )

    private fun draft(vararg facts: String) = DailyFactsStorage(memory).writeDraft(DAY, facts.toList())

    @Test
    fun kickoffSendsTheSystemPromptAndTheStartRequest() = runTest {
        draft("Went to the gym")
        val reply = backend.kickoff("chat-1", review, stream = null)
        assertEquals("Hi! Did you go to the gym (D1)?", reply)
        val messages = chatRequests.single()
        assertEquals(listOf("system", "user"), messages.map { it.role })
        assertTrue("D1. Went to the gym" in messages[0].content)
        assertEquals("Start the daily facts review from the current batch. Ask me about up to 3 items.", messages[1].content)
    }

    @Test
    fun aNavigationRequestShowsTheNextBatchWithoutChanges() = runTest {
        draft("Went to the gym", "Read a book")
        backend.handleReply("chat-1", review, userPrompt = "next batch please", raw = "{\"assistant_message\":\"x\",\"confirmed_facts\":[\"D1\"]}")
        val text = chats.assistantTexts("chat-1").single()
        assertTrue(text.startsWith("Got it — here is the current next batch.\n\nNext batch to review:\nD1) Went to the gym\nD2) Read a book"))
        assertTrue(text.endsWith("Please confirm or reject by ID (e.g., 'D1 yes, D2 no, U1 yes')."))
        assertEquals(listOf("Went to the gym", "Read a book"), DailyFactsStorage(memory).load(DAY).draft)
    }

    @Test
    fun anEmptyQueueSaysAllCaughtUp() = runTest {
        backend.handleReply("chat-1", review, userPrompt = "continue", raw = "")
        assertEquals(
            listOf("You're all caught up. There are no pending daily facts to review right now."),
            chats.assistantTexts("chat-1"),
        )
    }

    @Test
    fun aParsedUpdateConfirmsRejectsAndPromotesUserFacts() = runTest {
        draft("Went to the gym", "Read a book")
        CandidateUserFactsStorage(memory).append(DAY, listOf("Likes tea"))
        backend.handleReply(
            "chat-1", review, userPrompt = "D1 yes, D2 no",
            raw = "{\"assistant_message\":\"Thanks!\",\"confirmed_facts\":[\"D1\"],\"rejected_facts\":[\"D2\"],\"new_facts\":[\"Cooked dinner\"]}",
        )
        val state = DailyFactsStorage(memory).load(DAY)
        assertEquals(listOf("Cooked dinner"), state.draft)
        assertEquals(listOf("Went to the gym"), state.confirmed)
        assertEquals("Thanks!\n\nNext batch to review:\nD1) Cooked dinner\nPlease confirm or reject by ID (e.g., 'D1 yes, D2 no, U1 yes').", chats.assistantTexts("chat-1").single())

        // Drafts done: the user-fact candidates come next, and a confirmed one goes to USER_FACTS.md.
        backend.handleReply(
            "chat-1", review, userPrompt = "D1 yes and U1 yes",
            raw = "{\"assistant_message\":\"Done\",\"confirmed_facts\":[\"D1\"],\"confirmed_user_facts\":[\"U1\"]}",
        )
        // U1 was not in the batch when the reply was made (daily facts were pending), so only D1 applies.
        assertEquals(listOf("Went to the gym", "Cooked dinner"), DailyFactsStorage(memory).load(DAY).confirmed)
        assertTrue(chats.assistantTexts("chat-1").last().contains("User-fact candidates:\nU1) Likes tea"))

        backend.handleReply("chat-1", review, userPrompt = "U1 yes", raw = "{\"assistant_message\":\"Saved\",\"confirmed_user_facts\":[\"U1\"]}")
        assertTrue("- Likes tea" in files.read("USER_FACTS.md"))
        assertEquals(emptyList(), CandidateUserFactsStorage(memory).load(DAY))
        assertEquals("Saved", chats.assistantTexts("chat-1").last())
    }

    @Test
    fun localModelsReadIdsFromAFreeFormAnswer() = runTest {
        local = true
        draft("Went to the gym", "Read a book")
        backend.handleReply("chat-1", review, userPrompt = "D1 yes, D2 no", raw = "Sounds good!")
        val state = DailyFactsStorage(memory).load(DAY)
        assertEquals(emptyList(), state.draft)
        assertEquals(listOf("Went to the gym"), state.confirmed)
        // The repair attempt ran on the provider; the heuristic answered before the local inference.
        assertEquals(1, textPrompts.size)
        assertEquals(0, localPrompts.size)
        assertEquals("Sounds good!", chats.assistantTexts("chat-1").single())
    }

    @Test
    fun anUnparsableJsonReplyKeepsTheQueueAndAsksAgain() = runTest {
        draft("Went to the gym")
        // JSON without any review field: nothing parses, the repair returns nothing, and raw JSON is never shown.
        backend.handleReply("chat-1", review, userPrompt = "D1 yes", raw = "{\"note\": \"great\"}")
        assertEquals(listOf("Went to the gym"), DailyFactsStorage(memory).load(DAY).draft)
        val text = chats.assistantTexts("chat-1").single()
        assertTrue(text.startsWith("I couldn't parse the structured update, so your queue is unchanged."))
        assertTrue(text.contains("Current daily batch: D1) Went to the gym"))
    }

    @Test
    fun aPlainTextReplyIsShownAsIs() = runTest {
        draft("Went to the gym")
        backend.handleReply("chat-1", review, userPrompt = "D1 yes", raw = "Great to hear about the gym!")
        assertEquals(listOf("Great to hear about the gym!"), chats.assistantTexts("chat-1"))
        assertEquals(listOf("Went to the gym"), DailyFactsStorage(memory).load(DAY).draft)
    }

    @Test
    fun queueStatusCountsAndMarksAnEmptyDayReviewed() = runTest {
        draft("A")
        assertEquals("Queue integrity: ok · pending 1 · confirmed 0 · user candidates 0", backend.queueStatus(DAY))
        assertEquals("COLLECTING", prefs.enrichmentStatus(DAY))
        DailyFactsStorage(memory).writeDraft(DAY, emptyList())
        backend.queueStatus(DAY)
        assertEquals("REVIEWED", prefs.enrichmentStatus(DAY))
    }

    @Test
    fun buildMessagesDropsDebugMessagesAndUsesProviderRoles() = runTest {
        chats.addMessage("chat-1", ChatRole.USER, "Start", 1)
        chats.addMessage("chat-1", ChatRole.ASSISTANT, ChatThreadViewModel.DAILY_REVIEW_DEBUG_PREFIX + " raw", 2)
        chats.addMessage("chat-1", ChatRole.ASSISTANT, "Did you read (D1)?", 3)
        val messages = backend.buildMessages("chat-1", review)
        assertEquals(listOf("system", "user", "assistant"), messages.map { it.role })
        assertEquals(listOf("Start", "Did you read (D1)?"), messages.drop(1).map { it.content })
    }

    @Test
    fun savedConfigsRoundTrip() {
        backend.save("chat-9", DAY, 3)
        assertEquals(DailyReviewConfig(DAY, 3), backend.savedConfig("chat-9"))
        backend.forgetThread("chat-9")
        assertEquals(null, backend.savedConfig("chat-9"))
        assertEquals(7, backend.retentionDays())
    }

    @Test
    fun historyTrimKeepsTheNewestMessagesWithinTheBudget() {
        val history = (1..10).map { SharedDailyReviewBackend.HistoryMessage("User", "x".repeat(400)) }
        // Each message is about (400 + 4) / 4 = 101 tokens; 260 tokens keep two, and the newest one always stays.
        assertEquals(2, SharedDailyReviewBackend.trimHistoryForContext(history, 260).size)
        assertEquals(1, SharedDailyReviewBackend.trimHistoryForContext(history.take(1), 0).size)
    }

    @Test
    fun navigationAndDecisionWords() {
        assertEquals(false, SharedDailyReviewBackend.shouldApplyStructuredUpdate("next batch"))
        assertEquals(true, SharedDailyReviewBackend.shouldApplyStructuredUpdate("D1 yes"))
        assertEquals(true, SharedDailyReviewBackend.shouldApplyStructuredUpdate("all of them are correct"))
        assertEquals(false, SharedDailyReviewBackend.shouldApplyStructuredUpdate("hello"))
    }
}
