package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression for the device-epoch hazard: the server returns issued/expires in device-epoch, but a
 * [ServerSignedTicket] holds Unix and the frame re-applies the offset. This exercises the full
 * server->ticket->wire chain (what the round-trip test skipped) so the offset is applied exactly once.
 */
class HeyCyanTicketEpochTest {

    private val sig = ByteArray(256) { 1 }

    @Test
    fun serverDeviceEpochBecomesUnixAndWireIsDeviceEpochExactlyOnce() {
        val nowUnix = System.currentTimeMillis() / 1000
        // Simulate what the live server sends: window bounds already in device-epoch.
        val issuedDevice = HeyCyanServerAuthFrames.toDeviceEpoch(nowUnix - 10)
        val expiresDevice = HeyCyanServerAuthFrames.toDeviceEpoch(nowUnix + 172_800)

        val ticket = ServerSignedTicket.fromServerDeviceEpoch("AABBCCDDEEFF", issuedDevice, expiresDevice, sig)

        // Stored in Unix, so cache validity against the system clock works.
        assertEquals(nowUnix - 10, ticket.issuedEpoch)
        assertEquals(nowUnix + 172_800, ticket.expiresEpoch)
        assertTrue("ticket must be valid now", ticket.isValidAt(nowUnix))

        // On the wire, the window must be the ORIGINAL device-epoch values — offset applied exactly once,
        // not twice (double-subtraction would make these negative and fail the firmware check).
        val frame = HeyCyanServerAuthFrames.serverSignatureFrame(ticket.issuedEpoch, ticket.expiresEpoch, sig)
        val inner = HeyCyanAuthProtocol.parseBcFrame(frame)!!.payload
        assertEquals(issuedDevice, HeyCyanServerAuthFrames.readLe32(inner, 4))
        assertEquals(expiresDevice, HeyCyanServerAuthFrames.readLe32(inner, 8))
        assertTrue("wire window must be positive", HeyCyanServerAuthFrames.readLe32(inner, 4) > 0)
    }

    @Test
    fun matchesCapturedSample() {
        // Example: ticketIssued 848886883 is device-epoch for unix 1795542882 (+/-1s rounding).
        val ticket = ServerSignedTicket.fromServerDeviceEpoch("AABBCCDDEEFF", 848_886_883L, 849_059_683L, sig)
        assertEquals(848_886_883L + 946_656_000L, ticket.issuedEpoch)
        assertEquals(172_800L, ticket.expiresEpoch - ticket.issuedEpoch) // 48h window
        val inner = HeyCyanAuthProtocol.parseBcFrame(
            HeyCyanServerAuthFrames.serverSignatureFrame(ticket.issuedEpoch, ticket.expiresEpoch, sig),
        )!!.payload
        assertEquals(848_886_883L, HeyCyanServerAuthFrames.readLe32(inner, 4)) // back to device-epoch on the wire
    }
}
