package com.fersaiyan.cyanbridge.glasses.offlineauth.server

import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class HeyCyanSignatureCodecTest {

    private val sig = ByteArray(256) { (it xor 0x5A and 0xFF).toByte() }

    @Test
    fun decodesHex() {
        val hex = HeyCyanSignatureCodec.encodeHex(sig)
        assertEquals(512, hex.length)
        assertContentEquals(sig, HeyCyanSignatureCodec.decodeSignature(hex))
    }

    @Test
    fun decodesHexUpperCase() {
        val hex = HeyCyanSignatureCodec.encodeHex(sig).uppercase()
        assertContentEquals(sig, HeyCyanSignatureCodec.decodeSignature(hex))
    }

    @Test
    fun decodesStandardBase64() {
        val b64 = Base64.Default.encode(sig)
        assertContentEquals(sig, HeyCyanSignatureCodec.decodeSignature(b64))
    }

    @Test
    fun decodesUrlSafeBase64() {
        val b64 = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(sig)
        assertContentEquals(sig, HeyCyanSignatureCodec.decodeSignature(b64))
    }

    @Test
    fun rejectsWrongLength() {
        assertFailsWith<IllegalArgumentException> {
            HeyCyanSignatureCodec.decodeSignature(HeyCyanSignatureCodec.encodeHex(ByteArray(128)))
        }
    }
}
