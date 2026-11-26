package com.fersaiyan.cyanbridge.glasses.offlineauth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

 




class HeyCyanCapabilityReplyTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private data class Case(val label: String, val frame: String, val cap: Int)

    private val cases = listOf(
        Case("AM01W 2.20.x", "bc47100046920109010081004000d000000000000000", 0xD0),
        Case("A02S 5.40.x", "bc471000b9850109010080000000d000000000000000", 0xD0),
        Case("C11M10A 2.00.x", "bc471000b0b70122010090807d20d000000000000000", 0xD0),
        Case("A02S 2.40.x", "bc471000b1e501090100800000005000000000000000", 0x50),
    )

    @Test
    fun realRepliesParseAndReportAuthAndBindRequired() {
        for (c in cases) {
            val frame = HeyCyanAuthProtocol.parseBcFrame(hex(c.frame))
            assertNotNull("${c.label}: frame must parse (CRC ok)", frame)
            assertEquals(HeyCyanAuthProtocol.CMD_CAPABILITY, frame!!.opcode)
            assertEquals("${c.label}: 16-byte payload", 16, frame.payload.size)
            assertEquals("${c.label}: payload[14] is always 0", 0, frame.payload[14].toInt())
            val cap = HeyCyanAuthProtocol.capabilityByteOf(frame.payload)
            assertEquals("${c.label}: capability byte", c.cap, cap)
            val req = HeyCyanAuthProtocol.parseCapability(cap!!)
            assertTrue("${c.label}: device-auth required", req.deviceAuthRequired)
            assertTrue("${c.label}: bind required", req.bindRequired)
        }
    }
}
