package com.fersaiyan.cyanbridge.shared.devices

import com.fersaiyan.cyanbridge.shared.devices.eyevue.JieliRcsp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UnitMacTest {
    @Test
    fun normalisesTheUsualSpellingsToUppercaseColons() {
        for (raw in listOf("a4:c1:38:0b:5e:7f", "A4-C1-38-0B-5E-7F", "a4c1380b5e7f", " A4:C1:38:0B:5E:7F ")) {
            assertEquals("A4:C1:38:0B:5E:7F", UnitMac.normalize(raw), raw)
        }
    }

    @Test
    fun rejectsWhatIsNotAUnitAddress() {
        val notMacs = listOf(
            null, "", "A4:C1:38:0B:5E", "A4:C1:38:0B:5E:7F:00", "A4:C1-38:0B:5E:7F", "G4:C1:38:0B:5E:7F",
            "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF",
            // An iOS peripheral identifier is a per-phone UUID, never the unit's address.
            "5A1B2C3D-4E5F-6071-8293-A4B5C6D7E8F9",
        )
        for (raw in notMacs) assertNull(UnitMac.normalize(raw), raw.toString())
    }

    @Test
    fun heyCyanUsesTheSdkStringAsIs() {
        assertEquals("12:34:56:78:9A:BC", UnitMac.fromHeyCyanSdk("12:34:56:78:9A:BC"))
        assertNull(UnitMac.fromHeyCyanSdk(""))
        assertNull(UnitMac.fromHeyCyanSdk(null))
    }

    @Test
    fun eyeVueEdrAttributeIsByteReversed() {
        val reply = byteArrayOf(0x7F, 0x5E, 0x0B, 0x38, 0xC1.toByte(), 0xA4.toByte())
        assertEquals("A4:C1:38:0B:5E:7F", UnitMac.fromRcspEdrAttribute(reply))
        // Trailing fields after the six address bytes are ignored.
        assertEquals("A4:C1:38:0B:5E:7F", UnitMac.fromRcspEdrAttribute(reply + byteArrayOf(0x01, 0x00)))
        assertNull(UnitMac.fromRcspEdrAttribute(reply.copyOfRange(0, 5)))
        assertNull(UnitMac.fromRcspEdrAttribute(ByteArray(6)))
    }

    @Test
    fun eyeVueTargetInfoCarriesTheEdrAddress() {
        // TLVs: [len, type, value...]: EDR address (type 2) then the version (type 5).
        val payload = byteArrayOf(7, 2, 0x7F, 0x5E, 0x0B, 0x38, 0xC1.toByte(), 0xA4.toByte(), 3, 5, 0x13, 0x60)
        val info = JieliRcsp.parseTargetInfo(payload)
        assertEquals("A4:C1:38:0B:5E:7F", info.edrAddress)
        assertEquals("1.3.6.0", info.version)
        assertNull(JieliRcsp.parseTargetInfo(byteArrayOf(3, 5, 0x13, 0x60)).edrAddress)
    }

    @Test
    fun tuneBudsAddressComesFromTheAdvert() {
        val address = byteArrayOf(0xFA.toByte(), 0x00, 0x11, 0x15, 0xA1.toByte(), 0x7B)
        val advert = byteArrayOf(0x01, 0x02, 0x03) + ByteArray(6) { (address[it].toInt() xor 0xAD).toByte() }
        assertEquals("FA:00:11:15:A1:7B", UnitMac.fromTuneBudsAdvert(advert))
        assertNull(UnitMac.fromTuneBudsAdvert(byteArrayOf(0x01, 0x02, 0x03)))
    }
}
