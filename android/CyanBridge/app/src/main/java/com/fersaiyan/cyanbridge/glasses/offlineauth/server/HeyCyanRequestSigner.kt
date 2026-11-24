package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

 












class HeyCyanRequestSigner(
    private val keyId: String,
    private val apiSecret: String,
    private val signatureVersion: String = "2",
    private val nonceFactory: () -> String = { UUID.randomUUID().toString() },
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
     
    fun headers(method: String, target: String, body: ByteArray, accountToken: String): Map<String, String> {
        val nonce = nonceFactory()
        val timestamp = clockSeconds().toString()
        val signature = sign(method, target, body, nonce, timestamp)
        return linkedMapOf(
            "X-Signature-Version" to signatureVersion,
            "X-Key-Id" to keyId,
            "X-Nonce" to nonce,
            "X-Timestamp" to timestamp,
            "X-Signature" to signature,
            "token" to accountToken,
        )
    }

     
    fun sign(method: String, target: String, body: ByteArray, nonce: String, timestamp: String): String {
        val canonical = buildString {
            append("v").append(signatureVersion).append('\n')
            append(keyId).append('\n')
            append(timestamp).append('\n')
            append(nonce).append('\n')
            append(method.uppercase()).append('\n')
            append(target).append('\n')
            append(sha256Hex(body))
        }
        return hmacSha256Hex(apiSecret.toByteArray(Charsets.UTF_8), canonical.toByteArray(Charsets.UTF_8))
    }

    companion object {
        fun sha256Hex(data: ByteArray): String =
            HeyCyanSignatureCodec.encodeHex(MessageDigest.getInstance("SHA-256").digest(data))

        fun hmacSha256Hex(key: ByteArray, data: ByteArray): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return HeyCyanSignatureCodec.encodeHex(mac.doFinal(data))
        }
    }
}
