package com.fersaiyan.cyanbridge.shared.media.rtsp

/**
 * Splits the bytes of an RTSP connection into messages and interleaved media (`$` channel length payload), however
 * TCP cut them. Media may come at any point, also before the reply to PLAY (EyeVue). HeyCyan glasses send a packet
 * shorter than announced when their Wi-Fi stalls; the parser then goes on at the next packet of a known RTP source.
 */
internal class RtspStreamParser {
    interface Listener {
        fun onMessage(message: RtspMessage)
        fun onInterleaved(channel: Int, payload: ByteArray)
    }

    private var buffer = ByteArray(16 * 1024)
    private var start = 0
    private var end = 0

    /** Headers whose body is still incomplete, and that body's size. */
    private var pendingHeaders: List<String>? = null
    private var pendingBodySize = 0

    /** The RTP or RTCP source seen on each channel. */
    private val sources = mutableMapOf<Int, Int>()

    /** Looking for a packet, across the bytes of several reads. */
    private var searching = false

    /** Bytes skipped to find the next packet, for the log. */
    var skippedBytes = 0L
        private set

    fun feed(bytes: ByteArray, listener: Listener) {
        append(bytes)
        while (next(listener)) Unit
        if (start == end) {
            start = 0
            end = 0
        }
    }

    private fun append(bytes: ByteArray) {
        if (end + bytes.size > buffer.size) {
            val used = end - start
            val target = if (used + bytes.size > buffer.size) ByteArray(maxOf(buffer.size * 2, used + bytes.size)) else buffer
            buffer.copyInto(target, 0, start, end)
            buffer = target
            start = 0
            end = used
        }
        bytes.copyInto(buffer, end)
        end += bytes.size
    }

    /** One message or packet; false when more bytes are needed. */
    private fun next(listener: Listener): Boolean {
        val available = end - start
        pendingHeaders?.let { headers ->
            if (available < pendingBodySize) return false
            val body = buffer.copyOfRange(start, start + pendingBodySize)
            start += pendingBodySize
            pendingHeaders = null
            listener.onMessage(RtspMessage(headers, body))
            return true
        }
        if (available == 0) return false
        if (searching) return skipToPacket(start)
        val first = buffer[start]
        if (first == DOLLAR) {
            if (available < 4) return false
            if (sources.isNotEmpty() && (buffer[start + 1].toInt() and 0xFF) !in sources && buffer[start + 1] !in 0..3) return skipToPacket(start + 1)
            val size = ((buffer[start + 2].toInt() and 0xFF) shl 8) or (buffer[start + 3].toInt() and 0xFF)
            if (available < 4 + size) return false
            val channel = buffer[start + 1].toInt() and 0xFF
            val payload = buffer.copyOfRange(start + 4, start + 4 + size)
            start += 4 + size
            source(channel, payload, 0, payload.size)?.let { if (channel !in sources) sources[channel] = it }
            listener.onInterleaved(channel, payload)
            return true
        }
        if (first == CR || first == LF) { // Empty lines between messages.
            start++
            return true
        }
        if (sources.isNotEmpty()) {
            when (startsMessage()) {
                true -> Unit
                false -> return skipToPacket(start + 1)
                null -> return false
            }
        }
        return readHeaders()
    }

    /** Whether a reply or a request starts here; null while too few bytes tell. */
    private fun startsMessage(): Boolean? {
        val length = minOf(end - start, LONGEST_START)
        val text = rtspAsciiString(buffer.copyOfRange(start, start + length))
        if (MESSAGE_STARTS.any { text.startsWith(it) }) return true
        return if (MESSAGE_STARTS.any { it.startsWith(text) }) null else false
    }

    /** Drops bytes up to the next packet of a known source at or after [from]; false when it has not arrived yet. */
    private fun skipToPacket(from: Int): Boolean {
        var i = from
        while (i + PACKET_CHECK_BYTES <= end) {
            if (buffer[i] == DOLLAR) {
                val channel = buffer[i + 1].toInt() and 0xFF
                val size = ((buffer[i + 2].toInt() and 0xFF) shl 8) or (buffer[i + 3].toInt() and 0xFF)
                val known = sources[channel]
                if (known != null && size >= 12 && source(channel, buffer, i + 4, 12) == known) {
                    skippedBytes += i - start
                    start = i
                    searching = false
                    return true
                }
            }
            i++
        }
        // The last bytes may be the beginning of a packet: the search goes on there with the next ones.
        skippedBytes += i - start
        start = i
        searching = true
        return false
    }

    /** The RTP (even channel) or RTCP (odd channel) source, or null when it is neither. */
    private fun source(channel: Int, bytes: ByteArray, at: Int, size: Int): Int? {
        if (size < 12 || (bytes[at].toInt() and 0xC0) != 0x80) return null
        val from = at + if (channel % 2 == 0) 8 else 4
        return (0 until 4).fold(0) { value, i -> (value shl 8) or (bytes[from + i].toInt() and 0xFF) }
    }

    private fun readHeaders(): Boolean {
        val lines = mutableListOf<String>()
        var lineStart = start
        var i = start
        while (i < end) {
            if (buffer[i] == LF) {
                val lineEnd = if (i > lineStart && buffer[i - 1] == CR) i - 1 else i
                if (lineEnd == lineStart) {
                    start = i + 1
                    pendingBodySize = contentLength(RtspMessage(lines))
                    pendingHeaders = lines
                    return true
                }
                lines += rtspAsciiString(buffer.copyOfRange(lineStart, lineEnd))
                lineStart = i + 1
            }
            i++
        }
        if (end - start > MAX_HEADER_BYTES) throw RtspFormatException("RTSP headers too large")
        return false
    }

    private fun contentLength(headers: RtspMessage): Int {
        val value = headers.header("Content-Length") ?: return 0
        return value.toIntOrNull()?.takeIf { it in 0..MAX_BODY_BYTES }
            ?: throw RtspFormatException("Invalid RTSP Content-Length: $value")
    }

    private companion object {
        const val DOLLAR = '$'.code.toByte()
        const val CR = '\r'.code.toByte()
        const val LF = '\n'.code.toByte()
        const val MAX_HEADER_BYTES = 64 * 1024
        const val MAX_BODY_BYTES = 1_048_576
        /** `$`, channel, size and the RTP header up to its source. */
        const val PACKET_CHECK_BYTES = 16
        val MESSAGE_STARTS = listOf(
            "RTSP/", "OPTIONS ", "GET_PARAMETER ", "SET_PARAMETER ", "ANNOUNCE ", "REDIRECT ", "TEARDOWN ", "PLAY_NOTIFY ", "PAUSE ",
        )
        const val LONGEST_START = 14
    }
}
