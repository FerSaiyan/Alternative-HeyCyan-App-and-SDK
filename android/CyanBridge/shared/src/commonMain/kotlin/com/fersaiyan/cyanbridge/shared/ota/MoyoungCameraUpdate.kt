package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.glasses.MoyoungWifiRefusal
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile

/** What the glasses say during an update of their camera chip. */
sealed interface MoyoungCameraEvent {
    /** Where they are in their own network, as a web address. */
    data class Address(val url: String) : MoyoungCameraEvent
    data class Refused(val refusal: MoyoungWifiRefusal) : MoyoungCameraEvent
    data class Progress(val percent: Int) : MoyoungCameraEvent
    data object Installed : MoyoungCameraEvent
    data class Failed(val detail: String) : MoyoungCameraEvent

    companion object {
        /** From the iPhone's MoyoungGlassesBridge.swift: a word and, after a space, its value; null when it is neither. */
        fun parse(text: String): MoyoungCameraEvent? {
            val value = text.substringAfter(' ', "")
            return when (text.substringBefore(' ')) {
                "address" -> Address(value)
                "refused" -> Refused(MoyoungWifiRefusal.of(value))
                "progress" -> value.toIntOrNull()?.let(::Progress)
                "installed" -> Installed
                "failed" -> Failed(value)
                else -> null
            }
        }
    }
}

/** The phone's side of the update, on the platform. */
interface MoyoungCameraUpdatePort {
    val isConnected: Boolean

    /** Receives everything the glasses say until the update ends. */
    var onEvent: ((MoyoungCameraEvent) -> Unit)?

    /** Asks for the update mode, in which the glasses open their hotspot; false when the command was not sent. */
    suspend fun enterUpdateMode(): Boolean

    /** Null when the phone joined, else why not. */
    suspend fun join(): String?

    /** The user declined the last [join]: they are not asked again. */
    val joinDeclined: Boolean

    /** The phone's address in the glasses' network ([glassesHost] when they told it), or null after a time limit. */
    suspend fun phoneAddress(glassesHost: String?): String?

    /** Offers [image] on [address]; fails when the port cannot be opened. */
    suspend fun serve(address: String, fileName: String, image: ByteArray): () -> ServedFirmware

    /** Tells the glasses to fetch and write the image. */
    suspend fun sendAddress(url: String, size: Int): Boolean

    /** Closes the glasses' hotspot. */
    suspend fun leaveUpdateMode()

    /** Ends the server and leaves the glasses' network. Never throws. */
    suspend fun close()
}

/**
 * The image for the camera chip of MoYoung glasses over their own hotspot, in the order of MoYoung's sample app: update
 * mode, join, serve the file, send its address, wait. Until the address is sent every problem ends it with nothing written;
 * from then on the glasses decide, so it cannot be stopped. Whether it worked is up to the version they report afterwards.
 */
