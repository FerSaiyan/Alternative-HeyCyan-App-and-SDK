package com.fersaiyan.cyanbridge.shared.platform

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The closing tone that replaces the spoken "Um momento." after a question. */
class QuestionClosingToneTest {
    private fun samples(ms: Int) = QuestionAudio.SAMPLE_RATE * ms / 1000

    /** Sign changes per second: about twice the pitch of a sine. */
    private fun crossingsPerSecond(pcm: ShortArray): Double {
        var crossings = 0
        for (i in 1 until pcm.size) if ((pcm[i - 1] < 0) != (pcm[i] < 0)) crossings++
        return crossings * QuestionAudio.SAMPLE_RATE.toDouble() / pcm.size
    }

    @Test
    fun itIsALeadInThenTwoQuickDescendingNotes() {
        val lead = 150
        val tone = QuestionAudio.closingTone(lead)
        val note = samples(QuestionAudio.CLOSING_NOTE_MS)
        val gap = samples(QuestionAudio.CLOSING_GAP_MS)
        assertEquals(samples(lead) + 2 * note + gap, tone.size)
        assertTrue(tone.copyOfRange(0, samples(lead)).all { it == 0.toShort() }, "the lead-in is silence")

        val first = tone.copyOfRange(samples(lead), samples(lead) + note)
        val second = tone.copyOfRange(samples(lead) + note + gap, tone.size)
        assertTrue(first.any { it != 0.toShort() } && second.any { it != 0.toShort() })
        // Descending, and neither note is the 1 kHz listening tone.
        assertTrue(crossingsPerSecond(first) > crossingsPerSecond(second) * 1.3)
        assertTrue(crossingsPerSecond(first) > 2 * 1_150 && crossingsPerSecond(second) < 2 * 950)
        // About as short as the listening tone, so it never stands in front of the answer.
        assertTrue(2 * QuestionAudio.CLOSING_NOTE_MS + QuestionAudio.CLOSING_GAP_MS <= 120)
    }

    @Test
    fun theSpokenWaitCueIsOffAndTheWakeDoesNotWaitForTheRelease() {
        assertFalse(SPOKEN_WAIT_CUE)
        assertTrue(WAKE_RELEASE_IN_BACKGROUND)
    }
}
