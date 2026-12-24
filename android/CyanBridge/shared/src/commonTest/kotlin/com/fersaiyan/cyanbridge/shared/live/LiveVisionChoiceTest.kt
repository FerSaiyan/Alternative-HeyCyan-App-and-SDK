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
    fun liveVideoIsTheDefaultUntilTheUserChooses() {
        listOf(null, 0, 3, 42).forEach { assertEquals(LiveVisionChoice.VIDEO, LiveVisionChoice.resolve(it)) }
        listOf(2, 10).forEach { assertEquals(LiveVisionChoice.EVERY_TURN, LiveVisionChoice.resolve(it)) }
    }

    @Test
    fun theIphoneOpensVideoByDefaultForHeyCyanAndEyevueOnly() {
        listOf(DeviceClass.HEY_CYAN, DeviceClass.EYEVUE).forEach { glasses ->
            assertEquals(true, LiveVisionChoice.opensVideo(null, glasses))
            assertEquals(false, LiveVisionChoice.opensVideo(LiveVisionChoice.EVERY_TURN, glasses))
            // No video (screen off, no mobile data, no Wi-Fi): a photo each turn, as on Android.
            assertEquals(LiveVisionMode.EVERY_TURN, LiveVisionChoice.photoSettings(LiveVisionChoice.VIDEO, glasses).mode)
        }
        assertEquals(false, LiveVisionChoice.opensVideo(null, DeviceClass.TUNEBUDS))
        assertEquals(true, LiveVisionChoice.opensVideo(LiveVisionChoice.VIDEO, DeviceClass.TUNEBUDS))
        assertEquals(LiveVisionMode.INTERVAL, LiveVisionChoice.photoSettings(LiveVisionChoice.VIDEO, DeviceClass.TUNEBUDS).mode)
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
