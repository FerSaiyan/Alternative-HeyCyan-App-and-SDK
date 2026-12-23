package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.bridge.core.CameraCapture
import com.fersaiyan.cyanbridge.bridge.core.OnboardRecording
import com.fersaiyan.cyanbridge.bridge.core.VolumeReporting
import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesActions
import com.fersaiyan.cyanbridge.shared.ble.SdkGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.awaitPerform
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraGalleryApi
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraGalleryImporter
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraGalleryStore
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraGallerySyncPlanner
import com.fersaiyan.cyanbridge.shared.devices.mentra.MentraPlannedFile
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.GlassesMediaCounts
import com.fersaiyan.cyanbridge.shared.media.GlassesMediaTypes
import com.fersaiyan.cyanbridge.shared.persistence.MediaRecordEntity
import com.fersaiyan.cyanbridge.shared.persistence.MediaRecordRepository
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber

/**
 * The camera, volume and gallery of Mentra Live through its Swift bridge (Android: MentraLiveGlasses). Photos and
 * videos taken here stay in the glasses' gallery until "Sync data", as on Android.
 */
internal class IosMentraLiveControls(
    private val scope: CoroutineScope,
    private val host: IosGlassesHost,
    private val bridge: () -> SdkGlassesBridge?,
    private val isConnected: () -> Boolean,
) {
    /** The running video, which only its own request id can stop. */
    private var videoRequestId: String? = null

    val isRecording: Boolean get() = videoRequestId != null

    val sync = IosMentraGallerySync(scope, host, bridge, isConnected, isRecording = { videoRequestId != null }, afterSync = ::readMediaCount)

    val camera = CameraCapture {
        perform(SdkGlassesActions.SAVE_PHOTO) { show(Res.string.ios_other_photo_on_glasses) }
    }

    val recording = object : OnboardRecording {
        override fun toggleVideoRecording() {
            val running = videoRequestId
            if (running == null) {
                perform(SdkGlassesActions.START_VIDEO) { requestId ->
                    videoRequestId = requestId
                    host.updateDashboard { it.copy(isVideoRecording = true) }
                }
            } else {
                perform(SdkGlassesActions.STOP_VIDEO, running) { forgetVideo() }
            }
        }

        /** The glasses have none; the dashboard shows no button for it. */
        override fun toggleAudioRecording() = Unit
    }

    val volume = VolumeReporting {
        perform(SdkGlassesActions.VOLUME) { level -> show(Res.string.ios_other_volume, level) }
    }

    fun requestMediaCount() = perform(SdkGlassesActions.MEDIA_COUNT, then = ::showMediaCount)

    /** The link ended; the glasses finish a running video by themselves. */
    fun onDisconnected() = forgetVideo()

    private fun forgetVideo() {
        videoRequestId = null
        host.updateDashboard { it.copy(isVideoRecording = false) }
    }

    private suspend fun readMediaCount() {
        bridge()?.awaitPerform(SdkGlassesActions.MEDIA_COUNT)?.onSuccess(::showMediaCount)
    }

    /** [value]: "photos videos". */
    private fun showMediaCount(value: String) {
        val (photos, videos) = value.split(' ').mapNotNull { it.toIntOrNull() }.takeIf { it.size == 2 } ?: return
        host.updateDashboard { it.copy(mediaCounts = GlassesMediaCounts(photos, videos, 0)) }
    }

    private fun perform(action: String, argument: String = "", then: (String) -> Unit) {
        val glasses = bridge()
        if (glasses == null || !isConnected()) return show(Res.string.i18n_ios_eyevue_not_connected)
        if (sync.isRunning) return show(Res.string.i18n_ios_eyevue_wifi_in_use)
        scope.launch {
            glasses.awaitPerform(action, argument)
                .onSuccess(then)
                .onFailure { error ->
                    DiagnosticEvents.warn(
                        DiagnosticSubsystem.MENTRA,
                        "mentra command failed",
                        mapOf("command" to action, "error" to error.message.orEmpty()),
                    )
                    show(Res.string.i18n_ios_eyevue_command_failed)
                }
        }
    }

    private fun show(message: StringResource, vararg args: Any) {
        scope.launch {
            val text = getString(message, *args)
            host.updateDashboard { it.copy(agentLastError = text) }
        }
    }
}

