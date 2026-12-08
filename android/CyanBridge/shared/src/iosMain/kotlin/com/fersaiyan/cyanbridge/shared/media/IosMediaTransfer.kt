package com.fersaiyan.cyanbridge.shared.media

import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import com.fersaiyan.cyanbridge.shared.persistence.MediaRecordEntity
import com.fersaiyan.cyanbridge.shared.persistence.MediaRecordRepository
import com.fersaiyan.cyanbridge.shared.platform.IosMediaPlatform
import com.fersaiyan.cyanbridge.shared.platform.PlatformFilePaths
import com.fersaiyan.cyanbridge.shared.platform.PlatformHttpClient
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import platform.Foundation.NSFileManager
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * iOS implementation of the glasses HTTP media protocol over their hotspot (Android: HeyCyanHotspotSync).
 *
 * BLE supplies the glasses IP; this class deliberately does not guess a group-owner address. It reads the media list
 * ([GlassesMediaListing]: AQC `vf_list.txt`, else HeyCyan `media.config`), validates each filename, stores files in
 * the app Documents directory, and records them for the shared gallery presentation.
 */
/** [newRecords] were downloaded in this run; the rest were already on the phone. */
data class IosMediaSyncResult(
    val records: List<MediaRecordEntity>,
    val newRecords: List<MediaRecordEntity>,
)

@OptIn(ExperimentalForeignApi::class)
class IosMediaTransfer(
    private val repository: MediaRecordRepository,
    private val httpClient: PlatformHttpClient = PlatformHttpClient(),
) {
    suspend fun sync(
        glassesIpAddress: String,
        onProgress: ((completed: Int, total: Int) -> Unit)? = null,
    ): IosMediaSyncResult {
        val entries = listMedia(glassesIpAddress)
        val destinationDirectory = PlatformFilePaths.dataDirectory() + "/CyanBridgeMedia"
        NSFileManager.defaultManager.createDirectoryAtPath(
            path = destinationDirectory,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )

        val downloaded = mutableListOf<MediaRecordEntity>()
        val newRecords = mutableListOf<MediaRecordEntity>()
        entries.forEachIndexed { index, entry ->
            val filename = entry.name
            val destination = "$destinationDirectory/$filename"
            val existing = repository.getByFilename(filename)
            val existsOnDisk = NSFileManager.defaultManager.fileExistsAtPath(destination)
            if (existing != null && existsOnDisk) {
                downloaded += existing
                onProgress?.invoke(index + 1, entries.size)
                return@forEachIndexed
            }

            val response = withAttempts(filename) {
                httpClient.download(url = entry.url, destinationPath = destination).also { response ->
                    check(response.isSuccessful) { "HTTP ${response.statusCode}" }
                }
            }
            if (filename.endsWith(".opus", ignoreCase = true)) {
                // Glasses store bare Opus packets; wrap them so players can open the file.
                IosMediaPlatform.readFile(destination)?.let { raw ->
                    val wrapped = OggOpusWrapper.wrapIfNeeded(raw)
                    if (wrapped !== raw) IosMediaPlatform.writeFile(destination, wrapped)
                }
            }
            val record = MediaRecordEntity(
                id = filename,
                filename = filename,
                mimeType = GlassesMediaTypes.mimeType(filename),
                filePath = destination,
                downloadedAt = platformCurrentTimeMillis(),
                fileSize = response.downloadedFileSize ?: response.bodyBytes?.size?.toLong() ?: -1L,
                source = "glasses-ios",
            )
            repository.insert(record)
            downloaded += record
            newRecords += record
            onProgress?.invoke(index + 1, entries.size)
        }
        PlatformLogger.i(TAG, "Downloaded ${downloaded.size} media files from ${GlassesMediaListing.host(glassesIpAddress)}")
        return IosMediaSyncResult(records = downloaded, newRecords = newRecords)
    }

    /**
     * The files the glasses list ([GlassesMediaListing]): AQC `vf_list.txt` first, else HeyCyan `media.config`,
     * asked for every 2 s for up to 30 s.
     */
    suspend fun listMedia(glassesIpAddress: String): List<GlassesMediaEntry> =
        GlassesMediaListing.list(glassesIpAddress, ::answer).also { entries ->
            PlatformLogger.i(TAG, "Glasses media list: ${entries.size} files")
        }

    /**
     * One file's bytes, kept in memory only: nothing is stored or recorded, so a later [sync]
     * still downloads, saves and offers to delete it like any other new file.
     */
    suspend fun downloadBytes(entry: GlassesMediaEntry): ByteArray = withAttempts(entry.name) {
        val response = httpClient.get(entry.url)
        check(response.isSuccessful) { "HTTP ${response.statusCode}" }
        val bytes = response.bodyBytes
        check(bytes != null && bytes.isNotEmpty()) { "no data" }
        bytes
    }

    /**
     * True when the glasses HTTP server serves a media list at [glassesIpAddress], i.e. the phone is on their hotspot.
     * Both layouts are asked at once (AQC firmware has no media.config, HeyCyan firmware no vf_list.txt).
     */
    suspend fun isReachable(glassesIpAddress: String): Boolean = withTimeoutOrNull(REACHABILITY_TIMEOUT_MS) {
        val host = GlassesMediaListing.host(glassesIpAddress)
        coroutineScope {
            val aqc = async { answer(AqcHotspotProtocol.fileListUrl(host)).isSuccessful }
            val heyCyan = async { answer(GlassesMediaListing.mediaConfigUrl(host)).isSuccessful }
            if (aqc.await()) {
                heyCyan.cancel()
                true
            } else {
                heyCyan.await()
            }
        }
    } ?: false

    private suspend fun answer(url: String): GlassesHttpAnswer = try {
        withTimeoutOrNull(REQUEST_TIMEOUT_MS) {
            val response = httpClient.get(url)
            GlassesHttpAnswer(response.statusCode, if (response.isSuccessful) response.body else "")
        } ?: GlassesHttpAnswer(-1, error = "no answer in ${REQUEST_TIMEOUT_MS / 1_000} s")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        GlassesHttpAnswer(-1, error = error.message ?: "request failed")
    }

    /** [DOWNLOAD_ATTEMPTS] tries of one file download (Android: HeyCyanHotspotSync.download). */
    private suspend fun <T> withAttempts(filename: String, download: suspend () -> T): T {
        var lastError: Exception? = null
        repeat(DOWNLOAD_ATTEMPTS) { attempt ->
            try {
                return download()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                lastError = error
                PlatformLogger.w(TAG, "Download of $filename failed (attempt ${attempt + 1}/$DOWNLOAD_ATTEMPTS): ${error.message}")
            }
        }
        throw IllegalStateException("Media download failed for $filename: ${lastError?.message}", lastError)
    }

    companion object {
        private const val TAG = "IosMediaTransfer"
        private const val DOWNLOAD_ATTEMPTS = 2
        private const val REQUEST_TIMEOUT_MS = 8_000L
        private const val REACHABILITY_TIMEOUT_MS = 4_000L
    }
}
