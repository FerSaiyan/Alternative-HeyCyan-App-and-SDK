package com.fersaiyan.cyanbridge.shared.devices.tunebuds

import com.fersaiyan.cyanbridge.shared.glasses.GlassesHttpReply
import com.fersaiyan.cyanbridge.shared.glasses.MediaSyncTally
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** The phone's side of a media sync. */
interface TuneBudsMediaStore {
    /** A file with this name was copied before and is still on the phone. */
    suspend fun has(item: TuneBudsMediaItem): Boolean

    /** Downloads [url] to a temporary place, or throws. Returns the bytes received. */
    suspend fun download(item: TuneBudsMediaItem, url: String): Long

    /** Keeps the downloaded file for good, or throws. False when it is the same as one copied before. */
    suspend fun keep(item: TuneBudsMediaItem, receivedBytes: Long): Boolean
}

/** [skipped]: files left out; [stoppedBy]: why it ended before the last file, or null. */
class TuneBudsImportResult(val total: Int, val copied: Int, val skipped: List<String>, val stoppedBy: String?)

/**
 * Copies the glasses' media over the open hotspot, one file after the other, leaving out files that cannot be read.
 * Nothing is ever deleted on the glasses.
 */
class TuneBudsMediaImporter(
    private val baseUrl: String,
    private val store: TuneBudsMediaStore,
    private val get: suspend (url: String) -> GlassesHttpReply?,
    /** Why the glasses' Wi-Fi is gone, or null while it is up. */
    private val linkProblem: () -> String? = { null },
    /** The glasses said that they hold no files: a missing list is then no error. */
    private val reportsNoFiles: Boolean = false,
) {
    /** Throws when the list cannot be read. */
    suspend fun run(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): TuneBudsImportResult {
        val items = manifest()
        val tally = MediaSyncTally()
        var copied = 0
        var stoppedBy: String? = null
        onProgress(0, items.size)
        for ((index, item) in items.withIndex()) {
            if (!item.hasUniqueName || !store.has(item)) {
                val (isNew, error) = copy(item)
                if (error == null) {
                    tally.imported()
                    if (isNew) copied++
                } else {
                    val goOn = tally.skip(item.fileName) && linkProblem() == null && get(TuneBudsMedia.manifestUrl(baseUrl)) != null
                    PlatformLogger.w(TAG, "Leaving out ${item.fileName} (${if (goOn) "going on" else "stopping"}): $error")
                    if (!goOn) {
                        stoppedBy = linkProblem() ?: error
                        break
                    }
                }
            }
            onProgress(index + 1, items.size)
        }
        return TuneBudsImportResult(items.size, copied, tally.skipped, stoppedBy)
    }

    /** Whether [item] is new on the phone, and why it could not be copied, or null. */
    private suspend fun copy(item: TuneBudsMediaItem): Pair<Boolean, String?> {
        var error = ""
        repeat(DOWNLOAD_ATTEMPTS) { attempt ->
            linkProblem()?.let { return false to it }
            if (attempt > 0) delay(SETTLE_AFTER_FAILURE_MS)
            try {
                val received = store.download(item, TuneBudsMedia.mediaUrl(baseUrl, item.remoteName))
                check(received > 0L) { "empty file" }
                val isNew = store.keep(item, received)
                PlatformLogger.i(TAG, "Copied ${item.fileName}: $received bytes" + if (isNew) "" else " (already here)")
                return isNew to null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "download failed"
                PlatformLogger.w(TAG, "Copying ${item.fileName} failed (try ${attempt + 1} of $DOWNLOAD_ATTEMPTS): $error")
            }
        }
        return false to error
    }

    private suspend fun manifest(): List<TuneBudsMediaItem> {
        var problem = "no answer"
        repeat(LIST_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(SETTLE_AFTER_FAILURE_MS)
            val answer = get(TuneBudsMedia.manifestUrl(baseUrl)) ?: return@repeat
            if (answer.isSuccessful) return TuneBudsMedia.parseManifest(answer.body)
            problem = "HTTP ${answer.status}"
        }
        if (reportsNoFiles && problem != "no answer") return emptyList()
        throw IllegalStateException("The glasses did not send their media list ($problem)")
    }

    companion object {
        private const val TAG = "TuneBudsMedia"
        const val DOWNLOAD_ATTEMPTS = 2
        const val LIST_ATTEMPTS = 3
        const val SETTLE_AFTER_FAILURE_MS = 1_500L
    }
}
