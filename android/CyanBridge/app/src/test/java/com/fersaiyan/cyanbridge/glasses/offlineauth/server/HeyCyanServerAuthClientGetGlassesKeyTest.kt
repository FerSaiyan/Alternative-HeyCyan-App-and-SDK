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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * The 1.0.182+ app self-provisions its signing credential:
 *
 *  1. `POST encryption/getGlassesKey` is **unsigned** and carries only the account/guest `token`.
 *  2. The response wraps a 32-byte AES key with RSA-OAEP and the 43-character signing key with AES-GCM.
 *  3. Signed requests use the issued `keyId`/signing key and the guest JWT returned by getGlassesKey.
 *
 * No network: the interceptor plays the server, then stops the flow at the first signed request.
 */
@RunWith(RobolectricTestRunner::class)
class HeyCyanServerAuthClientGetGlassesKeyTest {

    private val config = HeyCyanServerAuthConfig(
        baseUrl = "https://example.invalid/future/", appId = "CyanBridge", accountToken = "guest-token",
    )

    @Test
    fun getGlassesKeyIsUnsignedAndUsesTheToken() = runBlocking {
        var captured: Request? = null
        var capturedBody = ByteArray(0)
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            captured = chain.request()
            capturedBody = Buffer().also { chain.request().body!!.writeTo(it) }.readByteArray()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(401).message("x")
                .body("""{"retCode":401}""".toResponseBody("application/json".toMediaType())).build()
        }).build()

        val result = runCatching { androidServerAuthClient(config, http).fetchTicket("D49E3F257A01", ByteArray(16)) }
        assertTrue("the 401 stops the flow", result.isFailure)

        assertNotNull(captured)
        val req = captured!!
        assertEquals("/future/encryption/getGlassesKey", req.url.encodedPath)
        assertNull(req.header("X-Signature-Version"))
        assertNull(req.header("X-Key-Id"))
        assertEquals("guest-token", req.header("token"))

        val json = JSONObject(String(capturedBody))
        assertEquals("glassesKey", json.getString("keyType"))
        assertEquals("CyanBridge", json.getString("app"))
        assertEquals(1, json.getInt("type"))
        assertTrue(json.getString("publicKey").isNotBlank())
    }

    @Test
    fun provisionedNeedsBaseUrlAppIdAndToken() {
        assertTrue(config.isProvisioned)
        assertFalse(config.copy(baseUrl = "").isProvisioned)
        assertFalse(config.copy(appId = "").isProvisioned)
        assertFalse(config.copy(accountToken = "").isProvisioned)
    }

    @Test
    fun unwrapsTheIssuedSigningKeyAndSignsWithTheGuestJwt() = runBlocking {
        val keyId = "612a0e9c-5443-4e2a-9ee3-85a5a779e9cc"
        val signingKey = "q8LF1tiAL9Sn6KiXxR9Jl7H2O2btDITq6Dh4GDBD6Kc"
        val guestJwt = "guest-jwt-from-server"
        val expiresAtSeconds = System.currentTimeMillis() / 1000 + 3600

        var requests = 0
        var second: Request? = null
        var secondBody = ByteArray(0)
        val http = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val body = Buffer().also { req.body!!.writeTo(it) }.readByteArray()
            requests++
            if (requests == 1) {
                val pubB64 = JSONObject(String(body)).getString("publicKey")
                val pub = KeyFactory.getInstance("RSA")
                    .generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(pubB64)))

                val aesKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
                val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
                val rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
                rsa.init(
                    Cipher.ENCRYPT_MODE, pub,
                    OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec("SHA-1"), PSource.PSpecified.DEFAULT),
                )
                val encryptedAesKey = Base64.getEncoder().encodeToString(rsa.doFinal(aesKey))
                val aes = Cipher.getInstance("AES/GCM/NoPadding")
                aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), GCMParameterSpec(128, iv))
                val encryptedSigningKey = Base64.getEncoder()
                    .encodeToString(aes.doFinal(signingKey.toByteArray(Charsets.UTF_8)))
                val response = JSONObject()
                    .put("retCode", 0)
                    .put(
                        "data", JSONObject()
                            .put("keyId", keyId)
                            .put("signatureVersion", 2)
                            .put("encryptedAESKey", encryptedAesKey)
                            .put("iv", Base64.getEncoder().encodeToString(iv))
                            .put("encryptedApiKey", encryptedSigningKey)
                            .put("expiresAt", expiresAtSeconds)
                            .put("guestJwt", guestJwt),
                    )
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(response.toString().toResponseBody("application/json".toMediaType())).build()
            } else {
                second = req
                secondBody = body
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("stop")
                    .body("""{"retCode":401,"message":"stop"}""".toResponseBody("application/json".toMediaType())).build()
            }
        }).build()

        val failure = runCatching {
            androidServerAuthClient(config, http).fetchTicket("D49E3F257A01", ByteArray(16))
        }.exceptionOrNull()
        assertTrue(failure is HeyCyanServerAuthException)
        assertEquals(HeyCyanServerAuthException.Reason.TOKEN_REJECTED, (failure as HeyCyanServerAuthException).reason)
        assertEquals(2, requests)

        val signed = second!!
        assertEquals("/future/sdk/ai/device/ticket", signed.url.encodedPath)
        assertEquals("2", signed.header("X-Signature-Version"))
        assertEquals(keyId, signed.header("X-Key-Id"))
        assertEquals(guestJwt, signed.header("token"))
        val nonce = signed.header("X-Nonce")!!
        val ts = signed.header("X-Timestamp")!!
        val expected = HeyCyanRequestSigner(keyId, signingKey, JcaHeyCyanAuthCrypto)
            .sign("POST", "/future/sdk/ai/device/ticket", secondBody, nonce, ts)
        assertEquals(expected, signed.header("X-Signature"))
    }
}
