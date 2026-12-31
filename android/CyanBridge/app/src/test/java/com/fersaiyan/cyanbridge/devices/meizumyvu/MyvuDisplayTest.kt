package com.fersaiyan.cyanbridge.devices.meizumyvu

import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayHandling
import com.fersaiyan.cyanbridge.shared.display.DisplayScreen
import com.fersaiyan.cyanbridge.shared.display.DisplayScreens
import com.myvu.client.app.feature.AiProtocol
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class MyvuDisplayTest {
    private val sent = mutableListOf<String>()
    private val prompted = mutableListOf<String>()
    private val display = MyvuDisplay({ json, _, _ -> sent += json }, { text, _ -> prompted += text }, nowMs = { 1_000L })

    private fun show(content: DisplayContent) = runBlocking { display.show(DisplayScreen(content, DisplayScreens.text(content))) }

    private fun assertSent(vararg json: String) {
        assertEquals(json.toList(), sent)
        sent.clear()
    }

    @Test
    fun `an answer to the button goes on the page it opened`() {
        display.openAssistant()
        val opening = sent.toList()
        assertEquals(2, opening.size)
        sent.clear()
        show(DisplayContent.Answer("It is noon.", "What time is it?"))
        assertTrue(sent.none { it == opening.first() })
        assertTrue(AiProtocol.answerCard("It is noon.") in sent)
        assertTrue(sent.any { "What time is it?" in it })
        sent.clear()
        display.giveUpWaiting()
        assertSent()
        runBlocking { display.clear() }
        assertSent(AiProtocol.playState(AiProtocol.PLAY_STATE_END), AiProtocol.endTurn(), AiProtocol.vrState(AiProtocol.VR_CLOSE))
    }

    @Test
    fun `a question without an answer closes its page once`() {
        display.openAssistant()
        sent.clear()
        display.giveUpWaiting()
        assertSent(AiProtocol.endTurn(), AiProtocol.vrState(AiProtocol.VR_CLOSE))
        display.giveUpWaiting()
        assertSent()
    }

    @Test
    fun `a sentence being heard only changes the text of the teleprompter`() {
        show(DisplayContent.Caption("one", final = false))
        show(DisplayContent.Caption("one two", final = false))
        assertEquals(listOf("one"), prompted)
        assertEquals(1, sent.size)
        assertTrue("one two" in sent.single())
    }

    @Test
    fun `notifications lie over the page and have ids of their own`() {
        val notification = DisplayContent.Notification("App", "Title", "Body", "com.example.app")
        assertEquals(DisplayHandling.OVERLAY, display.handling(notification))
        show(notification)
        show(notification)
        assertEquals(2, sent.toSet().size)
        assertTrue("com.example.app" in sent.first())
        assertTrue(prompted.isEmpty())
    }
}
