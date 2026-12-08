package com.fersaiyan.cyanbridge.localmodels.provider

import com.fersaiyan.cyanbridge.localmodels.engine.ChatTurn
import com.fersaiyan.cyanbridge.localmodels.templates.PromptMessage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** LiteRT text chats: a real system turn and earlier turns as messages, and kept conversations (owner 2026-12-07). */
class LiteRtTextRequestTest {
    @After fun tearDown() = OpenChats.clearForTest()

    @Test fun splitsSystemHistoryAndTheNewUserTurn() {
        val r = buildLiteRtTextRequest("Be brief.", listOf(
            PromptMessage("system", "You are CyanBridge."), PromptMessage("User", "Hi"), PromptMessage("assistant", "Hello!"),
            PromptMessage("user", "What is 2+2?"),
        ))
        assertEquals("Be brief.\n\nYou are CyanBridge.", r.systemInstruction)
        assertEquals(listOf(ChatTurn(true, "Hi"), ChatTurn(false, "Hello!")), r.history)
        assertEquals("What is 2+2?", r.prompt)
        assertFalse(r.prompt.contains("<start_of_turn>"))
    }

    @Test fun aChatContinuesWhenItsHistoryIsTheOpenConversation() {
        val first = buildLiteRtTextRequest("", listOf(PromptMessage("user", "Hi")))
        val p1 = OpenChats.plan("chat_1", first, appendTurns = false)
        assertFalse(p1.turn.continueExisting)
        OpenChats.answered(p1, "Hello!")
        val second = buildLiteRtTextRequest("", listOf(PromptMessage("user", "Hi"), PromptMessage("assistant", "Hello! "), PromptMessage("user", "More")))
        assertTrue(OpenChats.plan("chat_1", second, appendTurns = false).turn.continueExisting)
        // An edited history starts a new conversation with it.
        val edited = buildLiteRtTextRequest("", listOf(PromptMessage("user", "Hey"), PromptMessage("assistant", "Hello!"), PromptMessage("user", "More")))
        val p3 = OpenChats.plan("chat_1", edited, appendTurns = false)
        assertFalse(p3.turn.continueExisting)
        assertEquals(edited.history, p3.history)
    }

    @Test fun plannerStepsAppendWhileTheSystemTurnStaysTheSame() {
        val step = { n: Int -> buildLiteRtTextRequest("", listOf(PromptMessage("system", "Planner"), PromptMessage("user", "step $n"))) }
        val p1 = OpenChats.plan("run", step(1), appendTurns = true)
        assertFalse(p1.turn.continueExisting)
        OpenChats.answered(p1, "{\"action\":1}")
        val p2 = OpenChats.plan("run", step(2), appendTurns = true)
        assertTrue(p2.turn.continueExisting)
        assertTrue(p2.fullHistory.isEmpty()) // a run that outgrows the context restarts with the step alone
        OpenChats.answered(p2, "")
        assertFalse(OpenChats.plan("run", step(3), appendTurns = true).turn.continueExisting) // empty reply: not kept
        val other = buildLiteRtTextRequest("", listOf(PromptMessage("system", "Other"), PromptMessage("user", "x")))
        assertFalse(OpenChats.plan("run", other, appendTurns = true).turn.continueExisting)
    }
}
