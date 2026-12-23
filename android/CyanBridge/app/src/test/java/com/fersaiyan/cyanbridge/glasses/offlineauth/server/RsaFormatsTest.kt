package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.interfaces.RSAPrivateKey
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

/** The RSA formats iOS builds from raw operations, checked against JCA. */
class RsaFormatsTest {
    private val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val sha1 = { data: ByteArray -> MessageDigest.getInstance("SHA-1").digest(data) }

    private fun rawDecrypt(ciphertext: ByteArray): ByteArray {
        val key = pair.private as RSAPrivateKey
        val number = BigInteger(1, ciphertext).modPow(key.privateExponent, key.modulus).toByteArray()
        val out = ByteArray(RsaFormats.MODULUS_BYTES)
        val from = maxOf(0, number.size - out.size)
        number.copyInto(out, out.size - (number.size - from), from)
        return out
    }

    @Test
    fun unpadsWhatJcaPadded() {
        val secret = ByteArray(32) { (it * 7).toByte() }
        val sealed = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
            init(Cipher.ENCRYPT_MODE, pair.public, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec("SHA-1"), PSource.PSpecified.DEFAULT))
            doFinal(secret)
        }
        val encoded = rawDecrypt(sealed)
        assertArrayEquals(secret, RsaFormats.oaepUnpad(encoded, JcaHeyCyanAuthCrypto::sha256, sha1))
        // The mix matters: MGF1 with SHA-256 must not pass as valid padding.
        assertThrows(IllegalArgumentException::class.java) {
            RsaFormats.oaepUnpad(encoded, JcaHeyCyanAuthCrypto::sha256, JcaHeyCyanAuthCrypto::sha256)
        }
    }

    @Test
    fun wrapsAPkcs1KeyAsX509() {
        val x509 = pair.public.encoded
        val pkcs1 = x509.copyOfRange(x509.size - 270, x509.size)
        assertArrayEquals(x509, RsaFormats.subjectPublicKeyInfo(pkcs1))
    }
}
