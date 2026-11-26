package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

 




class HeyCyanTicketEpochTest {

    private val sig = ByteArray(256) { 1 }

    @Test
    fun serverDeviceEpochBecomesUnixAndWireIsDeviceEpochExactlyOnce() {
        val nowUnix = System.currentTimeMillis() / 1000
         
        val issuedDevice = HeyCyanServerAuthFrames.toDeviceEpoch(nowUnix - 10)
        val expiresDevice = HeyCyanServerAuthFrames.toDeviceEpoch(nowUnix + 172_800)

        val ticket = ServerSignedTicket.fromServerDeviceEpoch("AABBCCDDEEFF", issuedDevice, expiresDevice, sig)

         
        assertEquals(nowUnix - 10, ticket.issuedEpoch)
        assertEquals(nowUnix + 172_800, ticket.expiresEpoch)
        assertTrue("ticket must be valid now", ticket.isValidAt(nowUnix))

         
         
        val frame = HeyCyanServerAuthFrames.serverSignatureFrame(ticket.issuedEpoch, ticket.expiresEpoch, sig)
        val inner = HeyCyanAuthProtocol.parseBcFrame(frame)!!.payload
        assertEquals(issuedDevice, HeyCyanServerAuthFrames.readLe32(inner, 4))
        assertEquals(expiresDevice, HeyCyanServerAuthFrames.readLe32(inner, 8))
        assertTrue("wire window must be positive", HeyCyanServerAuthFrames.readLe32(inner, 4) > 0)
    }

    @Test
    fun matchesCapturedSample() {
         
        val ticket = ServerSignedTicket.fromServerDeviceEpoch("AABBCCDDEEFF", 848_886_883L, 849_059_683L, sig)
        assertEquals(848_886_883L + 946_656_000L, ticket.issuedEpoch)
        assertEquals(172_800L, ticket.expiresEpoch - ticket.issuedEpoch)  
        val inner = HeyCyanAuthProtocol.parseBcFrame(
            HeyCyanServerAuthFrames.serverSignatureFrame(ticket.issuedEpoch, ticket.expiresEpoch, sig),
        )!!.payload
        assertEquals(848_886_883L, HeyCyanServerAuthFrames.readLe32(inner, 4))  
    }
}
