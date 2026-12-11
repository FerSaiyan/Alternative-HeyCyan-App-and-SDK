package com.fersaiyan.cyanbridge.shared.transcription

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MeetingTranscriptFormatTest {
    @Test
    fun theEnrolledVoiceIsNamedOnlyWhenItClearlyMatchesOneSpeaker() {
        val a = floatArrayOf(1f, 0f, 0f)
        val b = floatArrayOf(0f, 1f, 0f)
        val centroids = mapOf(0 to a, 1 to b)
        assertEquals(1, MeetingTranscriptFormat.youCluster(centroids, floatArrayOf(0.1f, 2f, 0f)))
        // Halfway between both: no "You".
        assertEquals(-1, MeetingTranscriptFormat.youCluster(centroids, floatArrayOf(1f, 1f, 0f)))
        assertEquals(-1, MeetingTranscriptFormat.youCluster(centroids, null))
        assertEquals(
            mapOf(0 to "Speaker 1", 1 to "You", 2 to "Speaker 2"),
            MeetingTranscriptFormat.names(listOf(0, 1, 2), 1, "You") { "Speaker $it" },
        )
        assertEquals("01:05", MeetingTranscriptFormat.clock(65.0))
        assertEquals("1:01:05", MeetingTranscriptFormat.clock(3665.0))
    }

    @Test
    fun parakeetLanguagesAcceptAppleAndBcp47Tags() {
        assertTrue(ParakeetCatalog.supports("pt-BR"))
        assertTrue(ParakeetCatalog.supports("de_DE"))
        assertFalse(ParakeetCatalog.supports("zh-Hans-CN"))
        assertFalse(ParakeetCatalog.supports(""))
    }
}
