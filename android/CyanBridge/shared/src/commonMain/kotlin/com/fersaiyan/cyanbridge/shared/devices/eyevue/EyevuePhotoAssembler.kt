package com.fersaiyan.cyanbridge.shared.devices.eyevue

import com.fersaiyan.cyanbridge.shared.devices.GlassesPhotoLimits
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/** What one AA15 AI-photo transfer produced. */
class EyevuePhotoResult(
    /** The image (missing chunks left as zero bytes), or null when no image data arrived. */
    val jpeg: ByteArray?,
    /** Size from the 0x97 start frame; null when that frame was missed. */
    val announcedSize: Int?,
    /** Size the image was assembled to: announced, else inferred from the short last chunk and FF D9. */
    val size: Int,
    val receivedBytes: Int,
    /** Start addresses of the chunks that never arrived; empty when every chunk is in. */
    val missingAddresses: List<Int>,
    /** The image ends with the JPEG end marker FF D9. */
    val endMarker: Boolean,
    val reason: EndReason,
    val durationMs: Long,
) {
    enum class EndReason {
        /** Every chunk is in and the image ends with FF D9. */
        COMPLETE,

        /** The 0x99 end frame came before the image was complete. */
        END_FRAME,

        /** No AA15 frame for [EyevuePhotoAssembler.INACTIVITY_TIMEOUT_MS]. */
        INACTIVITY,

        /** The size-scaled limit ([EyevuePhotoAssembler.hardCapMs]) ran out. */
        HARD_CAP,

        /** The photo command got no AA15 frame within [EyevuePhotoAssembler.START_TIMEOUT_MS]. */
        NO_START,
    }

    val complete: Boolean get() = reason == EndReason.COMPLETE

    /** Chunks are missing: the image has a hole. A later change may retake or crop on this. */
    val hasGap: Boolean get() = missingAddresses.isNotEmpty()

    fun summary(): String =
        "ended=$reason announced=${announcedSize ?: "missed"} size=$size received=$receivedBytes " +
            "endMarker=$endMarker ms=$durationMs" +
            if (hasGap) " missing=${missingAddresses.joinToString(prefix = "[", postfix = "]") { "0x" + it.toString(16) }}" else ""
}

/**
 * Reassembles the AA15 AI-photo stream by chunk address.
 *
 * Frames: `52 58 | len BE16 (payload + 2) | cmd | payload | sum(cmd + payload) | 58 52`.
 * 0x97 announces `{size BE32, type}`, 0x98 carries `{addr BE32, data}` in [CHUNK_BYTES] chunks,
 * 0x99 `{00}` ends the transfer. The glasses send each frame once: a chunk that does not fit the
 * link in time is skipped and never resent, and the start and end frames can be lost too. So
 * each chunk goes to its address in a buffer with a bitmap of received chunks, and the photo is
 * complete once every chunk is in and the image ends with FF D9; 0x99 is only a hint. Without the
 * start frame the size comes from the short last chunk ending in FF D9. A transfer that stalls
 * ends after [INACTIVITY_TIMEOUT_MS] without a frame, or at [hardCapMs]; an incomplete image is
 * still handed on, flagged ([EyevuePhotoResult.hasGap]).
 *
 * Passive: [expire] must be called at [nextDeadline] to apply the timeouts.
 */
