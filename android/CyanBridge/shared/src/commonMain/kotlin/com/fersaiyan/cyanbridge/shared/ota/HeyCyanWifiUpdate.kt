package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import com.fersaiyan.cyanbridge.shared.network.GlassesWifiNotify
import com.fersaiyan.cyanbridge.shared.network.session.GlassesWifiErrorAction
import com.fersaiyan.cyanbridge.shared.network.session.GlassesWifiErrorContext
import com.fersaiyan.cyanbridge.shared.network.session.GlassesWifiErrorPolicy
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The answer to the update-mode command. */
sealed interface HeyCyanUpdateMode {
    /** The glasses are ready for an update and named their hotspot. */
    data class Ready(val hotspot: AqcHotspotProtocol.HotspotCredentials) : HeyCyanUpdateMode

    /** Refused, no answer, an answer that does not say "ready", or no hotspot name. */
    data class NotReady(val reason: String) : HeyCyanUpdateMode
}

/** What the glasses fetched from the phone so far. */
data class ServedFirmware(val url: String, val requested: Boolean = false, val sentBytes: Long = 0, val complete: Boolean = false)

/** The phone's side of the update, on the platform. */
interface HeyCyanWifiUpdatePort {
    val isConnected: Boolean

    /** Receives every device notify until the update ends. */
    var onNotify: ((GlassesWifiNotify) -> Unit)?
    suspend fun enterUpdateMode(): HeyCyanUpdateMode

    /** Null when the phone joined, else why not. */
    suspend fun join(hotspot: AqcHotspotProtocol.HotspotCredentials): String?

    /** The phone's address in the glasses' network, once it has one; null after a time limit. */
    suspend fun phoneAddress(): String?

    /** Offers [image] on [address]; fails when the port cannot be opened. */
    suspend fun serve(address: String, fileName: String, image: ByteArray): () -> ServedFirmware

    /** Tells the glasses to fetch and write the image; false without a clean answer, though they may have got it. */
    suspend fun sendLink(url: String): Boolean
    suspend fun leaveUpdateMode()

    /** Ends the server and leaves the glasses' network. Never throws. */
    suspend fun close()
}

/**
 * The HeyCyan Wi-Fi chip's `.swu` over the glasses' own hotspot, in the order of Android's OtaManager.runWifiOta: update
 * mode, join, serve the file, send its address, wait for the glasses' result. Only result 1 counts as installed. Until the
 * address is sent, every problem ends it with nothing written; from then on the glasses decide, so it cannot be stopped,
 * and the phone keeps the file ready until they report or the time is up.
 */
