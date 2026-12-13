package com.fersaiyan.cyanbridge.glasses.offlineauth

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

/**
 * Replies longer than the link's notification size arrive split. Seen on a test rig (20-byte notifications):
 * the cmd-0x47 capability reply (22 bytes on current units) came split, the app never matched it and the unlock timed out.
 */
class HeyCyanAuthRawChannelReassemblyTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val capReply = hex("bc47100046920109010081004000d000000000000000")
    private val nak = hex("bc410100ff4103")

    @Before
    fun clear() {
        // A complete frame resets any buffered fragment.
        HeyCyanAuthRawChannel.reassemble(nak)
    }

    @Test
    fun splitCapabilityReplyIsReassembled() {
        assertNull(HeyCyanAuthRawChannel.reassemble(capReply.copyOfRange(0, 20)))
        assertArrayEquals(capReply, HeyCyanAuthRawChannel.reassemble(capReply.copyOfRange(20, capReply.size)))
    }

    @Test
    fun wholeFramesPassStraightThrough() {
        assertArrayEquals(nak, HeyCyanAuthRawChannel.reassemble(nak))
        assertArrayEquals(capReply, HeyCyanAuthRawChannel.reassemble(capReply))
    }

    @Test
    fun aNewFrameReplacesAnUnfinishedOne() {
        assertNull(HeyCyanAuthRawChannel.reassemble(capReply.copyOfRange(0, 20)))
        assertArrayEquals(nak, HeyCyanAuthRawChannel.reassemble(nak))
    }

    @Test
    fun rcspFramesAreNeverGluedToABufferedBcFragment() {
        val rcsp = hex("fedcba00") + ByteArray(16) { it.toByte() }
        assertNull(HeyCyanAuthRawChannel.reassemble(capReply.copyOfRange(0, 20)))
        assertArrayEquals(rcsp, HeyCyanAuthRawChannel.reassemble(rcsp))
    }

    @Test
    fun detectsGatedOneByteNaksIncludingVolumeAndPromptSound() {
        for (cmd in listOf(0x41, 0x45, 0x51, 0x52)) {
            val frame = HeyCyanAuthProtocol.bcFrame(cmd, byteArrayOf(0x03))
            assertEquals(cmd, HeyCyanAuthRawChannel.detectNak(frame))
        }
        // Real captured 0x51 NAK vs normal 20-byte 0x51 volume snapshot reply.
        assertEquals(0x51, HeyCyanAuthRawChannel.detectNak(hex("bc510100ff4103")))
        val normalVolumeReply = hex("bc511400f08d01010010000200100f0300100a03000000000000")
        assertNull(HeyCyanAuthRawChannel.detectNak(normalVolumeReply))
    }
}
