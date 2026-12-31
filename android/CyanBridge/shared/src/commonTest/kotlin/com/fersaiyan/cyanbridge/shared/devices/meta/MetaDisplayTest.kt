package com.fersaiyan.cyanbridge.shared.devices.meta

import com.fersaiyan.cyanbridge.shared.display.DisplayContent
import com.fersaiyan.cyanbridge.shared.display.DisplayInput
import com.fersaiyan.cyanbridge.shared.display.DisplayScreen
import com.fersaiyan.cyanbridge.shared.display.DisplayScreens
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetaDisplayTest {
    private val labels = MetaDisplayLabels("Next", "Back", "Close")
    private val drawn = mutableListOf<MetaDisplayView>()
    private val display = MetaDisplay({ labels }, clearGlasses = { drawn.clear() }) { drawn += it }

    @Test
    fun longAnswersBringTheirPageButtons() {
        val answer = DisplayContent.Answer("text")
        fun inputs(page: Int) = display.view(DisplayScreen(answer, "page", page, 3), labels).buttons.map { MetaDisplay.inputFor(it.id) }
        assertEquals(listOf<DisplayInput?>(DisplayInput.Next), inputs(0))
        assertEquals(listOf<DisplayInput?>(DisplayInput.Next, DisplayInput.Back), inputs(1))
        assertEquals(listOf<DisplayInput?>(DisplayInput.Dismiss, DisplayInput.Back), inputs(2))
        assertEquals("2 / 3", display.view(DisplayScreen(answer, "page", 1, 3), labels).footnote)
    }

    @Test
    fun aChoiceIsOneButtonPerOption() {
        val choice = DisplayContent.Choice("Call?", listOf(DisplayContent.Choice.Option("y", "Yes"), DisplayContent.Choice.Option("n", "No")))
        val buttons = display.view(DisplayScreen(choice, ""), labels).buttons
        assertEquals(listOf("Yes", "No"), buttons.map { it.label })
        assertEquals(1, buttons.count { it.primary })
        assertEquals(DisplayInput.Choose("n"), MetaDisplay.inputFor(buttons.last().id))
        assertNull(MetaDisplay.inputFor("unknown"))
    }

    @Test
    fun captionsAreBareText() = runTest {
        val caption = DisplayContent.Caption("now", earlier = listOf("before"))
        display.show(DisplayScreen(caption, DisplayScreens.text(caption)))
        assertEquals(listOf(MetaDisplayView(body = "before\nnow", card = false)), drawn)
        display.clear()
        assertTrue(drawn.isEmpty())
    }

    @Test
    fun theIphoneGetsEveryField() {
        // Swift decodes the view with every key required.
        val json = Json.parseToJsonElement(MetaDisplay.json(MetaDisplayView(buttons = listOf(MetaDisplayButton("next", "Next"))))).jsonObject
        assertEquals(setOf("heading", "body", "footnote", "card", "buttons"), json.keys)
        assertTrue("primary" in json.getValue("buttons").toString())
    }
}
