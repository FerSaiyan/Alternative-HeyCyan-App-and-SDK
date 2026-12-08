package com.fersaiyan.cyanbridge.shared.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TentativeEndpointTest {
    private fun TentativeEndpoint.feed(voiced: Boolean, ms: Int): List<TentativeEndpoint.Event> =
        (0 until ms / 20).map { advance(voiced, 20) }.filter { it != TentativeEndpoint.Event.NONE }

    @Test
    fun aTentativeEndComesAfterHalfASecondOfSilenceAndBeforeTheEndpoint() {
        val tentative = TentativeEndpoint(tentativeSilenceMs = 500)
        val endpoint = QuestionEndpoint()
        var elapsed = 0L
        val events = mutableListOf<Pair<Long, TentativeEndpoint.Event>>()
        var completedAt = -1L
        fun frame(voiced: Boolean) {
            elapsed += 20
            tentative.advance(voiced, 20).takeIf { it != TentativeEndpoint.Event.NONE }?.let { events += elapsed to it }
            if (endpoint.advance(voiced, 20, elapsed) == QuestionEndpoint.Decision.COMPLETE && completedAt < 0) completedAt = elapsed
        }
        repeat(10) { frame(false) }
        repeat(75) { frame(true) } // 1.5 s of speech, ending at 1.7 s
        repeat(60) { frame(false) }
        assertEquals(listOf(2_200L to TentativeEndpoint.Event.TENTATIVE_END), events)
        assertEquals(2_700L, completedAt)
    }

    @Test
    fun speechAfterATentativeEndResumesTheQuestionAndALaterSilenceEndsItAgain() {
        val tentative = TentativeEndpoint(tentativeSilenceMs = 500)
        assertEquals(emptyList(), tentative.feed(true, 600))
        assertEquals(listOf(TentativeEndpoint.Event.TENTATIVE_END), tentative.feed(false, 600))
        assertTrue(tentative.pending)
        assertEquals(listOf(TentativeEndpoint.Event.RESUMED), tentative.feed(true, 400))
        assertFalse(tentative.pending)
        assertEquals(listOf(TentativeEndpoint.Event.TENTATIVE_END), tentative.feed(false, 1_000))
    }

    @Test
    fun shortPausesAndNoiseBeforeSpeechAreNotEnds() {
        val tentative = TentativeEndpoint(tentativeSilenceMs = 500)
        // Silence and a 40 ms click before speech: no onset yet, so no end.
        assertEquals(emptyList(), tentative.feed(false, 1_000) + tentative.feed(true, 40) + tentative.feed(false, 800))
        // A 460 ms pause inside the question (Piper's longest comma pause in the bench set) is not an end.
        assertEquals(emptyList(), tentative.feed(true, 800) + tentative.feed(false, 460) + tentative.feed(true, 600))
    }
}
