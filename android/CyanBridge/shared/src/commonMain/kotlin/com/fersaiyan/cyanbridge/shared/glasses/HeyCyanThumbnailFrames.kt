package com.fersaiyan.cyanbridge.shared.glasses

/**
 * The HeyCyan AI thumbnail over Bluetooth (Android: LargeDataHandler.syncPictureThumbnails and HeyCyanThumbnailReceiver),
 * shared so iOS can download it without QCSDK. The phone asks for packet `i` with a big-data frame of command 0xFD and
 * payload `[01, i lo, i hi]`; each reply is a 0xFD frame `[BC FD len(2) crc(2) ?? total(2 LE) index(2 LE) data…]`.
 */
object HeyCyanThumbnailFrames {
    const val COMMAND = 0xFD
    private const val HEADER = 11

    class Packet(val total: Int, val index: Int, val data: ByteArray)

    /** The request payload for packet [index] (framed by the transport as `[BC FD len crc payload]`). */
    fun requestPayload(index: Int): ByteArray = byteArrayOf(0x01, (index and 0xFF).toByte(), ((index shr 8) and 0xFF).toByte())

    /** One reply frame, or null when it is not a 0xFD frame with a packet header. */
    fun parse(frame: ByteArray): Packet? {
        if (frame.size < HEADER || frame[0] != 0xBC.toByte() || (frame[1].toInt() and 0xFF) != COMMAND) return null
        val total = u16(frame, 7)
        val index = u16(frame, 9)
        return Packet(total, index, frame.copyOfRange(HEADER, frame.size))
    }

    /** A whole JPEG: starts with FF D8 and ends with FF D9 (a cut transfer must not reach the model). */
    fun isCompleteJpeg(bytes: ByteArray): Boolean =
        bytes.size > 4 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
            bytes[bytes.size - 2] == 0xFF.toByte() && bytes[bytes.size - 1] == 0xD9.toByte()

    /** Joins the packets in order; [accept] says whether the picture is complete. */
    class Assembler {
        private val parts = mutableListOf<ByteArray>()
        var total = -1
            private set
        val nextIndex: Int get() = parts.size

        /** True once every packet arrived; a packet out of order or of another picture throws. */
        fun accept(packet: Packet): Boolean {
            if (total < 0) {
                require(packet.total > 0) { "the glasses reported no thumbnail packets" }
                total = packet.total
            }
            require(packet.total == total) { "packet count changed from $total to ${packet.total}" }
            if (packet.index < parts.size) return parts.size == total // a repeated packet
            require(packet.index == parts.size) { "expected packet ${parts.size}, got ${packet.index}" }
            parts += packet.data
            return parts.size == total
        }

        fun bytes(): ByteArray {
            val out = ByteArray(parts.sumOf { it.size })
            var offset = 0
            parts.forEach { it.copyInto(out, offset); offset += it.size }
            return out
        }
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)
}
