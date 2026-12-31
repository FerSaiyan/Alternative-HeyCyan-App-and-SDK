package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MoyoungMediaListTest {
    @Test
    fun namesBecomeUrlsUnderTheReportedAddress() {
        val files = MoyoungMediaList.parse("http://192.168.1.1/files/", "IMG_20261222_101500.jpg\r\n\n/video/a b.mp4\nIMG_20261222_101500.jpg\n")
        assertEquals(
            listOf(
                MoyoungMediaFile("IMG_20261222_101500.jpg", "http://192.168.1.1/files/IMG_20261222_101500.jpg"),
                MoyoungMediaFile("a b.mp4", "http://192.168.1.1/files/video/a%20b.mp4", "video/a b.mp4"),
            ),
            files,
        )
        assertTrue(files[0].isUniquelyNamed)
        assertFalse(files[1].isUniquelyNamed)
        assertEquals("http://192.168.1.1/files//IMG_20261222_101500.jpg", files[0].keepUrl)
        assertEquals("http://192.168.1.1/files//video/a%20b.mp4", files[1].keepUrl)
    }

    @Test
    fun bareSoundBecomesAWavFile() {
        assertTrue(MoyoungRawAudio.isRaw("20261222_101500.PCM"))
        assertFalse(MoyoungRawAudio.isRaw("20261222_101500.opus"))
        assertEquals("20261222_101500.wav", MoyoungRawAudio.wavName("20261222_101500.PCM"))
    }

    @Test
    fun pathsThatLeaveTheFolderAreIgnored() {
        assertEquals(emptyList(), MoyoungMediaList.parse("http://192.168.1.1", "../secret.jpg\na/../b.jpg\n..\nc\\d.jpg"))
    }
}
