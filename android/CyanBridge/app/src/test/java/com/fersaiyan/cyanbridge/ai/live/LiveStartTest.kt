package com.fersaiyan.cyanbridge.ai.live

import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import com.fersaiyan.cyanbridge.audio.TtsEngine
import com.fersaiyan.cyanbridge.audio.TtsEngineCallbacks
import com.fersaiyan.cyanbridge.audio.TtsSpeaker
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanControlReply
import com.oudmon.ble.base.communication.bigData.resp.GlassModelControlResponse
import java.util.Locale
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** How a Live session starts for the user: the cue, Gemini's greeting, and when its voice is over. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class LiveStartTest {
    private val events = mutableListOf<String>()
    private lateinit var callbacks: TtsEngineCallbacks
    private val speaker = TtsSpeaker(null, "Test", engineFactory = { callbacks = it; Engine() })

    private inner class Engine : TtsEngine {
        override fun setLanguage(locale: Locale) = 0
        override fun setSpeechRate(rate: Float) = Unit
        override fun setAudioAttributes(attributes: AudioAttributes): Int = 0.also { events += "usage ${attributes.usage}" }
        override fun speak(text: String, queueMode: Int, params: Bundle?, utteranceId: String): Int {
            events += "$text"
            lastId = utteranceId
            return TextToSpeech.SUCCESS
        }
        override val isSpeaking = false
        override fun stop() = Unit
        override fun shutdown() = Unit
    }

    private var lastId = ""

    @Test
    fun `the cue plays on the reply route with the microphone muted`() = runTest {
        callbacks.onInit(true)
        val cue = LiveStartCue(speaker, { TtsSpeaker.VOICE_COMMUNICATION_SPEECH }) { events += "own speech $it" }
        val job = launch { cue.speak("pt-BR") }
        runCurrent()
        val usage = "usage ${AudioAttributes.USAGE_VOICE_COMMUNICATION}"
        assertEquals(listOf(usage, "own speech true", "Iniciando o Live."), events)
        callbacks.onDone(lastId)
        job.join()
        assertEquals("own speech false", events.last())
    }

    @Test
    fun `a cue that never ends or is no longer wanted leaves the microphone open`() = runTest {
        callbacks.onInit(true)
        val cue = LiveStartCue(speaker, { TtsSpeaker.VOICE_COMMUNICATION_SPEECH }) { events += "own speech $it" }
        cue.speak("en") { false }
        assertEquals(emptyList<String>(), events)
        cue.speak("en")
        assertEquals("own speech false", events.last())
    }

    @Test
    fun `an ending is said on the reply route, with time for the headset to play it out`() = runTest {
        callbacks.onInit(true)
        val cue = LiveStartCue(speaker, { TtsSpeaker.VOICE_COMMUNICATION_SPEECH }) { }
        val job = launch { cue.speakEnding(GeminiLiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN, "en") }
        runCurrent()
        assertEquals(listOf("usage ${AudioAttributes.USAGE_VOICE_COMMUNICATION}", "Your cloud models usage quota has run out."), events)
        val doneAt = currentTime
        callbacks.onDone(lastId)
        job.join()
        assertEquals(400L, currentTime - doneAt)
    }

    /** The vendor SDK's own reading of the glasses' low battery reply, up to what Live says about it. */
    @Test
    fun `too little battery for video is told in the session`() = runTest {
        val reply = GlassModelControlResponse()
        fun bytes(hex: String) = hex.split(' ').map { it.toInt(16).toByte() }.toByteArray()
        reply.acceptData(bytes("bc 41 05 00 d9 c9 89 01 8a 00 00"))
        assertTrue(HeyCyanControlReply.isLowBattery(reply.dataType, reply.glassWorkType))
        val other = GlassModelControlResponse().apply { acceptData(bytes("bc 41 08 00 0c fe 02 03 c0 a8 31 28 00 00")) }
        assertFalse(HeyCyanControlReply.isLowBattery(other.dataType, other.glassWorkType))

        callbacks.onInit(true)
        val cue = LiveStartCue(speaker, { TtsSpeaker.VOICE_COMMUNICATION_SPEECH }) { events += "own speech $it" }
        val job = launch { cue.speakNotice(GeminiLiveAnnouncement.VIDEO_BATTERY_LOW, "en-US") { true } }
        runCurrent()
        assertEquals(listOf("own speech true", "Your glasses' battery is too low for video. Please charge them."), events.takeLast(2))
        callbacks.onDone(lastId)
        job.join()
        assertFalse("the session goes on", GeminiLiveAnnouncement.VIDEO_BATTERY_LOW.endsSession)
    }

    @Test
    fun `Gemini greets once, and only when the user has not spoken`() {
        var now = 10_000L
        val greeting = LiveGreeting { now }
        assertNull("not armed: the session has its own opening turn", greeting.waitMs())
        greeting.arm()
        assertEquals(0L, greeting.waitMs())
        assertNull("once", greeting.waitMs())

        greeting.arm()
        greeting.onSpeechActivity(true)
        assertEquals(200L, greeting.waitMs())
        greeting.onSpeechActivity(false)
        now += 1_400
        assertEquals("the transcription may still come", 100L, greeting.waitMs())
        now += 100
        assertEquals("it was noise", 0L, greeting.waitMs())

        greeting.arm()
        greeting.onSpeechActivity(true)
        greeting.onSpeechActivity(false)
        greeting.drop()
        now += 5_000
        assertNull("the user spoke first", greeting.waitMs())
    }

    @Test
    fun `the reply is over when its audio has played out, not when the turn completes`() = runTest {
        var endsAt = 0L
        var turnOpen = true
        val changes = mutableListOf<Pair<Boolean, Long>>()
        val playback = LiveReplyPlayback(backgroundScope, { endsAt - currentTime }, { turnOpen }) { changes += it to currentTime }
        endsAt = 3_000
        playback.onAudio()
        advanceTimeBy(1_000)
        playback.onAudio()
        turnOpen = false
        advanceTimeBy(2_200)
        assertEquals(listOf(true to 0L), changes)
        advanceTimeBy(200)
        assertEquals(2, changes.size)
        assertEquals(false, changes[1].first)

        // A pause inside an open turn does not count, a dropped connection does.
        turnOpen = true
        endsAt = currentTime + 100
        playback.onAudio()
        advanceTimeBy(1_500)
        assertEquals(3, changes.size)
        advanceTimeBy(1_000)
        assertEquals(4, changes.size)
    }
}
