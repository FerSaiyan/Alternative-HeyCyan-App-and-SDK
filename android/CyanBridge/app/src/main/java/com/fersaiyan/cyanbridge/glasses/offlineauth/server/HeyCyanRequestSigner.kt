package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Builds the signed-request headers the HeyCyan AI endpoints require. Pure (no Android, no OkHttp) so
 * the signing is JVM-unit-testable.
 *
 * Signature: a 7-line canonical string
 * ```
 *   v2 \n keyId \n timestamp \n nonce \n method \n target \n lowerhex(SHA256(body))
 * ```
 * HMAC-SHA256 with the server-issued apiSecret as the key, output lowercase hex. `timestamp` is epoch
 * seconds, `nonce` a fresh UUID per request, `target` the request path (and query, if any), `method`
 * upper-case. The request body for device-auth is plaintext JSON (these endpoints do not encrypt the
 * body), so `SHA256(body)` is over the exact bytes sent.
 */
class HeyCyanRequestSigner(
    private val keyId: String,
    private val apiSecret: String,
    private val signatureVersion: String = "2",
    private val nonceFactory: () -> String = { UUID.randomUUID().toString() },
    private val clockSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    /** The headers to attach to a signed request to [target] (path[+query]) with [method] and [body]. */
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

    /** The lowercase-hex HMAC-SHA256 over the canonical string, for the given request parts. */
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
