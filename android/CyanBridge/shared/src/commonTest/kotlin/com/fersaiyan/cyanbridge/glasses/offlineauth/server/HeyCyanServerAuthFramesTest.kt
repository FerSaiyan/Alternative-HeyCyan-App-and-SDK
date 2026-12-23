package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pure wire-format checks for the cmd-0x72 device-auth frames (no Android, no device). */
class HeyCyanServerAuthFramesTest {

    @Test
    fun le32RoundTrips() {
        for (v in listOf(0L, 1L, 0xFFL, 0x1234L, 1_700_000_000L, 0xFFFFFFFFL)) {
            val enc = HeyCyanServerAuthFrames.le32(v)
            assertEquals(4, enc.size)
            assertEquals(v, HeyCyanServerAuthFrames.readLe32(enc, 0))
        }
    }

    @Test
    fun le32IsLittleEndian() {
        assertContentEquals(byteArrayOf(0x78, 0x56, 0x34, 0x12), HeyCyanServerAuthFrames.le32(0x12345678L))
    }

    @Test
    fun ticketFrameHasCorrectStructureAndCrc() {
        val issued = 1_700_000_000L
        val expires = issued + 172_800L
        val sig = ByteArray(256) { (it and 0xFF).toByte() }

        val frame = HeyCyanServerAuthFrames.serverSignatureFrame(issued, expires, sig)

        // Outer frame parses and the CRC-16/MODBUS verifies (parse returns null on bad CRC).
        val parsed = HeyCyanAuthProtocol.parseBcFrame(frame)
        assertTrue(parsed != null, "outer frame must parse and pass CRC")
        assertEquals(HeyCyanServerAuthFrames.CMD_DEVICE_AUTH, parsed!!.opcode)

        val inner = parsed.payload
        // inner = [0x02, 0x02, 0x08, 0x01, data(264)]  (the confirmed offline-ticket shape)
        assertEquals(4 + HeyCyanServerAuthFrames.TICKET_DATA_LEN, inner.size)
        assertEquals(HeyCyanServerAuthFrames.SUBOP_WRITE, inner[0].toInt() and 0xFF)
        assertEquals(HeyCyanServerAuthFrames.MODE_WRITE_TICKET, inner[1].toInt() and 0xFF)
        assertEquals(0x08, inner[2].toInt() and 0xFF)
        assertEquals(0x01, inner[3].toInt() and 0xFF)
        val dataLen = (inner[2].toInt() and 0xFF) or ((inner[3].toInt() and 0xFF) shl 8)
        assertEquals(HeyCyanServerAuthFrames.TICKET_DATA_LEN, dataLen)

        // Windows are carried in device-epoch (Unix minus the device-epoch offset).
        assertEquals(HeyCyanServerAuthFrames.toDeviceEpoch(issued), HeyCyanServerAuthFrames.readLe32(inner, 4))
        assertEquals(HeyCyanServerAuthFrames.toDeviceEpoch(expires), HeyCyanServerAuthFrames.readLe32(inner, 8))
        assertContentEquals(sig, inner.copyOfRange(12, 12 + 256))
    }

    @Test
    fun deviceEpochConversionRoundTrips() {
        val unix = 1_700_000_000L
        assertEquals(unix, HeyCyanServerAuthFrames.fromDeviceEpoch(HeyCyanServerAuthFrames.toDeviceEpoch(unix)))
        assertEquals(unix - 946_656_000L, HeyCyanServerAuthFrames.toDeviceEpoch(unix))
    }

    @Test
    fun ticketRejectsWrongSignatureLength() {
        assertFailsWith<IllegalArgumentException> { HeyCyanServerAuthFrames.serverSignatureFrame(1L, 2L, ByteArray(255)) }
    }

    @Test
    fun challengeRequestFrameIsLiteral0101() {
        val frame = HeyCyanServerAuthFrames.challengeRequestFrame()
        val parsed = HeyCyanAuthProtocol.parseBcFrame(frame)!!
        assertEquals(HeyCyanServerAuthFrames.CMD_DEVICE_AUTH, parsed.opcode)
        assertContentEquals(byteArrayOf(0x01, 0x01), parsed.payload)
    }

    @Test
    fun signedMessageLayout() {
        val mac = byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte())
        val msg = HeyCyanServerAuthFrames.signedMessage(mac, 0x11111111L, 0x22222222L)
        // "GSAT"(4) + mac(6) + start(4) + end(4) = 18
        assertEquals(18, msg.size)
        assertContentEquals("GSAT".encodeToByteArray(), msg.copyOfRange(0, 4))
        assertContentEquals(mac, msg.copyOfRange(4, 10))
        assertContentEquals(byteArrayOf(0x11, 0x11, 0x11, 0x11), msg.copyOfRange(10, 14))
        assertContentEquals(byteArrayOf(0x22, 0x22, 0x22, 0x22), msg.copyOfRange(14, 18))
    }

    @Test
    fun replyInterpretation() {
        assertTrue(HeyCyanServerAuthFrames.isAuthAccepted(byteArrayOf(0x02, 0x01)))
        assertFalse(HeyCyanServerAuthFrames.isAuthAccepted(byteArrayOf(0x02, 0x00)))
        assertFalse(HeyCyanServerAuthFrames.isAuthAccepted(byteArrayOf(0x02)))
    }

    @Test
    fun challengeFromReplyReturnsOnlyThe16ChallengeBytes() {
        // Reply payload as the glasses send it: 01 | status 01 | len 10 00 | 16 bytes.
        val challenge = ByteArray(16) { (0x60 + it).toByte() }
        val reply = byteArrayOf(0x01, 0x01, 0x10, 0x00) + challenge
        assertContentEquals(challenge, HeyCyanServerAuthFrames.challengeFromReply(reply))
        // The length field is not part of the challenge (the server gets exactly 32 hex chars).
        assertEquals(32, HeyCyanSignatureCodec.encodeHex(HeyCyanServerAuthFrames.challengeFromReply(reply)!!).length)
    }

    @Test
    fun challengeFromReplyRejectsRefusalsAndOtherLayouts() {
        val challenge = ByteArray(16) { it.toByte() }
        assertNull(HeyCyanServerAuthFrames.challengeFromReply(byteArrayOf(0x01, 0x00, 0x10, 0x00) + challenge), "status 0 = refused")
        assertNull(HeyCyanServerAuthFrames.challengeFromReply(byteArrayOf(0x01, 0x01, 0x08, 0x00) + challenge), "wrong length field")
        assertNull(HeyCyanServerAuthFrames.challengeFromReply(byteArrayOf(0x02, 0x01, 0x10, 0x00) + challenge), "not a challenge reply")
        assertNull(HeyCyanServerAuthFrames.challengeFromReply(byteArrayOf(0x01, 0x01, 0x10, 0x00, 0x01)), "truncated")
        assertNull(HeyCyanServerAuthFrames.challengeFromReply(ByteArray(0)))
    }
}
