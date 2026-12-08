package com.fersaiyan.cyanbridge.shared.assistant

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpokenDecisionInstructionsTest {
    @Test
    fun theNoPhoneRoutesKeepEveryOtherTagAndAnswerPhoneRequestsThemselves() {
        val routes = SpokenDecisionInstructions.ROUTES_NO_PHONE
        assertFalse("[phone]" in routes)
        listOf("[camera]", "[search]", "[live]", "[ignore]", "[answer]").forEach { tag -> assertTrue(tag in routes, tag) }
        assertTrue("can't control their phone" in routes)
        assertTrue("[answer] Sorry, I can't control your phone." in routes)
        assertEquals(SpokenDecisionInstructions.ROUTES, SpokenDecisionInstructions.routes(phoneTasks = true))
        assertEquals(routes, SpokenDecisionInstructions.routes(phoneTasks = false))
    }

    @Test
    fun theHeardLineIsTakenOffTheReply() {
        val (answer, heard) = SpokenDecisionInstructions.splitHeard("[answer] Canberra.\n[heard] Qual é a capital da Austrália?")
        assertEquals("[answer] Canberra.", answer)
        assertEquals("Qual é a capital da Austrália?", heard)
        // A route tag that parses after the split.
        assertEquals(SpokenRoute.ANSWER, SpokenDecisionParser.parse(answer).route)
    }

    @Test
    fun aReplyWithoutTheHeardLineIsKept() {
        val (answer, heard) = SpokenDecisionInstructions.splitHeard("[camera]")
        assertEquals("[camera]", answer)
        assertNull(heard)
        assertEquals("[ignore]" to null, SpokenDecisionInstructions.splitHeard("[ignore]\n[heard]   "))
    }

    @Test
    fun theSpokenSystemTurnPutsTheRoutesAfterTheVoiceInstructionAndNoClockWhenAsked() {
        val system = AssistantSystemPrompt.build(
            memoryContext = "",
            spokenQuestion = true,
            responseLanguageInstruction = { SpokenDecisionInstructions.responseLanguageInstruction("Portuguese", "pt-BR") },
            spokenQuestionInstruction = { SpokenDecisionInstructions.spokenQuestionInstruction("Portuguese") },
            decisionRoutes = SpokenDecisionInstructions.ROUTES_NO_PHONE,
            extraInstruction = SpokenDecisionInstructions.HEARD_INSTRUCTION,
            spokenMemory = { "" },
            currentContext = { "" },
        ).trimEnd()
        assertTrue(system.startsWith("You are the voice assistant in the user's smart glasses."))
        assertTrue("(if unsure, in Portuguese)" in system)
        assertTrue(system.indexOf("Start every reply with one tag") > system.indexOf("voice assistant"))
        assertTrue(system.endsWith(SpokenDecisionInstructions.HEARD_INSTRUCTION))
        assertFalse("Current local time" in system)
    }

    @Test
    fun theClockLineNamesTheZoneAndRegion() {
        assertEquals(
            "Current local time: Wednesday 2026-11-25 20:41 (America/Sao_Paulo), device region BR.",
            SpokenDecisionInstructions.currentContextInstruction("Wednesday 2026-11-25 20:41", "America/Sao_Paulo", "BR"),
        )
        assertEquals(
            "Current local time: Monday 2026-01-05 08:00 (UTC).",
            SpokenDecisionInstructions.currentContextInstruction("Monday 2026-01-05 08:00", "UTC", null),
        )
    }
}
