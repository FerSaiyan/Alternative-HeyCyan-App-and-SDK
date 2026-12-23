package com.fersaiyan.cyanbridge.media.sync

import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueMediaProfile
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueMediaSync
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueMediaType
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueWifiTransport
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungNothingNewException
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungWifiCredentials
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungWifiRefusedException
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsLocalHotspot
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsMediaSync
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsMediaType
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSyncFlow
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungSyncTexts
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungTransferResult
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungWifi
import com.fersaiyan.cyanbridge.shared.prefs.MediaPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.fersaiyan.cyanbridge.ui.hasBluetooth
import com.fersaiyan.cyanbridge.ui.hasWifiP2pPermission
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Eyevue, TuneBuds and MoYoung / W620 media sync over each vendor's own Wi-Fi transport. */
internal class VendorMediaSyncController(
    private val activity: AppCompatActivity,
    private val host: VendorMediaSyncHost,
    private val transferUi: TransferProgressPresenter,
    private val mediaLibrary: GlassesMediaLibrary,
) {
    var eyevueMediaJob: Job? = null
        private set
    private var eyevueMediaTransport: EyevueWifiTransport? = null
    private var eyevueMediaCancelled = false
    var tuneBudsMediaJob: Job? = null
        private set
    private var tuneBudsMediaHotspot: TuneBudsLocalHotspot? = null
    private var tuneBudsMediaCancelled = false
    private var moyoungMediaJob: Job? = null
    private var moyoungMediaCancelled = false

    fun startEyevueMediaSync() {
        if (eyevueMediaJob?.isActive == true) return
        if (!hasBluetooth(activity) || !hasWifiP2pPermission(activity)) {
            host.ensureGlassesTransportPermissions("Eyevue media sync") {
                startEyevueMediaSync()
            }
            return
        }

        val manager = host.getOrCreateEyevueManager()
        if (!manager.isConnected()) {
            Toast.makeText(activity, "Connect to Eyevue over Bluetooth first.", Toast.LENGTH_LONG).show()
            return
        }
        if (GlassesSessionCoordinator.currentSession() != null) {
            Toast.makeText(activity, "Another glasses session is already active.", Toast.LENGTH_SHORT).show()
            return
        }

        val lease = host.acquireExclusiveGlassesSession(GlassesSession.MEDIA_SYNC) ?: return
        host.mediaSessionLease = lease
        eyevueMediaCancelled = false
        transferUi.setTransferUiVisible(true)
        transferUi.setTransferFlowLabel(GlassesSyncFlow.CUSTOM)
        transferUi.setTransferDetail("Starting Eyevue media sync...")
        transferUi.resetTransferUiState()
        transferUi.setTransferUiVisible(true)

        val transport = EyevueWifiTransport(activity)
        eyevueMediaTransport = transport
        val temporaryDirectory = File(activity.cacheDir, "eyevue_media_${System.currentTimeMillis()}")
        eyevueMediaJob = activity.lifecycleScope.launch(Dispatchers.IO) {
            var result: Result<Int>? = null
            try {
                val project = manager.awaitProject()
                    ?: throw IOException("Eyevue did not report its project/model; refusing to guess AP vs P2P")
                val profile = EyevueMediaProfile.fromProject(project)
                val sync = EyevueMediaSync(manager, transport, temporaryDirectory)
                result = sync.sync(
                    profile = profile,
                    onState = { syncState ->
                        withContext(Dispatchers.Main) {
                            if (eyevueMediaCancelled) return@withContext
                            if (syncState.total > 0) {
                                transferUi.transferTotalJpg = syncState.total
                                transferUi.transferTotalMp4 = 0
                                transferUi.transferTotalOpus = 0
                                transferUi.transferDoneJpg = syncState.completed
                                transferUi.transferDoneMp4 = 0
                                transferUi.transferDoneOpus = 0
                            }
                            transferUi.renderTransferProgress()
                            transferUi.setTransferDetail("${syncState.detail} (${profile.mode.name})")
                        }
                    },
                    onProgress = { item, downloaded, total ->
                        if (total > 0L) {
                            withContext(Dispatchers.Main) {
                                if (!eyevueMediaCancelled) {
                                    transferUi.setTransferDetail(
                                        "Downloading ${item.fileName}: " +
                                            "${downloaded / 1024} / ${total / 1024} KB",
                                    )
                                }
                            }
                        }
                    },
                    onFile = { item, file ->
                        val vendorItem = VendorMediaItem(
                            fileName = item.fileName,
                            type = when (item.type) {
                                EyevueMediaType.PHOTO -> VendorMediaType.PHOTO
                                EyevueMediaType.VIDEO -> VendorMediaType.VIDEO
                                EyevueMediaType.AUDIO -> VendorMediaType.AUDIO
                            },
                        )
                        mediaLibrary.importVendorMediaFile(file, vendorItem)
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Uncaught here, this crashed the app from lifecycleScope (Play vitals, 2.3.0:
                // IOException "did not report its project/model"); report it as a failed sync.
                Log.w("VendorMediaSync", "Eyevue media sync failed", e)
                result = Result.failure(e)
            } finally {
                withContext(Dispatchers.Main) {
                    val completed = result?.getOrNull()
                    val failureDetail = result?.exceptionOrNull()?.message
                    val cancelled = eyevueMediaCancelled
                    eyevueMediaJob = null
                    eyevueMediaTransport = null
                    transferUi.setTransferUiVisible(false)
                    host.releaseExclusiveGlassesSession(lease)
                    if (!cancelled) {
                        if (completed != null) {
                            Toast.makeText(
                                activity,
                                "Eyevue sync complete: $completed files",
                                Toast.LENGTH_LONG,
                            ).show()
                        } else {
                            Toast.makeText(
                                activity,
                                "Eyevue media sync failed: " + (failureDetail?.take(140) ?: "unknown error"),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }
            }
        }
    }

    fun stopEyevueMediaSync() {
        if (eyevueMediaJob?.isActive != true) return
        eyevueMediaCancelled = true
        host.getOrCreateEyevueManager().finishTransfer()
        eyevueMediaTransport?.disconnect()
        eyevueMediaJob?.cancel()
        transferUi.setTransferUiVisible(false)
        host.releaseExclusiveGlassesSession(host.mediaSessionLease)
        host.mediaSessionLease = null
    }

    fun startTuneBudsMediaSync() {
        if (tuneBudsMediaJob != null) return
        if (!hasBluetooth(activity) || !hasWifiP2pPermission(activity)) {
            host.ensureGlassesTransportPermissions("TuneBuds media sync") {
                startTuneBudsMediaSync()
            }
            return
        }

        val manager = host.getOrCreateTuneBudsManager()
        if (!manager.isConnected()) {
            Toast.makeText(activity, "Connect TuneBuds glasses first.", Toast.LENGTH_LONG).show()
            return
        }
        if (manager.state.value.isVideoRecording || manager.state.value.isAudioRecording ||
            host.isTuneBudsAiPhotoInProgress() || host.isImageQuestionWorkActive()
        ) {
            Toast.makeText(activity, "Stop recording or photo capture before syncing TuneBuds media.", Toast.LENGTH_LONG).show()
            return
        }
        if (GlassesSessionCoordinator.currentSession() != null) {
            Toast.makeText(activity, "Another glasses session is already active.", Toast.LENGTH_SHORT).show()
            return
        }

        val lease = host.acquireExclusiveGlassesSession(GlassesSession.MEDIA_SYNC) ?: return
        host.mediaSessionLease = lease
        tuneBudsMediaCancelled = false
        transferUi.resetTransferUiState()
        transferUi.setTransferUiVisible(true)
        transferUi.setTransferFlowLabel(GlassesSyncFlow.CUSTOM)
        transferUi.setTransferDetail("Starting TuneBuds media sync...")

        val hotspot = TuneBudsLocalHotspot(activity)
        tuneBudsMediaHotspot = hotspot
        val temporaryDirectory = File(activity.cacheDir, "tunebuds_media_${System.currentTimeMillis()}")
        tuneBudsMediaJob = activity.lifecycleScope.launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            var result: Result<Int>? = null
            try {
                val sync = TuneBudsMediaSync(manager, hotspot, temporaryDirectory, context = activity)
                result = sync.sync(
                    onState = { syncState ->
                        withContext(Dispatchers.Main) {
                            if (tuneBudsMediaCancelled) return@withContext
                            if (syncState.total > 0) {
                                transferUi.transferTotalJpg = syncState.totalsByType[TuneBudsMediaType.PHOTO] ?: 0
                                transferUi.transferTotalMp4 = syncState.totalsByType[TuneBudsMediaType.VIDEO] ?: 0
                                transferUi.transferTotalOpus = syncState.totalsByType[TuneBudsMediaType.AUDIO] ?: 0
                                transferUi.transferDoneJpg = syncState.completedByType[TuneBudsMediaType.PHOTO] ?: 0
                                transferUi.transferDoneMp4 = syncState.completedByType[TuneBudsMediaType.VIDEO] ?: 0
                                transferUi.transferDoneOpus = syncState.completedByType[TuneBudsMediaType.AUDIO] ?: 0
                            }
                            transferUi.renderTransferProgress()
                            transferUi.setTransferDetail(
                                syncState.lastError?.let { "${syncState.detail}: $it" }
                                    ?: syncState.detail,
                            )
                        }
                    },
                    onProgress = { item, downloaded, total ->
                        if (total > 0L) {
                            withContext(Dispatchers.Main) {
                                if (!tuneBudsMediaCancelled) {
                                    transferUi.setTransferDetail(
                                        "Downloading ${item.fileName}: ${downloaded / 1024} / ${total / 1024} KB",
                                    )
                                }
                            }
                        }
                    },
                    onFile = { item, file ->
                        mediaLibrary.importVendorMediaFile(
                            file,
                            VendorMediaItem(
                                fileName = item.fileName,
                                type = when (item.type) {
                                    TuneBudsMediaType.PHOTO -> VendorMediaType.PHOTO
                                    TuneBudsMediaType.VIDEO -> VendorMediaType.VIDEO
                                    TuneBudsMediaType.AUDIO -> VendorMediaType.AUDIO
                                },
                            ),
                        )
                    },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Same as Eyevue: report a thrown sync error as a failure instead of crashing.
                Log.w("VendorMediaSync", "TuneBuds media sync failed", e)
                result = Result.failure(e)
            } finally {
                withContext(Dispatchers.Main + kotlinx.coroutines.NonCancellable) {
                    val completed = result?.getOrNull()
                    val cancelled = tuneBudsMediaCancelled
                    tuneBudsMediaJob = null
                    tuneBudsMediaHotspot = null
                    transferUi.setTransferUiVisible(false)
                    host.releaseExclusiveGlassesSession(lease)
                    host.mediaSessionLease = null
                    if (!cancelled) {
                        Toast.makeText(
                            activity,
                            completed?.let { "TuneBuds sync complete: $it files" }
                                ?: "TuneBuds media sync failed. Check the transfer details and retry.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }
    }

    fun stopTuneBudsMediaSync() {
        if (tuneBudsMediaJob?.isActive != true) return
        tuneBudsMediaCancelled = true
        // The sync job owns cancellation-safe camera/hotspot cleanup and its lease.
        tuneBudsMediaJob?.cancel()
        transferUi.setTransferUiVisible(false)
    }

    fun startMoyoungW620MediaSync() {
        if (moyoungMediaJob?.isActive == true) return
        if (!hasBluetooth(activity) || !hasWifiP2pPermission(activity)) {
            host.ensureGlassesTransportPermissions("MoYoung media sync") {
                startMoyoungW620MediaSync()
            }
            return
        }

        val manager = host.getOrCreateMoyoungW620Manager()
        if (!manager.isConnected()) {
            Toast.makeText(activity, "Connect MoYoung / W620 glasses first.", Toast.LENGTH_LONG).show()
            return
        }
        if (GlassesSessionCoordinator.currentSession() != null) {
            Toast.makeText(activity, "Another glasses session is already active.", Toast.LENGTH_SHORT).show()
            return
        }

        moyoungMediaCancelled = false
        moyoungMediaJob = activity.lifecycleScope.launch {
            val storedNow = withContext(Dispatchers.IO) { manager.storeKeptMedia(::importMoyoungFile) }
            val listed = manager.newMediaCount()
            DiagnosticEvents.info(
                DiagnosticSubsystem.SYNC,
                "moyoung sync asked for",
                mapOf("listed" to (listed?.toString() ?: "no answer"), "stored_from_copy" to storedNow.toString()),
            )
            when {
                listed != 0 -> {
                    // The sync is a job of its own.
                    moyoungMediaJob = null
                    beginMoyoungW620MediaSync(manager, moyoungWifi())
                }
                storedNow > 0 -> showMoyoungMessage(moyoungComplete(storedNow))
                else -> showMoyoungMessage(MoyoungSyncTexts.nothingNew())
            }
        }
    }

    private fun moyoungComplete(files: Int) = "MoYoung / W620 sync complete: $files files"

    private fun showMoyoungMessage(message: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        ExpressiveDialogs.alert(activity, title = null, message = message, confirm = ExpressiveDialogs.Action("OK") {})
    }

    private suspend fun importMoyoungFile(file: File): Boolean {
        val type = when (file.extension.lowercase()) {
            "jpg", "jpeg", "png", "heic" -> VendorMediaType.PHOTO
            "mp4", "mov", "m4v" -> VendorMediaType.VIDEO
            else -> VendorMediaType.AUDIO
        }
        return mediaLibrary.importVendorMediaFile(file, VendorMediaItem(file.name, type))
    }

    /** The Wi-Fi name and password the glasses open for this phone. */
    private fun moyoungWifi(): MoyoungWifiCredentials {
        val prefs = MediaPrefs.MoyoungW620
        val password = MoyoungWifi.password(prefs.fileWifiPassword[activity])
        prefs.fileWifiPassword[activity] = password
        return MoyoungWifiCredentials(ssid = prefs.fileWifiSsid[activity], password = password)
    }

    private fun beginMoyoungW620MediaSync(
        manager: MoyoungW620Manager,
        wifiCredentials: MoyoungWifiCredentials,
    ) {
        if (moyoungMediaJob?.isActive == true) return

        val lease = host.acquireExclusiveGlassesSession(GlassesSession.MEDIA_SYNC) ?: return
        host.mediaSessionLease = lease
        moyoungMediaCancelled = false
        transferUi.resetTransferUiState()
        transferUi.setTransferUiVisible(true)
        transferUi.setTransferFlowLabel(GlassesSyncFlow.CUSTOM)
        transferUi.setTransferDetail("Starting MoYoung / W620 media sync...")

        moyoungMediaJob = activity.lifecycleScope.launch(Dispatchers.IO) {
            var result: Result<MoyoungTransferResult>? = null
            try {
                result = runCatching {
                    manager.downloadMedia(wifiCredentials, ::importMoyoungFile) { done, total ->
                        activity.runOnUiThread {
                            if (!moyoungMediaCancelled && total > 0) {
                                transferUi.setTransferDetail("Downloading from W620: $done / $total")
                            }
                        }
                    }
                }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    val cancelled = moyoungMediaCancelled
                    // Stop has done this already, and another sync may run by now.
                    if (!cancelled) {
                        moyoungMediaJob = null
                        transferUi.setTransferUiVisible(false)
                        host.releaseExclusiveGlassesSession(lease)
                        host.mediaSessionLease = null
                    }
                    reportMoyoungSync(result, cancelled)
                }
            }
        }
    }

    private suspend fun reportMoyoungSync(result: Result<MoyoungTransferResult>?, cancelled: Boolean) {
        val done = result?.getOrNull()
        val failure = result?.exceptionOrNull()
        DiagnosticEvents.info(
            DiagnosticSubsystem.SYNC,
            "moyoung sync ended",
            mapOf(
                "stage" to when {
                    done != null -> if (done.isComplete) "done" else "done_with_open_files"
                    cancelled -> "cancelled"
                    failure is MoyoungNothingNewException -> "nothing_new"
                    failure is MoyoungWifiRefusedException -> "wifi_${failure.refusal.name.lowercase()}"
                    else -> "failed"
                },
                "copied" to (done?.stored ?: 0).toString(),
                "skipped" to (done?.skipped?.size ?: 0).toString(),
                "not_stored" to (done?.notStored?.size ?: 0).toString(),
                "phone_full" to (done?.phoneFull ?: false).toString(),
            ),
        )
        if (failure != null && !cancelled) Log.e("MoyoungW620", "Media sync failed", failure)
        if (cancelled) return
        when {
            done != null && done.foundNothingNew || failure is MoyoungNothingNewException -> showMoyoungMessage(MoyoungSyncTexts.nothingNew())
            done != null -> {
                val problems = MoyoungSyncTexts.problems(done)
                if (problems != null) {
                    showMoyoungMessage(moyoungComplete(done.stored) + "\n" + problems)
                } else {
                    Toast.makeText(activity, moyoungComplete(done.stored), Toast.LENGTH_LONG).show()
                }
            }
            failure is MoyoungWifiRefusedException -> showMoyoungMessage(MoyoungSyncTexts.refusal(failure.refusal))
            else -> Toast.makeText(
                activity,
                "MoYoung / W620 sync failed: ${failure?.message ?: "unknown error"}",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    fun stopMoyoungW620MediaSync() {
        if (moyoungMediaJob?.isActive != true) return
        moyoungMediaCancelled = true
        host.getOrCreateMoyoungW620Manager().stopMediaSync()
        moyoungMediaJob?.cancel()
        transferUi.setTransferUiVisible(false)
        host.releaseExclusiveGlassesSession(host.mediaSessionLease)
        host.mediaSessionLease = null
    }

    /** Activity teardown: cancel running vendor sync jobs without touching the transfer UI. */
    fun cancelSyncJobsForDestroy(moyoungW620Manager: MoyoungW620Manager?) {
        if (eyevueMediaJob?.isActive == true) {
            eyevueMediaCancelled = true
            eyevueMediaTransport?.disconnect()
            eyevueMediaJob?.cancel()
        }
        if (tuneBudsMediaJob?.isActive == true) {
            tuneBudsMediaCancelled = true
            tuneBudsMediaJob?.cancel()
        }
        if (moyoungMediaJob?.isActive == true) {
            moyoungMediaCancelled = true
            moyoungW620Manager?.stopMediaSync()
            moyoungMediaJob?.cancel()
        }
    }

    fun disconnectEyevueTransport() {
        eyevueMediaTransport?.disconnect()
    }
}
