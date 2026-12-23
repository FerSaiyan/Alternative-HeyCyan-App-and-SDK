package com.fersaiyan.cyanbridge.shared.media.rtsp

/**
 * Splits the bytes of an RTSP connection into messages and interleaved media (`$` channel length payload), however
 * TCP cut them. Media may come at any point, also before the reply to PLAY (EyeVue).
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
        val first = buffer[start]
        if (first == DOLLAR) {
            if (available < 4) return false
            val size = ((buffer[start + 2].toInt() and 0xFF) shl 8) or (buffer[start + 3].toInt() and 0xFF)
            if (available < 4 + size) return false
            val channel = buffer[start + 1].toInt() and 0xFF
            val payload = buffer.copyOfRange(start + 4, start + 4 + size)
            start += 4 + size
            listener.onInterleaved(channel, payload)
            return true
        }
        if (first == CR || first == LF) { // Empty lines between messages.
            start++
            return true
        }
        return readHeaders()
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
    }
}
