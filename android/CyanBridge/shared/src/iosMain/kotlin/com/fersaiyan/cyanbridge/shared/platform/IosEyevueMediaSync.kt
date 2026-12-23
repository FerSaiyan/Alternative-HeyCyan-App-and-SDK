package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.IosEyevueSession
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueImportResult
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueMediaImporter
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueMediaItem
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueMediaStore
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueProtocol
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueWifiException
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueWifiStep
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.GlassesTransferUiState
import com.fersaiyan.cyanbridge.shared.media.GlassesMediaTypes
import com.fersaiyan.cyanbridge.shared.media.OggOpusWrapper
import com.fersaiyan.cyanbridge.shared.persistence.MediaRecordEntity
import com.fersaiyan.cyanbridge.shared.persistence.MediaRecordRepository
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSFileManager
import platform.UIKit.UIApplication

/** "Sync data" for EyeVue glasses: their hotspot, the shared importer, the gallery and Photos. Main thread only. */
internal class IosEyevueMediaSync(
    private val session: IosEyevueSession,
    private val wifi: IosEyevueWifi,
    private val scope: CoroutineScope,
    private val host: IosGlassesHost,
) {
    private var job: Job? = null

    /** Hides a finished sync's card (as HeyCyan's sync does). */
    private var dismissJob: Job? = null

    fun start() {
        // A stopped sync still ends the glasses' Wi-Fi mode: the next one waits for the user to press again.
        if (job?.isCompleted == false) return
        dismissJob?.cancel()
        job = scope.launch { run() }
    }

    /** Stop while it runs, Close once it ended. */
    fun stop() {
        dismissJob?.cancel()
        if (job?.isActive != true) {
            host.updateDashboard { it.copy(transfer = GlassesTransferUiState()) }
            return
        }
        job?.cancel()
        scope.launch {
            val stopped = getString(Res.string.i18n_ios_glasses_sync_stopped)
            host.updateDashboard { it.copy(transfer = GlassesTransferUiState(detail = stopped)) }
        }
    }

    private fun detail(text: String, progress: Float? = null) = host.updateDashboard {
        it.copy(transfer = it.transfer.copy(isVisible = true, detail = text, progress = progress))
    }

    /** The card stays with [text] and a Close button. */
    private fun finished(text: String, progress: Float? = null) = host.updateDashboard {
        it.copy(transfer = it.transfer.copy(isVisible = true, detail = text, progress = progress, isFinished = true))
    }

    private suspend fun run() {
        val flow = getString(Res.string.i18n_ios_glasses_sync_flow_hotspot)
        host.updateDashboard { it.copy(agentLastError = "", transfer = GlassesTransferUiState(isVisible = true, flowLabel = flow)) }
        if (!session.state.value.isConnected) return finished(getString(Res.string.i18n_ios_eyevue_not_connected))
        val lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.MEDIA_SYNC)
        val hotspot = if (lease == null) null else wifi.claim(live = false)
        if (lease == null || hotspot == null) {
            lease?.let(GlassesSessionCoordinator::release)
            return finished(getString(Res.string.i18n_ios_eyevue_wifi_in_use))
        }
        val startedAt = platformElapsedRealtimeMillis()
        // A locked iPhone suspends the app and drops the glasses' Wi-Fi in the middle of a long video.
        val application = UIApplication.sharedApplication
        val keptAwake = application.idleTimerDisabled
        application.idleTimerDisabled = true
        val background = IosBackgroundExecution.begin("EyeVue media sync")
        val store = IosEyevueMediaStore(CyanBridgeServices.mediaRecordRepository)
        var result: EyevueImportResult? = null
        var failure: String? = null
        var cleared = false
        try {
            val link = hotspot.open(wifi.profile()) { step, ssid ->
                detail(
                    when (step) {
                        EyevueWifiStep.STARTING -> getString(Res.string.i18n_ios_eyevue_wifi_starting)
                        EyevueWifiStep.JOINING -> getString(Res.string.i18n_ios_glasses_sync_joining_hotspot, ssid.orEmpty())
                        EyevueWifiStep.REACHING -> getString(Res.string.i18n_ios_glasses_sync_looking, ssid.orEmpty())
                    },
                )
            }
            detail(getString(Res.string.i18n_ios_glasses_sync_reading_list))
            val downloaded = getString(Res.string.i18n_ios_glasses_sync_downloaded)
            result = EyevueMediaImporter(link.profile, store, wifi::get).run { done, total ->
                if (total > 0) detail(downloaded.fillResourceArgs(done, total), done.toFloat() / total)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: EyevueWifiException) {
            failure = wifi.message(error)
        } catch (error: Exception) {
            PlatformLogger.w(TAG, "Eyevue media sync failed", error)
            failure = error.message ?: getString(Res.string.i18n_ios_glasses_sync_failed)
        } finally {
            withContext(NonCancellable) {
                val packet = result?.finishPacket() ?: EyevueProtocol.buildFinishTransferPacket()
                val sent = wifi.release(hotspot, packet)
                cleared = sent && result?.everythingStored == true
                GlassesSessionCoordinator.release(lease)
                application.idleTimerDisabled = keptAwake
                IosBackgroundExecution.end(background, "media sync ended")
                report(result, store.kept.size, failure, cleared, platformElapsedRealtimeMillis() - startedAt)
            }
        }
        showResult(result, store.kept, failure, cleared)
        session.readMediaCount()
    }

    private suspend fun showResult(result: EyevueImportResult?, files: List<MediaRecordEntity>, failure: String?, cleared: Boolean) {
        if (result == null) return finished(failure ?: getString(Res.string.i18n_ios_glasses_sync_failed))
        if (result.total == 0) return finished(getString(Res.string.i18n_ios_eyevue_sync_empty), 1f)
        val counts = getString(
            Res.string.i18n_ios_glasses_counts_label,
            files.count { GlassesMediaTypes.isImage(it.filename) },
            files.count { GlassesMediaTypes.isVideo(it.filename) },
            files.count { GlassesMediaTypes.isAudio(it.filename) },
        )
        host.updateDashboard { it.copy(transfer = it.transfer.copy(countsLabel = counts)) }
        var inPhotos = 0
        files.filter { GlassesMediaTypes.isImage(it.filename) || GlassesMediaTypes.isVideo(it.filename) }.forEach { record ->
            if (IosMediaPlatform.saveToPhotoLibrary(record.filePath, GlassesMediaTypes.isVideo(record.filename))) inPhotos++
        }
        val lines = listOfNotNull(
            result.stoppedBy,
            getString(Res.string.i18n_ios_glasses_sync_complete_saved, files.size, inPhotos).takeIf { result.stoppedBy == null || files.isNotEmpty() },
            result.skipped.takeIf { it.isNotEmpty() }?.let { getString(Res.string.i18n_ios_glasses_sync_left_out, it.joinToString()) },
            getString(if (cleared) Res.string.i18n_ios_eyevue_sync_cleared else Res.string.i18n_ios_eyevue_sync_kept),
        )
        val complete = result.stoppedBy == null && result.skipped.isEmpty()
        finished(lines.joinToString("\n"), if (complete) 1f else null)
        // With files left out the card stays until closed, so their names can be read.
        if (complete) dismissJob = scope.launch {
            delay(RESULT_VISIBLE_MS)
            host.updateDashboard { state -> if (state.transfer.isFinished) state.copy(transfer = GlassesTransferUiState()) else state }
        }
    }

    private fun report(result: EyevueImportResult?, kept: Int, failure: String?, cleared: Boolean, elapsedMs: Long) {
        val fields = mapOf(
            "listed" to (result?.total?.toString() ?: "?"),
            "copied" to kept.toString(),
            "left_out" to (result?.skipped?.size?.toString() ?: "?"),
            "stopped_by" to (failure ?: result?.stoppedBy ?: if (result == null) "cancelled" else "-"),
            "cleared" to cleared.toString(),
            "s" to (elapsedMs / 1_000).toString(),
        )
        PlatformLogger.i(TAG, "Eyevue media sync ended: $fields")
        if (result != null && result.stoppedBy == null && result.skipped.isEmpty()) {
            DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "eyevue sync ended", fields)
        } else {
            DiagnosticEvents.warn(DiagnosticSubsystem.SYNC, "eyevue sync incomplete", fields)
        }
    }

    private companion object {
        const val TAG = "IosEyevueSync"
        const val RESULT_VISIBLE_MS = 6_000L
    }
}

