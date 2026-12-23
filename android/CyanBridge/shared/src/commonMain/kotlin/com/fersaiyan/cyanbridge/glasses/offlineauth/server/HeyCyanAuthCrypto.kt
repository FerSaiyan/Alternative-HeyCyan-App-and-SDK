package com.fersaiyan.cyanbridge.glasses.offlineauth.server

/** The platform cryptography behind the server-ticket path (Android: JCA; iOS: CommonCrypto, Security and CryptoKit). */
interface HeyCyanAuthCrypto {
    fun randomUuid(): String
    fun sha256(data: ByteArray): ByteArray
    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray

    /** AES-GCM with a 128-bit tag at the end of [sealed]; throws when the tag does not match. */
    fun aesGcmDecrypt(key: ByteArray, iv: ByteArray, sealed: ByteArray): ByteArray

    /** A new in-memory RSA-2048 key pair for one session. */
    fun newRsaKey(): RsaKey

    interface RsaKey {
        /** X.509 SubjectPublicKeyInfo, DER. */
        val publicKeyDer: ByteArray

        /** RSA-OAEP, SHA-256 label hash, MGF1 with SHA-1 (what JCA's default OAEP parameters use). */
        fun unwrapOaep(ciphertext: ByteArray): ByteArray
    }
}

/** What platforms without these exact RSA formats need on top of a raw RSA operation. */
object RsaFormats {
    const val MODULUS_BYTES = 256

    /** SEQUENCE { AlgorithmIdentifier rsaEncryption, BIT STRING { the PKCS#1 key } } for a 270-byte RSA-2048 key. */
    private val SPKI_PREFIX = byteArrayOf(
        0x30, 0x82.toByte(), 0x01, 0x22, 0x30, 0x0D, 0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(),
        0x0D, 0x01, 0x01, 0x01, 0x05, 0x00, 0x03, 0x82.toByte(), 0x01, 0x0F, 0x00,
    )
    private const val PKCS1_LENGTH = 270

    /** The X.509 form of an RSA-2048 public key exported as PKCS#1 (exponent 65537). */
    fun subjectPublicKeyInfo(pkcs1: ByteArray): ByteArray {
        require(pkcs1.size == PKCS1_LENGTH) { "expected a $PKCS1_LENGTH-byte RSA-2048 key, got ${pkcs1.size}" }
        return SPKI_PREFIX + pkcs1
    }

    /**
     * Removes OAEP padding (RFC 8017, 7.1.2, empty label) from [encoded], the raw RSA result. Hashes are parameters
     * because the label hash and the MGF1 hash differ here, a mix iOS has no ready-made algorithm for.
     */
    fun oaepUnpad(encoded: ByteArray, labelHash: (ByteArray) -> ByteArray, mgfHash: (ByteArray) -> ByteArray): ByteArray {
        val expectedLabel = labelHash(ByteArray(0))
        val hashLength = expectedLabel.size
        require(encoded.size == MODULUS_BYTES) { "OAEP block has ${encoded.size} bytes" }
        val maskedSeed = encoded.copyOfRange(1, 1 + hashLength)
        val maskedData = encoded.copyOfRange(1 + hashLength, encoded.size)
        val seed = maskedSeed xor mgf1(maskedData, hashLength, mgfHash)
        val data = maskedData xor mgf1(seed, maskedData.size, mgfHash)
        var bad = encoded[0].toInt()
        for (i in 0 until hashLength) bad = bad or (data[i].toInt() xor expectedLabel[i].toInt())
        var separator = hashLength
        while (separator < data.size && data[separator].toInt() == 0) separator++
        require(bad == 0 && separator < data.size && data[separator].toInt() == 1) { "OAEP padding does not match" }
        return data.copyOfRange(separator + 1, data.size)
    }

    private fun mgf1(seed: ByteArray, length: Int, hash: (ByteArray) -> ByteArray): ByteArray {
        var mask = ByteArray(0)
        var counter = 0
        while (mask.size < length) {
            mask += hash(seed + byteArrayOf((counter ushr 24).toByte(), (counter ushr 16).toByte(), (counter ushr 8).toByte(), counter.toByte()))
            counter++
        }
        return mask.copyOf(length)
    }

    private infix fun ByteArray.xor(other: ByteArray) = ByteArray(size) { (this[it].toInt() xor other[it].toInt()).toByte() }
}
