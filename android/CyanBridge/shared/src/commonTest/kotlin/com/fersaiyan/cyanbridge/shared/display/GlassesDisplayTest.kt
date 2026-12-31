package com.fersaiyan.cyanbridge.shared.display

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GlassesDisplayTest {
    private class Glasses(override val profile: DisplayProfile? = DisplayProfile(columns = 10, lines = 1, maxBytes = 390)) : DisplayRenderer {
        /** What was sent, "-" for a cleared screen. */
        val sent = mutableListOf<String>()
        var refuses = false
        override fun handling(content: DisplayContent) =
            if (content is DisplayContent.Notification) DisplayHandling.OVERLAY else DisplayHandling.PAGES

        override suspend fun show(screen: DisplayScreen) {
            check(!refuses) { "refused" }
            sent += screen.text
        }

        override suspend fun clear() {
            sent += "-"
        }
    }

    private class Harness(val scope: TestScope, var glasses: Glasses? = Glasses(), var readingTime: Int = 100) {
        val display = GlassesDisplay(scope.backgroundScope, { scope.currentTime }, { readingTime }) { glasses }
        val sent get() = glasses!!.sent
        fun after(ms: Long) = apply {
            scope.advanceTimeBy(ms)
            scope.runCurrent()
        }
    }

    private fun display(readingTime: Int = 100, glasses: Glasses? = Glasses(), body: suspend TestScope.(Harness) -> Unit) =
        runTest { body(Harness(this, glasses, readingTime)) }

    private fun status(text: String) = DisplayContent.Status(text)

    @Test
    fun anAnswerCoversTheCaptionsAndTheyComeBack() = display { h ->
        val captions = h.display.open("captions")
        captions.update(status("caption"))
        h.after(0)
        assertTrue(h.display.show("answer", status("answer"), DisplayPriority.ANSWER).isSuccess)
        captions.update(status("caption 2"))
        h.after(1_000)
        assertEquals(listOf("caption", "answer"), h.sent)
        // The captions wait behind it, so it does not linger after it was read.
        h.after(5_000)
        assertEquals(listOf("caption", "answer", "caption 2"), h.sent)
        captions.close()
        h.after(1_000)
        assertEquals("-", h.sent.last())
        assertNull(h.display.screen.value)
    }

    @Test
    fun aLongAnswerTurnsItsPagesThenLingersAndGoes() = display { h ->
        assertTrue(h.display.show("answer", DisplayContent.Answer("one two three four"), DisplayPriority.ANSWER).isSuccess)
        assertEquals(DisplayScreen(DisplayContent.Answer("one two three four"), "one two", 0, 2), h.display.screen.value)
        h.after(3_100)
        assertEquals(listOf("one two", "three four"), h.sent)
        h.after(20_000)
        assertEquals(2, h.sent.size)
        h.after(20_000)
        assertEquals("-", h.sent.last())
        h.after(100_000)
        assertEquals(3, h.sent.size)
    }

    @Test
    fun theWearersReadingTimeCounts() = display(readingTime = 200) { h ->
        h.display.show("answer", DisplayContent.Answer("one two three four"), DisplayPriority.ANSWER)
        h.after(5_000)
        assertEquals(1, h.sent.size)
        h.after(1_100)
        assertEquals(2, h.sent.size)
    }

    @Test
    fun theWearerTurnsPagesClosesAndBringsBack() = display { h ->
        val session = h.display.open("captions")
        session.update(DisplayContent.Answer("one two three four"))
        h.after(1_000)
        assertTrue(h.display.onInput(DisplayInput.Next))
        h.after(1_000)
        assertFalse(h.display.onInput(DisplayInput.Next))
        assertTrue(h.display.onInput(DisplayInput.Back))
        h.after(1_000)
        assertEquals(listOf("one two", "three four", "one two"), h.sent)
        assertTrue(h.display.onInput(DisplayInput.Dismiss))
        h.after(1_000)
        session.update(status("later"))
        h.after(1_000)
        assertEquals("-", h.sent.last())
        assertTrue(h.display.onInput(DisplayInput.Dismiss))
        h.after(1_000)
        assertEquals("later", h.sent.last())
        assertFalse(h.display.onInput(DisplayInput.Ask))
    }

    @Test
    fun aChoiceIsAnsweredOnTheGlasses() = runTest {
        val h = Harness(this, Glasses(DisplayProfile(columns = 10, lines = 4, maxBytes = 390)))
        val chosen = mutableListOf<DisplayInput>()
        val session = h.display.open("question", DisplayPriority.ANSWER) { input -> (input is DisplayInput.Choose).also { if (it) chosen += input } }
        session.update(DisplayContent.Choice("Call?", listOf(DisplayContent.Choice.Option("y", "Yes"), DisplayContent.Choice.Option("n", "No"))))
        h.after(1_000)
        assertTrue(h.display.onInput(DisplayInput.Next))
        h.after(1_000)
        assertTrue(h.display.onInput(DisplayInput.Select))
        assertEquals(listOf("Call?\n> Yes\n  No", "Call?\n  Yes\n> No"), h.sent)
        assertEquals(listOf<DisplayInput>(DisplayInput.Choose("n")), chosen)
    }

    @Test
    fun fastUpdatesAreThinnedToWhatTheGlassesTake() = display { h ->
        val captions = h.display.open("captions")
        repeat(30) {
            captions.update(status("word $it"))
            h.after(10)
        }
        h.after(1_000)
        assertEquals("word 29", h.sent.last())
        assertTrue(h.sent.size <= 3, h.sent.toString())
        // The same text again is not sent again.
        val before = h.sent.size
        captions.update(status("word 29"))
        h.after(1_000)
        assertEquals(before, h.sent.size)
    }

    @Test
    fun aNativeNotificationLeavesTheScreenAlone() = display { h ->
        val captions = h.display.open("captions")
        captions.update(status("caption"))
        h.after(1_000)
        assertTrue(h.display.show("notification", DisplayContent.Notification("App", "Hi", "There"), DisplayPriority.ALERT).isSuccess)
        h.after(60_000)
        assertEquals(listOf("caption", "App: Hi\nThere"), h.sent)
    }

    @Test
    fun subtitlesGoAwayAfterTheirTime() = display { h ->
        val session = h.display.open("live")
        session.update(status("hello"), stayMs = 5_000)
        h.after(4_000)
        assertEquals(listOf("hello"), h.sent)
        h.after(1_500)
        assertEquals(listOf("hello", "-"), h.sent)
    }

    @Test
    fun withoutADisplayMessagesFailAndSessionsWait() = display(glasses = null) { h ->
        assertTrue(h.display.show("answer", status("answer"), DisplayPriority.ANSWER).isFailure)
        val captions = h.display.open("captions")
        captions.update(status("caption"))
        h.after(1_000)
        val glasses = Glasses()
        h.glasses = glasses
        h.display.refresh()
        h.after(1_000)
        assertEquals(listOf("caption"), glasses.sent)
        // The glasses come back with an empty screen.
        h.display.refresh()
        h.after(1_000)
        assertEquals(listOf("caption", "caption"), glasses.sent)
    }

    @Test
    fun aRefusedMessageIsReportedAndDropped() = display { h ->
        h.glasses!!.refuses = true
        assertTrue(h.display.show("answer", status("answer"), DisplayPriority.ANSWER).isFailure)
        h.after(5_000)
        // Whatever they did show of it is taken away, once.
        assertEquals(listOf("-"), h.sent)
        h.glasses!!.refuses = false
        assertTrue(h.display.show("answer", status("again"), DisplayPriority.ANSWER).isSuccess)
        assertEquals(listOf("-", "again"), h.sent)
    }

    @Test
    fun clearAllEmptiesTheGlassesAndCancelTakesOneMessage() = display { h ->
        launch { h.display.show("reminder", status("reminder"), DisplayPriority.ALERT) }
        h.after(1_000)
        h.display.cancel("other")
        h.after(1_000)
        assertEquals(listOf("reminder"), h.sent)
        h.display.cancel("reminder")
        h.after(1_000)
        assertEquals(listOf("reminder", "-"), h.sent)
        h.display.clearAll()
        h.after(1_000)
        assertEquals(listOf("reminder", "-", "-"), h.sent)
    }

    @Test
    fun captionsRollAndTranslationsKeepTheirSource() = runTest {
        val h = Harness(this, Glasses(DisplayProfile(columns = 20, lines = 2, maxBytes = 390)))
        val captions = GlassesCaptions("captions", h.display)
        captions.partial("not open")
        captions.open()
        captions.partial("good")
        h.after(1_000)
        captions.final("good morning")
        h.after(1_000)
        captions.partial("how are")
        h.after(1_000)
        assertEquals(listOf("good", "good morning", "good morning\nhow are"), h.sent)
        captions.final("wie geht es dir", "how are you", "en", "de")
        h.after(1_000)
        assertEquals(
            DisplayContent.Translation("wie geht es dir", "how are you", true, listOf("good morning"), 1, "en", "de"),
            h.display.screen.value?.content,
        )
        captions.close()
        captions.partial("closed")
        h.after(1_000)
        assertEquals("-", h.sent.last())
    }

    @Test
    fun liveSubtitlesShowTheTurnAndCanBeOff() = runTest {
        val h = Harness(this, Glasses(DisplayProfile(columns = 20, lines = 4, maxBytes = 390)))
        var enabled = true
        val subtitles = LiveSubtitles(h.display) { enabled }
        subtitles.onText(input = true, "What time ")
        subtitles.onText(input = true, "is it?")
        h.after(1_000)
        subtitles.onText(input = false, "It is ")
        subtitles.onText(input = false, "noon.")
        h.after(1_000)
        subtitles.onText(input = true, "Thanks")
        h.after(1_000)
        assertEquals(listOf("› What time is it?", "› What time is it?\nIt is noon.", "› Thanks"), h.sent)
        enabled = false
        subtitles.onText(input = true, " a lot")
        subtitles.close()
        h.after(1_000)
        assertEquals("-", h.sent.last())
    }
}
