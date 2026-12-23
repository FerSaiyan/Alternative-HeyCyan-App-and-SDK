package com.fersaiyan.cyanbridge.shared.media.rtsp

/** An RTP packet; the payload is `data[payloadStart, payloadEnd)`. */
internal class RtpPacket(
    val sequence: Int,
    val timestamp: Long,
    val marker: Boolean,
    val data: ByteArray,
    val payloadStart: Int,
    val payloadEnd: Int,
) {
    companion object {
        /** Null for anything that is not a complete RTP packet with a payload. */
        fun parse(data: ByteArray): RtpPacket? {
            if (data.size < 12 || (data[0].toInt() and 0xC0) != 0x80) return null
            val first = data[0].toInt()
            var start = 12 + (first and 0x0F) * 4
            if (first and 0x10 != 0) {
                if (data.size < start + 4) return null
                start += 4 + data.u16(start + 2) * 4
            }
            val padding = if (first and 0x20 != 0) data.last().toInt() and 0xFF else 0
            val end = data.size - padding
            if (start >= end) return null
            return RtpPacket(
                sequence = data.u16(2),
                timestamp = (data.u16(4).toLong() shl 16) or data.u16(6).toLong(),
                marker = data[1].toInt() and 0x80 != 0,
                data = data,
                payloadStart = start,
                payloadEnd = end,
            )
        }
    }
}

internal fun ByteArray.u16(offset: Int): Int =
    ((this[offset].toInt() and 0xFF) shl 8) or (this[offset + 1].toInt() and 0xFF)

/**
 * Hands RTP packets on in sequence order. A gap waits for up to [maxHeld] later packets (glasses sometimes send
 * slightly out of order, and drop packets themselves when their link is slow), then counts as loss.
 */
internal class RtpReorderBuffer(private val maxHeld: Int = 8) {
    private val held = mutableListOf<RtpPacket>()
    private var expected = -1

    var lostPackets = 0L
        private set

    /** [onPacket] gets each packet and whether packets are missing right before it. */
    fun offer(packet: RtpPacket, onPacket: (RtpPacket, lossBefore: Boolean) -> Unit) {
        if (expected < 0) expected = packet.sequence
        val ahead = distance(expected, packet.sequence)
        when {
            ahead == 0 -> {
                deliver(packet, false, onPacket)
                drain(onPacket)
            }
            // The camera restarted its numbering, not a late packet.
            ahead < -RESTART_DISTANCE || ahead > RESTART_DISTANCE -> {
                held.clear()
                deliver(packet, true, onPacket)
            }
            ahead < 0 || held.any { it.sequence == packet.sequence } -> Unit // Late or duplicate.
            else -> {
                held += packet
                if (held.size > maxHeld) skipGap(onPacket)
            }
        }
    }

    private fun skipGap(onPacket: (RtpPacket, Boolean) -> Unit) {
        val next = held.minBy { distance(expected, it.sequence) }
        lostPackets += distance(expected, next.sequence)
        held.remove(next)
        deliver(next, true, onPacket)
        drain(onPacket)
    }

    private fun drain(onPacket: (RtpPacket, Boolean) -> Unit) {
        while (true) {
            val next = held.firstOrNull { it.sequence == expected } ?: return
            held.remove(next)
            deliver(next, false, onPacket)
        }
    }

    private fun deliver(packet: RtpPacket, loss: Boolean, onPacket: (RtpPacket, Boolean) -> Unit) {
        expected = (packet.sequence + 1) and 0xFFFF
        onPacket(packet, loss)
    }

    /** Signed distance on the 16-bit circle. */
    private fun distance(from: Int, to: Int): Int = ((to - from) and 0xFFFF).let { if (it >= 0x8000) it - 0x10000 else it }

    private companion object {
        const val RESTART_DISTANCE = 3_000
    }
}
