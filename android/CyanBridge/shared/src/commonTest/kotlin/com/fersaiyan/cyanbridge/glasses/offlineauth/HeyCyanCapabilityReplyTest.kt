package com.fersaiyan.cyanbridge.glasses.offlineauth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Capability replies exactly as current HeyCyan units send them (cmd 0x47, 16-byte payload). The bitfield
 * is payload[8]; payload[14] is always 0. Reading byte 14 made every gated unit report "no unlock needed"
 * while the glasses kept refusing the Wi-Fi start with the 1-byte 03 reply.
 */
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
            assertNotNull(frame, "${c.label}: frame must parse (CRC ok)")
            assertEquals(HeyCyanAuthProtocol.CMD_CAPABILITY, frame!!.opcode)
            assertEquals(16, frame.payload.size, "${c.label}: 16-byte payload")
            assertEquals(0, frame.payload[14].toInt(), "${c.label}: payload[14] is always 0")
            val cap = HeyCyanAuthProtocol.capabilityByteOf(frame.payload)
            assertEquals(c.cap, cap, "${c.label}: capability byte")
            val req = HeyCyanAuthProtocol.parseCapability(cap!!)
            assertTrue(req.deviceAuthRequired, "${c.label}: device-auth required")
            assertTrue(req.bindRequired, "${c.label}: bind required")
        }
    }

    /** Payload byte 1 is the control-layout id the controls guide is looked up by (padded to two digits there). */
    @Test
    fun realRepliesCarryTheControlLayoutId() {
        val expected = mapOf("AM01W 2.20.x" to 0x09, "A02S 5.40.x" to 0x09, "C11M10A 2.00.x" to 0x22, "A02S 2.40.x" to 0x09)
        for (c in cases) {
            val frame = HeyCyanAuthProtocol.parseBcFrame(hex(c.frame))!!
            assertEquals(expected.getValue(c.label), HeyCyanAuthProtocol.layoutIdOf(frame.payload), c.label)
        }
        // A short reply (the 1-byte refusal) has no layout id.
        assertEquals(null, HeyCyanAuthProtocol.layoutIdOf(byteArrayOf(0x03)))
        assertEquals(null, HeyCyanAuthProtocol.layoutIdOf(ByteArray(8)))
    }

    /** The glasses keep the BCD wall time and ignore the zone byte, so the zone written decides their clock. */
    @Test
    fun clockRecordIsWrittenInTheRequestedZone() {
        val instant = 1_795_669_200_000L // 2026-11-26T05:00:00Z
        val base = byteArrayOf(0, 0, 0, 0, 0, 0, 0x01, 0, 0)
        val utc8 = HeyCyanAuthProtocol.clockRecordInZone(base, instant, HeyCyanAuthProtocol.TICKET_CLOCK_OFFSET_MINUTES)
        assertEquals("26 11 26 13 00 01 01 11 01", utc8.joinToString(" ") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') })
        val saoPaulo = HeyCyanAuthProtocol.clockRecordInZone(base, instant, -3 * 60)
        assertEquals("26 11 26 02 00 01 01 2b 01", saoPaulo.joinToString(" ") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') })
    }
}
