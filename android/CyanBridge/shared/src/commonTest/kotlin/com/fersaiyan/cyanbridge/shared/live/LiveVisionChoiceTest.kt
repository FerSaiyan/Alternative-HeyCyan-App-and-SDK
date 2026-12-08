package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Live images choice shared with Android 2.6.0 (AssistantPrefs.GeminiLive.imageDelaySeconds, GeminiLiveVisionPreferences). */
class LiveVisionChoiceTest {
    @Test
    fun androidValuesMapToTheLiveVisionModes() {
        assertEquals(LiveVisionMode.EVERY_TURN, LiveVisionChoice.settings(2).mode)
        // No glasses video on iOS: Android's live video becomes a photo every 30 s.
        assertEquals(LiveVisionMode.INTERVAL, LiveVisionChoice.settings(3).mode)
        assertEquals(30_000L, LiveVisionChoice.settings(3).effectiveIntervalMs)
        // "Only the first image" is retired: a stored 0 is never the opening-photo-only mode again.
        assertEquals(LiveVisionMode.INTERVAL, LiveVisionChoice.settings(0).mode)
        assertEquals(listOf(LiveVisionChoice.EVERY_TURN, LiveVisionChoice.VIDEO), LiveVisionChoice.OPTIONS)
    }

    @Test
    fun theDefaultFollowsTheGlassesUntilTheUserChooses() {
        // GeminiLiveInputRouteTest: "EyeVue defaults to live video only until the user chooses".
        assertEquals(LiveVisionChoice.VIDEO, LiveVisionChoice.resolve(null, DeviceClass.EYEVUE))
        assertEquals(LiveVisionChoice.EVERY_TURN, LiveVisionChoice.resolve(null, DeviceClass.HEY_CYAN))
        assertEquals(LiveVisionChoice.VIDEO, LiveVisionChoice.resolve(0, DeviceClass.EYEVUE))
        assertEquals(LiveVisionChoice.EVERY_TURN, LiveVisionChoice.resolve(0, DeviceClass.HEY_CYAN))
        assertEquals(LiveVisionChoice.EVERY_TURN, LiveVisionChoice.resolve(10, DeviceClass.EYEVUE))
        assertEquals(LiveVisionChoice.VIDEO, LiveVisionChoice.resolve(3, DeviceClass.HEY_CYAN))
        assertEquals(LiveVisionChoice.VIDEO, LiveVisionChoice.resolve(42, DeviceClass.TUNEBUDS))
        assertEquals(LiveVisionChoice.EVERY_TURN, LiveVisionChoice.defaultMode(DeviceClass.HEY_CYAN))
        assertEquals(LiveVisionChoice.VIDEO, LiveVisionChoice.defaultMode(DeviceClass.MEMOMIND))
    }

    @Test
    fun olderDelaysMeanEveryTurnAndUnknownValuesLiveVideo() {
        listOf(5, 10, 15).forEach { assertEquals(LiveVisionChoice.EVERY_TURN, LiveVisionChoice.normalize(it)) }
        // Android setImageDelaySeconds: unsupported cadences and the retired only-first value become live video.
        assertEquals(LiveVisionChoice.VIDEO, LiveVisionChoice.normalize(7))
        assertEquals(LiveVisionChoice.VIDEO, LiveVisionChoice.normalize(0))
        assertEquals(LiveVisionChoice.VIDEO, LiveVisionChoice.normalize(-1))
        assertEquals(LiveVisionChoice.EVERY_TURN, LiveVisionChoice.normalize(2))
    }
}
