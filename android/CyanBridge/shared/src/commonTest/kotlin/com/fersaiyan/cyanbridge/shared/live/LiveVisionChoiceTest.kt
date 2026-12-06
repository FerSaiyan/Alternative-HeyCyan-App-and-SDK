package com.fersaiyan.cyanbridge.shared.live

import kotlin.test.Test
import kotlin.test.assertEquals

/** The Live images choice shared with Android (AssistantPrefs.GeminiLive.imageDelaySeconds). */
class LiveVisionChoiceTest {
    @Test
    fun androidValuesMapToTheLiveVisionModes() {
        assertEquals(LiveVisionMode.OPENING, LiveVisionChoice.settings(0).mode)
        assertEquals(LiveVisionMode.EVERY_TURN, LiveVisionChoice.settings(2).mode)
        // No glasses video on iOS: Android's live video becomes a photo every 30 s.
        assertEquals(LiveVisionMode.INTERVAL, LiveVisionChoice.settings(3).mode)
        assertEquals(30_000L, LiveVisionChoice.settings(3).effectiveIntervalMs)
    }

    @Test
    fun olderDelaysMeanEveryTurnAndUnknownValuesTheDefault() {
        listOf(5, 10, 15).forEach { assertEquals(LiveVisionChoice.EVERY_TURN, LiveVisionChoice.normalize(it)) }
        assertEquals(LiveVisionChoice.ONLY_FIRST, LiveVisionChoice.normalize(7))
        assertEquals(LiveVisionChoice.ONLY_FIRST, LiveVisionChoice.normalize(-1))
    }
}
