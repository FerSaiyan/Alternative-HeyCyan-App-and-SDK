package com.fersaiyan.cyanbridge.shared.devices.tunebuds

import com.fersaiyan.cyanbridge.shared.glasses.GlassesHttpReply
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TuneBudsMediaTest {
    @Test fun allVendorManifestFormsPreserveAudioPhotoAndExtensionlessVideoNames() {
        val names = listOf("20250102155119977.JPG", "video-123", "Audio/recording.opus")
        val json = "[\"${names.joinToString("\",\"")}\"]"
        for (body in listOf(names.joinToString("\r\n"), json, "{\"files\":$json}",
            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n$json")) {
            val items = TuneBudsMedia.parseManifest(body)
            assertEquals(names, items.map { it.remoteName })
            assertEquals(listOf(TuneBudsMediaType.PHOTO, TuneBudsMediaType.VIDEO, TuneBudsMediaType.AUDIO), items.map { it.type })
            assertEquals("video-123.mp4", items[1].fileName)
            assertEquals(listOf(true, false, false), items.map { it.hasUniqueName })
        }
        assertTrue(TuneBudsMedia.parseManifest("").isEmpty())
        assertTrue(TuneBudsMedia.parseManifest("../../secret.jpg\nnotes.txt").isEmpty())
    }

    @Test fun portFallbackPreservesExplicit80AndVendorPathPrefixOnRepeatedNormalization() {
        for ((source, expected) in listOf(
            "http://192.168.49.82/vendor/media" to "http://192.168.49.82:8080/vendor/media/",
            "http://10.230.84.141:80/files/" to "http://10.230.84.141:80/files/",
            "http://192.168.49.82:8090/custom/" to "http://192.168.49.82:8090/custom/")) {
            assertEquals(expected, TuneBudsMedia.normalizeBaseUrl(source))
            assertEquals(expected, TuneBudsMedia.normalizeBaseUrl(TuneBudsMedia.normalizeBaseUrl(source)))
        }
        for (bad in listOf("", "192.168.31.1", "ftp://10.0.0.2/files/", "http://user@10.0.0.2/files/", "http://10.0.0.2/#a")) {
            assertFailsWith<IllegalArgumentException> { TuneBudsMedia.normalizeBaseUrl(bad) }
        }
        assertEquals(
            "http://192.168.31.1:80/files/Audio/photo%201.JPG?key=1",
            TuneBudsMedia.mediaUrl("http://192.168.31.1:80/files/?key=1", "Audio/photo 1.JPG"),
        )
    }

    private class Store(val onPhone: Set<String> = emptySet(), val broken: Set<String> = emptySet(), val same: Set<String> = emptySet()) :
        TuneBudsMediaStore {
        val downloads = mutableListOf<String>()
        override suspend fun has(item: TuneBudsMediaItem) = item.fileName in onPhone
        override suspend fun download(item: TuneBudsMediaItem, url: String): Long {
            downloads += item.fileName
            check(item.fileName !in broken) { "cut off" }
            return 10L
        }
        override suspend fun keep(item: TuneBudsMediaItem, receivedBytes: Long) = item.fileName !in same
    }

    private fun importer(list: String, store: Store, linkProblem: () -> String? = { null }, status: Int = 200, noFiles: Boolean = false) =
        TuneBudsMediaImporter("http://192.168.31.1:80/files/", store, { GlassesHttpReply(status, list) }, linkProblem, noFiles)

    @Test fun badFilesAreLeftOutAndOnlyDatedNamesCountAsCopiedBefore() = runTest {
        val dated = "20250102155119977.JPG"
        val store = Store(onPhone = setOf(dated, "video-1.mp4"), broken = setOf("2.jpg"), same = setOf("video-1.mp4"))
        val result = importer("$dated\nvideo-1\n2.jpg\n3.jpg", store).run()
        // "video-1" may be a new video under an old name, so it is fetched and compared.
        assertEquals(listOf("video-1.mp4", "2.jpg", "2.jpg", "3.jpg"), store.downloads)
        assertEquals(listOf("2.jpg"), result.skipped)
        assertEquals(1, result.copied)
        assertEquals(null, result.stoppedBy)
    }

    @Test fun aClosedHotspotEndsTheSyncAtOnce() = runTest {
        var problem: String? = null
        val store = Store(broken = setOf("1.jpg"))
        val result = importer("1.jpg\n2.jpg", store, linkProblem = { problem.also { problem = "gone" } }).run()
        assertEquals(listOf("1.jpg"), store.downloads)
        assertEquals("gone", result.stoppedBy)
    }

    @Test fun aMissingListIsOnlyEmptyWhenTheGlassesSaySo() = runTest {
        assertFailsWith<IllegalStateException> { importer("", Store(), status = 404).run() }
        assertEquals(0, importer("", Store(), status = 404, noFiles = true).run().total)
        assertFalse(GlassesHttpReply(404, "").isSuccessful)
    }
}
