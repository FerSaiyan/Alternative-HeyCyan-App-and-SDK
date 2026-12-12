package com.fersaiyan.cyanbridge.shared.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChatTitlesTest {
    @Test
    fun questionsAreCroppedToTheFirstLineAtAWordBoundary() {
        assertEquals("What is the capital of France?", ChatTitles.fromQuestion("  What   is the\tcapital of France?  \nMore detail"))
        assertEquals("Explique a diferença entre fotossíntese e…", ChatTitles.fromQuestion("Explique a diferença entre fotossíntese e respiração celular em plantas"))
        val oneWord = "a".repeat(80)
        assertEquals("a".repeat(ChatTitles.MAX_LENGTH - 1) + "…", ChatTitles.fromQuestion(oneWord))
        assertEquals("What is this?", ChatTitles.fromQuestion(ChatImageMarkup.attach("chat-image-1.jpg", "What is this?")))
        assertEquals(ChatTitles.NEW_CHAT, ChatTitles.fromQuestion("  \n "))
    }

    @Test
    fun storedErrorTitlesShowTheFirstQuestion() {
        assertTrue(ChatTitles.looksLikeError("Relay error: Unable to resolve host"))
        assertTrue(ChatTitles.looksLikeError("Falha na autenticação. Faça login novamente"))
        assertTrue(ChatTitles.looksLikeError("Error: on-device model failed"))
        assertFalse(ChatTitles.looksLikeError("Error handling in Kotlin"))

        assertEquals("Capital of France", ChatTitles.forDisplay("Capital of France") { error("not read for a good title") })
        assertEquals("what is the capital of France", ChatTitles.forDisplay("Authentication failed. Please sign in again") { "what is the capital of France" })
    }
}
