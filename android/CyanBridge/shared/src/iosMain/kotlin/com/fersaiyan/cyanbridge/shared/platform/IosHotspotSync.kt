package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.GlassesHttpReply
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.GlassesTransferUiState
import com.fersaiyan.cyanbridge.shared.media.GlassesMediaTypes
import com.fersaiyan.cyanbridge.shared.persistence.MediaRecordEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.getString
import platform.UIKit.UIApplication

/** [skipped]: files left out; [stoppedBy]: why it ended before the last file; [note]: one more line for the user. */
internal class HotspotSyncOutcome(val total: Int, val skipped: List<String>, val stoppedBy: String?, val note: String? = null)

/**
 * "Sync data" over the glasses' own hotspot, as far as it is the same for every family: the exclusive session, the
 * progress card, the result with Photos, and the report. The glasses always leave Wi-Fi mode, also after Stop. Nothing
 * is deleted on the glasses. Main thread only. (EyeVue's and HeyCyan's syncs came before this and do the same.)
 */
internal abstract class IosHotspotSync(
    private val family: String,
    private val scope: CoroutineScope,
    private val host: IosGlassesHost,
) {
    private var job: Job? = null

    /** Hides a finished sync's card (as HeyCyan's sync does). */
    private var dismissJob: Job? = null

    /** The files the current sync brought over. */
    protected abstract val kept: List<MediaRecordEntity>

    /** Null when the glasses' Wi-Fi is ours now, else what the user reads. */
    protected abstract suspend fun claim(): String?

    /** Opens the hotspot, joins it and copies the files. Throws when it cannot, see [message]. */
    protected abstract suspend fun copyFiles(): HotspotSyncOutcome

    /** Ends Wi-Fi mode and leaves the network, also when [copyFiles] failed or was cancelled. */
    protected abstract suspend fun release()

    /** What the user reads for an [error] of [copyFiles]; null: its own message. */
    protected open suspend fun message(error: Exception): String? = null

    protected open fun reportFields(): Map<String, String> = emptyMap()

    protected open suspend fun afterwards() = Unit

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

    protected fun step(text: String) = card(text, null)

    /** The progress of the copies; [downloaded] is the loaded text for it. */
    protected fun progress(downloaded: String, done: Int, total: Int) {
        if (total > 0) card(downloaded.fillResourceArgs(done, total), done.toFloat() / total)
    }

    private fun card(text: String, progress: Float?) = host.updateDashboard {
        it.copy(transfer = it.transfer.copy(isVisible = true, detail = text, progress = progress))
    }

    /** The card stays with [text] and a Close button. */
    private fun finished(text: String, progress: Float? = null) = host.updateDashboard {
        it.copy(transfer = it.transfer.copy(isVisible = true, detail = text, progress = progress, isFinished = true))
    }

    private suspend fun run() {
        val flow = getString(Res.string.i18n_ios_glasses_sync_flow_hotspot)
        host.updateDashboard { it.copy(agentLastError = "", transfer = GlassesTransferUiState(isVisible = true, flowLabel = flow)) }
        val lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.MEDIA_SYNC)
            ?: return finished(getString(Res.string.i18n_ios_eyevue_wifi_in_use))
        val refusal = claim()
        if (refusal != null) {
            GlassesSessionCoordinator.release(lease)
            return finished(refusal)
        }
        val startedAt = platformElapsedRealtimeMillis()
        // A locked iPhone suspends the app and drops the glasses' Wi-Fi in the middle of a long video.
        val application = UIApplication.sharedApplication
        val keptAwake = application.idleTimerDisabled
        application.idleTimerDisabled = true
        val background = IosBackgroundExecution.begin("$family media sync")
        var outcome: HotspotSyncOutcome? = null
        var failure: String? = null
        try {
            outcome = copyFiles()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            PlatformLogger.w(TAG, "$family media sync failed", error)
            failure = message(error) ?: error.message ?: getString(Res.string.i18n_ios_glasses_sync_failed)
        } finally {
            withContext(NonCancellable) {
                release()
                GlassesSessionCoordinator.release(lease)
                application.idleTimerDisabled = keptAwake
                IosBackgroundExecution.end(background, "media sync ended")
                report(outcome, failure, platformElapsedRealtimeMillis() - startedAt)
            }
        }
        showResult(outcome, failure)
        afterwards()
    }

    private suspend fun showResult(outcome: HotspotSyncOutcome?, failure: String?) {
        if (outcome == null) return finished(failure ?: getString(Res.string.i18n_ios_glasses_sync_failed))
        if (outcome.total == 0) {
            return finished(listOfNotNull(getString(Res.string.i18n_ios_eyevue_sync_empty).takeIf { outcome.note == null }, outcome.note).joinToString("\n"), 1f)
        }
        val files = kept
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
            outcome.stoppedBy,
            getString(Res.string.i18n_ios_glasses_sync_complete_saved, files.size, inPhotos)
                .takeIf { outcome.stoppedBy == null || files.isNotEmpty() },
            outcome.skipped.takeIf { it.isNotEmpty() }?.let { getString(Res.string.i18n_ios_glasses_sync_left_out, it.joinToString()) },
            outcome.note,
            getString(Res.string.i18n_ios_eyevue_sync_kept),
        )
        val complete = outcome.stoppedBy == null && outcome.skipped.isEmpty()
        finished(lines.joinToString("\n"), if (complete) 1f else null)
        // With files left out the card stays until closed, so their names can be read.
        if (complete) dismissJob = scope.launch {
            delay(RESULT_VISIBLE_MS)
            host.updateDashboard { state -> if (state.transfer.isFinished) state.copy(transfer = GlassesTransferUiState()) else state }
        }
    }

    private fun report(outcome: HotspotSyncOutcome?, failure: String?, elapsedMs: Long) {
        val fields = mapOf(
            "listed" to (outcome?.total?.toString() ?: "?"),
            "copied" to kept.size.toString(),
            "left_out" to (outcome?.skipped?.size?.toString() ?: "?"),
            "stopped_by" to (failure ?: outcome?.stoppedBy ?: if (outcome == null) "cancelled" else "-"),
            "s" to (elapsedMs / 1_000).toString(),
        ) + reportFields()
        PlatformLogger.i(TAG, "$family media sync ended: $fields")
        if (outcome != null && outcome.stoppedBy == null && outcome.skipped.isEmpty()) {
            DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "$family sync ended", fields)
        } else {
            DiagnosticEvents.warn(DiagnosticSubsystem.SYNC, "$family sync incomplete", fields)
        }
    }

    private companion object {
        const val TAG = "IosHotspotSync"
        const val RESULT_VISIBLE_MS = 6_000L
    }
}

