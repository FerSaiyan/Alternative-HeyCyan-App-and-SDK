package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import com.fersaiyan.cyanbridge.glasses.offlineauth.AuthResponse
import com.fersaiyan.cyanbridge.glasses.offlineauth.GlassesAuthTransport
import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature

 




class HeyCyanServerGateUnlockerTest {

    private val macStr = "123456789ABC"
    private val macBytes = byteArrayOf(0x12, 0x34, 0x56, 0x78, 0x9A.toByte(), 0xBC.toByte())
     
    private val now = System.currentTimeMillis() / 1000

    private val provisionedConfig = HeyCyanServerAuthConfig(
        baseUrl = "https://example.invalid/ai/", appId = "cyanbridge-test", accountToken = "guest",
    )

     
    private class SimServerGlasses(
        private val publicKey: java.security.PublicKey,
        private val ownMac: ByteArray,
        private val clock: Long,
        private val bonded: Boolean = true,
        private val challenge: ByteArray = byteArrayOf(9, 8, 7, 6),
        private val connected: Boolean = true,
    ) : GlassesAuthTransport {
        var gateOpen = false; private set
        override fun isConnected() = connected
        override suspend fun send(frame: ByteArray): AuthResponse {
            val p = HeyCyanAuthProtocol.parseBcFrame(frame) ?: error("bad frame/CRC")
            assertEquals(HeyCyanServerAuthFrames.CMD_DEVICE_AUTH, p.opcode)
            val subop = p.payload[0].toInt() and 0xFF
            val mode = p.payload[1].toInt() and 0xFF
            return when {
                subop == HeyCyanServerAuthFrames.SUBOP_CHALLENGE ->  
                    AuthResponse(0x72, byteArrayOf(0x01, 0x01) + challenge)
                subop == HeyCyanServerAuthFrames.SUBOP_WRITE && mode == HeyCyanServerAuthFrames.MODE_WRITE_TICKET -> {
                    val start = HeyCyanServerAuthFrames.readLe32(p.payload, 4)  
                    val end = HeyCyanServerAuthFrames.readLe32(p.payload, 8)
                    val sig = p.payload.copyOfRange(12, 12 + 256)
                    val msg = HeyCyanServerAuthFrames.signedMessage(ownMac, start, end)
                    val nowDevice = HeyCyanServerAuthFrames.toDeviceEpoch(clock)
                    val ok = bonded && nowDevice in start..end && Signature.getInstance("SHA256withRSA").run {
                        initVerify(publicKey); update(msg); verify(sig)
                    }
                    if (ok) gateOpen = true
                    AuthResponse(0x72, if (ok) HeyCyanServerAuthFrames.REPLY_OK else HeyCyanServerAuthFrames.REPLY_FAIL)
                }
                else -> error("unexpected inner leading byte $mode")
            }
        }
    }

     
    private inner class FakeApi(private val kp: KeyPair) : HeyCyanServerAuthApi {
        var calls = 0; private set
        override suspend fun fetchTicket(mac: String, challenge: ByteArray) = sign(mac)
        override suspend fun fetchOnlineAuth(mac: String, challenge: ByteArray) = sign(mac)
        private fun sign(mac: String): ServerSignedTicket {
            calls++
            val start = now - 10; val end = now + 172_800
             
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
         
        HeyCyanServerGateUnlocker(SimServerGlasses(kp.public, macBytes, now), api, cache, provisionedConfig).unlock(macStr)
         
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
    fun rejectedWhenNotBondedButValidTicketIsKeptForRetry() = runBlocking {
        val kp = keyPair()
        val glasses = SimServerGlasses(kp.public, macBytes, now, bonded = false)
        val api = FakeApi(kp)
        val cache = memCache()
        val r = HeyCyanServerGateUnlocker(glasses, api, cache, provisionedConfig).unlock(macStr)
        assertEquals(ServerUnlockResult.AUTH_REJECTED, r)
         
         
        assertTrue(cache.getValid(macStr, now) != null)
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
