package com.fersaiyan.cyanbridge.ota

import com.fersaiyan.cyanbridge.glasses.offlineauth.OfflineUnlockResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CyanBridgeLinePolicyTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `offer only after the connection's authorization succeeded`() {
        val allowed = OfflineUnlockResult.entries.filter(CyanBridgeLinePolicy::authorizationAllowsOffer).toSet()
        assertEquals(
            setOf(OfflineUnlockResult.SUCCESS, OfflineUnlockResult.ALREADY_UNLOCKED, OfflineUnlockResult.NOT_REQUIRED),
            allowed,
        )
        assertFalse(CyanBridgeLinePolicy.authorizationAllowsOffer(OfflineUnlockResult.BOUND_TO_OTHER))
    }

    @Test
    fun `later lasts three days for Bluetooth and one for the camera`() {
        val now = 1_800_000_000_000L
        val day = 24L * 60L * 60L * 1000L
        for ((chip, lasts) in listOf(CyanBridgeLineChip.BLUETOOTH to 3 * day, CyanBridgeLineChip.CAMERA to day)) {
            val until = CyanBridgeLinePolicy.snoozeUntil(now, chip)
            assertFalse(CyanBridgeLinePolicy.isSnoozed(0L, now, chip))
            assertTrue(CyanBridgeLinePolicy.isSnoozed(until, now, chip))
            assertTrue(CyanBridgeLinePolicy.isSnoozed(until, now + lasts - 1, chip))
            assertFalse(CyanBridgeLinePolicy.isSnoozed(until, now + lasts, chip))
            // A clock that jumped back does not stretch the snooze.
            assertFalse(CyanBridgeLinePolicy.isSnoozed(until, now - 1_000L, chip))
        }
    }

    @Test
    fun `the Bluetooth offer goes first`() {
        assertTrue(CyanBridgeLinePolicy.allowsCameraOffer(CyanBridgeLineLookup.NotAvailable))
        assertTrue("put off by the user", CyanBridgeLinePolicy.allowsCameraOffer(null))
        val offer = CyanBridgeLineOffer("H", "B", "T", "t.bin", "0".repeat(64), 1)
        for (answer in listOf(CyanBridgeLineLookup.Available(offer), CyanBridgeLineLookup.RateLimited, CyanBridgeLineLookup.Failed("x"))) {
            assertFalse("$answer", CyanBridgeLinePolicy.allowsCameraOffer(answer))
        }
    }

    @Test
    fun `snooze key is per unit and installed build`() {
        assertEquals("AA_BB_CC_DD_EE_FF_A02S_2.00.20_261015", CyanBridgeLinePolicy.snoozeKey("aa:bb:cc:dd:ee:ff", "A02S_2.00.20_261015"))
        assertEquals("AA_BB_CC_DD_EE_FF_A_B_C", CyanBridgeLinePolicy.snoozeKey("AA:BB:CC:DD:EE:FF", "A B/C"))
    }

    @Test
    fun `at most one offer per connection`() {
        val once = OncePerConnection()
        val first = once.claim()
        assertNotNull(first)
        assertNull(once.claim())
        assertTrue(once.isCurrent(first!!))
        once.reset()
        assertFalse(once.isCurrent(first))
        val second = once.claim()
        assertNotNull(second)
        assertNull(once.claim())
    }

    @Test
    fun `downloaded image must match size and sha256`() {
        val file = temp.newFile("A02S.bin").apply { writeBytes("firmware".toByteArray()) }
        val sha = "c3bf47ea1f4a4a605470313cacb3a44f4a461f68c6faeab07e737610cb5ac835" // sha256("firmware")
        assertEquals(sha, firmwareSha256Hex(file))
        assertTrue(isExpectedFirmwareImage(file, sha, file.length()))
        assertTrue(isExpectedFirmwareImage(file, sha.uppercase(), file.length()))
        assertFalse(isExpectedFirmwareImage(file, sha, file.length() + 1))
        assertFalse(isExpectedFirmwareImage(file, "0".repeat(64), file.length()))
        assertFalse(isExpectedFirmwareImage(file, "not-hex", file.length()))
        assertFalse(isExpectedFirmwareImage(java.io.File(temp.root, "missing.bin"), sha, 8))
    }
}
