package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.security.MessageDigest

class HeyCyanRequestSignerTest {

    private val keyId = "kid-123"
    private val apiSecret = "s3cr3t-abc"
    private val signer = HeyCyanRequestSigner(
        keyId = keyId, apiSecret = apiSecret, crypto = JcaHeyCyanAuthCrypto,
        nonceFactory = { "fixed-nonce" }, clockSeconds = { 1_700_000_000L },
    )

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test
    fun canonicalStringMatchesSpecAndHmac() {
        val body = """{"mac":"AABBCCDDEEFF","challenge":"deadbeef"}""".toByteArray()
        val target = "/future/sdk/ai/device/ticket"
        val bodyHash = hex(MessageDigest.getInstance("SHA-256").digest(body))
        val expectedCanonical = "v2\n$keyId\n1700000000\nfixed-nonce\nPOST\n$target\n$bodyHash"
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(apiSecret.toByteArray(), "HmacSHA256")) }
        val expected = hex(mac.doFinal(expectedCanonical.toByteArray()))

        assertEquals(expected, signer.sign("POST", target, body, "fixed-nonce", "1700000000"))
    }

    @Test
    fun headersCarryAllFields() {
        val h = signer.headers("POST", "/future/sdk/ai/device/ticket", "{}".toByteArray(), "guest-token")
        assertEquals("2", h["X-Signature-Version"])
        assertEquals(keyId, h["X-Key-Id"])
        assertEquals("fixed-nonce", h["X-Nonce"])
        assertEquals("1700000000", h["X-Timestamp"])
        assertEquals("guest-token", h["token"])
        assertEquals(64, h["X-Signature"]!!.length) // SHA-256 HMAC = 32 bytes = 64 hex chars
        assertTrue(h["X-Signature"]!!.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun methodIsUppercasedInSignature() {
        val body = "{}".toByteArray()
        assertEquals(
            signer.sign("POST", "/x", body, "n", "1"),
            signer.sign("post", "/x", body, "n", "1"),
        )
    }
}
