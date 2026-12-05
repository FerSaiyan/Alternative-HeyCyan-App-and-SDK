package com.fersaiyan.cyanbridge.media.rtsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RtpArrivalStatsTest {
    private var nowMs = 1_000L
    private val logs = mutableListOf<String>()
    private val stats = RtpArrivalStats("TCP", { logs += it }, clockMs = { nowMs }, windowMs = 1_000L)

    private fun rtp(sequence: Int, timestamp: Long) = ByteArray(20).also {
        it[0] = 0x80.toByte()
        it[1] = 96
        it[2] = (sequence shr 8).toByte(); it[3] = sequence.toByte()
        it[4] = (timestamp shr 24).toByte(); it[5] = (timestamp shr 16).toByte()
        it[6] = (timestamp shr 8).toByte(); it[7] = timestamp.toByte()
    }

    @Test
    fun `packets arriving on time show no backlog`() {
        repeat(40) { frame ->
            stats.onPacket(rtp(frame, frame * 3_000L)) // 30 fps at 90 kHz
            nowMs += 33
        }
        assertTrue((stats.lastBacklogMs ?: -1) in 0L..10L)
        assertTrue(logs.single(), logs.single().contains("backlog avg 0 ms"))
    }

    @Test
    fun `a stalled link shows up as growing backlog`() {
        stats.onPacket(rtp(0, 0))
        nowMs += 2_000 // 1 s of video arrives 2 s later: 1 s of backlog.
        stats.onPacket(rtp(1, 90_000))
        assertEquals(1_000L, stats.lastBacklogMs)
    }

    @Test
    fun `sequence gaps count as lost packets and timestamps unwrap`() {
        stats.onPacket(rtp(65_534, 0xFFFF_FFFFL - 2_999))
        nowMs += 33
        stats.onPacket(rtp(1, 0)) // Sequence wrapped with 65535 and 0 missing; timestamp wrapped.
        nowMs += 1_000
        stats.onPacket(rtp(2, 90_000 - 3_000 + 90_000))
        assertTrue(logs.single(), logs.single().contains("lost 2"))
        assertTrue((stats.lastBacklogMs ?: -1) in 0L..40L)
    }

    @Test
    fun `non RTP payloads are ignored`() {
        stats.onPacket(ByteArray(4))
        stats.onPacket(ByteArray(20)) // Version 0.
        assertEquals(null, stats.lastBacklogMs)
    }
}
