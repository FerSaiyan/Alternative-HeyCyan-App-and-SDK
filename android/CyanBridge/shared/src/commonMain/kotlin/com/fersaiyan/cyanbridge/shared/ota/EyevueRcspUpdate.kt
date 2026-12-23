package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.devices.eyevue.JieliRcsp
import com.fersaiyan.cyanbridge.shared.devices.eyevue.RcspOtaSender
import com.fersaiyan.cyanbridge.shared.devices.eyevue.RcspTargetInfo
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyFirmwareRules
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/** The JieLi update service (AE00) of the connected glasses. */
interface RcspLink {
    val isConnected: Boolean

    /** This link passed the RCSP authentication; false again on every new link. */
    var authenticated: Boolean

    /** Receives every AE02 notification while set. */
    var onBytes: ((ByteArray) -> Unit)?

    /** Finds the service and turns its notifications on; false when the glasses have none. */
    suspend fun enable(): Boolean

    /** Writes [data] in pieces the link accepts, in order; false when it could not all be written. */
    suspend fun write(data: ByteArray): Boolean

    /** Ends this link and tries once to open a new one to the same glasses. */
    suspend fun reopen(): Boolean
}

/**
 * Runs [RcspOtaSender] over an [RcspLink]: Android's EyevueManager.runRcsp for the iPhone. The glasses lead: they ask
 * for each block and say where to go on after a lost link. Different from Android:
 * - a request to stop is not honoured while the restarted glasses authenticate again: by then they run the update mode
 *   or the new firmware, so stopping there would leave them without one, or report a finished update as stopped;
 * - a link lost while the app was writing is reopened like one lost while it was waiting (Android ends the update);
 * - at most [MAX_LOST_LINKS] links lost outside the planned restarts;
 * - a transfer that is given up while it can still be ended is ended with the glasses' own exit command;
 * - "installed" needs the restarted glasses to report the version.
 */
class EyevueRcspUpdate(private val link: RcspLink, private val random: Random = Random.Default) {
    sealed interface Event {
        /** [cancelable]: stopping now keeps the installed firmware. */
        data class Sending(val percent: Int, val cancelable: Boolean) : Event
        data object Restarting : Event
    }

    /** Model and version over RCSP; null when the glasses do not answer. Changes nothing on the glasses. */
    suspend fun readInfo(): RcspTargetInfo? {
        val sender = RcspOtaSender(ByteArray(0), readInfoOnly = true, random = random)
        return if (run(sender, mayReopen = false, INFO_TIMEOUT_MS, { false }, {}) == OK) sender.info else null
    }

    suspend fun install(
        image: ByteArray,
        targetVersion: String?,
        cancelRequested: () -> Boolean,
        onEvent: (Event) -> Unit,
    ): FirmwareInstallOutcome {
        val sender = RcspOtaSender(image, random = random)
        return when (val result = run(sender, mayReopen = true, IDLE_TIMEOUT_MS, cancelRequested, onEvent)) {
            OK -> confirm(sender, targetVersion)
            NOT_BACK -> FirmwareInstallOutcome.Unconfirmed
            "error: cancelled" -> FirmwareInstallOutcome.Cancelled
            else -> FirmwareInstallOutcome.Failed(describe(result.removePrefix("error: ")))
        }
    }

    private fun confirm(sender: RcspOtaSender, targetVersion: String?): FirmwareInstallOutcome {
        val after = sender.info.version?.let(::shortVersion) ?: return FirmwareInstallOutcome.Unconfirmed
        if (targetVersion != null && FamilyFirmwareRules.compareVersions(after, targetVersion) != 0) {
            return FirmwareInstallOutcome.Failed("The glasses still report firmware $after, not $targetVersion.")
        }
        return FirmwareInstallOutcome.Installed(after)
    }

