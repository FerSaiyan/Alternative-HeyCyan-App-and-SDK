package com.fersaiyan.cyanbridge.media.rtsp

import java.nio.ByteBuffer

/**
 * One continuous H.264 RTP stream for the relay's viewers while the glasses' stream behind it is closed and opened
 * again. A new glasses stream has its own source, sequence and clock; the viewers keep seeing the first one's, so
 * LibVLC neither resets its clock nor notices the change. Packets pass untouched until the first [hold].
 *
 * Not thread-safe: the relay locks it, so packets also reach the viewers in order.
 */
internal class RtpVideoHold(private val clockMs: () -> Long) {
    private enum class State { OPEN, HELD, AWAITING_KEY_FRAME }

    private var state = State.OPEN
    private var rewrites = false
    private var sequenceShift = 0
    private var timestampShift = 0

    /** The last packet the viewers got. */
    private var last: Header? = null

    private class Header(val payloadType: Int, val sequence: Int, val timestamp: Int, val source: Int, val sentAtMs: Long)

    /** The glasses' RTCP describes their own clock, which the viewers no longer see after a [hold]. */
    val passesRtcp: Boolean get() = state == State.OPEN && !rewrites

    fun hold() {
        state = State.HELD
    }

    /** The glasses stream again: viewers continue at the first packet of a whole picture. */
    fun expectKeyFrame() {
        state = State.AWAITING_KEY_FRAME
    }

    /** New viewers: back to the glasses' own stream. */
    fun reset() {
        state = State.OPEN
        rewrites = false
        last = null
    }

    /** The packet for the viewers, or null when they must not see it. */
    fun forward(packet: ByteArray): ByteArray? {
        val payload = payloadOffset(packet) ?: return packet.takeIf { state == State.OPEN }
        val header = ByteBuffer.wrap(packet)
        when (state) {
            State.OPEN -> Unit
            State.HELD -> return null
            State.AWAITING_KEY_FRAME -> {
                if (!startsKeyFrame(packet, payload)) return null
                last?.let {
                    sequenceShift = it.sequence + 1 - header.getShort(2)
                    timestampShift = timestampNow(it) - header.getInt(4)
                    rewrites = true
                }
                state = State.OPEN
            }
        }
        val out = if (!rewrites) packet else packet.copyOf().also {
            ByteBuffer.wrap(it)
                .putShort(2, (header.getShort(2) + sequenceShift).toShort())
                .putInt(4, header.getInt(4) + timestampShift)
                .putInt(8, last?.source ?: header.getInt(8))
        }
        remember(out)
        return out
    }

    /**
     * An empty picture boundary (access unit delimiter) for viewers during a [hold]: LibVLC ends a stream that sends
     * nothing for about 10 s. Null when the glasses stream, or before their first packet.
     */
    fun filler(): ByteArray? {
        val previous = last ?: return null
        if (state == State.OPEN) return null
        val packet = ByteArray(RTP_HEADER + 2)
        ByteBuffer.wrap(packet)
            .put(0, 0x80.toByte())
            .put(1, (0x80 or previous.payloadType).toByte())
            .putShort(2, (previous.sequence + 1).toShort())
            .putInt(4, timestampNow(previous))
            .putInt(8, previous.source)
            .put(RTP_HEADER, NAL_ACCESS_UNIT_DELIMITER.toByte())
            .put(RTP_HEADER + 1, 0xF0.toByte())
        remember(packet)
        return packet
    }

    private fun timestampNow(from: Header): Int = from.timestamp + ((clockMs() - from.sentAtMs) * VIDEO_TICKS_PER_MS).toInt()

    private fun remember(packet: ByteArray) {
        val header = ByteBuffer.wrap(packet)
        last = Header(packet[1].toInt() and 0x7F, header.getShort(2).toInt() and 0xFFFF, header.getInt(4), header.getInt(8), clockMs())
    }

    private fun payloadOffset(packet: ByteArray): Int? {
        if (packet.size <= RTP_HEADER || (packet[0].toInt() and 0xC0) != 0x80) return null
        var offset = RTP_HEADER + 4 * (packet[0].toInt() and 0x0F)
        if (packet[0].toInt() and 0x10 != 0) {
            if (packet.size < offset + 4) return null
            offset += 4 + 4 * (ByteBuffer.wrap(packet).getShort(offset + 2).toInt() and 0xFFFF)
        }
        return offset.takeIf { it < packet.size }
    }

    /** The parameter sets before a key frame, or the key frame's first packet. */
    private fun startsKeyFrame(packet: ByteArray, at: Int): Boolean {
        fun byte(index: Int) = packet.getOrElse(index) { 0 }.toInt()
        return when (byte(at) and 0x1F) {
            NAL_KEY_FRAME, NAL_SEQUENCE_PARAMETERS -> true
            NAL_AGGREGATE -> (byte(at + 3) and 0x1F).let { it == NAL_KEY_FRAME || it == NAL_SEQUENCE_PARAMETERS }
            NAL_FRAGMENT -> byte(at + 1) and 0x80 != 0 && byte(at + 1) and 0x1F == NAL_KEY_FRAME
            else -> false
        }
    }

    private companion object {
        const val RTP_HEADER = 12
        const val VIDEO_TICKS_PER_MS = 90L
        const val NAL_KEY_FRAME = 5
        const val NAL_SEQUENCE_PARAMETERS = 7
        const val NAL_ACCESS_UNIT_DELIMITER = 9
        const val NAL_AGGREGATE = 24
        const val NAL_FRAGMENT = 28
    }
}
