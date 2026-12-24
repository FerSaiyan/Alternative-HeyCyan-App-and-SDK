package com.fersaiyan.cyanbridge.ai.live

import org.junit.Assert.assertEquals
import org.junit.Test

class GeminiLiveAnnouncementTest {

    @Test
    fun `the start cue follows the app language`() {
        val texts = listOf("en", "pt-BR", "es", "de", "fr", "it", "zh", "ko", "ru")
            .map { GeminiLiveAnnouncementMessages.text(GeminiLiveAnnouncement.STARTING, it) }
        assertEquals("Starting Live.", texts[0])
        assertEquals("Iniciando o Live.", texts[1])
        assertEquals(texts.size, texts.toSet().size)
    }

    @Test
    fun `used-up usage says so in every language, without an upgrade on the top plan`() {
        fun text(kind: GeminiLiveAnnouncement, language: String) = GeminiLiveAnnouncementMessages.text(kind, language)
        assertEquals("Your free Live usage for today has ended. Please consider our Pro Sub, starting at 1 dollar a month, for more usage.", text(GeminiLiveAnnouncement.FREE_DAILY_LIMIT_REACHED, "en-US"))
        assertEquals("Your cloud models usage quota has run out. Please consider upgrading.", text(GeminiLiveAnnouncement.quotaExhausted("standard"), "en"))
        assertEquals("Your cloud models usage quota has run out.", text(GeminiLiveAnnouncement.quotaExhausted("max"), "en"))
        for (kind in GeminiLiveAnnouncement.entries.filter { it.usageLimit != null }) {
            val texts = listOf("en", "pt-BR", "es", "de", "fr", "it", "zh-CN", "ko", "ru").map { text(kind, it) }
            assertEquals("$kind", texts.size, texts.toSet().size)
        }
    }

    @Test
    fun `unsupported languages fall back to English`() {
        assertEquals(
            "Live is busy. Please try again in a moment.",
            GeminiLiveAnnouncementMessages.text(GeminiLiveAnnouncement.FREE_BUSY, "ja-JP"),
        )
    }

    @Test
    fun `free proxy rotation is announced only near five minutes`() {
        assertEquals(
            null,
            GeminiLiveReconnectAnnouncementPolicy.resolve(true, true, true, 60_000, "network lost"),
        )
        assertEquals(
            GeminiLiveAnnouncement.FREE_SESSION_RESTARTING,
            GeminiLiveReconnectAnnouncementPolicy.resolve(true, true, true, 285_000, "abnormal close"),
        )
        assertEquals(
            GeminiLiveAnnouncement.FREE_SESSION_RESTARTING,
            GeminiLiveReconnectAnnouncementPolicy.resolve(true, true, true, 60_000, "free_session_rotation"),
        )
    }

    @Test
    fun `image cap announces the automatic replacement session`() {
        assertEquals(
            GeminiLiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING,
            GeminiLiveReconnectAnnouncementPolicy.resolve(true, true, true, 30_000, "Live image limit reached"),
        )
    }
}