    private suspend fun run(
        sender: RcspOtaSender,
        mayReopen: Boolean,
        idleTimeoutMs: Long,
        cancelRequested: () -> Boolean,
        onEvent: (Event) -> Unit,
    ): String {
        val incoming = Channel<ByteArray>(Channel.UNLIMITED)
        link.onBytes = { incoming.trySend(it) }
        suspend fun flush(): Boolean {
            // Remember a passed authentication before writing: the next session on this link reuses it.
            if (sender.linkAuthenticated) link.authenticated = true
            return sender.drainOutbox().all { link.write(it) }
        }
        try {
            if (!link.isConnected || !link.enable()) return NO_SERVICE
            sender.onConnected(linkAuthenticated = link.authenticated)
            if (!flush()) return WRITE_FAILED
            var lastPercent = -1
            var lostLinks = 0
            var reopened = false
            fun canStop() = sender.canCancel && (!reopened || sender.state == RcspOtaSender.State.TRANSFER)
            while (sender.state != RcspOtaSender.State.DONE) {
                if (cancelRequested() && canStop() && sender.cancel()) {
                    flush()
                    return "error: cancelled"
                }
                val restarting = sender.state == RcspOtaSender.State.RECONNECT || sender.state == RcspOtaSender.State.REBOOTING
                val wait = if (restarting) RESTART_WAIT_MS else idleTimeoutMs
                var data: ByteArray? = null
                var waited = 0L
                while (data == null && waited < wait && !(cancelRequested() && canStop()) &&
                    (restarting || waited == 0L || link.isConnected)
                ) {
                    val slice = minOf(CANCEL_POLL_MS, wait - waited)
                    data = withTimeoutOrNull(slice) { incoming.receive() }
                    waited += slice
                }
                if (data == null && cancelRequested() && canStop()) continue
                if (data != null) {
                    sender.onBytes(data)
                    if (!flush() && !restarting && link.isConnected) return giveUp(sender, WRITE_FAILED, ::flush)
                    sender.progressPercent?.takeIf { it != lastPercent && sender.state == RcspOtaSender.State.TRANSFER }?.let {
                        lastPercent = it
                        onEvent(Event.Sending(it, canStop()))
                    }
                    continue
                }
                if (sender.state == RcspOtaSender.State.VERIFY && link.isConnected) return NOT_BACK
                if (!restarting && link.isConnected) {
                    return giveUp(sender, "error: the glasses stopped answering (${sender.state})", ::flush)
                }
                if (!mayReopen) return "error: the link ended"
                if (!restarting && ++lostLinks > MAX_LOST_LINKS) return "error: the Bluetooth link was lost $lostLinks times"
                val rebooting = sender.state == RcspOtaSender.State.REBOOTING || sender.state == RcspOtaSender.State.VERIFY
                onEvent(Event.Restarting)
                if (!reopen()) return if (rebooting) NOT_BACK else "error: could not reconnect to the glasses"
                if (!link.enable()) return if (rebooting) NOT_BACK else "error: the glasses have no JieLi update service after restart"
                while (incoming.tryReceive().isSuccess) Unit
                reopened = true
                sender.onReconnected()
                if (!flush() && link.isConnected) return if (rebooting) NOT_BACK else WRITE_FAILED
            }
            return sender.result ?: "error: no result"
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { giveUp(sender, "", ::flush) }
            throw cancelled
        } catch (error: Exception) {
            return giveUp(sender, "error: ${error.message ?: "unexpected answer"}", ::flush)
        } finally {
            link.onBytes = null
        }
    }

    /** Ends the transfer on the glasses too, where that keeps their firmware; [result] stays the reason. */
    private suspend fun giveUp(sender: RcspOtaSender, result: String, flush: suspend () -> Boolean): String {
        if (link.isConnected && sender.state == RcspOtaSender.State.TRANSFER && sender.cancel()) runCatching { flush() }
        return result
    }

    private suspend fun reopen(): Boolean {
        repeat(REOPEN_ATTEMPTS) {
            delay(REOPEN_DELAY_MS)
            if (link.reopen()) return true
        }
        return false
    }

    companion object {
        private const val OK = "ok"
        private const val NOT_BACK = "not back"
        private const val NO_SERVICE = "error: the glasses have no JieLi update service"
        private const val WRITE_FAILED = "error: write failed"
        const val IDLE_TIMEOUT_MS = 20_000L
        const val INFO_TIMEOUT_MS = 6_000L
        const val RESTART_WAIT_MS = 4_000L
        const val REOPEN_ATTEMPTS = 20
        const val REOPEN_DELAY_MS = 3_000L
        const val CANCEL_POLL_MS = 500L
        const val MAX_LOST_LINKS = 3

        /** RCSP versions are 4 nibbles; the shipped files name them `1.3.6`, so trailing `.0` parts are dropped (min 3). */
        fun shortVersion(version: String): String {
            val parts = version.split('.').toMutableList()
            while (parts.size > 3 && parts.last() == "0") parts.removeAt(parts.lastIndex)
            return parts.joinToString(".")
        }

        /** Android's EyevueFirmwareInstaller texts. */
        internal fun describe(error: String): String {
            val refusal = Regex("E2 refused: (\\d+)").find(error)?.groupValues?.get(1)?.toIntOrNull()
            return when (refusal) {
                1 -> "The glasses refused the update: their battery is too low. Charge them and try again."
                2 -> "The glasses refused the file as damaged or not for them."
                3 -> "The glasses already run this firmware."
                null -> "The update failed: $error"
                else -> "The glasses refused the update: ${JieliRcsp.E2_CODES[refusal] ?: "code $refusal"}."
            }
        }
    }
}
