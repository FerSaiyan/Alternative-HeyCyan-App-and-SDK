package com.fersaiyan.cyanbridge.devices.njy

import android.util.Log
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.media.sync.GlassesMediaLibrary
import com.fersaiyan.cyanbridge.media.sync.TransferProgressPresenter
import com.fersaiyan.cyanbridge.media.sync.VendorMediaItem
import com.fersaiyan.cyanbridge.media.sync.VendorMediaType
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyMediaKind
import com.fersaiyan.cyanbridge.shared.devices.njy.NjyMediaManifest
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSyncFlow
import com.fersaiyan.cyanbridge.ui.main.MainScreenHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** The dashboard's media sync for Microwear W AI glasses: progress, gallery import and the session lease. */
internal class NjyMediaSync(private val screen: MainScreenHost, private val manager: NjyManager) {
    private val activity get() = screen.activity
    private val transferUi = TransferProgressPresenter({ screen.binding }, screen::updateDashboardState)
    private val mediaLibrary by lazy { GlassesMediaLibrary(activity) }
    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) return

        if (!manager.isConnected()) {
            toast("Connect the Microwear W AI glasses first.")
            return
        }

        val lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.MEDIA_SYNC)
        if (lease == null) {
            toast("Another glasses session is still running.")
            return
        }

        transferUi.resetTransferUiState()
        transferUi.setTransferUiVisible(true)
        transferUi.setTransferFlowLabel(GlassesSyncFlow.CUSTOM)

        val temporaryDirectory = File(activity.cacheDir, "njy_media_${System.currentTimeMillis()}")
        job = activity.lifecycleScope.launch {
            val outcome = runCatching { NjyMediaTransfer(activity, manager, temporaryDirectory).run(progress) }

            // Stop cancels this job; the lease and the progress panel still have to be given back.
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { temporaryDirectory.deleteRecursively() }
                transferUi.setTransferUiVisible(false)
                GlassesSessionCoordinator.release(lease)
                manager.requestMediaCount()
                report(outcome)
            }
        }
    }

    fun stop() {
        job?.cancel()
    }

    private fun report(outcome: Result<Int>) {
        val failure = outcome.exceptionOrNull()
        // A timeout is a failure to report; only Stop and a closing screen end the sync silently.
        if (failure is CancellationException && failure !is TimeoutCancellationException) return

        if (failure != null) {
            Log.e(TAG, "Media sync failed", failure)
            toast("Microwear W AI sync failed: ${failure.message ?: "unknown error"}")
            return
        }

        Log.i(TAG, "Media sync complete: ${outcome.getOrNull()} files")
        toast("Microwear W AI sync complete: ${outcome.getOrNull()} files")
    }

    private val progress = object : NjyMediaTransfer.Listener {
        override suspend fun onStatus(status: String) = onMain { transferUi.setTransferDetail(status) }

        override suspend fun onFileList(fileNames: List<String>) = onMain {
            val kinds = fileNames.mapNotNull(NjyMediaManifest::kindOf)

            transferUi.transferTotalJpg = kinds.count { it == NjyMediaKind.PHOTO }
            transferUi.transferTotalMp4 = kinds.count { it == NjyMediaKind.VIDEO }
            transferUi.transferTotalOpus = kinds.count { it == NjyMediaKind.AUDIO }
            transferUi.renderTransferProgress()
        }

        override suspend fun onFileDownloaded(file: File): Boolean {
            val type = NjyMediaManifest.kindOf(file.name)?.let(::vendorType) ?: return false
            val imported = mediaLibrary.importVendorMediaFile(file, VendorMediaItem(file.name, type))

            onMain {
                when (type) {
                    VendorMediaType.PHOTO -> transferUi.transferDoneJpg++
                    VendorMediaType.VIDEO -> transferUi.transferDoneMp4++
                    VendorMediaType.AUDIO -> transferUi.transferDoneOpus++
                }
                transferUi.renderTransferProgress()
            }

            return imported
        }
    }

    private fun vendorType(kind: NjyMediaKind): VendorMediaType = when (kind) {
        NjyMediaKind.PHOTO -> VendorMediaType.PHOTO
        NjyMediaKind.VIDEO -> VendorMediaType.VIDEO
        NjyMediaKind.AUDIO -> VendorMediaType.AUDIO
    }

    private suspend fun onMain(update: () -> Unit) = withContext(Dispatchers.Main) { update() }

    private fun toast(message: String) {
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    private companion object {
        const val TAG = "NjyMediaSync"
    }
}