class HeyCyanWifiUpdate(
    private val port: HeyCyanWifiUpdatePort,
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
) {
    enum class Step { ENTERING, JOINING, SENDING, WRITING }

    private var result: Boolean? = null
    private var wifiError: String? = null
    private var reportedPercent: Int? = null

    suspend fun install(
        fileName: String,
        image: ByteArray,
        cancelRequested: () -> Boolean,
        onProgress: (step: Step, percent: Int?, cancelable: Boolean) -> Unit,
    ): WifiPartOutcome {
        fileProblem(fileName, image)?.let { return WifiPartOutcome.Failed(it) }
        if (!port.isConnected) return unchanged("The Bluetooth link to the glasses is lost.")
        if (cancelRequested()) return WifiPartOutcome.Cancelled
        var modeAsked = false
        var linkSent = false
        port.onNotify = ::onNotify
        try {
            onProgress(Step.ENTERING, null, true)
            modeAsked = true
            val hotspot = when (val mode = port.enterUpdateMode()) {
                is HeyCyanUpdateMode.NotReady -> return unchanged("The glasses did not get ready for the update (${mode.reason}).")
                is HeyCyanUpdateMode.Ready -> mode.hotspot
            }
            if (cancelRequested()) return WifiPartOutcome.Cancelled
            onProgress(Step.JOINING, null, true)
            port.join(hotspot)?.let { return unchanged("The iPhone did not join the glasses' Wi-Fi ($it).") }
            val address = port.phoneAddress() ?: return unchanged("The iPhone got no address in the glasses' Wi-Fi.")
            val served = port.serve(address, fileName, image)
            wifiError?.let { return unchanged("The glasses reported a Wi-Fi problem ($it).") }
            if (!port.isConnected) return unchanged("The Bluetooth link to the glasses is lost.")
            if (cancelRequested()) return WifiPartOutcome.Cancelled
            // A result from before the file was offered says nothing about this file.
            result = null
            onProgress(Step.SENDING, 0, false)
            linkSent = true
            // Without a clean answer the glasses may still come for the file; whether they do decides.
            port.sendLink(served().url)
            return awaitResult(served, image.size, onProgress)
        } finally {
            withContext(NonCancellable) {
                port.onNotify = null
                if (modeAsked && !linkSent) runCatching { port.leaveUpdateMode() }
                port.close()
            }
        }
    }

    private suspend fun awaitResult(
        served: () -> ServedFirmware,
        size: Int,
        onProgress: (Step, Int?, Boolean) -> Unit,
    ): WifiPartOutcome {
        val startedAt = clock()
        var shown: Pair<Step, Int?>? = null
        while (true) {
            val file = served()
            when (result) {
                // The glasses cannot have written a file they never read to its end.
                true -> return if (file.complete) WifiPartOutcome.Installed else unknown("The glasses reported success before they had the whole file.")
                false -> return WifiPartOutcome.Failed(
                    "The glasses reported that the Wi-Fi part did not install. Keep them charged, reconnect them and check their firmware versions before anything else.",
                )
                null -> Unit
            }
            val waited = clock() - startedAt
            if (!file.requested) {
                wifiError?.let { return unchanged("The glasses reported a Wi-Fi problem ($it).") }
                if (!port.isConnected) return unchanged("The Bluetooth link to the glasses is lost.")
                if (waited > REQUEST_TIMEOUT_MS) return unchanged("The glasses never fetched the file.")
            }
            if (waited > RESULT_TIMEOUT_MS) return unknown("The glasses did not confirm the update.")
            val now = if (file.complete) {
                Step.WRITING to reportedPercent
            } else {
                Step.SENDING to (file.sentBytes * 100 / size).toInt()
            }
            if (now != shown) {
                shown = now
                onProgress(now.first, now.second, false)
            }
            delay(POLL_MS)
        }
    }

    private fun onNotify(notify: GlassesWifiNotify) {
        when (notify) {
            is GlassesWifiNotify.OtaResult -> result = notify.succeeded
            is GlassesWifiNotify.OtaProgress -> reportedPercent = notify.percent.takeIf { it in 0..100 }
            is GlassesWifiNotify.WifiError ->
                if (GlassesWifiErrorPolicy.decide(GlassesWifiErrorContext.OTA, notify.code, sessionActive = true) == GlassesWifiErrorAction.FAIL_OTA) {
                    wifiError = "code ${notify.code}" + (notify.reasonDescription?.let { ", $it" } ?: "")
                }
            is GlassesWifiNotify.GlassesIp, is GlassesWifiNotify.GlassesIpTooShort, is GlassesWifiNotify.Other -> Unit
        }
    }

    private fun unchanged(reason: String) = WifiPartOutcome.Failed("$reason Nothing was written; the glasses keep their Wi-Fi firmware.")

    private fun unknown(reason: String) = WifiPartOutcome.Failed(
        "$reason Leave the glasses on and near the iPhone for five minutes, reconnect them and check their firmware versions. Do not send the file again before that.",
    )

    companion object {
        const val POLL_MS = 500L
        const val REQUEST_TIMEOUT_MS = 60_000L

        /** Android's limit for download and writing. */
        const val RESULT_TIMEOUT_MS = 300_000L
        private const val MIN_BYTES = 64 * 1024

        /** Why this cannot be a HeyCyan Wi-Fi image; null when it can. The archive starts with its cpio number. */
        fun fileProblem(fileName: String, image: ByteArray): String? = when {
            !fileName.endsWith(".swu", ignoreCase = true) || fileName.any { !it.isLetterOrDigit() && it !in "._-" } ->
                "The HeyCyan Wi-Fi image must be a .swu file with a plain name."
            image.size < MIN_BYTES -> "The Wi-Fi firmware file is incomplete."
            !image.decodeToString(0, 6).let { it == "070701" || it == "070702" } -> "This is not a HeyCyan Wi-Fi firmware file."
            else -> null
        }
    }
}
