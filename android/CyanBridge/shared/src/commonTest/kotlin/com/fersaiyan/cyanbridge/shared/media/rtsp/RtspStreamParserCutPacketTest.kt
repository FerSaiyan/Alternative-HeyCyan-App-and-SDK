package com.fersaiyan.cyanbridge.shared.media.rtsp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** HeyCyan glasses send a packet shorter than announced when their Wi-Fi stalls. */
class RtspStreamParserCutPacketTest {
    private val packets = mutableListOf<Int>()
    private val messages = mutableListOf<String>()
    private val listener = object : RtspStreamParser.Listener {
        override fun onMessage(message: RtspMessage) { messages += message.firstLine }
        override fun onInterleaved(channel: Int, payload: ByteArray) {
            packets += ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
        }
    }

    private fun packet(sequence: Int, size: Int = 200) = interleaved(0, rtp(sequence, 0, ByteArray(size) { '$'.code.toByte() }))

    @Test
    fun theStreamGoesOnAtTheNextPacketHoweverTcpCutIt() {
        val stream = packet(1) + packet(2).copyOf(90) + (3..12).fold(ByteArray(0)) { all, i -> all + packet(i) } +
            "RTSP/1.0 200 OK\r\nCSeq: 9\r\n\r\n".encodeToByteArray() + packet(13)
        for (chunk in listOf(1, 7, 64, 1_000, stream.size)) {
            packets.clear()
            messages.clear()
            val parser = RtspStreamParser()
            stream.toList().chunked(chunk).forEach { parser.feed(it.toByteArray(), listener) }
            // Packet 2 swallows the start of packet 3; everything after it is whole.
            assertEquals(listOf(1, 2) + (4..13), packets, "in pieces of $chunk")
            assertEquals(listOf("RTSP/1.0 200 OK"), messages)
            assertTrue(parser.skippedBytes in 1..200, "${parser.skippedBytes}")
        }
    }
}
