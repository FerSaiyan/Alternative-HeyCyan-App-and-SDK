package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesActions
import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.awaitPerform
import com.fersaiyan.cyanbridge.shared.customization.WakeSampleAudio
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.GlassesTransferUiState
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungDownload
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungMediaFile
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungMediaList
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungMediaTransfer
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungRawAudio
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungSyncFolders
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungSyncTexts
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungTransferPhone
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungTransferResult
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungWifi
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungWifiRefusal
import com.fersaiyan.cyanbridge.shared.glasses.storeKeptCopies
import com.fersaiyan.cyanbridge.shared.media.GlassesMediaTypes
import com.fersaiyan.cyanbridge.shared.media.OggOpusWrapper
import com.fersaiyan.cyanbridge.shared.persistence.MediaRecordEntity
import com.fersaiyan.cyanbridge.shared.prefs.MediaPrefs
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSFileSystemFreeSize
import platform.Foundation.NSNumber
import platform.UIKit.UIApplication

/** The name and password MoYoung glasses open their access point with, which this phone chooses. */
internal fun moyoungWifiCredentials(): Pair<String, String> {
    val prefs = MediaPrefs.MoyoungW620
    val password = MoyoungWifi.password(prefs.fileWifiPassword.get())
    prefs.fileWifiPassword.set(password)
    return prefs.fileWifiSsid.get() to password
}

/** Why the glasses did not open their Wi-Fi, from the [reason] MoyoungGlassesBridge.swift names their error codes with. */
internal fun moyoungRefusal(reason: String?): MoyoungWifiRefusal = when (reason) {
    "low battery" -> MoyoungWifiRefusal.LOW_BATTERY
    "busy" -> MoyoungWifiRefusal.BUSY
    else -> MoyoungWifiRefusal.NOT_STARTED
}