/** "Sync data" for Mentra Live: the glasses' own hotspot, their camera server and the shared gallery parser. */
internal class IosMentraGallerySync(
    scope: CoroutineScope,
    host: IosGlassesHost,
    private val bridge: () -> SdkGlassesBridge?,
    private val isConnected: () -> Boolean,
    private val isRecording: () -> Boolean,
    private val afterSync: suspend () -> Unit,
) : IosHotspotSync("mentra", scope, host) {
    private class Failed(val shown: String, detail: String) : Exception(detail)

    private val network = IosGlassesNetwork(mapOf("Accept" to "application/json"))
    private var store: IosMentraGalleryStore? = null

    /** This sync turned the hotspot on, or may have. */
    private var opened = false
    private var joinAsked = false
    private var stage = ""

    /** The glasses' Wi-Fi is, or may be, on for a sync. */
    var isRunning = false
        private set

    override val kept: List<MediaRecordEntity> get() = store?.kept.orEmpty()

    override suspend fun claim(): String? {
        store = null
        stage = "start"
        if (bridge() == null || !isConnected()) return getString(Res.string.i18n_ios_eyevue_not_connected)
        if (isRecording()) return getString(Res.string.i18n_ios_eyevue_wifi_recording)
        isRunning = true
        return null
    }

    override suspend fun copyFiles(): HotspotSyncOutcome {
        val glasses = checkNotNull(bridge())
        step(getString(Res.string.i18n_ios_eyevue_wifi_starting))
        stage = "hotspot"
        // A missing reply does not prove that the hotspot stayed off.
        opened = true
        val reply = glasses.awaitPerform(SdkGlassesActions.HOTSPOT_ON)
            .getOrElse { throw Failed(getString(Res.string.i18n_ios_eyevue_wifi_no_name), it.message.orEmpty()) }
        val parts = reply.split('\n')
        if (parts.size != 4) throw Failed(getString(Res.string.i18n_ios_eyevue_wifi_no_name), "unusable hotspot reply")
        val (ssid, password, address, wasOff) = parts
        opened = wasOff == "1"
        // The Mentra app waits this long for the network to appear.
        if (opened) delay(BROADCAST_DELAY_MS)

        stage = "join"
        step(getString(Res.string.i18n_ios_glasses_sync_joining_hotspot, ssid))
        joinAsked = true
        val joinError = network.join(ssid, password)
        if (joinError != null) {
            PlatformLogger.w(TAG, "The phone did not join $ssid: $joinError")
            network.askUserToJoin(ssid, password)
        }

        stage = "server"
        step(getString(Res.string.i18n_ios_glasses_sync_looking, ssid))
        val base = MentraGalleryApi.baseUrl(address)
        val until = platformElapsedRealtimeMillis() + if (joinError == null) REACH_TIMEOUT_MS else MANUAL_JOIN_TIMEOUT_MS
        while (network.get(MentraGalleryApi.statusUrl(base))?.isSuccessful != true) {
            if (platformElapsedRealtimeMillis() >= until) {
                throw Failed(
                    getString(Res.string.i18n_ios_eyevue_wifi_unreachable, ssid),
                    "no answer from $base" + (joinError?.let { "; join: $it" } ?: ""),
                )
            }
            delay(REACH_POLL_MS)
        }

        stage = "files"
        step(getString(Res.string.i18n_ios_glasses_sync_reading_list))
        val downloaded = getString(Res.string.i18n_ios_glasses_sync_downloaded)
        val files = IosMentraGalleryStore(CyanBridgeServices.mediaRecordRepository).also { store = it }
        val result = MentraGalleryImporter(base, files, network::get).run { done, total -> progress(downloaded, done, total) }
        return HotspotSyncOutcome(
            total = result.listed,
            skipped = result.skipped,
            stoppedBy = result.stoppedBy,
            note = result.unsupported.takeIf { it > 0 }?.let { getString(Res.string.ios_other_sync_unsupported, it) },
        )
    }

    /** Ends the hotspot first: iOS then goes back to its own network by itself. */
    override suspend fun release() {
        if (opened) {
            opened = false
            var off = false
            var tries = 0
            // An interrupted "on" still waits for its answer for a while and refuses the "off".
            while (!off && tries++ < HOTSPOT_OFF_TRIES && isConnected()) {
                if (tries > 1) delay(HOTSPOT_OFF_RETRY_MS)
                off = withTimeoutOrNull(HOTSPOT_OFF_TIMEOUT_MS) {
                    bridge()?.awaitPerform(SdkGlassesActions.HOTSPOT_OFF)?.onFailure {
                        PlatformLogger.w(TAG, "The glasses hotspot was not turned off: ${it.message}")
                    }?.isSuccess
                } == true
            }
        }
        if (joinAsked) {
            joinAsked = false
            network.leave()
        }
        isRunning = false
    }

    override suspend fun message(error: Exception): String? = (error as? Failed)?.shown

    override fun reportFields() = mapOf("stage" to stage)

    override suspend fun afterwards() = afterSync()

    private companion object {
        const val TAG = "IosMentraSync"
        const val BROADCAST_DELAY_MS = 3_000L
        const val REACH_TIMEOUT_MS = 30_000L
        const val MANUAL_JOIN_TIMEOUT_MS = 120_000L
        const val REACH_POLL_MS = 1_000L
        const val HOTSPOT_OFF_TRIES = 4
        const val HOTSPOT_OFF_RETRY_MS = 5_000L
        const val HOTSPOT_OFF_TIMEOUT_MS = 20_000L
    }
}

