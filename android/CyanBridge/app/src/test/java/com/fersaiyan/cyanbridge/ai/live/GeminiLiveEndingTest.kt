package com.fersaiyan.cyanbridge.ai.live

import android.os.Looper
import android.speech.tts.TextToSpeech
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

/** What the user hears when Live cannot start or runs into a limit: the reason, on the glasses, and no start cue. */
@RunWith(RobolectricTestRunner::class)
class GeminiLiveEndingTest {
    private val controller = Robolectric.buildService(GeminiLiveForegroundService::class.java).create()
    private val service = controller.get()

    @Before
    fun setUp() {
        shadowOf(engine()).onInitListener.onInit(TextToSpeech.SUCCESS)
    }

    @After
    fun tearDown() {
        controller.destroy()
    }

    @Test
    fun `the reason is said before the audio route and the service go`() {
        val free = "Your free Live usage for today has ended. Please consider our Pro Sub, starting at 1 dollar a month, for more usage."
        service.onAnnouncement(GeminiLiveAnnouncement.FREE_DAILY_LIMIT_REACHED)
        service.onStateChanged(GeminiLiveState.STOPPED, "Stopped")
        service.onStateChanged(GeminiLiveState.ERROR, free)
        assertTrue(until { spoken().isNotEmpty() })
        assertEquals(listOf(free), spoken())
        assertTrue("the route waits for the sentence", routeHeld())
        assertFalse(shadowOf(service).isStoppedBySelf)

        // Robolectric's engine reports the end of the sentence by itself.
        assertTrue(until { shadowOf(service).isStoppedBySelf })
        assertFalse(routeHeld())
        assertEquals("one reason only", listOf(free), spoken())
    }

    @Test
    fun `a session that already failed never says Starting Live`() {
        service.onAnnouncement(GeminiLiveAnnouncement.QUOTA_EXHAUSTED)
        GeminiLiveForegroundService::class.java.getDeclaredMethod("speakStartCue", String::class.java)
            .apply { isAccessible = true }.invoke(service, "en")
        assertTrue(until { spoken().isNotEmpty() })
        until(600) { false }
        assertEquals(listOf("Your cloud models usage quota has run out. Please consider upgrading."), spoken())
    }

    @Test
    fun `an error without a reason still says that Live failed`() {
        service.onStateChanged(GeminiLiveState.ERROR, "Microphone could not be initialized")
        assertTrue(until { spoken().isNotEmpty() })
        assertEquals(listOf("Gemini Live session failed. Please try again."), spoken())
    }

    private fun until(timeoutMs: Long = 8_000, condition: () -> Boolean): Boolean {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(20))
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private fun spoken(): List<String> = shadowOf(engine()).spokenTextList

    private fun engine(): TextToSpeech = field(field(field(service, "announcementTts")!!, "engine")!!, "tts") as TextToSpeech

    private fun routeHeld() = field(field(service, "client")!!, "routeHeld") as Boolean

    private fun field(owner: Any, name: String): Any? =
        owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
}
