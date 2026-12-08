package com.fersaiyan.cyanbridge.shared.media

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The hotspot media list asks for AQC's vf_list.txt first, then HeyCyan's media.config (Android 2.6.0). */
class GlassesMediaListingTest {
    private val vfList = "http://192.168.31.1:80/storage/sd0/C/DCIM/1/vf_list.txt"
    private val mediaConfig = "http://192.168.31.1/files/media.config"

    /** A fake hotspot server: answers by URL; the clock moves only when the listing pauses. */
    private class FakeServer(private val answers: (url: String, call: Int) -> GlassesHttpAnswer) {
        val requests = mutableListOf<String>()
        var clock = 0L

        suspend fun fetch(url: String): GlassesHttpAnswer {
            requests += url
            return answers(url, requests.size)
        }

        suspend fun list(ip: String, timeoutMs: Long = GlassesMediaListing.TIMEOUT_MS): List<GlassesMediaEntry> =
            GlassesMediaListing.list(ip, ::fetch, timeoutMs = timeoutMs, now = { clock }, pause = { clock += it })
    }

    @Test
    fun aqcFirmwareListsItsFilesByLastPathSegment() = runTest {
        val body = """{"file_list":[
            {"f":"storage/sd0/C/DCIM/1/IMG 0001.JPG","s":1},
            {"f":"/storage/sd0/C/DCIM/1/VID0002.mov"},
            {"f":"storage/sd0/C/DCIM/1/REC0003.m4a"},
            {"f":"storage/sd0/C/DCIM/1/thumbs.db"},
            {"f":"storage/sd0/C/DCIM/2/VID0002.mov"}
        ]}"""
        val server = FakeServer { url, _ -> if (url == vfList) GlassesHttpAnswer(200, body) else GlassesHttpAnswer(500) }

        assertEquals(
            listOf(
                GlassesMediaEntry("IMG 0001.JPG", "http://192.168.31.1:80/storage/sd0/C/DCIM/1/IMG%200001.JPG"),
                GlassesMediaEntry("VID0002.mov", "http://192.168.31.1:80/storage/sd0/C/DCIM/1/VID0002.mov"),
                GlassesMediaEntry("REC0003.m4a", "http://192.168.31.1:80/storage/sd0/C/DCIM/1/REC0003.m4a"),
            ),
            server.list("http://192.168.31.1:80/"),
        )
        assertEquals(listOf(vfList), server.requests, "media.config is not asked once vf_list.txt answered")
    }

    @Test
    fun heyCyanFirmwareFallsBackToMediaConfig() = runTest {
        val server = FakeServer { url, _ ->
            when (url) {
                vfList -> GlassesHttpAnswer(404)
                mediaConfig -> GlassesHttpAnswer(200, "20260127095159018.jpg\n20260127095201004.mp4\nnotes.txt\n")
                else -> GlassesHttpAnswer(-1, error = "unexpected $url")
            }
        }

        assertEquals(
            listOf(
                GlassesMediaEntry("20260127095159018.jpg", "http://192.168.31.1/files/20260127095159018.jpg"),
                GlassesMediaEntry("20260127095201004.mp4", "http://192.168.31.1/files/20260127095201004.mp4"),
            ),
            server.list("192.168.31.1"),
        )
        assertEquals(listOf(vfList, mediaConfig), server.requests)
    }

    @Test
    fun aServerStillStartingIsAskedAgainEveryTwoSeconds() = runTest {
        val server = FakeServer { url, call ->
            when {
                call <= 2 -> GlassesHttpAnswer(-1, error = "Could not connect to the server.")
                url == vfList -> GlassesHttpAnswer(200, """{"file_list":[]}""")
                else -> GlassesHttpAnswer(500)
            }
        }

        assertEquals(emptyList<GlassesMediaEntry>(), server.list("192.168.31.1"))
        assertEquals(listOf(vfList, vfList, vfList), server.requests, "no media.config while nothing answers")
        assertEquals(4_000L, server.clock)
    }

    @Test
    fun noListWithinThirtySecondsIsAReadableError() = runTest {
        val server = FakeServer { url, _ -> if (url == vfList) GlassesHttpAnswer(404) else GlassesHttpAnswer(500) }

        val error = assertFailsWith<IllegalStateException> { server.list("192.168.31.1") }
        assertTrue(error.message!!.contains("vf_list.txt HTTP 404, media.config HTTP 500"), error.message)
        assertTrue(server.clock <= GlassesMediaListing.TIMEOUT_MS)
        assertEquals(16, server.requests.count { it == vfList }, "every 2 s from 0 to 30 s")
    }

    @Test
    fun anUnreadableAqcListFailsAtOnce() = runTest {
        val server = FakeServer { _, _ -> GlassesHttpAnswer(200, "<html>busy</html>") }

        assertFailsWith<IllegalStateException> { server.list("192.168.31.1") }
        assertEquals(1, server.requests.size)
    }

    @Test
    fun unsafeOrUnknownNamesAreDropped() {
        val entries = GlassesMediaListing.fromAqcPaths(
            "192.168.31.1",
            listOf("storage/sd0/C/DCIM/1/..", "storage/a\\b.jpg", "storage/x..jpg", "storage/dir/", "a#1.heic"),
        )
        assertEquals(listOf(GlassesMediaEntry("a#1.heic", "http://192.168.31.1:80/a%231.heic")), entries)
    }

    @Test
    fun hostAcceptsAnAddressOrAUrl() {
        assertEquals("192.168.31.1", GlassesMediaListing.host(" http://192.168.31.1:80/files/ "))
        assertEquals("192.168.4.1", GlassesMediaListing.host("192.168.4.1"))
        assertEquals("192.168.4.1:8080", GlassesMediaListing.host("https://192.168.4.1:8080"))
    }

    @Test
    fun theNewMediaTypesHaveTheirMimeTypes() {
        assertEquals("image/heic", GlassesMediaTypes.mimeType("a.HEIC"))
        assertEquals("video/quicktime", GlassesMediaTypes.mimeType("a.mov"))
        assertEquals("video/x-m4v", GlassesMediaTypes.mimeType("a.m4v"))
        assertEquals("audio/ogg", GlassesMediaTypes.mimeType("a.opus"))
        assertEquals("audio/mpeg", GlassesMediaTypes.mimeType("a.mp3"))
        assertEquals("audio/aac", GlassesMediaTypes.mimeType("a.aac"))
        assertEquals("audio/mp4", GlassesMediaTypes.mimeType("a.m4a"))
        assertEquals("audio/wav", GlassesMediaTypes.mimeType("a.wav"))
        assertEquals("application/octet-stream", GlassesMediaTypes.mimeType("a.txt"))
        assertTrue(GlassesMediaTypes.isImage("x.heic") && GlassesMediaTypes.isVideo("x.M4V") && GlassesMediaTypes.isAudio("x.ogg"))
        assertEquals("20260127095300000.heic", GlassesMediaList.newestImage(listOf("20260127095159018.jpg", "20260127095300000.heic")))
    }
}
