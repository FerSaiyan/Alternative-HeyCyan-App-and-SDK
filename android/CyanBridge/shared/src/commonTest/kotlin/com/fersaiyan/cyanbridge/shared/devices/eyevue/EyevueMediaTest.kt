package com.fersaiyan.cyanbridge.shared.devices.eyevue

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class EyevueMediaTest {
    private val hotspot = EyevueMediaProfile.fromProject("S3").onHotspot()

    // 2026-12-22 15:30:10 as a packed FAT date and time.
    private val timecode = ((46L shl 25) or (12L shl 21) or (22L shl 16)) or ((15L shl 11) or (30L shl 5) or 5L)

    private fun file(name: String, size: Long, time: Long = timecode) =
        "<File>\n<NAME>$name</NAME><FPATH>A:\\DCIM\\100HUNTI\\$name</FPATH><SIZE>$size</SIZE><TIMECODE>$time</TIMECODE>" +
            "<TIME>2026/12/22 15:30:10</TIME><ATTR>32</ATTR></File>"

    private fun list(vararg files: String) =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n<LIST>\n<ALLFile>${files.joinToString("\n")}</ALLFile>\n</LIST>\n"

    @Test
    fun iphoneUsesTheGlassesOwnHotspotForEveryModel() {
        assertEquals("http://192.168.1.254/?custom=1&cmd=3015", hotspot.manifestUrl)
        assertEquals("rtsp://192.168.1.254/xxx.mov", hotspot.liveStreamUrl)
        assertFalse(hotspot.isTSeries)
        assertEquals("http://192.168.169.1/app/getfilelist", EyevueMediaProfile.fromProject("T01").onHotspot().manifestUrl)
        assertEquals("192.168.49.207", EyevueMediaProfile.fromProject("S3").baseIp)
    }

    @Test
    fun readsTheXmlListAndBuildsTheVendorAddresses() {
        val manifest = hotspot.parseManifest(list(file("IMAG0001.JPG", 345_678), file("A:\\DCIM\\100HUNTI\\MOV 2.MP4", 9), file("x.txt", 1)))
        assertEquals(listOf("IMAG0001.JPG", "MOV 2.MP4"), manifest.items.map { it.fileName })
        assertEquals(listOf("x.txt"), manifest.notListed)
        assertEquals("http://192.168.1.254/DCIM/100HUNTI/IMAG0001.JPG", hotspot.mediaUrl(manifest.items[0]))
        assertEquals("http://192.168.1.254/DCIM/100HUNTI/MOV%202.MP4", hotspot.mediaUrl(manifest.items[1]))
        assertEquals("20261222153010_IMAG0001_345678.JPG", manifest.items[0].localFileName())
        assertEquals(0, hotspot.parseManifest(list()).items.size)
    }

    @Test
    fun readsTheJsonListOfTheTSeries() {
        val profile = EyevueMediaProfile.fromProject("T01")
        val item = profile.parseManifest(
            """{"result":0,"info":[{"folder":"loop","files":[{"name":"/mnt/DCIM/a.jpg","size":12,"createtimestr":"20260102030405"}]}]}""",
        ).items.single()
        assertEquals(12L, item.sizeBytes)
        assertEquals("http://192.168.169.1/mnt/DCIM/a.jpg", profile.mediaUrl(item))
        assertEquals("20260102030405", item.captureStamp())
    }

    /** A cut list would hide files, and hidden files would be lost when the glasses clear their storage. */
    @Test
    fun aCutListIsAnError() {
        val whole = list(file("IMAG0001.JPG", 1), file("IMAG0002.JPG", 2))
        assertFailsWith<IllegalStateException> { hotspot.parseManifest(whole.substringBefore("</ALLFile>")) }
        assertFailsWith<IllegalStateException> { hotspot.parseManifest(whole.substringBefore("<TIMECODE>")) }
        assertFailsWith<IllegalStateException> { hotspot.parseManifest("") }
    }

    private class FakeGlasses(val lists: List<String>, val files: Map<String, Long>) : EyevueMediaStore {
        val stored = mutableMapOf<String, Long>()
        val names = mutableListOf<String>()
        val asked = mutableListOf<String>()
        private var reads = 0

        fun list(): String = lists[minOf(reads++, lists.lastIndex)]

        override suspend fun has(identity: String) = identity in stored

        override suspend fun download(item: EyevueMediaItem, url: String): Long {
            asked += item.fileName
            return files[item.fileName] ?: throw IllegalStateException("HTTP 404")
        }

        override suspend fun keep(item: EyevueMediaItem, receivedBytes: Long) {
            stored[checkNotNull(item.identity)] = receivedBytes
            names += item.localFileName()
        }
    }

    private suspend fun FakeGlasses.sync() = EyevueMediaImporter(hotspot, this, { list() }).run()

    private val clear = EyevueProtocol.buildFinishTransferAndClearPacket()
    private val keep = EyevueProtocol.buildFinishTransferPacket()

    @Test
    fun clearsOnlyAfterEveryFileIsStored() = runTest {
        val glasses = FakeGlasses(listOf(list(file("IMAG0001.JPG", 10), file("IMAG0002.MP4", 20))), mapOf("IMAG0001.JPG" to 10L, "IMAG0002.MP4" to 20L))
        val result = glasses.sync()
        assertEquals(2, result.copied)
        assertContentEquals(clear, result.finishPacket())

        // Everything is on the phone already: nothing is downloaded again.
        glasses.asked.clear()
        assertEquals(0, glasses.sync().copied)
        assertEquals(emptyList(), glasses.asked)
    }

    @Test
    fun aBadOrShortFileIsLeftOutAndKeepsEverythingOnTheGlasses() = runTest {
        val names = listOf(file("IMAG0001.JPG", 10), file("IMAG0002.JPG", 20), file("IMAG0003.JPG", 30), file("IMAG0004.JPG", 40))
        val glasses = FakeGlasses(listOf(list(*names.toTypedArray())), mapOf("IMAG0001.JPG" to 10L, "IMAG0003.JPG" to 29L, "IMAG0004.JPG" to 40L))
        val result = glasses.sync()
        assertEquals(listOf("IMAG0002.JPG", "IMAG0003.JPG"), result.skipped)
        assertEquals(2, result.copied)
        assertEquals(null, result.stoppedBy)
        assertContentEquals(keep, result.finishPacket())
    }

    /** The numbering starts again after the glasses were emptied: the same name is then another photo. */
    @Test
    fun aReusedNameIsANewFile() = runTest {
        val first = FakeGlasses(listOf(list(file("IMAG0001.JPG", 10))), mapOf("IMAG0001.JPG" to 10L))
        first.sync()
        val second = FakeGlasses(listOf(list(file("IMAG0001.JPG", 12, timecode + 1))), mapOf("IMAG0001.JPG" to 12L))
        second.stored += first.stored
        assertEquals(1, second.sync().copied)
        assertEquals(2, second.stored.size)
        assertNotEquals(first.names.single(), second.names.single())
    }

    @Test
    fun aFileThatAppearsDuringTheSyncOrOfAnotherTypeKeepsTheStorage() = runTest {
        val photo = file("IMAG0001.JPG", 10)
        val files = mapOf("IMAG0001.JPG" to 10L)
        assertContentEquals(keep, FakeGlasses(listOf(list(photo), list(photo, file("IMAG0002.JPG", 5))), files).sync().finishPacket())
        assertContentEquals(keep, FakeGlasses(listOf(list(photo, file("IMAG0009.MOV", 5))), files).sync().finishPacket())
        assertContentEquals(keep, FakeGlasses(listOf(list(photo, file("IMAG0001.JPG", 11))), files).sync().finishPacket())
        assertContentEquals(keep, FakeGlasses(listOf(list()), files).sync().finishPacket())
    }

    @Test
    fun stopsWhenTheGlassesStopWorking() = runTest {
        val names = (1..6).map { file("IMAG000$it.JPG", 10) }
        val result = FakeGlasses(listOf(list(*names.toTypedArray())), emptyMap()).sync()
        assertEquals(3, result.skipped.size)
        assertTrue(result.stoppedBy != null)
        assertContentEquals(keep, result.finishPacket())
    }
}
