package com.fersaiyan.cyanbridge.shared.devices.mentra

import com.fersaiyan.cyanbridge.shared.glasses.GlassesHttpReply
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MentraGalleryImporterTest {
    private val base = MentraGalleryApi.baseUrl("192.168.43.1")

    private class Store(val onPhone: Map<String, Long?> = emptyMap(), val received: Map<String, Long> = emptyMap()) : MentraGalleryStore {
        val downloads = mutableListOf<String>()
        val kept = mutableListOf<String>()
        override suspend fun phoneGallery() = onPhone
        override suspend fun download(file: MentraPlannedFile, url: String): Long {
            downloads += url.substringAfter("file=")
            return received[file.item.remoteFile] ?: file.item.sizeBytes
        }
        override suspend fun keep(file: MentraPlannedFile, receivedBytes: Long) { kept += file.localName }
    }

    private fun capture(id: String, name: String) =
        """{"capture_id":"$id","files":[{"name":"$id/$name","size":100,"role":"primary"}]}"""

    @Test
    fun allPagesAreReadAndOnlyCompleteNewFilesAreKept() = runTest {
        val pages = mapOf(
            MentraGalleryApi.statusUrl(base) to "{}",
            MentraGalleryApi.capabilitiesUrl(base) to """{"data":{"api_version":3,"max_manifest_page_size":2}}""",
            MentraGalleryApi.manifestUrl(base, 2, null) to
                """{"data":{"has_more":true,"next_cursor":"b","captures":[${capture("IMG_1", "base.jpg")},${capture("IMG_2", "base.jpg")}]}}""",
            MentraGalleryApi.manifestUrl(base, 2, "b") to
                """{"data":{"has_more":false,"captures":[${capture("VID_3", "video.mp4")},${capture("IMG_4", "base.heic")}]}}""",
        )
        val store = Store(onPhone = mapOf("mentralive_img_1.jpg" to 100L), received = mapOf("IMG_2/base.jpg" to 40L))
        val result = MentraGalleryImporter(base, store) { url -> GlassesHttpReply(if (url in pages) 200 else 404, pages[url].orEmpty()) }.run()
        assertEquals(listOf("IMG_2%2Fbase.jpg", "IMG_2%2Fbase.jpg", "VID_3%2Fvideo.mp4"), store.downloads)
        assertEquals(listOf("MentraLive_VID_3.mp4"), store.kept)
        assertEquals(listOf("MentraLive_IMG_2.jpg"), result.skipped)
        assertEquals(listOf(4, 1, 1), listOf(result.listed, result.copied, result.unsupported))
        assertEquals(null, result.stoppedBy)
    }

    @Test
    fun olderFirmwareIsListedByItsOwnPageAndASilentServerIsAnError() = runTest {
        val store = Store()
        val result = MentraGalleryImporter(base, store) { url ->
            if (url == MentraGalleryApi.galleryUrl(base)) GlassesHttpReply(200, """{"data":{"photos":[{"name":"a.jpg","size":9}]}}""")
            else GlassesHttpReply(404, "")
        }.run()
        assertEquals(1, result.copied)
        assertFailsWith<IllegalStateException> { MentraGalleryImporter(base, store) { null }.run() }
    }
}
