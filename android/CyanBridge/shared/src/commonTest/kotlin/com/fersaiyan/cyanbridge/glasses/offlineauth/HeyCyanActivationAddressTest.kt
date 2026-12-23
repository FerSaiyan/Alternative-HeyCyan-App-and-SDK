package com.fersaiyan.cyanbridge.glasses.offlineauth

import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanActivationAddress.Candidate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Addresses here are made up, not from any real unit.
class HeyCyanActivationAddressTest {

    @Test
    fun takesTheFirstValidCandidateInOrder() {
        val resolved = HeyCyanActivationAddress.resolve(
            listOf(
                Candidate("empty", ""),
                Candidate("all_zero", "00:00:00:00:00:00"),
                Candidate("bt_report", "12:34:56:78:9A:BC"),
                Candidate("later", "AA:BB:CC:DD:EE:FF"),
            ),
            bleName = null,
        )
        assertEquals("12:34:56:78:9A:BC", resolved?.mac)
        assertEquals("bt_report", resolved?.source)
        assertNull(resolved?.nameConfirmed)
    }

    @Test
    fun noUsableCandidateGivesNull() {
        assertNull(
            HeyCyanActivationAddress.resolve(
                listOf(
                    Candidate("none", null),
                    Candidate("ff", "FF:FF:FF:FF:FF:FF"),
                    // An iOS peripheral identifier is a per-phone UUID, never the unit's address.
                    Candidate("uuid", "5A1B2C3D-4E5F-6071-8293-A4B5C6D7E8F9"),
                ),
                bleName = "CY 01_9ABC",
            ),
        )
    }

    @Test
    fun theNameSuffixConfirmsTheLastFourDigits() {
        // The vendor builds the advertised name's `_XXXX` from the last four hex digits of the ticket address.
        assertEquals(true, HeyCyanActivationAddress.nameConfirms("CY 01_9ABC", "12:34:56:78:9A:BC"))
        assertEquals(true, HeyCyanActivationAddress.nameConfirms("CY 01_9abc", "12:34:56:78:9A:BC"))
        assertEquals(false, HeyCyanActivationAddress.nameConfirms("CY 01_0000", "12:34:56:78:9A:BC"))
        // No `_XXXX` suffix: nothing to confirm.
        assertNull(HeyCyanActivationAddress.nameConfirms("CY 01", "12:34:56:78:9A:BC"))
        assertNull(HeyCyanActivationAddress.nameConfirms(null, "12:34:56:78:9A:BC"))
    }

    @Test
    fun resolveReportsTheNameCrossCheck() {
        val match = HeyCyanActivationAddress.resolve(
            listOf(Candidate("bt_report", "12:34:56:78:9A:BC")),
            bleName = "CY 01_9ABC",
        )
        assertEquals(true, match?.nameConfirmed)

        val mismatch = HeyCyanActivationAddress.resolve(
            listOf(Candidate("bt_report", "12:34:56:78:9A:BC")),
            bleName = "CY 01_1111",
        )
        assertEquals(false, mismatch?.nameConfirmed)
    }

    @Test
    fun maskingHidesTheMiddleBytes() {
        val masked = HeyCyanActivationAddress.masked("12:34:56:78:9A:BC")
        assertEquals("12:34:**:**:**:BC", masked)
        assertTrue(!masked.contains("56") && !masked.contains("78") && !masked.contains("9A"))
    }
}
