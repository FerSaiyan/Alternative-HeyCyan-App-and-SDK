package com.fersaiyan.cyanbridge.glasses.offlineauth

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

 



class HeyCyanServerDeviceAuthOrderTest {

     
    private class FakeTransport(val events: MutableList<String>) : GlassesAuthTransport {
        override fun isConnected() = true
        override suspend fun send(frame: ByteArray): AuthResponse {
            val p = HeyCyanAuthProtocol.parseBcFrame(frame) ?: error("bad frame")
            return when (p.opcode) {
                HeyCyanAuthProtocol.CMD_CAPABILITY -> {
                    events += "capability"
                    val pl = ByteArray(15)
                    pl[HeyCyanAuthProtocol.CAPABILITY_BYTE_INDEX] =
                        (HeyCyanAuthProtocol.CAP_DEVICE_AUTH_REQUIRED or HeyCyanAuthProtocol.CAP_BIND_REQUIRED).toByte()
                    AuthResponse(HeyCyanAuthProtocol.CMD_CAPABILITY, pl)
                }
                HeyCyanAuthProtocol.CMD_BIND -> when (p.payload[0].toInt() and 0xFF) {
                    HeyCyanAuthProtocol.BIND_MODE_STATUS -> {
                        events += "bind-status"
                        AuthResponse(HeyCyanAuthProtocol.CMD_BIND, byteArrayOf(3, HeyCyanAuthProtocol.BIND_STATUS_UNBOUND.toByte()))
                    }
                    HeyCyanAuthProtocol.BIND_MODE_BIND -> {
                        events += "bind-arm"
                        AuthResponse(HeyCyanAuthProtocol.CMD_BIND, byteArrayOf(2, HeyCyanAuthProtocol.BIND_RESULT_OK.toByte()))
                    }
                    else -> error("unexpected bind mode")
                }
                else -> error("unexpected opcode 0x%02X".format(p.opcode))
            }
        }
    }

    @Test
    fun serverStepRunsAfterBindAndSucceeds() = runBlocking {
        val events = mutableListOf<String>()
        val transport = FakeTransport(events)
        val machine = HeyCyanOfflineAuthStateMachine(
            transport = transport,
            serverDeviceAuth = { events += "server"; OfflineUnlockResult.SUCCESS },
        )
        val result = machine.unlock()
        assertEquals(OfflineUnlockResult.SUCCESS, result)
        assertEquals(true, machine.deviceAuthOk)
         
        assertTrue("bind must run before the server step", events.indexOf("bind-arm") < events.indexOf("server"))
        assertTrue(events.contains("server"))
    }

    @Test
    fun serverStepFailurePropagatesAfterBind() = runBlocking {
        val events = mutableListOf<String>()
        val transport = FakeTransport(events)
        val machine = HeyCyanOfflineAuthStateMachine(
            transport = transport,
            serverDeviceAuth = { events += "server"; OfflineUnlockResult.AUTH_FAILED },
        )
        val result = machine.unlock()
        assertEquals(OfflineUnlockResult.AUTH_FAILED, result)
        assertEquals(false, machine.deviceAuthOk)
        assertTrue(events.indexOf("bind-arm") < events.indexOf("server"))
    }

    @Test
    fun legacyPathUnchangedWhenNoServerStep() = runBlocking {
         
        val events = mutableListOf<String>()
        val transport = FakeTransport(events)
        val machine = HeyCyanOfflineAuthStateMachine(transport = transport, serverDeviceAuth = null)
         
         
        runCatching { machine.unlock() }
        assertTrue("no server step in legacy mode", !events.contains("server"))
    }
}
