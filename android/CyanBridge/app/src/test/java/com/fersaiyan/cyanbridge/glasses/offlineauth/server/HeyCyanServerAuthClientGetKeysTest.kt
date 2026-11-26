package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

 




@RunWith(RobolectricTestRunner::class)
class HeyCyanServerAuthClientGetKeysTest {

    private val config = HeyCyanServerAuthConfig(
        baseUrl = "https://example.invalid/future/", appId = "CyanBridge", accountToken = "guest-token",
        bootstrapKeyId = "boot-key-id", bootstrapSecret = "boot-secret-0123456789",
    )

    @Test
    fun getKeysIsSignedWithTheBootstrapKey() = runBlocking {
        var captured: Request? = null
        var capturedBody = ByteArray(0)
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            captured = chain.request()
            capturedBody = Buffer().also { chain.request().body!!.writeTo(it) }.readByteArray()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(401).message("x")
                .body("""{"retCode":401}""".toResponseBody("application/json".toMediaType())).build()
        }).build()

        val result = runCatching { HeyCyanServerAuthClient(config, http = http).fetchTicket("D49E3F257A01", ByteArray(16)) }
        assertTrue("the 401 stops the flow", result.isFailure)

        assertNotNull(captured)
        val req = captured!!
        assertEquals("/future/encryption/getKeys", req.url.encodedPath)
        assertEquals("2", req.header("X-Signature-Version"))
        assertEquals("boot-key-id", req.header("X-Key-Id"))
        assertEquals("guest-token", req.header("token"))
        val nonce = req.header("X-Nonce")!!
        val ts = req.header("X-Timestamp")!!
        val expected = HeyCyanRequestSigner("boot-key-id", "boot-secret-0123456789")
            .sign("POST", "/future/encryption/getKeys", capturedBody, nonce, ts)
        assertEquals(expected, req.header("X-Signature"))

        val json = JSONObject(String(capturedBody))
        assertEquals("aiKeys", json.getString("keyType"))
        assertEquals("CyanBridge", json.getString("app"))
    }

    @Test
    fun notProvisionedWithoutTheBootstrapKey() {
        assertTrue(config.isProvisioned)
        assertFalse(config.copy(bootstrapKeyId = "").isProvisioned)
        assertFalse(config.copy(bootstrapSecret = "").isProvisioned)
    }
}