/** Glasses files in the app's Documents folder and the shared gallery's records. */
@OptIn(ExperimentalForeignApi::class)
internal class IosEyevueMediaStore(
    private val repository: MediaRecordRepository,
    private val http: PlatformHttpClient = PlatformHttpClient(),
) : EyevueMediaStore {
    private val files = NSFileManager.defaultManager
    private val directory = PlatformFilePaths.dataDirectory() + "/CyanBridgeMedia"

    /** The files kept in this sync. */
    val kept = mutableListOf<MediaRecordEntity>()

    init {
        files.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
        // Left behind by a sync that ended between a download and keeping it.
        files.contentsOfDirectoryAtPath(directory, error = null)?.mapNotNull { it as? String }
            ?.filter { it.startsWith(PART_PREFIX) }
            ?.forEach { files.removeItemAtPath("$directory/$it", null) }
    }

    /** By file name in today's folder: the app's container moves with an update, the recorded path does not. */
    override suspend fun has(identity: String): Boolean =
        repository.get(identity)?.let { files.fileExistsAtPath("$directory/${it.filename}") } == true

    override suspend fun download(item: EyevueMediaItem, url: String): Long {
        val response = http.download(url = url, destinationPath = partPath(item))
        check(response.isSuccessful) { "HTTP ${response.statusCode}" }
        return response.downloadedFileSize ?: response.bodyBytes?.size?.toLong() ?: 0L
    }

    override suspend fun keep(item: EyevueMediaItem, receivedBytes: Long) {
        val part = partPath(item)
        val name = freeName(item)
        val path = "$directory/$name"
        if (name.endsWith(".opus", ignoreCase = true)) {
            // Bare Opus packets: players only open them inside an Ogg file.
            IosMediaPlatform.readFile(part)?.let { raw ->
                val wrapped = OggOpusWrapper.wrapIfNeeded(raw)
                if (wrapped !== raw) check(IosMediaPlatform.writeFile(part, wrapped)) { "could not store $name" }
            }
        }
        if (files.fileExistsAtPath(path)) files.removeItemAtPath(path, null)
        check(files.moveItemAtPath(part, toPath = path, error = null)) { "could not store $name" }
        val record = MediaRecordEntity(
            id = item.identity ?: "eyevue|$name",
            filename = name,
            mimeType = GlassesMediaTypes.mimeType(name),
            filePath = path,
            downloadedAt = platformCurrentTimeMillis(),
            fileSize = receivedBytes,
            source = "glasses-ios",
        )
        repository.insert(record)
        kept += record
    }

    private fun partPath(item: EyevueMediaItem) = "$directory/$PART_PREFIX${item.localFileName()}"

    /** A file without a safe identity never replaces one that is already here. */
    private fun freeName(item: EyevueMediaItem): String {
        val name = item.localFileName()
        if (item.identity != null || !files.fileExistsAtPath("$directory/$name")) return name
        return "${platformCurrentTimeMillis()}_$name"
    }

    private companion object {
        const val PART_PREFIX = ".eyevue_part_"
    }
}
