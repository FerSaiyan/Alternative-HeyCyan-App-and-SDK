package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import kotlin.io.encoding.Base64

/**
 * Decodes the signature string returned by the signing server into the raw 256-byte RSA signature the
 * glasses verify. The server encodes it as either hex (512 chars) or standard/URL-safe base64; this
 * accepts both and validates the decoded length.
 *
 * Pure Kotlin so it is JVM-unit-testable (no platform Base64).
 */
object HeyCyanSignatureCodec {

    /** Decodes [encoded] (hex or base64) to exactly [expectedLen] bytes, or throws with a clear message. */
    fun decodeSignature(encoded: String, expectedLen: Int = HeyCyanServerAuthFrames.SIGNATURE_LEN): ByteArray {
        val trimmed = encoded.trim()
        val bytes = when {
            looksLikeHex(trimmed) -> decodeHex(trimmed)
            else -> decodeBase64(trimmed)
        }
        require(bytes.size == expectedLen) {
            "decoded signature is ${bytes.size} bytes, expected $expectedLen"
        }
        return bytes
    }

    private fun looksLikeHex(s: String): Boolean =
        s.length % 2 == 0 && s.length >= 2 && s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    fun decodeHex(s: String): ByteArray {
        require(s.length % 2 == 0) { "hex string must have even length" }
        return ByteArray(s.length / 2) { i ->
            val hi = s[i * 2].digitToIntOrNull(16) ?: -1
            val lo = s[i * 2 + 1].digitToIntOrNull(16) ?: -1
            require(hi >= 0 && lo >= 0) { "invalid hex at index ${i * 2}" }
            ((hi shl 4) or lo).toByte()
        }
    }

    fun decodeBase64(s: String): ByteArray {
        // Normalize URL-safe to standard, then pad.
        var t = s.replace('-', '+').replace('_', '/').filterNot { it == '\n' || it == '\r' }
        when (t.length % 4) {
            2 -> t += "=="
            3 -> t += "="
            1 -> throw IllegalArgumentException("invalid base64 length")
        }
        return Base64.Default.decode(t)
    }

    fun encodeHex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append("0123456789abcdef"[v ushr 4])
            append("0123456789abcdef"[v and 0x0F])
        }
    }
}