/** The phone's side of a glasses hotspot: join, find the web server, leave. */
internal class IosGlassesNetwork(private val headers: Map<String, String> = emptyMap()) {
    private val http = PlatformHttpClient()
    private val network: IosWifiP2pManager?
        get() = if (CyanBridgeServices.isInitialized()) CyanBridgeServices.wifiP2pManager as? IosWifiP2pManager else null

    /** The user declined the last [join] question. */
    val joinDeclined: Boolean get() = network?.joinDeclined == true

    /** Asks iOS to join; null when it accepted, else its reason. */
    suspend fun join(ssid: String, password: String): String? {
        val wifi = network ?: return "Wi-Fi is not available"
        var error: String? = "no answer to the join question"
        withTimeoutOrNull(JOIN_TIMEOUT_MS) { error = wifi.requestHotspotJoin(ssid, password) }
        if (error == null) wifi.markConnected()
        return error
    }

    /** iOS cannot join by itself: how the user does it. */
    suspend fun askUserToJoin(ssid: String, password: String) = IosMediaPlatform.showCopyAlert(
        title = getString(Res.string.i18n_ios_glasses_join_wifi_title),
        message = getString(Res.string.i18n_ios_eyevue_join_instructions, ssid, password),
        copyTitle = getString(Res.string.i18n_ios_glasses_copy_password),
        copyValue = password,
    )

    /** The phone's Wi-Fi address belongs to the same network as [host]. */
    fun isOnNetworkOf(host: String): Boolean {
        val phone = IosNetworkInterfaces.wifiIpv4() ?: return false
        val own = octets(phone.address) ?: return false
        val other = octets(host) ?: return false
        val mask = phone.netmask?.let(::octets) ?: listOf(255, 255, 255, 0)
        return own != other && (0..3).all { own[it] and mask[it] == other[it] and mask[it] }
    }

    /** Null without an answer within [GET_TIMEOUT_MS]. */
    suspend fun get(url: String): GlassesHttpReply? = try {
        withTimeoutOrNull(GET_TIMEOUT_MS) { http.get(url, headers + ("Cache-Control" to "no-cache")) }
            ?.let { GlassesHttpReply(it.statusCode, it.body) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        null
    }

    suspend fun leave() {
        network?.disconnect()
    }

    private fun octets(address: String): List<Int>? =
        address.split('.').mapNotNull { it.toIntOrNull()?.takeIf { value -> value in 0..255 } }.takeIf { it.size == 4 }

    private companion object {
        /** The user has to answer iOS's "Join Wi-Fi network?" in it. */
        const val JOIN_TIMEOUT_MS = 45_000L
        const val GET_TIMEOUT_MS = 8_000L
    }
}
