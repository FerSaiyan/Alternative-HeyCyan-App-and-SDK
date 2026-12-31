package com.fersaiyan.cyanbridge.shared.display

import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraSdkModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DisplayTextTest {
    @Test
    fun wrapsWordsKeepsBreaksAndSplitsLongWords() {
        assertEquals(
            listOf("The quick", "brown fox", "jumps", "Second", "line"),
            DisplayText.wrap("The quick  brown fox jumps\r\n\nSecond line", columns = 10),
        )
        assertEquals(listOf("abcdefghij", "klm next"), DisplayText.wrap("abcdefghijklm next", columns = 10))
        // Wide characters take two columns; an emoji's surrogate pair is never split.
        assertEquals(listOf("你好世界", "你好"), DisplayText.wrap("你好世界你好", columns = 8))
        assertEquals(listOf("a😀", "😀"), DisplayText.wrap("a😀😀", columns = 3))
        assertEquals(emptyList(), DisplayText.wrap(" \n ", columns = 10))
    }

    @Test
    fun pagesRespectLinesAndTheByteBudget() {
        val limits = DisplayProfile(columns = 10, lines = 2, maxBytes = 390)
        assertEquals(
            listOf("one two\nthree four", "five six\nseven"),
            DisplayText.pages("one two three four five six seven", limits),
        )
        // Every model's pages fit its screen and its text command.
        MentraSdkModel.entries.mapNotNull { it.display }.forEach { model ->
            val answer = "Ünïcödé answer with plenty of words to fill several screens of the display. ".repeat(12)
            DisplayText.pages(answer, model).forEach { page ->
                val lines = page.split('\n')
                assertTrue(lines.size <= model.lines, "$model lines")
                assertTrue(lines.all { it.length <= model.columns }, "$model columns")
                assertTrue(page.encodeToByteArray().size <= model.maxBytes, "$model bytes")
            }
        }
        val tight = DisplayProfile(columns = 4, lines = 5, maxBytes = 12)
        assertEquals(listOf("éééé", "éééé"), DisplayText.pages("éééé éééé", tight))
    }

    @Test
    fun glassesThatWrapThemselvesGetWholeParagraphs() {
        val wraps = DisplayProfile(columns = 10, lines = 2, maxBytes = 390, wrapsText = true)
        assertEquals(listOf("one two three four", "five six\nseven"), DisplayText.pages("one two three four five six\nseven", wraps))
        // A word that was cut to measure it is whole again.
        assertEquals(listOf("abcdefghijklm"), DisplayText.pages("abcdefghijklm", wraps))
    }

    @Test
    fun captionsKeepTheirEnd() {
        assertEquals("three four\nfive", DisplayText.tail("one two three four five", DisplayProfile(columns = 10, lines = 2, maxBytes = 390)))
        assertEquals("", DisplayText.tail("", DisplayProfile(columns = 10, lines = 2, maxBytes = 390)))
    }

    @Test
    fun cutsBetweenCharacters() {
        assertEquals("abc", DisplayText.cutToBytes("abc", 3))
        assertEquals("a…", DisplayText.cutToBytes("aéé", 4))
        assertEquals("…", DisplayText.cutToBytes("😀😀", 6))
    }

    @Test
    fun dwellFollowsTheLengthWithinBounds() {
        assertEquals(3_000L, DisplayText.dwellMs("Hi"))
        assertEquals(12_000L, DisplayText.dwellMs("x".repeat(400)))
    }
}
