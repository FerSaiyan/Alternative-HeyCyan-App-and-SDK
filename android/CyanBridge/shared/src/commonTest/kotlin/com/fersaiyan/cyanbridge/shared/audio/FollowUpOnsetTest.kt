package com.fersaiyan.cyanbridge.shared.audio

import com.fersaiyan.cyanbridge.shared.assistant.SpokenFollowUps
import com.fersaiyan.cyanbridge.shared.audio.QuestionEndpoint.Decision
import kotlin.test.Test
import kotlin.test.assertEquals

/** HeyCyan plays a sound of about 0.9 s when its microphone opens; as "speech" it answered itself without end. */
class FollowUpOnsetTest {
    private val guardMs = 1_000L

    /** 20 ms frames, voiced inside [sounds]; the first [droppedMs] never reach the endpoint. */
    private fun listen(endpoint: QuestionEndpoint, vararg sounds: LongRange, droppedMs: Long = 500): Decision {
        var at = droppedMs
        while (true) {
            at += 20
            val decision = endpoint.advance(voiced = sounds.any { at in it }, frameMs = 20, elapsedMs = at)
            if (decision != Decision.CONTINUE) return decision
        }
    }

    private fun followUp() = QuestionEndpoint(
        SpokenFollowUps.LISTEN_MS + guardMs, minimumOnsetMs = SpokenFollowUps.MINIMUM_SPEECH_MS, onsetGuardMs = guardMs,
    )

    @Test
    fun theGlassesOwnSoundClosesTheWindow() {
        // What happened before: the rest of the sound was a question.
        assertEquals(Decision.COMPLETE, listen(QuestionEndpoint(SpokenFollowUps.LISTEN_MS), 0L..900L))
        listOf(0L, 100L, 300L, 450L).forEach { late ->
            assertEquals(Decision.NO_SPEECH, listen(followUp(), late..late + 900), "sound starting at $late ms")
        }
    }

    @Test
    fun aFollowUpIsHeardAfterTheSoundAndWhenSpokenOverIt() {
        assertEquals(Decision.COMPLETE, listen(followUp(), 0L..900L, 1_100L..1_400L), "a short reply right after the sound")
        assertEquals(Decision.COMPLETE, listen(followUp(), 0L..900L, 950L..2_000L), "spoken over the end of it")
        assertEquals(Decision.COMPLETE, listen(followUp(), 300L..1_200L, 1_300L..1_600L), "a short reply after a late sound")
        assertEquals(Decision.COMPLETE, listen(followUp(), 4_800L..5_400L), "as much time to speak as before")
    }
}
