package com.fersaiyan.cyanbridge.shared.devices.eyevue

import com.fersaiyan.cyanbridge.shared.glasses.MediaSyncTally
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** The phone's side of a media sync. */
interface EyevueMediaStore {
    /** The file with this [EyevueMediaItem.identity] was copied before and is still on the phone. */
    suspend fun has(identity: String): Boolean

    /** Downloads [url] to a temporary place, or throws. Returns the bytes received. */
    suspend fun download(item: EyevueMediaItem, url: String): Long

    /** Keeps the downloaded file for good and lists it in the gallery, or throws. */
    suspend fun keep(item: EyevueMediaItem, receivedBytes: Long)
}

/** [skipped]: files left out; [stoppedBy]: why it ended before the last file, or null. */
class EyevueImportResult(
    val total: Int,
    val copied: Int,
    val skipped: List<String>,
    val stoppedBy: String?,
    /**
     * Every file the glasses have is on the phone, checked against a list read again at the end. Only then may they be
     * told to clear their storage.
     */
    val everythingStored: Boolean,
) {
    /**
     * How to end the transfer on the glasses. The vendor's "n files copied" variant is not used: it does not say which
     * ones, so after a skipped file it could cost that one.
     */
    fun finishPacket(): ByteArray =
        if (everythingStored) EyevueProtocol.buildFinishTransferAndClearPacket() else EyevueProtocol.buildFinishTransferPacket()
}

/** Copies the glasses' media over the open hotspot, one file after the other, leaving out files that cannot be read. */
class EyevueMediaImporter(
    private val profile: EyevueMediaProfile,
    private val store: EyevueMediaStore,
    /** The body of a successful GET, or null. */
    private val get: suspend (url: String) -> String?,
) {
    /** Throws when the list cannot be read. */
    suspend fun run(onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): EyevueImportResult {
        val items = manifest().items
        val tally = MediaSyncTally()
        val stored = mutableSetOf<String>()
        var copied = 0
        var stoppedBy: String? = null
        onProgress(0, items.size)
        for ((index, item) in items.withIndex()) {
            val identity = item.identity
            if (identity != null && store.has(identity)) {
                stored += identity
            } else {
                val error = copy(item)
                if (error == null) {
                    copied++
                    tally.imported()
                    if (identity != null) stored += identity
                } else {
                    val goOn = tally.skip(item.fileName) && get(profile.manifestUrl) != null
                    PlatformLogger.w(TAG, "Leaving out ${item.fileName} (${if (goOn) "going on" else "stopping"}): $error")
                    if (!goOn) {
                        stoppedBy = error
                        break
                    }
                }
            }
            onProgress(index + 1, items.size)
        }
        val complete = stoppedBy == null && tally.skipped.isEmpty() && items.isNotEmpty() && allStored(stored)
        return EyevueImportResult(items.size, copied, tally.skipped, stoppedBy, complete)
    }

    /** Null when [item] is on the phone, else why not. */
    private suspend fun copy(item: EyevueMediaItem): String? {
        var error = ""
        repeat(DOWNLOAD_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(SETTLE_AFTER_FAILURE_MS)
            try {
                val received = store.download(item, profile.mediaUrl(item))
                check(received > 0L) { "empty file" }
                if (!profile.isTSeries && item.sizeBytes > 0L) {
                    check(received == item.sizeBytes) { "incomplete: $received of ${item.sizeBytes} bytes" }
                }
                store.keep(item, received)
                PlatformLogger.i(TAG, "Copied ${item.fileName}: $received bytes")
                return null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "download failed"
                PlatformLogger.w(TAG, "Copying ${item.fileName} failed (try ${attempt + 1} of $DOWNLOAD_ATTEMPTS): $error")
            }
        }
        return error
    }

    private suspend fun allStored(stored: Set<String>): Boolean {
        // Models whose list does not state exact sizes cannot prove that a file is complete.
        if (profile.isTSeries) return false
        val now = try {
            manifest()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            PlatformLogger.w(TAG, "The media list could not be read again: ${failure.message}")
            return false
        }
        val missing = now.items.count { it.sizeBytes <= 0L || it.identity !in stored }
        if (missing > 0 || now.notListed.isNotEmpty()) {
            PlatformLogger.i(TAG, "The glasses keep their files: $missing not copied, ${now.notListed.size} of another type")
        }
        return missing == 0 && now.notListed.isEmpty()
    }

    private suspend fun manifest(): EyevueManifest {
        var error: Exception? = null
        repeat(LIST_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(SETTLE_AFTER_FAILURE_MS)
            val body = get(profile.manifestUrl) ?: return@repeat
            try {
                return profile.parseManifest(body)
            } catch (failure: Exception) {
                error = failure
            }
        }
        throw error ?: IllegalStateException("The glasses did not send their media list")
    }

    companion object {
        private const val TAG = "EyevueMedia"
        const val DOWNLOAD_ATTEMPTS = 2
        const val LIST_ATTEMPTS = 3
        const val SETTLE_AFTER_FAILURE_MS = 1_500L
    }
}
