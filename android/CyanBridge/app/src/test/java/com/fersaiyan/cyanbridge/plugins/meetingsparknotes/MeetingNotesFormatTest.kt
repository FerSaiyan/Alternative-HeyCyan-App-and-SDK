package com.fersaiyan.cyanbridge.plugins.meetingsparknotes

import com.fersaiyan.cyanbridge.shared.transcription.SpeakerDiarization.TimedWord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MeetingNotesFormatTest {
    @Test fun `long transcripts split at turns, never above the limit`() {
        val turns = List(40) { "Speaker ${it % 3 + 1}: " + "word ".repeat(30 + it).trim() }
        val text = turns.joinToString("\n\n")
        val parts = MeetingSummarizer.splitTranscript(text, 1_000)
        assertTrue(parts.size > 1)
        assertTrue(parts.all { it.length <= 1_000 })
        assertEquals(turns, parts.flatMap { it.split("\n\n") })
        // A single huge turn is cut at spaces.
        val huge = MeetingSummarizer.splitTranscript("Speaker 1: " + "abc ".repeat(1_000), 1_000)
        assertTrue(huge.size >= 4 && huge.all { it.length <= 1_000 })
    }

    @Test fun `summary reply parses title and body`() {
        val s = MeetingSummarizer.parse("Title: Oven budget review\n## Summary\nWe agreed on the oven.\n## Action items\n- [ ] You: call the supplier")
        assertEquals("Oven budget review", s.title)
        assertTrue(s.markdown.startsWith("## Summary"))
        val noTitle = MeetingSummarizer.parse("## Weekly sync\nShort.")
        assertEquals("Weekly sync", noTitle.title)
        assertEquals("Short.", noTitle.markdown)
    }

    @Test fun `prompts carry the settings`() {
        val p = MeetingSummarizer.finalPrompt("Speaker 1: hi", fromPartNotes = false,
            MeetingSummarizer.Options(style = "action_focused", actionItems = false, participants = true, customPrompt = "Use bullet points", labelledSpeakers = true))
        assertTrue(p.contains("Focus on decisions"))
        assertFalse(p.contains("## Action items"))
        assertTrue(p.contains("\"You\" is the person who recorded"))
        assertTrue(p.contains("Use bullet points"))
    }

    @Test fun `stored speaker transcript converts to plain turns`() {
        val md = "**Speaker 1** · 00:00\nHello everyone.\n\n**You** · 00:12\nThanks for coming.\n\n**Speaker 1** · 00:20\nLet's start."
        assertEquals("Speaker 1: Hello everyone.\n\nYou: Thanks for coming.\n\nSpeaker 1: Let's start.", MeetingNoteMarkdown.plainTranscript(md))
        assertEquals(2, MeetingNoteMarkdown.speakerCount(md))
        assertEquals(0, MeetingNoteMarkdown.speakerCount("[00:00] plain paragraph"))
    }

    @Test fun `note body has the summary, then the transcript or the privacy notice`() {
        val body = MeetingNoteMarkdown.noteBody("## Summary\nDone.", null, "**You** · 00:00\nHi", "Parakeet (on this phone)", 2, 600)
        assertTrue(body.startsWith("## Summary\nDone."))
        assertTrue(body.contains("## Transcript\n\n_10 min · 2 speakers · transcribed by Parakeet (on this phone)_\n\n**You** · 00:00\nHi"))
        val private = MeetingNoteMarkdown.noteBody(null, "Summary failed.", null, "cloud", 0, 60)
        assertTrue(private.contains("_Summary failed._"))
        assertTrue(private.contains("transcript storage is off"))
        // A 36 s meeting said "1 min".
        assertTrue(MeetingNoteMarkdown.noteBody(null, "x", "Hi", "cloud", 0, 36).contains("_36 s · transcribed by cloud_"))
    }

    @Test fun `paragraphs break at pauses and clock formats hours`() {
        val words = listOf(TimedWord(0.0, "a"), TimedWord(0.5, "b"), TimedWord(3.0, "c"), TimedWord(3.4, "d"))
        assertEquals(listOf(0.0 to "a b", 3.0 to "c d"), MeetingTranscriber.paragraphs(words))
        assertEquals("01:05", MeetingTranscriber.clock(65.0))
        assertEquals("1:01:05", MeetingTranscriber.clock(3665.0))
    }
}
