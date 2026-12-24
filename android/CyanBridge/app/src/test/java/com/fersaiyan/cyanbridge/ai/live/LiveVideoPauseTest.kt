package com.fersaiyan.cyanbridge.ai.live

import com.fersaiyan.cyanbridge.shared.live.LiveVideoPause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The glasses' video closes between the user's last word and the end of Gemini's answer. */
class LiveVideoPauseTest {
    private var now = 1_000L
    private val pause = LiveVideoPause { now }

    private fun turn() {
        pause.onSpeech(true)
        pause.onPictureWanted(forButton = false)
        pause.onPictureDone()
        pause.onSpeech(false)
    }

    @Test
    fun `closes after the user's words, before the answer, and reopens after it`() {
        assertFalse(pause.pausesVideo)
        turn()
        assertFalse("a pause inside a sentence", pause.pausesVideo)
        assertEquals(LiveVideoPause.END_OF_SPEECH_MS, pause.recheckMs)
        now += LiveVideoPause.END_OF_SPEECH_MS
        assertTrue(pause.pausesVideo)
        now += 900
        pause.onReply(true)
        now += 60_000
        assertTrue("a long answer", pause.pausesVideo)
        assertNull(pause.recheckMs)
        pause.onReply(false)
        assertFalse(pause.pausesVideo)
    }

    @Test
    fun `reopens when the user goes on talking or no answer comes`() {
        turn()
        now += 400
        assertTrue(pause.pausesVideo)
        pause.onSpeech(true)
        assertFalse(pause.pausesVideo)
        pause.onSpeech(false)
        now += LiveVideoPause.END_OF_SPEECH_MS
        assertTrue(pause.pausesVideo)
        assertEquals(LiveVideoPause.ANSWER_WAIT_MS, pause.recheckMs)
        now += LiveVideoPause.ANSWER_WAIT_MS
        assertFalse("no answer", pause.pausesVideo)
        assertNull(pause.recheckMs)
        pause.onReply(true)
        assertTrue("it came late", pause.pausesVideo)
    }

    @Test
    fun `waits for the picture of the turn`() {
        pause.onSpeech(true)
        pause.onPictureWanted(forButton = false)
        pause.onSpeech(false)
        now += 2_000
        assertFalse(pause.pausesVideo)
        pause.onPictureDone()
        assertTrue(pause.pausesVideo)

        // An answer that starts anyway needs no picture any more; the photo button does.
        pause.onReply(true)
        pause.onPictureWanted(forButton = true)
        assertFalse(pause.pausesVideo)
        pause.onPictureDone()
        assertTrue(pause.pausesVideo)
    }
}
