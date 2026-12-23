package com.fersaiyan.cyanbridge.glasses.offlineauth

import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerAuthApi
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerAuthConfig
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerAuthException
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerAuthFrames
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanServerGateUnlocker
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.HeyCyanTicketCache
import com.fersaiyan.cyanbridge.glasses.offlineauth.server.ServerSignedTicket
import com.fersaiyan.cyanbridge.shared.glasses.splitForBluetooth
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest

/** The iPhone's activation path from the first refusal to the open gate: split writes, server ticket, front button. */
class HeyCyanSerialActivationTest {
    private val mac = "12:34:56:78:9A:BC"
    private val issued = 1_795_669_200L

    @BeforeTest
    fun clear() = HeyCyanGateState.clear()

    /** Locked glasses behind a link of [maxWrite] bytes that never answer in the same turn. */
    private inner class LockedGlasses(
        private val scope: CoroutineScope,
        private val maxWrite: Int,
        private val pressesButton: Boolean = true,
        private val signature: Byte = 7,
    ) {
        lateinit var transport: HeyCyanSerialAuthTransport
        val opcodes = mutableListOf<Int>()
        var open = false
        private var ticketAccepted = false
        private var received = ByteArray(0)

        suspend fun write(frame: ByteArray): Boolean {
            splitForBluetooth(frame, maxWrite).forEach { piece ->
                received += piece
                HeyCyanAuthProtocol.parseBcFrame(received)?.let { command ->
                    received = ByteArray(0)
                    opcodes += command.opcode
                    scope.launch { answer(command.opcode, command.payload) }
                }
            }
            return true
        }

        private suspend fun answer(opcode: Int, payload: ByteArray) {
            delay(50)
            val reply = when (opcode) {
                HeyCyanAuthProtocol.CMD_CAPABILITY -> ByteArray(16).also { it[1] = 0x22; it[8] = 0xD0.toByte() }
                HeyCyanAuthProtocol.CMD_CLOCK -> byteArrayOf(0)
                HeyCyanServerAuthFrames.CMD_DEVICE_AUTH -> when {
                    payload[0].toInt() == 1 -> byteArrayOf(1, 1, 16, 0) + ByteArray(16)
                    payload.size == 4 + HeyCyanServerAuthFrames.TICKET_DATA_LEN && payload.last() == signature -> {
                        ticketAccepted = true
                        HeyCyanServerAuthFrames.REPLY_OK
                    }
                    else -> HeyCyanServerAuthFrames.REPLY_FAIL
                }
                HeyCyanAuthProtocol.CMD_BIND -> when {
                    !ticketAccepted -> byteArrayOf(3)
                    payload[0].toInt() == HeyCyanAuthProtocol.BIND_MODE_STATUS -> byteArrayOf(3, 2)
                    pressesButton -> {
                        delay(8_000)
                        open = true
                        byteArrayOf(2, 1, 1)
                    }
                    else -> {
                        delay(20_000)
                        byteArrayOf(2, 0, 0)
                    }
                }
                else -> error("unexpected command $opcode")
            }
            transport.onFrame(0x73, byteArrayOf(5)) // an unrelated notify in between
            transport.onFrame(opcode, reply)
        }
    }

    private fun controller(glasses: LockedGlasses, api: HeyCyanServerAuthApi, prompts: MutableList<String>) =
        HeyCyanGateController {
            HeyCyanOfflineAuthCoordinator(
                isEnabled = { true },
                transportFactory = { prompt ->
                    HeyCyanSerialAuthTransport({ true }, glasses::write, prompt).also { glasses.transport = it }
                },
                serverDeviceAuthFactory = { transport ->
                    val unlocker = HeyCyanServerGateUnlocker(
                        transport = transport,
                        api = api,
                        cache = HeyCyanTicketCache(object : HeyCyanTicketCache.Store {
                            override fun read(mac: String): String? = null
                            override fun write(mac: String, value: String) = Unit
                            override fun remove(mac: String) = Unit
                        }),
                        config = HeyCyanServerAuthConfig("https://example.invalid/", "CyanBridge", "token"),
                        clockPayload = { HeyCyanAuthProtocol.clockRecord(issued * 1000, -180) },
                        nowMillis = { issued * 1000 },
                    );
                    { unlocker.unlock(mac).toOfflineResult() }
                },
            )
        }

    private fun server(signature: Byte, requests: MutableList<String> = mutableListOf()) = object : HeyCyanServerAuthApi {
        override suspend fun fetchTicket(mac: String, challenge: ByteArray): ServerSignedTicket {
            requests += "$mac/${challenge.size}"
            return ServerSignedTicket(mac, issued, issued + 172_800, ByteArray(256) { signature })
        }

        override suspend fun fetchOnlineAuth(mac: String, challenge: ByteArray) = fetchTicket(mac, challenge)
    }

    @Test
    fun aRefusedCommandActivatesTheGlassesAndIsSentAgain() = runTest {
        for (maxWrite in listOf(20, 182)) {
            HeyCyanGateState.clear()
            val glasses = LockedGlasses(this, maxWrite)
            val requests = mutableListOf<String>()
            val prompts = mutableListOf<String>()
            var resent = 0
            val result = controller(glasses, server(7, requests), prompts)
                .onGatedNak(0x41, prompt = { prompts += "press" }, retry = { resent++ })
            assertEquals(OfflineUnlockResult.SUCCESS, result)
            assertTrue(glasses.open)
            assertEquals(1, resent)
            assertEquals(listOf("press"), prompts)
            assertEquals(listOf("$mac/16"), requests)
            // Capability, clock in UTC+8, challenge, ticket, local clock again, bind status, bind.
            assertEquals(listOf(0x47, 0x40, 0x72, 0x72, 0x40, 0x71, 0x71), glasses.opcodes)
            assertEquals(0x22, HeyCyanGateState.layoutId)
        }
    }

    @Test
    fun aMissedButtonPressIsNotAnActivation() = runTest {
        val glasses = LockedGlasses(this, 182, pressesButton = false)
        var resent = 0
        val result = controller(glasses, server(7), mutableListOf()).onGatedNak(0x41, retry = { resent++ })
        assertEquals(OfflineUnlockResult.BIND_REJECTED, result)
        assertFalse(glasses.open)
        assertEquals(0, resent)
    }

    @Test
    fun aRefusedTicketAndAServerFailureStopBeforeTheButton() = runTest {
        val refused = LockedGlasses(this, 182)
        assertEquals(OfflineUnlockResult.AUTH_FAILED, controller(refused, server(9), mutableListOf()).onGatedNak(0x41))
        assertFalse(HeyCyanAuthProtocol.CMD_BIND in refused.opcodes)

        val offline = object : HeyCyanServerAuthApi {
            override suspend fun fetchTicket(mac: String, challenge: ByteArray): ServerSignedTicket =
                throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.NETWORK, "offline")

            override suspend fun fetchOnlineAuth(mac: String, challenge: ByteArray) = fetchTicket(mac, challenge)
        }
        val unreachable = LockedGlasses(this, 182)
        assertEquals(OfflineUnlockResult.TRANSPORT_ERROR, controller(unreachable, offline, mutableListOf()).onGatedNak(0x41))
        assertFalse(HeyCyanAuthProtocol.CMD_BIND in unreachable.opcodes)
    }

    @Test
    fun silentGlassesEndInATransportError() = runTest {
        val transport = HeyCyanSerialAuthTransport({ true }, { true }, {})
        assertEquals(OfflineUnlockResult.TRANSPORT_ERROR, HeyCyanOfflineAuthStateMachine(transport).unlock())
    }
}