/**
 * "Sync data" for MoYoung / W620 glasses (Android: MoyoungW620Manager.downloadMedia): the vendor SDK makes them open an
 * access point with the name and password the phone chooses, then they report where they serve `media.config` and the
 * files. The glasses erase their storage at the end of a sync that emptied their list, so [MoyoungMediaTransfer] only
 * empties it once every file is stored on the phone. Main thread only.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosMoyoungMediaSync(
    private val scope: CoroutineScope,
    private val host: IosGlassesHost,
    private val bridge: () -> SdkGlassesBridge?,
    private val isConnected: () -> Boolean,
) {
    private class SyncFailed(message: String, val stage: String) : Exception(message)

    private var job: Job? = null
    private var dismissJob: Job? = null
    private val wifi = IosWifiP2pManager()
    private val http = PlatformHttpClient()
    private val files = NSFileManager.defaultManager
    private val directory get() = PlatformFilePaths.dataDirectory() + "/CyanBridgeMedia"

    /** Downloaded files that are not stored yet, and the notes of [MoyoungMediaTransfer], in a folder per pair of glasses. */
    private val workDirectory get() = PlatformFilePaths.dataDirectory() + "/MoyoungSync"

    val isRunning: Boolean get() = job?.isCompleted == false

    fun start() {
        if (isRunning) return
        dismissJob?.cancel()
        job = scope.launch { run() }
    }

    /** Stop while it runs, Close once it ended. */
    fun stop() {
        dismissJob?.cancel()
        val running = job?.isActive == true
        job?.cancel()
        scope.launch {
            val stopped = if (running) getString(Res.string.i18n_ios_glasses_sync_stopped) else ""
            host.updateDashboard { it.copy(transfer = GlassesTransferUiState(detail = stopped)) }
        }
    }

    private fun card(text: String, progress: Float? = null, finished: Boolean = false) = host.updateDashboard {
        it.copy(transfer = it.transfer.copy(isVisible = true, detail = text, progress = progress, isFinished = finished))
    }

    private suspend fun run() {
        val glasses = bridge()
        if (glasses == null || !isConnected()) {
            val text = getString(Res.string.ios_heycyan_moyoung_connect)
            host.updateDashboard { it.copy(agentLastError = text) }
            return
        }
        listOf(directory, workDirectory).forEach {
            files.createDirectoryAtPath(it, withIntermediateDirectories = true, attributes = null, error = null)
        }
        val folders = Folders()
        val kept = folders.kept
        val storedEarlier = folders.storeKeptCopies(GlassesMediaTypes::isImage)
        if (newFiles(glasses) == 0) {
            DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "moyoung sync ended", mapOf("stage" to "nothing_new", "copied" to storedEarlier.toString()))
            if (storedEarlier > 0) showResult(kept, null) else card(MoyoungSyncTexts.nothingNew(), finished = true)
            return
        }
        val (ssid, password) = moyoungWifiCredentials()
        val folder = MoyoungSyncFolders.nameFor(glasses.awaitPerform(SdkGlassesActions.GLASSES_IDENTIFIER).getOrNull())
        if (folder == null) {
            DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "moyoung sync ended", mapOf("stage" to "unknown_glasses", "copied" to storedEarlier.toString()))
            card(getString(Res.string.ios_heycyan_moyoung_connect), finished = true)
            return
        }
        val lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.MEDIA_SYNC) ?: run {
            card(getString(Res.string.ios_heycyan_in_use), finished = true)
            return
        }
        val application = UIApplication.sharedApplication
        val keptAwake = application.idleTimerDisabled
        var stage = "cancelled"
        var result: MoyoungTransferResult? = null
        try {
            application.idleTimerDisabled = true
            left = false
            val flow = getString(Res.string.i18n_ios_glasses_sync_flow_hotspot)
            host.updateDashboard { it.copy(agentLastError = "", transfer = GlassesTransferUiState(isVisible = true, flowLabel = flow)) }
            val baseUrl = openFileServer(glasses, ssid, password)
            card(getString(Res.string.i18n_ios_glasses_sync_reading_list))
            folders.progress = getString(Res.string.i18n_ios_glasses_sync_downloaded)
            val done = MoyoungMediaTransfer(folders.phone(folder), GlassesMediaTypes::isImage).run(baseUrl, mediaConfig(baseUrl)) { GlassesMediaTypes.isMedia(it) || MoyoungRawAudio.isRaw(it) }
            result = done
            stage = if (done.isComplete) "done" else "done_with_open_files"
            // Back on the internet before the pictures go to Photos.
            withContext(NonCancellable) { leave(glasses) }
            if (done.foundNothingNew && kept.isEmpty()) card(MoyoungSyncTexts.nothingNew(), finished = true) else showResult(kept, done)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SyncFailed) {
            stage = error.stage
            // With an empty list the glasses close the connection without an answer.
            val isEmpty = stage == STAGE_NO_LIST && newFiles(glasses) == 0
            if (isEmpty) stage = "nothing_new"
            card(if (isEmpty) MoyoungSyncTexts.nothingNew() else error.message.orEmpty(), finished = true)
        } catch (error: Exception) {
            stage = "failed"
            PlatformLogger.w(TAG, "MoYoung media sync failed", error)
            card(error.message ?: getString(Res.string.i18n_ios_glasses_sync_failed), finished = true)
        } finally {
            withContext(NonCancellable) { leave(glasses) }
            application.idleTimerDisabled = keptAwake
            GlassesSessionCoordinator.release(lease)
            DiagnosticEvents.info(
                DiagnosticSubsystem.SYNC,
                "moyoung sync ended",
                mapOf(
                    "stage" to stage,
                    "copied" to kept.size.toString(),
                    "skipped" to (result?.skipped?.size ?: 0).toString(),
                    "not_stored" to (result?.notStored?.size ?: 0).toString(),
                    "phone_full" to (result?.phoneFull ?: false).toString(),
                ),
            )
        }
    }

    /** How many files the glasses list; null when they did not say. */
    private suspend fun newFiles(glasses: SdkGlassesBridge): Int? = withTimeoutOrNull(COUNT_TIMEOUT_MS) {
        glasses.awaitPerform(SdkGlassesActions.MEDIA_COUNT).getOrNull()?.toIntOrNull()
    }

    /** Starts the access point, joins it and returns the address of the files. */
    private suspend fun openFileServer(glasses: SdkGlassesBridge, ssid: String, password: String): String = coroutineScope {
        card(getString(Res.string.ios_heycyan_moyoung_starting))
        // The glasses report the address once their server is up, before or after the phone joined.
        val address = async { glasses.awaitPerform(SdkGlassesActions.START_FILE_SYNC, "$ssid\n$password") }
        delay(ACCESS_POINT_START_MS)
        if (address.isCompleted) address.await().onFailure { throw refused(it.message) }
        card(getString(Res.string.i18n_ios_glasses_sync_joining_hotspot, ssid))
        val joinError = withTimeoutOrNull(JOIN_TIMEOUT_MS) { wifi.requestHotspotJoin(ssid, password) to true }
        if (joinError == null || joinError.first != null) {
            address.cancel()
            PlatformLogger.w(TAG, "Joining $ssid failed: ${joinError?.first ?: "timeout"}")
            throw SyncFailed(getString(Res.string.ios_heycyan_live_join_failed, ssid), "join")
        }
        val url = address.await().getOrElse { throw refused(it.message) }
        PlatformLogger.i(TAG, "MoYoung glasses serve their files at $url")
        url
    }

    private suspend fun refused(reason: String?): SyncFailed {
        PlatformLogger.w(TAG, "MoYoung file sync not started: $reason")
        val refusal = moyoungRefusal(reason)
        return SyncFailed(MoyoungSyncTexts.refusal(refusal), "wifi_${refusal.name.lowercase()}")
    }

    private suspend fun mediaConfig(baseUrl: String): String {
        repeat(LIST_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(LIST_RETRY_MS)
            try {
                val answer = withTimeoutOrNull(LIST_TIMEOUT_MS) { http.get(MoyoungMediaList.configUrl(baseUrl)) }
                if (answer?.isSuccessful == true) return answer.body
                PlatformLogger.w(TAG, "media.config: ${answer?.let { "HTTP ${it.statusCode}" } ?: "no answer"}")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                PlatformLogger.w(TAG, "media.config: ${error.message}")
            }
        }
        throw SyncFailed(getString(Res.string.ios_heycyan_moyoung_no_server), STAGE_NO_LIST)
    }

    private inner class Folders : MoyoungSyncFolders {
        val kept = mutableListOf<MediaRecordEntity>()
        var progress = ""

        override fun names(): List<String> = files.contentsOfDirectoryAtPath(workDirectory, null).orEmpty().mapNotNull { it as? String }

        override fun phone(folder: String): MoyoungTransferPhone = Phone(this, "$workDirectory/$folder")
    }

    /** Copies arrive in [copies] and are moved to [directory] once they are complete. */
    private inner class Phone(private val sync: Folders, private val copies: String) : MoyoungTransferPhone {
        private val notesPath = "$copies/notes.txt"

        init {
            files.createDirectoryAtPath(copies, withIntermediateDirectories = true, attributes = null, error = null)
        }

        private fun copyPath(file: MoyoungMediaFile) = "$copies/${file.name}"

        override fun hasRoom(): Boolean {
            val free = (files.attributesOfFileSystemForPath(directory, null)?.get(NSFileSystemFreeSize) as? NSNumber)?.longLongValue
            return free == null || free >= MIN_FREE_BYTES
        }

        override fun hasCopy(file: MoyoungMediaFile): Boolean = files.fileExistsAtPath(copyPath(file))

        override suspend fun download(file: MoyoungMediaFile, url: String): MoyoungDownload = try {
            val response = http.download(url = url, destinationPath = copyPath(file))
            if (response.isSuccessful) MoyoungDownload.Complete else MoyoungDownload.Refused(response.statusCode)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            PlatformLogger.w(TAG, "Download of ${file.name} failed: ${error.message}")
            MoyoungDownload.Failed(error.message.orEmpty())
        }

        override suspend fun store(file: MoyoungMediaFile): Boolean = withContext(NonCancellable) {
            try {
                move(file)
                true
            } catch (error: Exception) {
                PlatformLogger.w(TAG, "Could not store ${file.name}: ${error.message}")
                false
            }
        }

        private suspend fun move(file: MoyoungMediaFile) {
            val copy = copyPath(file)
            if (file.name.endsWith(".opus", ignoreCase = true)) {
                IosMediaPlatform.readFile(copy)?.let { raw ->
                    val wrapped = OggOpusWrapper.wrapIfNeeded(raw)
                    // Written as a whole or not at all, so the copy stays usable.
                    if (wrapped !== raw) check(IosMediaPlatform.writeFile(copy, wrapped)) { "no room to convert it" }
                }
            }
            val isRaw = MoyoungRawAudio.isRaw(file.name)
            if (isRaw) {
                // The copy may have been converted before a move that failed.
                IosMediaPlatform.readFile(copy)?.takeIf { it.size < 4 || it.decodeToString(0, 4) != "RIFF" }?.let { raw ->
                    check(IosMediaPlatform.writeFile(copy, WakeSampleAudio.toWav(raw))) { "no room to convert it" }
                }
            }
            val wanted = if (isRaw) MoyoungRawAudio.wavName(file.name) else file.name
            val existing = "$directory/$wanted"
            if (files.fileExistsAtPath(existing) && files.contentsEqualAtPath(existing, andPath = copy)) {
                files.removeItemAtPath(copy, null)
                return
            }
            // Another file may have used the name before: keep both.
            val name = if (files.fileExistsAtPath(existing)) "${platformCurrentTimeMillis()}_$wanted" else wanted
            val path = "$directory/$name"
            val size = (files.attributesOfItemAtPath(copy, null)?.get(NSFileSize) as? NSNumber)?.longLongValue ?: -1L
            check(files.moveItemAtPath(copy, toPath = path, error = null)) { "it could not be moved" }
            val record = MediaRecordEntity(
                id = "moyoung|$name",
                filename = name,
                mimeType = GlassesMediaTypes.mimeType(name),
                filePath = path,
                downloadedAt = platformCurrentTimeMillis(),
                fileSize = size,
                source = "glasses-ios",
            )
            try {
                CyanBridgeServices.mediaRecordRepository.insert(record)
            } catch (error: Exception) {
                files.moveItemAtPath(path, toPath = copy, error = null)
                throw error
            }
            sync.kept += record
        }

        override fun dropCopy(file: MoyoungMediaFile) {
            files.removeItemAtPath(copyPath(file), null)
        }

        override fun loadNotes(): String? = IosMediaPlatform.readFile(notesPath)?.decodeToString()

        override fun saveNotes(notes: String) {
            if (!IosMediaPlatform.writeFile(notesPath, notes.encodeToByteArray())) PlatformLogger.w(TAG, "Could not save the sync notes")
        }

        override fun onProgress(done: Int, total: Int) {
            if (total > 0) card(sync.progress.fillResourceArgs(done, total), done.toFloat() / total)
        }
    }

    /** The glasses are not in file mode (any more). */
    private var left = true

    /** Ends the glasses' file mode, which closes their access point, then leaves it. */
    private suspend fun leave(glasses: SdkGlassesBridge) {
        if (left) return
        left = true
        glasses.awaitPerform(SdkGlassesActions.STOP_FILE_SYNC)
        wifi.disconnect()
    }

    private suspend fun showResult(kept: List<MediaRecordEntity>, result: MoyoungTransferResult?) {
        var inPhotos = 0
        kept.filter { GlassesMediaTypes.isImage(it.filename) || GlassesMediaTypes.isVideo(it.filename) }.forEach { record ->
            if (IosMediaPlatform.saveToPhotoLibrary(record.filePath, GlassesMediaTypes.isVideo(record.filename))) inPhotos++
        }
        val problems = result?.let { MoyoungSyncTexts.problems(it) }
        card(getString(Res.string.i18n_ios_glasses_sync_complete_saved, kept.size, inPhotos) + problems?.let { "\n" + it }.orEmpty(), 1f, finished = true)
        if (problems != null) return
        dismissJob = scope.launch {
            delay(RESULT_VISIBLE_MS)
            host.updateDashboard { state -> if (state.transfer.isFinished) state.copy(transfer = GlassesTransferUiState()) else state }
        }
    }

    private companion object {
        const val TAG = "IosMoyoungSync"
        const val STAGE_NO_LIST = "no_list"

        /** Below this the sync stops, so that the phone keeps working and a long video fails before it fills it. */
        const val MIN_FREE_BYTES = 300L * 1024 * 1024
        const val COUNT_TIMEOUT_MS = 5_000L

        /** The vendor's sample waits this long for the access point before the phone joins. */
        const val ACCESS_POINT_START_MS = 5_000L
        const val JOIN_TIMEOUT_MS = 40_000L
        const val LIST_ATTEMPTS = 3
        const val LIST_RETRY_MS = 3_000L
        const val LIST_TIMEOUT_MS = 10_000L
        const val RESULT_VISIBLE_MS = 6_000L
    }
}
