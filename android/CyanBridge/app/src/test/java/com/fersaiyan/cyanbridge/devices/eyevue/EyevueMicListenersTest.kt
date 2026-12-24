package com.fersaiyan.cyanbridge.devices.eyevue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EyevueMicListenersTest {
    private var now = 10_000L
    private val listeners = EyevueMicListeners { now }

    @Test
    fun theWakeWordWorksDuringAMeetingRecordingButNotDuringAQuestion() {
        assertTrue(listeners.isWakeWord())
        val meeting: (ByteArray) -> Unit = {}
        listeners.add(meeting, background = true)
        listeners.onStartSent()
        assertFalse("the glasses' answer to our own start", listeners.isWakeWord())
        now += 1_500
        assertTrue(listeners.isWakeWord())

        val question: (ByteArray) -> Unit = {}
        listeners.add(question, background = false)
        assertFalse(listeners.isWakeWord())
        listeners.remove(question)
        assertTrue(listeners.isWakeWord())
    }

    @Test
    fun aQuestionDoesNotTakeTheAudioFromTheMeeting() {
        val heard = mutableListOf<String>()
        val meeting: (ByteArray) -> Unit = { heard += "meeting" }
        val question: (ByteArray) -> Unit = { heard += "question" }
        listeners.add(meeting, background = true)
        listeners.add(question, background = false)
        listeners.receive(ByteArray(1))
        listeners.remove(question)
        listeners.receive(ByteArray(1))
        assertEquals(listOf("meeting", "question", "meeting"), heard)
        assertTrue(meeting in listeners)
        assertFalse(question in listeners)
    }
}
