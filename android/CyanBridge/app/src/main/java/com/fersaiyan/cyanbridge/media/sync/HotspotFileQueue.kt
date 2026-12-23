package com.fersaiyan.cyanbridge.media.sync

import android.util.Log
import com.fersaiyan.cyanbridge.shared.glasses.MediaSyncTally
import java.io.File
import java.io.IOException
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request

/** Downloads the files the glasses listed, one after another, over a hotspot the phone already joined. */
internal class HotspotFileQueue(
    private val client: OkHttpClient,
    private val directory: File,
    /** The phone lost the glasses' hotspot: every further file would fail too. */
    private val linkLost: () -> Boolean,
    /** False when the phone is too full for this file; it is then not asked for and stays on the glasses. */
    private val hasRoom: (HotspotMediaFile) -> Boolean,
    private val onBytes: (HotspotMediaFile, Long, Long) -> Unit,
    /** Stores a downloaded file; false when it could not be stored. */
    private val onFile: suspend (HotspotMediaFile, File) -> Boolean,
    private val settleAfterFailureMs: Long = SETTLE_AFTER_FAILURE_MS,
    private val warn: (String, Throwable?) -> Unit = { message, error -> Log.w(HeyCyanHotspotSync.TAG, message, error) },
) {
    /**
     * A file that fails twice is left out and the rest goes on (see [MediaSyncTally]). Throws when the link is lost,
     * when the phone is almost full ([STAGE_PHONE_FULL]), when too many fail in a row, or when nothing at all could be downloaded.
     */
    suspend fun run(files: List<HotspotMediaFile>): MediaSyncTally {
        val tally = MediaSyncTally()
        for (file in files) {
            coroutineContext.ensureActive()
            stopIfLinkLost()
            if (!hasRoom(file)) throw HotspotSyncException(STAGE_PHONE_FULL, "The phone is almost full.")
            var problem: IOException? = null
            val local = try {
                download(file)
            } catch (error: IOException) {
                // The socket fails a moment before Android reports the lost network, and AQC glasses remount their
                // storage after a read error: wait before deciding, and before asking for the next file.
                delay(settleAfterFailureMs)
                stopIfLinkLost()
                problem = error
                null
            }
            if (local != null) {
                try {
                    if (onFile(file, local)) tally.imported() else problem = IOException("the phone could not store it")
                } finally {
                    local.delete()
                }
            }
            problem?.let { leaveOut(file, it, tally, files.size) }
        }
        return tally
    }

    private fun leaveOut(file: HotspotMediaFile, problem: IOException, tally: MediaSyncTally, listed: Int) {
        warn("Leaving out ${file.fileName}: ${problem.message}", null)
        val goOn = tally.skip(file.fileName)
        if (!goOn) {
            throw HotspotSyncException(
                "download_failed",
                "${MediaSyncTally.MAX_IN_A_ROW} files in a row could not be downloaded (last: ${file.fileName}, ${problem.message}).",
                problem,
            )
        }
        if (tally.skipped.size == listed) {
            throw HotspotSyncException("download_failed", "Could not download ${file.fileName}: ${problem.message}", problem)
        }
    }

    private fun stopIfLinkLost() {
        if (linkLost()) throw HotspotSyncException("connection_lost", "The glasses hotspot connection was lost.")
    }

    private suspend fun download(file: HotspotMediaFile): File {
        var lastError: IOException? = null
        repeat(DOWNLOAD_ATTEMPTS) { attempt ->
            coroutineContext.ensureActive()
            val target = File(directory, "${System.nanoTime()}_${file.fileName}")
            try {
                client.newCall(Request.Builder().url(file.url).build()).execute().use { response ->
                    if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                    val body = response.body ?: throw IOException("empty response")
                    val total = body.contentLength()
                    body.byteStream().use { input ->
                        target.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var copied = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                copied += read
                                onBytes(file, copied, total)
                            }
                        }
                    }
                }
                return target
            } catch (error: IOException) {
                target.delete()
                lastError = error
                warn("Download of ${file.fileName} failed (attempt ${attempt + 1}/$DOWNLOAD_ATTEMPTS)", error)
            }
        }
        throw lastError ?: IOException("no answer")
    }

    companion object {
        const val STAGE_PHONE_FULL = "phone_full"
        private const val DOWNLOAD_ATTEMPTS = 2
        private const val SETTLE_AFTER_FAILURE_MS = 1_500L
    }
}
