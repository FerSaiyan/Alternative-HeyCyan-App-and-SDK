package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.IosTuneBudsSession
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsHotspot
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsMediaImporter
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsMediaItem
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsMediaStore
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsMediaType
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsWifiException
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsWifiStep
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.media.GlassesMediaTypes
import com.fersaiyan.cyanbridge.shared.media.OggOpusWrapper
import com.fersaiyan.cyanbridge.shared.persistence.MediaRecordEntity
import com.fersaiyan.cyanbridge.shared.persistence.MediaRecordRepository
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSFileManager

/** "Sync data" for TuneBuds glasses: their hotspot and the shared importer. */
internal class IosTuneBudsMediaSync(
    private val tuneBuds: IosTuneBudsSession,
    private val wifi: IosTuneBudsWifi,
    scope: CoroutineScope,
    host: IosGlassesHost,
) : IosHotspotSync("tunebuds", scope, host) {
    private var hotspot: TuneBudsHotspot? = null
    private var store: IosTuneBudsMediaStore? = null

    override val kept: List<MediaRecordEntity> get() = store?.kept.orEmpty()

    override suspend fun claim(): String? {
        store = null
        hotspot = wifi.claim(live = false) ?: return wifi.busyMessage()
        return null
    }

    override suspend fun copyFiles(): HotspotSyncOutcome {
        val reportsNoFiles = tuneBuds.state.value.mediaCounts?.total == 0L
        val baseUrl = checkNotNull(hotspot).openFiles { step ->
            step(
                when (step) {
                    TuneBudsWifiStep.STARTING -> getString(Res.string.i18n_ios_eyevue_wifi_starting)
                    TuneBudsWifiStep.JOINING -> getString(Res.string.i18n_ios_glasses_sync_joining_hotspot, wifi.ssid)
                    TuneBudsWifiStep.REACHING -> getString(Res.string.i18n_ios_glasses_sync_looking, wifi.ssid)
                },
            )
        }
        step(getString(Res.string.i18n_ios_glasses_sync_reading_list))
        val downloaded = getString(Res.string.i18n_ios_glasses_sync_downloaded)
        val wifiGone = getString(Res.string.ios_other_wifi_gone)
        val files = IosTuneBudsMediaStore(CyanBridgeServices.mediaRecordRepository).also { store = it }
        val result = TuneBudsMediaImporter(
            baseUrl, files, wifi.network::get,
            linkProblem = { wifiGone.takeIf { wifi.wentDown } },
            reportsNoFiles = reportsNoFiles,
        ).run { done, total -> progress(downloaded, done, total) }
        return HotspotSyncOutcome(result.total, result.skipped, result.stoppedBy)
    }

    override suspend fun release() {
        hotspot?.let { wifi.release(it) }
        hotspot = null
    }

    override suspend fun message(error: Exception): String? = (error as? TuneBudsWifiException)?.let { wifi.message(it.problem) }

    override fun reportFields() = mapOf("without_length" to (store?.withoutLength ?: 0).toString())

    override suspend fun afterwards() {
        tuneBuds.runCamera("Media count") { requestStorageAndMediaCounts() }
    }
}

/** TuneBuds files in the app's Documents folder and the shared gallery's records. */
@OptIn(ExperimentalForeignApi::class)
internal class IosTuneBudsMediaStore(
    private val repository: MediaRecordRepository,
    private val http: PlatformHttpClient = PlatformHttpClient(),
) : TuneBudsMediaStore {
    private val files = NSFileManager.defaultManager
    private val directory = PlatformFilePaths.dataDirectory() + "/CyanBridgeMedia"

    /** The files kept in this sync. */
    val kept = mutableListOf<MediaRecordEntity>()

    /** Files whose length the glasses did not state: a cut-off one could not be noticed. For support reports. */
    var withoutLength = 0
        private set

    init {
        files.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
        // Left behind by a sync that ended between a download and keeping it.
        namesInDirectory().filter { it.startsWith(PART_PREFIX) }.forEach { files.removeItemAtPath("$directory/$it", null) }
    }

    /** By file name in today's folder: the app's container moves with an update, the recorded path does not. */
    override suspend fun has(item: TuneBudsMediaItem): Boolean =
        repository.get(id(item.fileName))?.let { files.fileExistsAtPath("$directory/${it.filename}") } == true

    /** The client already refuses a length other than the announced one. */
    override suspend fun download(item: TuneBudsMediaItem, url: String): Long {
        val response = http.download(url = url, destinationPath = partPath(item), headers = IosTuneBudsWifi.HTTP_HEADERS)
        check(response.isSuccessful) { "HTTP ${response.statusCode}" }
        if (response.headers.keys.none { it.equals("Content-Length", ignoreCase = true) }) withoutLength++
        return response.downloadedFileSize ?: response.bodyBytes?.size?.toLong() ?: 0L
    }

    override suspend fun keep(item: TuneBudsMediaItem, receivedBytes: Long): Boolean {
        val part = partPath(item)
        var content = ""
        if (item.type == TuneBudsMediaType.AUDIO && item.fileName.endsWith(".opus", ignoreCase = true)) {
            // Bare Opus packets: players only open them inside an Ogg file, which differs every time it is written.
            IosMediaPlatform.readFile(part)?.let { raw ->
                content = "|${raw.contentHashCode()}|${raw.size}"
                val wrapped = OggOpusWrapper.wrapIfNeeded(raw)
                if (wrapped !== raw) check(IosMediaPlatform.writeFile(part, wrapped)) { "could not store ${item.fileName}" }
            }
        }
        if (isHere(item, part, content)) {
            files.removeItemAtPath(part, null)
            return false
        }
        val name = if (files.fileExistsAtPath("$directory/${item.fileName}")) "${platformCurrentTimeMillis()}_${item.fileName}" else item.fileName
        val path = "$directory/$name"
        check(files.moveItemAtPath(part, toPath = path, error = null)) { "could not store $name" }
        val record = MediaRecordEntity(
            id = if (item.hasUniqueName) id(item.fileName) else id(name) + content,
            filename = name,
            mimeType = GlassesMediaTypes.mimeType(name),
            filePath = path,
            downloadedAt = platformCurrentTimeMillis(),
            fileSize = receivedBytes,
            source = "glasses-ios",
        )
        repository.insert(record)
        kept += record
        return true
    }

    /** The same file under this name, or under the time-prefixed one [keep] gave a second file of that name. */
    private suspend fun isHere(item: TuneBudsMediaItem, part: String, content: String): Boolean =
        namesInDirectory()
            .filter { !it.startsWith(PART_PREFIX) && (it == item.fileName || it.endsWith("_${item.fileName}")) }
            .any { name ->
                if (content.isEmpty()) files.contentsEqualAtPath("$directory/$name", andPath = part) else repository.get(id(name) + content) != null
            }

    private fun namesInDirectory(): List<String> =
        files.contentsOfDirectoryAtPath(directory, error = null)?.mapNotNull { it as? String }.orEmpty()

    private fun id(name: String) = "tunebuds|$name"

    private fun partPath(item: TuneBudsMediaItem) = "$directory/$PART_PREFIX${item.fileName}"

    private companion object {
        const val PART_PREFIX = ".tunebuds_part_"
    }
}
