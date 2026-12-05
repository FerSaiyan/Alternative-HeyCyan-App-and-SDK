package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64

class HeyCyanSignatureCodecTest {

    private val sig = ByteArray(256) { (it xor 0x5A and 0xFF).toByte() }

    @Test
    fun decodesHex() {
        val hex = HeyCyanSignatureCodec.encodeHex(sig)
        assertEquals(512, hex.length)
        assertArrayEquals(sig, HeyCyanSignatureCodec.decodeSignature(hex))
    }

    @Test
    fun decodesHexUpperCase() {
        val hex = HeyCyanSignatureCodec.encodeHex(sig).uppercase()
        assertArrayEquals(sig, HeyCyanSignatureCodec.decodeSignature(hex))
    }

    @Test
    fun decodesStandardBase64() {
        val b64 = Base64.getEncoder().encodeToString(sig)
        assertArrayEquals(sig, HeyCyanSignatureCodec.decodeSignature(b64))
    }

    @Test
    fun decodesUrlSafeBase64() {
        val b64 = Base64.getUrlEncoder().withoutPadding().encodeToString(sig)
        assertArrayEquals(sig, HeyCyanSignatureCodec.decodeSignature(b64))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsWrongLength() {
        HeyCyanSignatureCodec.decodeSignature(HeyCyanSignatureCodec.encodeHex(ByteArray(128)))
    }
}
