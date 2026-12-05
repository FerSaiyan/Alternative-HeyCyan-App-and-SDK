package com.fersaiyan.cyanbridge.ai.questions

import com.fersaiyan.cyanbridge.shared.ai.RelayTurn
import org.junit.Assert.assertEquals
import org.junit.Test

class RelayConversationTest {
    @Test fun `the heard line is taken off the reply and becomes the history of follow-ups`() {
        assertEquals(
            "[answer] They are yellow." to "What color are these socks?",
            RelayConversation.split("[answer] They are yellow.\n[heard] What color are these socks?"),
        )
        assertEquals("[ignore]" to null, RelayConversation.split("[ignore]"))

        RelayConversation.start(photo = "q.jpg")
        RelayConversation.record("What color are these socks?", "[camera]")
        // The [camera] reply was answered with the recording again: that answer is what follow-ups see.
        RelayConversation.replaceLastAnswer("They are yellow.")
        assertEquals(emptyList<RelayTurn>(), RelayConversation.history(excludingCurrent = true))
        assertEquals(
            listOf(RelayTurn(true, "What color are these socks?"), RelayTurn(false, "They are yellow.")),
            RelayConversation.history(),
        )
        RelayConversation.record(null, "[answer] Bright yellow toe socks.")
        assertEquals(RelayTurn(true, "(a spoken question)"), RelayConversation.history()[2])
        assertEquals("q.jpg", RelayConversation.photo)
    }

    @Test fun `a streamed reply is passed on without its heard line`() {
        val spoken = StringBuilder()
        val stream = RelayConversation.SpokenStream { spoken.append(it) }
        listOf("[ans", "wer] They are ", "yellow.", "\n[", "hea", "rd] What color", " are these socks?").forEach(stream::append)
        assertEquals("[answer] They are yellow.\n", spoken.toString())

        // The route line's break is passed on once the next line is [heard], so the route is known before it ends.
        val decided = StringBuilder()
        val search = RelayConversation.SpokenStream { decided.append(it) }
        listOf("[search] current US federal minimum wage", "\n[", "heard] What is the US federal minimum wage?").forEach(search::append)
        assertEquals("[search] current US federal minimum wage\n", decided.toString())
        assertEquals(true, com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionParser.isComplete(decided.toString()))
    }
}