class MoyoungCameraUpdate(
    private val port: MoyoungCameraUpdatePort,
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
) {
    enum class Step { ENTERING, JOINING, SENDING, WRITING }

    sealed interface Result {
        /** The glasses have the image: [confirmed] when they said that they installed it. */
        data class Sent(val confirmed: Boolean) : Result
        data class Failed(val message: String) : Result

        /** Stopped before the glasses knew of the image. */
        data object Cancelled : Result
    }

    // The glasses' events may come from another thread.
    @Volatile private var address: String? = null
    @Volatile private var refused: String? = null
    @Volatile private var installed = false
    @Volatile private var failed: String? = null
    @Volatile private var percent: Int? = null
    @Volatile private var lastSignAt = 0L
    private var served: (() -> ServedFirmware)? = null

    suspend fun install(
        fileName: String,
        image: ByteArray,
        cancelRequested: () -> Boolean,
        onProgress: (step: Step, percent: Int?, cancelable: Boolean) -> Unit,
    ): Result {
        if (!port.isConnected) return unchanged("The Bluetooth link to the glasses is lost.")
        if (cancelRequested()) return Result.Cancelled
        var result: Result? = null
        port.onEvent = ::onEvent
        try {
            onProgress(Step.ENTERING, null, true)
            offer(fileName, image, cancelRequested, onProgress)?.let { return it }
            // From here on the glasses decide; leaving them alone with a half-sent file would be worse than waiting.
            return withContext(NonCancellable) { send(checkNotNull(served), image.size, onProgress) }.also { result = it }
        } finally {
            withContext(NonCancellable) {
                port.onEvent = null
                // Without their answer the glasses may still be writing: their hotspot is left alone.
                if (result != Result.Sent(confirmed = false)) runCatching { port.leaveUpdateMode() }
                port.close()
            }
        }
    }

    /** Everything before the address of the file; null when the file is ready for the glasses. */
    private suspend fun offer(
        fileName: String,
        image: ByteArray,
        cancelRequested: () -> Boolean,
        onProgress: (Step, Int?, Boolean) -> Unit,
    ): Result? {
        fun stopped(): Result? = when {
            cancelRequested() -> Result.Cancelled
            refused != null -> unchanged("The glasses refused the update: $refused.")
            !port.isConnected -> unchanged("The Bluetooth link to the glasses is lost.")
            else -> null
        }
        if (!port.enterUpdateMode()) return unchanged("The glasses did not get ready for the update.")
        waitUntil(ACCESS_POINT_START_MS) { stopped() != null }
        stopped()?.let { return it }

        onProgress(Step.JOINING, null, true)
        var tries = 0
        while (true) {
            val problem = port.join() ?: break
            stopped()?.let { return it }
            if (++tries >= JOIN_TRIES || port.joinDeclined) return unchanged("The phone did not join the glasses' Wi-Fi ($problem).")
            delay(SETTLE_MS)
        }
        // MoYoung's sample app goes on without the glasses' address; with it the phone can tell whose network it is in.
        waitUntil(ADDRESS_TIMEOUT_MS) { address != null || stopped() != null }
        stopped()?.let { return it }
        val phone = port.phoneAddress(address?.let(::hostOf)) ?: return unchanged("The phone got no address in the glasses' Wi-Fi.")
        served = try {
            port.serve(phone, fileName, image)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            return unchanged("The phone could not offer the file (${error.message}).")
        }
        return stopped()
    }

    private suspend fun send(served: () -> ServedFirmware, size: Int, onProgress: (Step, Int?, Boolean) -> Unit): Result {
        // Nothing they reported before says anything about this file.
        installed = false
        failed = null
        percent = null
        onProgress(Step.SENDING, 0, false)
        lastSignAt = clock()
        if (!port.sendAddress(served().url, size)) return unchanged("The glasses did not take the address of the firmware.")
        return awaitResult(served, size, onProgress)
    }

    private suspend fun awaitResult(served: () -> ServedFirmware, size: Int, onProgress: (Step, Int?, Boolean) -> Unit): Result {
        val startedAt = clock()
        var file = served()
        var shown: Pair<Step, Int?>? = null
        while (true) {
            val now = served()
            if (now != file) lastSignAt = clock()
            file = now
            if (installed) return Result.Sent(confirmed = true)
            failed?.let { return Result.Failed("The glasses reported that the camera firmware did not install ($it). $CHECK_FIRST") }
            if (!file.requested && percent == null) {
                refused?.let { return unchanged("The glasses refused the update: $it.") }
                if (!port.isConnected) return unchanged("The Bluetooth link to the glasses is lost.")
                if (clock() - startedAt > REQUEST_TIMEOUT_MS) return unchanged("The glasses never fetched the file.")
            } else if (clock() - lastSignAt > SILENCE_MS) {
                return if (file.complete) Result.Sent(confirmed = false) else Result.Failed("The glasses stopped fetching the camera firmware. $CHECK_FIRST")
            }
            val step = if (file.complete || percent != null) {
                Step.WRITING to percent
            } else {
                Step.SENDING to (file.sentBytes * 100 / size.coerceAtLeast(1)).toInt()
            }
            if (step != shown) {
                shown = step
                onProgress(step.first, step.second, false)
            }
            delay(POLL_MS)
        }
    }

    private suspend fun waitUntil(limitMs: Long, done: () -> Boolean) {
        val startedAt = clock()
        while (!done() && clock() - startedAt < limitMs) delay(POLL_MS)
    }

    private fun onEvent(event: MoyoungCameraEvent) {
        lastSignAt = clock()
        when (event) {
            is MoyoungCameraEvent.Address -> address = event.url
            is MoyoungCameraEvent.Refused -> refused = when (event.refusal) {
                MoyoungWifiRefusal.LOW_BATTERY -> "their battery is too low"
                MoyoungWifiRefusal.BUSY -> "they are busy"
                MoyoungWifiRefusal.NOT_STARTED -> "they did not open their Wi-Fi"
            }
            is MoyoungCameraEvent.Progress -> percent = event.percent.coerceIn(0, 100)
            MoyoungCameraEvent.Installed -> installed = true
            is MoyoungCameraEvent.Failed -> failed = event.detail.ifBlank { "no reason given" }
        }
    }

    private fun unchanged(reason: String) = Result.Failed("$reason Nothing was written; the glasses keep their camera firmware.")

    companion object {
        const val POLL_MS = 500L

        /** As for a media sync: the access point needs this long before the phone can join. */
        const val ACCESS_POINT_START_MS = 5_000L
        const val JOIN_TRIES = 3
        const val SETTLE_MS = 2_000L
        const val ADDRESS_TIMEOUT_MS = 10_000L
        const val REQUEST_TIMEOUT_MS = 60_000L

        /** Android's limit for glasses that report nothing any more. */
        const val SILENCE_MS = 120_000L
        private const val CHECK_FIRST = "Keep them charged, reconnect them and check their versions before anything else."

        /** `192.168.1.1` of `http://192.168.1.1:80/files`; null when it is no web address with an IPv4 host. */
        fun hostOf(url: String): String? = Regex("https?://(\\d{1,3}(?:\\.\\d{1,3}){3})(?::\\d+)?(?:/.*)?").matchEntire(url.trim())?.groupValues?.get(1)
    }
}