class EyevuePhotoAssembler(
    private val maxImageBytes: Int = GlassesPhotoLimits.MAX_IMAGE_BYTES,
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
) {
    private enum class State { IDLE, ARMED, RECEIVING }

    private val lock = SynchronizedObject()
    private var state = State.IDLE
    private var armedAt = 0L
    private var startedAt = 0L
    private var lastFrameAt = 0L
    private var announced: Int? = null

    /** End of the image from a short last chunk ending in FF D9 (start frame missed). */
    private var inferredSize: Int? = null
    private var buffer = ByteArray(0)
    private var received = BooleanArray(0)
    private var extent = 0
    private var receivedBytes = 0

    /** A transfer is armed (photo command sent) or receiving. */
    val active: Boolean get() = synchronized(lock) { state != State.IDLE }

    /** Image frames are arriving (after a 0x97, or a 0x98 when the start frame was missed). */
    val receiving: Boolean get() = synchronized(lock) { state == State.RECEIVING }

    /** The photo command was sent: an AA15 frame must follow within [START_TIMEOUT_MS]. */
    fun arm() {
        synchronized(lock) {
            clear()
            state = State.ARMED
            armedAt = clock()
        }
    }

    /** Feeds one AA15 notification; returns the result when this frame ended the transfer. */
    fun append(packet: ByteArray): EyevuePhotoResult? = synchronized(lock) {
        val now = clock()
        if (state == State.RECEIVING) lastFrameAt = now
        val frame = parseFrame(packet) ?: return null
        when (frame.commandId) {
            EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_START -> {
                val size = frame.payload.takeIf { it.size >= 4 }?.let { u32(it, 0) }
                if (size == null || size < 2 || size > maxImageBytes) return null
                clear()
                begin(now)
                announced = size
                allocate(size)
                null
            }
            EyevueProtocol.CMD_RECEIVE_PHOTO_DATA -> {
                if (frame.payload.size <= 4) return null
                if (state != State.RECEIVING) begin(now) // The start frame was lost.
                placeChunk(u32(frame.payload, 0), frame.payload)
                if (isComplete()) finish(EyevuePhotoResult.EndReason.COMPLETE, now) else null
            }
            EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_END ->
                if (state == State.IDLE) null else finish(EyevuePhotoResult.EndReason.END_FRAME, now)
            else -> null
        }
    }

    /** Applies the start, inactivity and size-scaled timeouts; returns the result when one ran out. */
    fun expire(): EyevuePhotoResult? = synchronized(lock) {
        val now = clock()
        when (state) {
            State.IDLE -> null
            State.ARMED -> if (now - armedAt >= START_TIMEOUT_MS) finish(EyevuePhotoResult.EndReason.NO_START, now) else null
            State.RECEIVING -> when {
                now - lastFrameAt >= INACTIVITY_TIMEOUT_MS -> finish(EyevuePhotoResult.EndReason.INACTIVITY, now)
                now - startedAt >= hardCapMs(expectedSize()) -> finish(EyevuePhotoResult.EndReason.HARD_CAP, now)
                else -> null
            }
        }
    }

    /** When [expire] should run next (the [clock] time base), or null when no transfer is active. */
    fun nextDeadline(): Long? = synchronized(lock) {
        when (state) {
            State.IDLE -> null
            State.ARMED -> armedAt + START_TIMEOUT_MS
            State.RECEIVING -> minOf(lastFrameAt + INACTIVITY_TIMEOUT_MS, startedAt + hardCapMs(expectedSize()))
        }
    }

    fun reset() {
        synchronized(lock) {
            clear()
            state = State.IDLE
        }
    }

    private fun begin(now: Long) {
        state = State.RECEIVING
        startedAt = now
        lastFrameAt = now
    }

    /** Validates a 0x98 payload `{addr BE32, data}` and stores it; drops duplicates and misfits. */
    private fun placeChunk(address: Int, payload: ByteArray) {
        val length = payload.size - 4
        if (address < 0 || address % CHUNK_BYTES != 0 || length > CHUNK_BYTES) return
        val size = announced ?: inferredSize
        if (size != null) {
            if (address >= size || length != minOf(CHUNK_BYTES, size - address)) return
        } else if (address.toLong() + length > maxImageBytes) {
            return
        }
        val index = address / CHUNK_BYTES
        if (size == null) allocate(address + length)
        if (received[index]) return
        payload.copyInto(buffer, address, 4, payload.size)
        received[index] = true
        receivedBytes += length
        extent = maxOf(extent, address + length)
        // Only the last chunk is short: it fixes the size when the start frame was missed.
        if (size == null && length < CHUNK_BYTES && extent == address + length && endsWithEoi(buffer, extent)) {
            inferredSize = extent
        }
    }

    /** Grows (or first allocates) the buffer and the chunk bitmap to [size] bytes. */
    private fun allocate(size: Int) {
        if (size <= buffer.size) return
        buffer = buffer.copyOf(size)
        received = received.copyOf((size + CHUNK_BYTES - 1) / CHUNK_BYTES)
    }

    private fun isComplete(): Boolean {
        val size = announced ?: inferredSize ?: return false
        val chunks = (size + CHUNK_BYTES - 1) / CHUNK_BYTES
        return (0 until chunks).all { received[it] } && endsWithEoi(buffer, size)
    }

    private fun expectedSize(): Int = announced ?: inferredSize ?: extent

    private fun finish(reason: EyevuePhotoResult.EndReason, now: Long): EyevuePhotoResult {
        val size = announced ?: inferredSize ?: extent
        val chunks = (size + CHUNK_BYTES - 1) / CHUNK_BYTES
        val image = if (receivedBytes > 0 && size > 0) buffer.copyOf(size) else null
        val result = EyevuePhotoResult(
            jpeg = image,
            announcedSize = announced,
            size = size,
            receivedBytes = receivedBytes,
            missingAddresses = (0 until chunks).filter { !received.getOrElse(it) { false } }.map { it * CHUNK_BYTES },
            endMarker = image != null && endsWithEoi(image, size),
            reason = reason,
            durationMs = now - if (state == State.ARMED) armedAt else startedAt,
        )
        clear()
        state = State.IDLE
        return result
    }

    private fun clear() {
        announced = null
        inferredSize = null
        buffer = ByteArray(0)
        received = BooleanArray(0)
        extent = 0
        receivedBytes = 0
    }

    companion object {
        const val CHUNK_BYTES = 496
        const val START_TIMEOUT_MS = 4_000L
        const val INACTIVITY_TIMEOUT_MS = 1_500L
        const val HARD_CAP_BASE_MS = 3_000L
        const val HARD_CAP_BYTES_PER_SECOND = 1_500L

        /** The longest a transfer of [size] bytes may take from its first frame. */
        fun hardCapMs(size: Int): Long = HARD_CAP_BASE_MS + size * 1_000L / HARD_CAP_BYTES_PER_SECOND

        /** Parses one AA15 frame; null when its markers, length or checksum do not match. */
        fun parseFrame(packet: ByteArray): EyevueFrame? {
            if (packet.size < 8 || packet[0] != MARK_R || packet[1] != MARK_X) return null
            val length = ((packet[2].toInt() and 0xFF) shl 8) or (packet[3].toInt() and 0xFF)
            if (length < 2 || packet.size != length + 6) return null
            if (packet[packet.size - 2] != MARK_X || packet[packet.size - 1] != MARK_R) return null
            val command = packet[4].toInt() and 0xFF
            val payload = packet.copyOfRange(5, packet.size - 3)
            if (EyevueProtocol.crc(command, payload) != (packet[packet.size - 3].toInt() and 0xFF)) return null
            return EyevueFrame(command, payload)
        }

        /** Builds an AA15 frame (tests and tools). */
        fun buildFrame(commandId: Int, payload: ByteArray): ByteArray {
            val length = payload.size + 2
            return byteArrayOf(MARK_R, MARK_X, (length shr 8).toByte(), length.toByte(), commandId.toByte()) +
                payload + byteArrayOf(EyevueProtocol.crc(commandId, payload).toByte(), MARK_X, MARK_R)
        }

        private const val MARK_R = 0x52.toByte()
        private const val MARK_X = 0x58.toByte()

        private fun endsWithEoi(bytes: ByteArray, end: Int): Boolean =
            end >= 2 && end <= bytes.size && bytes[end - 2] == 0xFF.toByte() && bytes[end - 1] == 0xD9.toByte()

        private fun u32(bytes: ByteArray, offset: Int): Int =
            ((bytes[offset].toInt() and 0xFF) shl 24) or ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 8) or (bytes[offset + 3].toInt() and 0xFF)
    }
}
