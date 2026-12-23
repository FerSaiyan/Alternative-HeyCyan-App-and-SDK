package com.fersaiyan.cyanbridge.glasses.offlineauth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * On server-ticket units the bind command (0x71) is refused with the 1-byte 03 reply until the server
 * ticket has been accepted, so the server step must run FIRST and the bind step after it. Pure
 * state-machine test with a fake unit; no device.
 */
class HeyCyanServerDeviceAuthOrderTest {

    /**
     * Fake server-ticket unit: requires device-auth and bind; answers 0x71 with the 03 refusal until the
     * ticket is accepted; then reports [registration] on the status query and answers the bind request
     * with a record when [pressed], else with an empty record (window over).
     */
    private class FakeServerUnit(
        val events: MutableList<String>,
        val registration: Int,
        val pressed: Boolean = true,
    ) : GlassesAuthTransport {
        var ticketAccepted = false
        override fun isConnected() = true
        override suspend fun send(frame: ByteArray): AuthResponse {
            val p = HeyCyanAuthProtocol.parseBcFrame(frame) ?: error("bad frame")
            return when (p.opcode) {
                HeyCyanAuthProtocol.CMD_CAPABILITY -> {
                    events += "capability"
                    val pl = ByteArray(16)
                    pl[0] = 0x01; pl[1] = 0x09; pl[2] = 0x01
                    pl[HeyCyanAuthProtocol.CAPABILITY_BYTE_INDEX] = 0xD0.toByte()
                    AuthResponse(HeyCyanAuthProtocol.CMD_CAPABILITY, pl)
                }
                HeyCyanAuthProtocol.CMD_BIND -> {
                    if (!ticketAccepted) {
                        events += "bind-refused"
                        return AuthResponse(HeyCyanAuthProtocol.CMD_BIND, byteArrayOf(0x03))
                    }
                    when (p.payload[0].toInt() and 0xFF) {
                        HeyCyanAuthProtocol.BIND_MODE_STATUS -> {
                            events += "bind-status"
                            AuthResponse(HeyCyanAuthProtocol.CMD_BIND, byteArrayOf(3, registration.toByte()))
                        }
                        HeyCyanAuthProtocol.BIND_MODE_BIND -> {
                            events += "bind-arm"
                            val record = if (pressed) byteArrayOf(2, 1, 1) else ByteArray(3).also { it[0] = 2 }
                            AuthResponse(HeyCyanAuthProtocol.CMD_BIND, record)
                        }
                        else -> error("unexpected bind mode")
                    }
                }
                else -> error("unexpected opcode ${p.opcode}")
            }
        }
    }

    private fun machine(unit: FakeServerUnit, serverResult: OfflineUnlockResult = OfflineUnlockResult.SUCCESS) =
        HeyCyanOfflineAuthStateMachine(
            transport = unit,
            serverDeviceAuth = {
                unit.events += "server"
                if (serverResult == OfflineUnlockResult.SUCCESS) unit.ticketAccepted = true
                serverResult
            },
        )

    @Test
    fun serverStepRunsBeforeBindAndUnregisteredUnitBindsWithFrontButton() = runTest {
        val events = mutableListOf<String>()
        val m = machine(FakeServerUnit(events, HeyCyanAuthProtocol.SERVER_BIND_UNREGISTERED))
        assertEquals(OfflineUnlockResult.SUCCESS, m.unlock())
        assertEquals(true, m.deviceAuthOk)
        assertEquals(true, m.bindOk)
        assertEquals(listOf("capability", "server", "bind-status", "bind-arm"), events)
        assertFalse(events.contains("bind-refused"), "bind must never be sent before the ticket")
    }

    @Test
    fun alreadyLinkedControllerNeedsNoFrontButton() = runTest {
        val events = mutableListOf<String>()
        val m = machine(FakeServerUnit(events, HeyCyanAuthProtocol.SERVER_BIND_LINKED))
        assertEquals(OfflineUnlockResult.SUCCESS, m.unlock())
        assertFalse(events.contains("bind-arm"))
        assertTrue(m.steps.contains("bind-status=linked"))
    }

    @Test
    fun unitRegisteredToAnotherControllerIsReported() = runTest {
        val events = mutableListOf<String>()
        val m = machine(FakeServerUnit(events, HeyCyanAuthProtocol.SERVER_BIND_OTHER_CONTROLLER))
        assertEquals(OfflineUnlockResult.BOUND_TO_OTHER, m.unlock())
        assertFalse(events.contains("bind-arm"))
    }

    @Test
    fun missedFrontButtonIsBindRejected() = runTest {
        val events = mutableListOf<String>()
        val m = machine(FakeServerUnit(events, HeyCyanAuthProtocol.SERVER_BIND_UNREGISTERED, pressed = false))
        assertEquals(OfflineUnlockResult.BIND_REJECTED, m.unlock())
        assertEquals(false, m.bindOk)
    }

    @Test
    fun serverStepFailureStopsBeforeBind() = runTest {
        val events = mutableListOf<String>()
        val m = machine(FakeServerUnit(events, HeyCyanAuthProtocol.SERVER_BIND_UNREGISTERED), OfflineUnlockResult.AUTH_FAILED)
        assertEquals(OfflineUnlockResult.AUTH_FAILED, m.unlock())
        assertEquals(false, m.deviceAuthOk)
        assertFalse(events.any { it.startsWith("bind") }, "no bind command after a rejected ticket")
    }

    @Test
    fun withoutServerStepTheUnitIsReportedAsNeedingActivation() = runTest {
        val events = mutableListOf<String>()
        val unit = FakeServerUnit(events, HeyCyanAuthProtocol.SERVER_BIND_UNREGISTERED)
        val m = HeyCyanOfflineAuthStateMachine(transport = unit, serverDeviceAuth = null)
        // The fake errors on anything but 0x47/0x71, so this also proves no handshake frame was sent.
        assertEquals(OfflineUnlockResult.ACTIVATION_UNAVAILABLE, m.unlock())
        assertEquals(listOf("capability"), events)
        assertEquals(false, m.deviceAuthOk)
    }
}
