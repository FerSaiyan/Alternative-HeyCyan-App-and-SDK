package com.fersaiyan.cyanbridge.media.rtsp

import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspDescription
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspFormatException
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspMessage
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer

// Message format and SDP rewriting live in shared code; this file adds the blocking socket I/O.

internal fun RtspMessage.requireOk(): RtspMessage = if (isOk) this else throw IOException(firstLine)

internal fun RtspDescription.Companion.from(
    response: RtspMessage,
    requestedUrl: String,
    appendTrackControl: Boolean = false,
): RtspDescription = try {
    parse(response, requestedUrl) { base, control ->
        if (appendTrackControl) base.substringBefore('?').trimEnd('/') + "/" + control.trimStart('/')
        else URI(base).resolve(control).toString()
    }
} catch (error: RtspFormatException) {
    throw IOException(error.message)
}

internal fun readRtspMessage(input: InputStream, first: Int = input.read()): RtspMessage? {
    if (first < 0) return null
    val lines = mutableListOf<String>()
    val line = StringBuilder().append(first.toChar())
    var total = 1
    while (true) {
        val byte = input.read()
        if (byte < 0) throw EOFException("Incomplete RTSP headers")
        if (++total > 64 * 1024) throw IOException("RTSP headers too large")
        if (byte == '\n'.code) {
            val text = line.toString().removeSuffix("\r")
            line.clear()
            if (text.isEmpty()) break
            lines.add(text)
        } else {
            line.append(byte.toChar())
        }
    }
    val headers = RtspMessage(lines)
    val size = headers.header("Content-Length")?.let {
        it.toIntOrNull()?.takeIf { count -> count in 0..1_048_576 }
            ?: throw IOException("Invalid RTSP Content-Length: $it")
    } ?: 0
    return headers.copy(body = readRtspBytes(input, size))
}

internal fun readRtspBytes(input: InputStream, count: Int): ByteArray {
    val result = ByteArray(count)
    var offset = 0
    while (offset < count) {
        val size = input.read(result, offset, count - offset)
        if (size < 0) throw EOFException("Incomplete RTSP body/packet ($offset/$count)")
        offset += size
    }
    return result
}

/**
 * Reads the next RTSP message from a connection that may already carry interleaved media.
 * EyeVue glasses send RTCP/RTP (`$` channel length payload) before their PLAY reply; reading
 * those bytes as header text made every live preview fail with "RTSP PLAY failed".
 */
internal fun readRtspMessageSkippingInterleaved(
    input: InputStream,
    interleaved: (channel: Int, payload: ByteArray) -> Unit,
): RtspMessage? {
    while (true) {
        val first = input.read()
        if (first < 0) return null
        if (first != '$'.code) return readRtspMessage(input, first)
        val header = readRtspBytes(input, 3)
        val size = ((header[1].toInt() and 255) shl 8) or (header[2].toInt() and 255)
        interleaved(header[0].toInt() and 255, readRtspBytes(input, size))
    }
}

/** Whether [first] and the bytes after it can start a media packet or an RTSP message, and not the middle of a video packet. */
internal fun startsRtspUnit(input: BufferedInputStream, first: Int): Boolean {
    input.mark(8)
    try {
        if (first == '$'.code) return input.read() in 0..7 // Interleaved channels are the ones we asked for: 0-3.
        val start = "${first.toChar()}" + String(readRtspBytes(input, 4), Charsets.ISO_8859_1)
        return start == "RTSP/" || start.all { it in 'A'..'Z' || it == '_' }
    } finally {
        input.reset()
    }
}

/**
 * Finds the next interleaved packet after the glasses sent a cut-off one. HeyCyan's RTSP server does that when its
 * Wi-Fi stalls and its send buffer is full; without this, one short stall ended the whole live video.
 * [sources] is the RTP source of each known channel. Leaves [input] just after the `$`; returns the bytes skipped.
 */
internal fun skipToInterleavedPacket(input: BufferedInputStream, sources: Map<Int, Int>): Int {
    var skipped = 0
    while (true) {
        val byte = input.read()
        if (byte < 0) throw EOFException("Glasses stream ended while finding the next packet")
        if (byte == '$'.code) {
            input.mark(32)
            val channel = input.read()
            val source = sources[channel]
            if (source != null) {
                val size = readRtspBytes(input, 2).let { ((it[0].toInt() and 255) shl 8) or (it[1].toInt() and 255) }
                val payload = readRtspBytes(input, 12)
                if (size >= 12 && interleavedSource(channel, payload) == source) {
                    input.reset()
                    return skipped
                }
            }
            input.reset()
        }
        skipped++
    }
}

/** The RTP (even channel) or RTCP (odd channel) source of a packet, or null when it is neither. */
internal fun interleavedSource(channel: Int, payload: ByteArray): Int? {
    val at = if (channel % 2 == 0) 8 else 4
    if (payload.size < 12 || (payload[0].toInt() and 0xC0) != 0x80) return null
    return ByteBuffer.wrap(payload, at, 4).int
}
