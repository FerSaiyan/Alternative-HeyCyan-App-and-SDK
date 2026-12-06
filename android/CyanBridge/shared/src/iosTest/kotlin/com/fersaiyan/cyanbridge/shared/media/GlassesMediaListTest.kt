package com.fersaiyan.cyanbridge.shared.media

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The camera button's question downloads only the newest photo listed in media.config. */
class GlassesMediaListTest {
    @Test
    fun parseKeepsSafeDistinctNamesInListOrder() {
        val config = "  20260127095159018.jpg \r\n\n../secret.jpg\nsub/dir.jpg\n..\n20260127095159018.jpg\n20260127095201004.mp4\r\n"

        assertEquals(listOf("20260127095159018.jpg", "20260127095201004.mp4"), GlassesMediaList.parse(config))
    }

    @Test
    fun newestImageIsTheLatestCaptureTimeWhateverTheListOrder() {
        val files = listOf("20260127095201004.jpg", "20260127095159018.jpg", "20260127095200999.jpg")

        assertEquals("20260127095201004.jpg", GlassesMediaList.newestImage(files))
    }

    @Test
    fun newerVideosAndRecordingsAreNotThePhoto() {
        val files = listOf("20260127095159018.jpg", "20260127100000000.mp4", "20260127100001000.opus")

        assertEquals("20260127095159018.jpg", GlassesMediaList.newestImage(files))
    }

    @Test
    fun uppercaseExtensionsAreImagesToo() {
        val files = listOf("20260127095159018.jpg", "20260127095300000.JPG", "20260127095200000.jpeg")

        assertEquals("20260127095300000.JPG", GlassesMediaList.newestImage(files))
    }

    @Test
    fun millisecondDigitsBreakTiesWithinTheSameSecond() {
        assertEquals(
            "20260127095159020.jpg",
            GlassesMediaList.newestImage(listOf("20260127095159020.jpg", "20260127095159018.jpg")),
        )
        assertEquals(
            "20260127095159001.jpg",
            GlassesMediaList.newestImage(listOf("20260127095159.jpg", "20260127095159001.jpg")),
        )
    }

    @Test
    fun timestampedNamesBeatUndatedOnesAndUndatedFallBackToTheGreaterName() {
        assertEquals(
            "20260127095159018.jpg",
            GlassesMediaList.newestImage(listOf("zzz.jpg", "20260127095159018.jpg", "IMG_9999.jpg")),
        )
        assertEquals("IMG_0010.jpg", GlassesMediaList.newestImage(listOf("IMG_0002.jpg", "IMG_0010.jpg")))
    }

    @Test
    fun noPhotoMeansNoNewestImage() {
        assertNull(GlassesMediaList.newestImage(emptyList()))
        assertNull(GlassesMediaList.newestImage(listOf("20260127095159018.mp4", "20260127095201004.opus")))
    }

    @Test
    fun newestImageFromARealisticMediaConfig() {
        val config = """
            20260127095159018.jpg
            20260127095203511.mp4
            20260127095210007.opus
            20260127101544120.jpg
            20260127101502999.jpg
        """.trimIndent()

        assertEquals("20260127101544120.jpg", GlassesMediaList.newestImage(GlassesMediaList.parse(config)))
    }

    @Test
    fun captureTimeKeyReadsTheLeadingTimestamp() {
        assertEquals(20260127095159L * 1_000L + 18L, GlassesMediaList.captureTimeKey("20260127095159018.jpg"))
        assertEquals(20260127095159L * 1_000L, GlassesMediaList.captureTimeKey("20260127095159.jpg"))
        assertEquals(20260127095159L * 1_000L + 1L, GlassesMediaList.captureTimeKey("2026012709515901_a.jpg"))
        assertNull(GlassesMediaList.captureTimeKey("2026012709515.jpg"))
        assertNull(GlassesMediaList.captureTimeKey("IMG_20260127095159018.jpg"))
    }
}
