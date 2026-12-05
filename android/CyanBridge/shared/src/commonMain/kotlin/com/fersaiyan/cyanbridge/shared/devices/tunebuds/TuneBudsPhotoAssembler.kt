package com.fersaiyan.cyanbridge.shared.devices.tunebuds

import com.fersaiyan.cyanbridge.shared.devices.GlassesPhotoLimits
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

/**
 * E3 status 1 = more, 0 = final. Only a JPEG start may open a new stream. Some firmware sends the
 * JPEG end in a status-1 chunk and then a final chunk that carries only the total length (4 bytes,
 * little-endian); others put the JPEG end inside the final chunk.
 */
class TuneBudsPhotoAssembler(private val maxBytes: Int = GlassesPhotoLimits.MAX_IMAGE_BYTES) {
    private val lock = SynchronizedObject()
    private var bytes = ByteArray(0)

    /** Why the last [append] that ended a photo did not return it (null when it did, or did not end one). */
    var lastError: String? = null
        private set

    fun isAtStart(): Boolean = synchronized(lock) { bytes.isEmpty() }

    /** Bytes collected so far for the photo in progress. */
    val receivedBytes: Int get() = synchronized(lock) { bytes.size }

    /**
     * Adds one chunk; returns the JPEG when [payload] completes it. [strictEnd] accepts only a final
     * chunk that ends the JPEG itself (no total-length check).
     */
    fun append(payload: ByteArray, strictEnd: Boolean = false): ByteArray? {
        return synchronized(lock) {
            lastError = null
            if (payload.isEmpty()) return null
            val status = payload[0].toInt() and 255
            if (status !in 0..1) { reset(); return null }
            val size = payload.size - 1
            if (!strictEnd && status == 0 && size == TOTAL_LENGTH_BYTES && endsWithJpegEnd(bytes)) {
                // The final frame carries the total length, so a missing chunk shows as a mismatch.
                val total = (0 until TOTAL_LENGTH_BYTES).fold(0L) { sum, i -> sum or ((payload[1 + i].toLong() and 0xFF) shl (8 * i)) }
                val current = bytes
                reset()
                if (total == current.size.toLong()) return current
                lastError = "final frame total $total != received ${current.size}"
                return null
            }
            if (bytes.isEmpty() && (size == 0 || payload[1] != 0xFF.toByte())) return null
            if ((bytes.isEmpty() && size >= 2 && payload[2] != 0xD8.toByte()) ||
                (bytes.size == 1 && size >= 1 && payload[1] != 0xD8.toByte())
            ) { reset(); return null }
            if (bytes.size + size > maxBytes) { reset(); return null }
            bytes += payload.copyOfRange(1, payload.size)
            if (status == 1) return null
            val current = bytes
            reset()
            if (endsWithJpegEnd(current)) return current
            if (!strictEnd) lastError = "final frame without a JPEG end, received ${current.size}"
            null
        }
    }

    fun reset() {
        synchronized(lock) {
            bytes = ByteArray(0)
        }
    }

    private fun endsWithJpegEnd(data: ByteArray): Boolean =
        data.size >= 4 && data[data.lastIndex - 1] == 0xFF.toByte() && data.last() == 0xD9.toByte()

    private companion object {
        const val TOTAL_LENGTH_BYTES = 4
    }
}
