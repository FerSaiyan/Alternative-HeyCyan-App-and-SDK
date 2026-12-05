package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.glasses.offlineauth.AuthResponse
import com.fersaiyan.cyanbridge.glasses.offlineauth.GlassesAuthTransport
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature

/**
 * End-to-end unlocker test with no Android and no device: a simulated server-gate unit that performs
 * the real RSA verify against a test key, a fake signing server that signs with the matching key, and
 * the real cache + frame builder. Proves the orchestration, caching, and challenge flow are correct.
 */
class HeyCyanServerGateUnlockerTest {

    private val macStr = "123456789ABC"
    private val macBytes = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x9A.toByte(), 0xBC.toByte())
    // Use the real clock: the cache validates ticket windows against System.currentTimeMillis().
    private val now = System.currentTimeMillis() / 1000

    private val provisionedConfig = HeyCyanServerAuthConfig(
        baseUrl = "https://example.invalid/ai/", appId = "cyanbridge-test", accountToken = "guest",
    )

    /** Simulated glasses that enforce the real RSA verify, the time window, and the bond precondition. */
    private class SimServerGlasses(
        private val publicKey: java.security.PublicKey,
        private val ownMac: ByteArray,
        private val clock: Long,
        private val bonded: Boolean = true,
        private val challenge: ByteArray = ByteArray(16) { (9 - it).toByte() },
        private val connected: Boolean = true,
        /** When true the unit refuses every ticket until its clock has been set (cmd 0x40). */
        private val requiresClock: Boolean = false,
    ) : GlassesAuthTransport {
        var gateOpen = false; private set
        val opcodes = mutableListOf<Int>()
        private var clockSet = false
        override fun isConnected() = connected
        override suspend fun send(frame: ByteArray): AuthResponse {
            val p = HeyCyanAuthProtocol.parseBcFrame(frame) ?: error("bad frame/CRC")
            opcodes += p.opcode
            if (p.opcode == HeyCyanAuthProtocol.CMD_CLOCK) {
                clockSet = true
                return AuthResponse(HeyCyanAuthProtocol.CMD_CLOCK, byteArrayOf(0x00))
            }
            assertEquals(HeyCyanServerAuthFrames.CMD_DEVICE_AUTH, p.opcode)
            val subop = p.payload[0].toInt() and 0xFF
            val mode = p.payload[1].toInt() and 0xFF
            return when {
                subop == HeyCyanServerAuthFrames.SUBOP_CHALLENGE -> // inner started 01 (challenge request)
                    AuthResponse(0x72, byteArrayOf(0x01, 0x01, 0x10, 0x00) + challenge)
                subop == HeyCyanServerAuthFrames.SUBOP_WRITE && mode == HeyCyanServerAuthFrames.MODE_WRITE_TICKET -> {
                    val start = HeyCyanServerAuthFrames.readLe32(p.payload, 4) // device-epoch
                    val end = HeyCyanServerAuthFrames.readLe32(p.payload, 8)
                    val sig = p.payload.copyOfRange(12, 12 + 256)
                    val msg = HeyCyanServerAuthFrames.signedMessage(ownMac, start, end)
                    val nowDevice = HeyCyanServerAuthFrames.toDeviceEpoch(clock)
                    val ok = bonded && (clockSet || !requiresClock) && nowDevice in start..end && Signature.getInstance("SHA256withRSA").run {
                        initVerify(publicKey); update(msg); verify(sig)
                    }
                    if (ok) gateOpen = true
                    AuthResponse(0x72, if (ok) HeyCyanServerAuthFrames.REPLY_OK else HeyCyanServerAuthFrames.REPLY_FAIL)
                }
                else -> error("unexpected inner leading byte $mode")
            }
        }
    }

    /** Fake signing server: signs the documented message with the test private key. Counts calls. */
    private inner class FakeApi(private val kp: KeyPair) : HeyCyanServerAuthApi {
        var calls = 0; private set
        override suspend fun fetchTicket(mac: String, challenge: ByteArray) = sign(mac)
        override suspend fun fetchOnlineAuth(mac: String, challenge: ByteArray) = sign(mac)
        private fun sign(mac: String): ServerSignedTicket {
            calls++
            val start = now - 10; val end = now + 172_800
            // The server signs over the device-epoch window (the exact bytes the frame carries).
            val msg = HeyCyanServerAuthFrames.signedMessage(
                macBytes, HeyCyanServerAuthFrames.toDeviceEpoch(start), HeyCyanServerAuthFrames.toDeviceEpoch(end),
            )
            val sig = Signature.getInstance("SHA256withRSA").run { initSign(kp.private); update(msg); sign() }
            return ServerSignedTicket(mac, start, end, sig)
        }
    }

    private fun memCache() = HeyCyanTicketCache(object : HeyCyanTicketCache.Store {
        val m = HashMap<String, String>()
        override fun read(mac: String) = m[mac]
        override fun write(mac: String, value: String) { m[mac] = value }
        override fun remove(mac: String) { m.remove(mac) }
    })

    private fun keyPair() = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    @Test
    fun unlocksAndOpensGateWithServerSignature() = runBlocking {
        val kp = keyPair()
        val glasses = SimServerGlasses(kp.public, macBytes, now)
        val api = FakeApi(kp)
        val unlocker = HeyCyanServerGateUnlocker(glasses, api, memCache(), provisionedConfig)
        val r = unlocker.unlock(macStr)
        assertEquals(ServerUnlockResult.SUCCESS, r)
        assertTrue(glasses.gateOpen)
        assertEquals(1, api.calls)
    }

    @Test
    fun cachedTicketAvoidsSecondServerCall() = runBlocking {
        val kp = keyPair()
        val api = FakeApi(kp)
        val cache = memCache()
        // First unlock populates the cache.
        HeyCyanServerGateUnlocker(SimServerGlasses(kp.public, macBytes, now), api, cache, provisionedConfig).unlock(macStr)
        // Second unlock (fresh connection) should reuse the cache: no new server call.
        val glasses2 = SimServerGlasses(kp.public, macBytes, now)
        val r = HeyCyanServerGateUnlocker(glasses2, api, cache, provisionedConfig).unlock(macStr)
        assertEquals(ServerUnlockResult.SUCCESS, r)
        assertTrue(glasses2.gateOpen)
        assertEquals("server must be called only once across two unlocks", 1, api.calls)
    }

    @Test
    fun notProvisionedShortCircuits() = runBlocking {
        val kp = keyPair()
        val unlocker = HeyCyanServerGateUnlocker(
            SimServerGlasses(kp.public, macBytes, now), FakeApi(kp), memCache(), HeyCyanServerAuthConfig.DISABLED,
        )
        assertEquals(ServerUnlockResult.NOT_PROVISIONED, unlocker.unlock(macStr))
    }

    @Test
    fun refusedFreshTicketIsDroppedFromTheCache() = runBlocking {
        val kp = keyPair()
        val glasses = SimServerGlasses(kp.public, macBytes, now, bonded = false)
        val api = FakeApi(kp)
        val cache = memCache()
        val r = HeyCyanServerGateUnlocker(glasses, api, cache, provisionedConfig).unlock(macStr)
        assertEquals(ServerUnlockResult.AUTH_REJECTED, r)
        // Re-presenting a refused ticket can only be refused again, so it must not stay cached.
        assertNull(cache.peek(macStr))
        assertEquals(1, api.calls)
    }

    @Test
    fun refusedCachedTicketIsReplacedByOneFreshFetch() = runBlocking {
        val kp = keyPair()
        val api = FakeApi(kp)
        val cache = memCache()
        // A cached ticket signed by some other key: still inside its window, but the unit refuses it.
        val stale = FakeApi(keyPair())
        cache.put(stale.fetchTicket(macStr, ByteArray(0)))
        val glasses = SimServerGlasses(kp.public, macBytes, now)
        val unlocker = HeyCyanServerGateUnlocker(glasses, api, cache, provisionedConfig)
        assertEquals(ServerUnlockResult.SUCCESS, unlocker.unlock(macStr))
        assertTrue(glasses.gateOpen)
        assertEquals("exactly one fresh fetch after the cached ticket was refused", 1, api.calls)
        assertTrue(unlocker.steps.containsAll(listOf("cache-hit", "cached-ticket-rejected", "fetched-ticket", "gate-opened")))
    }

    @Test
    fun clockIsSetToUtc8ForTheTicketThenRestoredToLocal() = runBlocking {
        val kp = keyPair()
        val glasses = SimServerGlasses(kp.public, macBytes, now, requiresClock = true)
        val local = byteArrayOf(0x26, 0x11, 0x26, 0x02, 0x00, 0x00, 0x01, 0x2B, 0x01)
        val sent = mutableListOf<ByteArray>()
        val recording = object : GlassesAuthTransport by glasses {
            override suspend fun send(frame: ByteArray): AuthResponse {
                val p = HeyCyanAuthProtocol.parseBcFrame(frame)
                if (p?.opcode == HeyCyanAuthProtocol.CMD_CLOCK) sent += p.payload
                return glasses.send(frame)
            }
        }
        val unlocker = HeyCyanServerGateUnlocker(
            recording, FakeApi(kp), memCache(), provisionedConfig, clockPayload = { local },
        )
        assertEquals(ServerUnlockResult.SUCCESS, unlocker.unlock(macStr))
        assertEquals(HeyCyanAuthProtocol.CMD_CLOCK, glasses.opcodes.first())
        assertEquals(HeyCyanAuthProtocol.CMD_CLOCK, glasses.opcodes.last())
        assertEquals(2, sent.size)
        assertEquals("ticket clock is UTC+8", 0x11, sent[0][7].toInt())
        assertEquals("language byte kept", 0x01, sent[0][6].toInt())
        assertTrue("local record restored last", sent[1].contentEquals(local))
    }

    @Test
    fun clockIsRestoredEvenWhenTheTicketIsRefused() = runBlocking {
        val kp = keyPair()
        val glasses = SimServerGlasses(kp.public, macBytes, now, bonded = false)
        val unlocker = HeyCyanServerGateUnlocker(
            glasses, FakeApi(kp), memCache(), provisionedConfig, clockPayload = { ByteArray(9) },
        )
        assertEquals(ServerUnlockResult.AUTH_REJECTED, unlocker.unlock(macStr))
        assertEquals(HeyCyanAuthProtocol.CMD_CLOCK, glasses.opcodes.last())
        assertTrue(unlocker.steps.contains("clock-restored"))
    }

    @Test
    fun clockFailureDoesNotBlockTheUnlock() = runBlocking {
        val kp = keyPair()
        val inner = SimServerGlasses(kp.public, macBytes, now)
        val noClockReply = object : GlassesAuthTransport by inner {
            override suspend fun send(frame: ByteArray): AuthResponse {
                if (HeyCyanAuthProtocol.parseBcFrame(frame)?.opcode == HeyCyanAuthProtocol.CMD_CLOCK) error("timeout")
                return inner.send(frame)
            }
        }
        val unlocker = HeyCyanServerGateUnlocker(
            noClockReply, FakeApi(kp), memCache(), provisionedConfig, clockPayload = { ByteArray(9) },
        )
        assertEquals(ServerUnlockResult.SUCCESS, unlocker.unlock(macStr))
        assertTrue(unlocker.steps.any { it.startsWith("clock-set-failed") })
    }

    @Test
    fun serverUnavailableIsReported() = runBlocking {
        val kp = keyPair()
        val failing = object : HeyCyanServerAuthApi {
            override suspend fun fetchTicket(mac: String, challenge: ByteArray) =
                throw HeyCyanServerAuthException(HeyCyanServerAuthException.Reason.NOT_AUTHORIZED, "no app id")
            override suspend fun fetchOnlineAuth(mac: String, challenge: ByteArray) = fetchTicket(mac, challenge)
        }
        val unlocker = HeyCyanServerGateUnlocker(SimServerGlasses(kp.public, macBytes, now), failing, memCache(), provisionedConfig)
        assertEquals(ServerUnlockResult.SERVER_UNAVAILABLE, unlocker.unlock(macStr))
    }
}