/** Mentra Live files in the app's Documents folder and the shared gallery's records. */
@OptIn(ExperimentalForeignApi::class)
internal class IosMentraGalleryStore(
    private val repository: MediaRecordRepository,
    private val http: PlatformHttpClient = PlatformHttpClient(),
) : MentraGalleryStore {
    private val files = NSFileManager.defaultManager
    private val directory = PlatformFilePaths.dataDirectory() + "/CyanBridgeMedia"

    /** The files kept in this sync. */
    val kept = mutableListOf<MediaRecordEntity>()

    init {
        files.createDirectoryAtPath(directory, withIntermediateDirectories = true, attributes = null, error = null)
        // Left behind by a sync that ended between a download and keeping it.
        names().filter { it.startsWith(PART_PREFIX) }.forEach { files.removeItemAtPath("$directory/$it", null) }
    }

    /** The capture's own name holds its date, time and an id, so a file with this name is the same capture. */
    override suspend fun phoneGallery(): Map<String, Long?> =
        names().filter { it.startsWith(MentraGallerySyncPlanner.LOCAL_PREFIX) }.associate { name ->
            name.lowercase() to (files.attributesOfItemAtPath("$directory/$name", null)?.get(NSFileSize) as? NSNumber)?.longLongValue
        }

    override suspend fun download(file: MentraPlannedFile, url: String): Long {
        val response = http.download(url = url, destinationPath = partPath(file), headers = mapOf("Accept" to "*/*"))
        check(response.isSuccessful) { "HTTP ${response.statusCode}" }
        return response.downloadedFileSize ?: 0L
    }

    override suspend fun keep(file: MentraPlannedFile, receivedBytes: Long) {
        val path = "$directory/${file.localName}"
        check(files.moveItemAtPath(partPath(file), toPath = path, error = null)) { "could not store ${file.localName}" }
        val record = MediaRecordEntity(
            id = "mentra|${file.localName}",
            filename = file.localName,
            mimeType = GlassesMediaTypes.mimeType(file.localName),
            filePath = path,
            downloadedAt = platformCurrentTimeMillis(),
            fileSize = receivedBytes,
            source = "glasses-ios",
        )
        repository.insert(record)
        kept += record
    }

    private fun names(): List<String> = files.contentsOfDirectoryAtPath(directory, error = null)?.mapNotNull { it as? String }.orEmpty()

    private fun partPath(file: MentraPlannedFile) = "$directory/$PART_PREFIX${file.localName}"

    private companion object {
        const val PART_PREFIX = ".mentra_part_"
    }
}
