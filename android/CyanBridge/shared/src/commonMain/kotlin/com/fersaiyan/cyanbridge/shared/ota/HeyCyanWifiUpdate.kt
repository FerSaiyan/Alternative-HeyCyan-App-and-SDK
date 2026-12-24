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

    /** The user declined the last [join]: they are not asked again. */
    val joinDeclined: Boolean

    /** The phone's address in the network of [glassesIp], once it has one; null after a time limit. */
    suspend fun phoneAddress(glassesIp: String): String?

    /** Leaves the glasses' network before another try. */
    suspend fun leaveNetwork()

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
 * mode, join, wait until the glasses saw the phone join, serve the file, send its address, wait for the glasses' result.
 * The glasses close their hotspot about half a minute after opening it when nobody joins, which the first "Join" question
 * can take, so joining gets [JOIN_TRIES] tries. Only result 1 counts as installed. Until the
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

    /** The glasses' own address; they report it once a phone joined their hotspot. */
    private var glassesIp: String? = null

    /** The glasses ended the update mode by themselves. */
    private var modeEnded = false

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
            var joined: String? = null
            var tries = 0
            while (joined == null) {
                onProgress(Step.ENTERING, null, true)
                modeAsked = true
                glassesIp = null
                modeEnded = false
                val hotspot = when (val mode = port.enterUpdateMode()) {
                    is HeyCyanUpdateMode.NotReady -> return unchanged("The glasses did not get ready for the update (${mode.reason}).")
                    is HeyCyanUpdateMode.Ready -> mode.hotspot
                }
                val openedAt = clock()
                if (cancelRequested()) return WifiPartOutcome.Cancelled
                onProgress(Step.JOINING, null, true)
                val problem = port.join(hotspot)?.let { "The iPhone did not join the glasses' Wi-Fi ($it)." } ?: run {
                    val ip = awaitGlassesIp(cancelRequested)
                    joined = ip?.let { port.phoneAddress(it) }
                    when {
                        joined != null -> null
                        ip == null -> "The glasses did not see the iPhone in their Wi-Fi."
                        else -> "The iPhone got no address in the glasses' Wi-Fi."
                    }
                } ?: break
                if (cancelRequested()) return WifiPartOutcome.Cancelled
                if (++tries >= JOIN_TRIES || port.joinDeclined) return unchanged(problem)
                port.leaveNetwork()
                // They take no other command until their own time limit ended the mode.
                while (!modeEnded && clock() - openedAt < MODE_LIMIT_MS) {
                    if (cancelRequested()) return WifiPartOutcome.Cancelled
                    if (!port.isConnected) return unchanged("The Bluetooth link to the glasses is lost.")
                    delay(POLL_MS)
                }
                delay(SETTLE_MS)
            }
            val address = checkNotNull(joined)
            delay(SETTLE_MS)
            val served = port.serve(address, fileName, image)
            wifiError?.let { return unchanged("The glasses reported a Wi-Fi problem ($it).") }
            if (modeEnded) return unchanged("The glasses ended the update before it began.")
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

    private suspend fun awaitGlassesIp(cancelRequested: () -> Boolean): String? {
        val startedAt = clock()
        while (glassesIp == null && !modeEnded && !cancelRequested() && port.isConnected && clock() - startedAt < SEEN_TIMEOUT_MS) delay(POLL_MS)
        return glassesIp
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
            is GlassesWifiNotify.OtaProgress -> reportedPercent = notify.installPercent?.takeIf { it in 0..100 }
            is GlassesWifiNotify.WifiError -> {
                if (notify.reason != null) modeEnded = true
                if (GlassesWifiErrorPolicy.decide(GlassesWifiErrorContext.OTA, notify.code, sessionActive = true) == GlassesWifiErrorAction.FAIL_OTA) {
                    wifiError = "code ${notify.code}" + (notify.reasonDescription?.let { ", $it" } ?: "")
                }
            }
            is GlassesWifiNotify.GlassesIp -> glassesIp = notify.ip
            is GlassesWifiNotify.GlassesIpTooShort, is GlassesWifiNotify.Other -> Unit
        }
    }

    private fun unchanged(reason: String) = WifiPartOutcome.Failed("$reason Nothing was written; the glasses keep their Wi-Fi firmware.")

    private fun unknown(reason: String) = WifiPartOutcome.Failed(
        "$reason Leave the glasses on and near the iPhone for five minutes, reconnect them and check their firmware versions. Do not send the file again before that.",
    )

    companion object {
        const val POLL_MS = 500L
        const val JOIN_TRIES = 3

        /** From joining to the glasses' report of it. */
        const val SEEN_TIMEOUT_MS = 15_000L

        /** The glasses end the update mode after about 31 s without a phone. */
        const val MODE_LIMIT_MS = 35_000L
        const val SETTLE_MS = 1_000L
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
