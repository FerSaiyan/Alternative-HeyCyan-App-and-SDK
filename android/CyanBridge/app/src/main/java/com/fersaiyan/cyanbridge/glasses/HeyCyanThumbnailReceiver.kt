package com.fersaiyan.cyanbridge.glasses

import android.os.SystemClock
import android.util.Log
import com.oudmon.ble.base.communication.ILargeDataResponse
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.bigData.resp.PictureThumbnailsResponse
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class HeyCyanThumbnailTransferException(message: String, cause: Throwable? = null) : GlassesPhotoTransferException(message, cause)

/** Caller must hold the Android background permit through receive AND cleanup. */
internal class HeyCyanThumbnailReceiver(
    private val transport: Transport = SdkTransport(),
    private val decode: (ByteArray) -> Boolean = GlassesPhotoValidation::isCompleteJpeg,
    private val timeoutMs: Long = 10_000,
    private val quietMs: Long = 750,
    private val drainLimitMs: Long = 2_000,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val valid: () -> Boolean = { true },
    /** Retry from the last packet received instead of packet 0; give up on stalls, not a flat timeout. */
    private val resume: Boolean = false,
    /** Packets requested ahead of the one being waited for (1 = one request per packet). */
    private val ahead: Int = 1,
    /** Called as soon as a complete image is in, before the quiet drain. */
    private val onImage: (() -> Unit)? = null,
    /** After each accepted packet: packets received, total, and the average milliseconds per packet so far. */
    private val onProgress: ((received: Int, total: Int, msPerPacket: Long) -> Unit)? = null,
) {
    interface Transport {
        fun attach(callback: (ByteArray) -> Unit)
        fun request(index: Int)
        fun detach()
    }

    suspend fun receive(settleMs: Long = 250): ByteArray {
        val lock = Any()
        var attempt: Attempt? = null
        var lastPacketAt = clock()
        try {
            check(valid()) { "Photo command ownership expired" }
            transport.attach { frame ->
                synchronized(lock) {
                    lastPacketAt = clock()
                    if (valid()) attempt?.accept(frame)
                    else attempt?.result?.completeExceptionally(IllegalStateException("Photo command ownership expired"))
                }
            }
            delay(settleMs)
            if (resume) {
                var current: Attempt? = null
                repeat(RESUME_ATTEMPTS) { number ->
                    val restart = current == null || current!!.aborted
                    val attemptNow = if (restart) newAttempt() else current!!.also { it.rearm() }
                    current = attemptNow
                    val startedAt = clock()
                    synchronized(lock) {
                        check(valid()) { "Photo command ownership expired" }
                        attempt = attemptNow
                        lastPacketAt = startedAt
                        attemptNow.start()
                    }
                    Log.i(TAG, "attempt=${number + 1} ${if (restart) "from packet 0" else "resuming at packet ${attemptNow.nextIndex}"} ahead=$ahead")
                    val bytes = try {
                        awaitProgress(attemptNow, startedAt) { synchronized(lock) { lastPacketAt } }
                    } finally {
                        synchronized(lock) { attempt = null }
                    }
                    check(valid()) { "Photo command ownership expired" }
                    if (bytes != null && decode(bytes)) {
                        onImage?.invoke()
                        return bytes
                    }
                    Log.w(TAG, "attempt=${number + 1} stalled packets=${attemptNow.nextIndex}/${attemptNow.totalCount} bytes=${attemptNow.bytes.size()} aborted=${attemptNow.aborted}")
                    if (bytes != null) current = null // Complete but undecodable: start over.
                }
                error("Glasses thumbnail transfer stalled or returned an invalid image")
            }
            repeat(2) { number ->
                val current = newAttempt()
                synchronized(lock) {
                    check(valid()) { "Photo command ownership expired" }
                    attempt = current
                    current.start()
                }
                val bytes = try {
                    withTimeoutOrNull(timeoutMs) { current.result.await() }
                } finally {
                    synchronized(lock) { attempt = null }
                }
                check(valid()) { "Photo command ownership expired" }
                if (bytes != null && decode(bytes)) {
                    onImage?.invoke()
                    return bytes
                }
                Log.w(TAG, "attempt=${number + 1} failed packets=${current.nextIndex} bytes=${current.bytes.size()}")
                // Keep the SAME raw handler while draining; it never chains discarded packets.
                // A tail arriving during retry cannot start an attempt: only index zero can.
                if (number == 0) check(drain { synchronized(lock) { lastPacketAt } }) {
                    "Glasses thumbnail transfer did not become idle"
                }
            }
            error("Glasses thumbnail transfer timed out or returned an invalid image")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw HeyCyanThumbnailTransferException(error.message ?: "Glasses thumbnail transfer failed", error)
        } finally {
            synchronized(lock) { attempt = null }
            withContext(NonCancellable) {
                try { drain { synchronized(lock) { lastPacketAt } } }
                finally { synchronized(lock) { transport.detach() } }
            }
        }
    }

    private fun newAttempt() = Attempt(ahead.coerceIn(1, 8), resume, clock, onProgress) { index ->
        check(valid()) { "Photo command ownership expired" }
        transport.request(index)
    }

    /** Waits for the image while packets keep coming; null after [STALL_MS] without one, or the cap. */
    private suspend fun awaitProgress(current: Attempt, startedAt: Long, lastPacket: () -> Long): ByteArray? {
        while (true) {
            withTimeoutOrNull(100) { current.result.await() }
            if (current.result.isCompleted) return current.result.await()
            val now = clock()
            if (now - maxOf(startedAt, lastPacket()) >= STALL_MS) return null
            val cap = HARD_CAP_BASE_MS + PER_PACKET_CAP_MS * maxOf(current.totalCount, 40)
            if (now - startedAt >= cap) return null
        }
    }

    private suspend fun drain(lastPacket: () -> Long): Boolean {
        val started = clock()
        // Require a full quiet window after closing, even if the last packet was old.
        while (clock() - maxOf(started, lastPacket()) < quietMs) {
            if (clock() - started >= drainLimitMs) return false
            delay(minOf(quietMs, 50))
        }
        return true
    }

    private class Attempt(
        private val ahead: Int,
        private val tolerant: Boolean,
        private val clock: () -> Long,
        private val onProgress: ((Int, Int, Long) -> Unit)?,
        val request: (Int) -> Unit,
    ) {
        var result = CompletableDeferred<ByteArray?>()
            private set
        val bytes = ByteArrayOutputStream()
        var nextIndex = 0
        var totalCount = -1
            private set
        /** The glasses answered "count = 0": their transfer session ended, so restart from 0. */
        var aborted = false
            private set
        private var requested = -1
        private var startedAt = 0L

        fun start() {
            startedAt = clock()
            requested = nextIndex
            request(nextIndex)
        }

        fun rearm() {
            result = CompletableDeferred()
        }

        fun accept(frame: ByteArray) {
            if (result.isCompleted) return
            if (frame.size < 11) { result.complete(null); return }
            val count = u16(frame, 7)
            val index = u16(frame, 9)
            Log.i(TAG, "packet index=$index total=$count expected=$nextIndex payloadBytes=${frame.size - 11} t=+${clock() - startedAt}ms")
            // Discard late tails from a previous attempt, without issuing another request.
            if (nextIndex == 0 && index != 0) return
            if (count == 0) { aborted = true; result.complete(null); return }
            if (index < nextIndex) return // Duplicate already accepted packet.
            if (index != nextIndex || index >= count || (totalCount != -1 && totalCount != count) ||
                frame.size == 11 || bytes.size() + frame.size - 11 > MAX_BYTES
            ) {
                // Resuming transfers wait for the missing packet instead of failing the attempt.
                if (tolerant && index > nextIndex && index < count && totalCount == count) return
                result.complete(null); return
            }
            totalCount = count
            bytes.write(frame, 11, frame.size - 11)
            nextIndex++
            onProgress?.let { report -> runCatching { report(nextIndex, totalCount, (clock() - startedAt) / nextIndex) } }
            if (nextIndex == totalCount) { result.complete(bytes.toByteArray()); return }
            try {
                val last = minOf(nextIndex + ahead - 1, totalCount - 1)
                while (requested < last) request(++requested)
            } catch (error: Exception) { result.completeExceptionally(error) }
        }

        private fun u16(data: ByteArray, offset: Int) =
            (data[offset].toInt() and 255) or ((data[offset + 1].toInt() and 255) shl 8)
    }

    /** Replace only FD's handler; leave control, audio and notification slots alone. */
    internal class SdkTransport : Transport {
        private val sdk = LargeDataHandler.getInstance()
        // The AAR exposes the response map but keeps its packet-request helper private.
        // Reuse its exact framing/queue/MTU logic rather than inventing a parallel BLE writer.
        private val requestPacket = LargeDataHandler::class.java
            .getDeclaredMethod("syncPictureThumbnails", Int::class.javaPrimitiveType)
            .apply { isAccessible = true }
        private var handler: ILargeDataResponse<PictureThumbnailsResponse>? = null

        override fun attach(callback: (ByteArray) -> Unit) {
            val owned = ILargeDataResponse<PictureThumbnailsResponse> { opcode, response ->
                if (opcode and 255 == 0xFD) callback(response.subData)
            }
            check(sdk.respMap.putIfAbsent(-3, owned) == null) { "Thumbnail response slot is already owned" }
            handler = owned
        }

        override fun request(index: Int) { requestPacket.invoke(sdk, index) }

        override fun detach() {
            handler?.let { sdk.respMap.remove(-3, it) }
            handler = null
        }
    }

    private companion object {
        const val TAG = "HeyCyanThumbnail"
        const val MAX_BYTES = 4 * 1024 * 1024
        const val RESUME_ATTEMPTS = 4
        /** Below the glasses' own 3 s transfer timeout, so a resume still finds their session open. */
        const val STALL_MS = 2_000L
        const val HARD_CAP_BASE_MS = 3_000L
        const val PER_PACKET_CAP_MS = 600L
    }
}
