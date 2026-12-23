package com.fersaiyan.cyanbridge.shared.devices.mentra

import com.fersaiyan.cyanbridge.shared.glasses.GlassesHttpReply
import com.fersaiyan.cyanbridge.shared.glasses.MediaSyncTally
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** The phone's side of a gallery download. */
interface MentraGalleryStore {
    /** Names (lower case) and sizes of what the phone has, see [MentraGallerySyncPlanner.plan]. */
    suspend fun phoneGallery(): Map<String, Long?>

    /** Downloads [url] to a temporary place, or throws. Returns the bytes received. */
    suspend fun download(file: MentraPlannedFile, url: String): Long

    /** Keeps the downloaded file for good, or throws. */
    suspend fun keep(file: MentraPlannedFile, receivedBytes: Long)
}

/** [unsupported]: files in a format the phone gallery cannot store; [skipped]: files that could not be copied. */
class MentraImportResult(val listed: Int, val copied: Int, val skipped: List<String>, val unsupported: Int, val stoppedBy: String?)

/**
 * Copies the Mentra Live gallery over the glasses' open hotspot (Android: MentraGallerySync, over a network-bound
 * client). Only complete files are kept; nothing is deleted on the glasses.
 */
class MentraGalleryImporter(
    private val base: String,
    private val store: MentraGalleryStore,
    private val get: suspend (url: String) -> GlassesHttpReply?,
) {
    /** Throws when the gallery cannot be listed. */
    suspend fun run(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): MentraImportResult {
        val (protocol, items) = list()
        val plan = MentraGallerySyncPlanner.plan(items, store.phoneGallery())
        PlatformLogger.i(
            TAG,
            "Gallery $protocol: ${items.size} listed, ${plan.downloads.size} new, ${plan.alreadyOnPhone.size} already here, " +
                "${plan.unsupported.size} unsupported",
        )
        val tally = MediaSyncTally()
        var stoppedBy: String? = null
        onProgress(0, plan.downloads.size)
        for ((index, file) in plan.downloads.withIndex()) {
            val error = copy(file)
            if (error == null) {
                tally.imported()
            } else {
                val goOn = tally.skip(file.localName) && get(MentraGalleryApi.statusUrl(base)) != null
                PlatformLogger.w(TAG, "Leaving out ${file.item.remoteFile} (${if (goOn) "going on" else "stopping"}): $error")
                if (!goOn) {
                    stoppedBy = error
                    break
                }
            }
            onProgress(index + 1, plan.downloads.size)
        }
        return MentraImportResult(items.size, tally.imported, tally.skipped, plan.unsupported.size, stoppedBy)
    }

    private suspend fun copy(file: MentraPlannedFile): String? {
        var error = ""
        repeat(DOWNLOAD_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(SETTLE_AFTER_FAILURE_MS)
            try {
                val received = store.download(file, MentraGalleryApi.downloadUrl(base, file.item.remoteFile))
                check(MentraGallerySyncPlanner.isCompleteDownload(file.item.sizeBytes, received)) {
                    "incomplete: $received of ${file.item.sizeBytes} bytes"
                }
                store.keep(file, received)
                return null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "download failed"
            }
        }
        return error
    }

    /** v3 manifest when the firmware offers it, else `/api/sync`, else `/api/gallery`. */
    private suspend fun list(): Pair<MentraGalleryProtocol, List<MentraGalleryItem>> {
        // A failed probe must not break older firmware (MentraOS does the same).
        val capabilities = get(MentraGalleryApi.capabilitiesUrl(base))?.takeIf { it.isSuccessful }
            ?.let { runCatching { MentraGalleryParser.capabilities(it.body) }.getOrNull() }
        if (capabilities != null) {
            val items = mutableListOf<MentraGalleryItem>()
            var cursor: String? = null
            var pages = 0
            do {
                val page = MentraGalleryParser.manifestPage(
                    fetch(MentraGalleryApi.manifestUrl(base, capabilities.maxManifestPageSize, cursor))
                        ?: error("The glasses gallery manifest is missing"),
                )
                items += page.items
                cursor = page.nextCursor
                pages++
            } while (cursor != null && pages < MAX_MANIFEST_PAGES)
            return MentraGalleryProtocol.V3_MANIFEST to items
        }
        val listing = fetch(MentraGalleryApi.syncUrl(base, CLIENT_ID))
            ?: fetch(MentraGalleryApi.galleryUrl(base))
            ?: error("The glasses offer no gallery listing")
        return MentraGalleryParser.listing(listing)
    }

    /** The body, or null when this firmware has no such page. */
    private suspend fun fetch(url: String): String? {
        val reply = get(url) ?: get(url) ?: error("The glasses gallery server did not answer")
        if (reply.status == 404) return null
        check(reply.isSuccessful) { "HTTP ${reply.status} from the glasses gallery server" }
        return reply.body
    }

    private companion object {
        const val TAG = "MentraGallery"
        const val CLIENT_ID = "cyanbridge"
        const val MAX_MANIFEST_PAGES = 50
        const val DOWNLOAD_ATTEMPTS = 2
        const val SETTLE_AFTER_FAILURE_MS = 1_500L
    }
}
