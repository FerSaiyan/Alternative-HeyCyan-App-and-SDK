package com.fersaiyan.cyanbridge.ui.main.glasses

import com.oudmon.ble.base.communication.bigData.resp.VolumeControlResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeyCyanVolumeTest {
    private val fresh = HeyCyanVolume(1, 220, 130, 2, 180, 100, 3, 200, 120, 2)

    @Test fun updatesOnlySystemLevelFromFreshSnapshot() {
        assertTrue(fresh.valid())
        assertEquals(fresh.copy(system = 140), fresh.withSystemLevel(140))
    }

    @Test fun refusesInvalidFixedUnchangedOrOutOfRangeWrites() {
        assertNull(fresh.withSystemLevel(120))
        assertNull(fresh.withSystemLevel(201))
        assertNull(fresh.copy(mode = 254).withSystemLevel(140))
        assertNull(fresh.copy(systemMin = 120, systemMax = 120).withSystemLevel(120))
        assertNull(HeyCyanVolume(0, 0, 0, 0, 0, 0, 0, 0, 0, 0).withSystemLevel(0))
        assertNull(fresh.copy(call = 181).withSystemLevel(140))
        assertNull(fresh.copy(musicMin = 255, musicMax = 0).withSystemLevel(140))
    }

    @Test fun readsAllThreeChannelsFromTheVendorResponse() {
        // The SDK exposes each protocol byte as a signed Java int.
        val frame = ByteArray(20)
        byteArrayOf(1, -36, -126, 2, 2, -76, 100, 3, 3, -56, 120, 2).copyInto(frame, 8)
        val response = VolumeControlResponse().apply { acceptData(frame) }
        assertEquals(fresh, response.volumeSnapshot())
    }

    @Test fun appliedSystemLevelRequiresValidSnapshotAndExactMatch() {
        assertTrue(fresh.appliedSystemLevel(120))
        assertFalse(fresh.appliedSystemLevel(121))
        assertFalse(fresh.copy(call = 181).appliedSystemLevel(120))
    }

    @Test fun appliedCallLevelRequiresValidSnapshotAndExactMatch() {
        assertTrue(fresh.appliedCallLevel(100))
        assertFalse(fresh.appliedCallLevel(99))
        assertFalse(fresh.copy(system = 300).appliedCallLevel(100))
    }

    @Test fun combinedLevelsWriteSystemCallOrBoth() {
        assertEquals(fresh.copy(call = 90), fresh.withLevels(120, 90))
        assertEquals(fresh.copy(system = 130), fresh.withLevels(130, 100))
        assertEquals(fresh.copy(system = 130, call = 90), fresh.withLevels(130, 90))
        assertNull(fresh.withLevels(120, 100))
        assertNull(fresh.withLevels(201, 100))
        assertNull(fresh.withLevels(120, 181))
        assertNull(fresh.copy(callMin = 100, callMax = 100).withLevels(120, 90))
        assertNull(fresh.copy(mode = 254).withLevels(130, 90))
    }

    @Test fun scalesGlassesVolumeRangeToPhoneStreamWithClamping() {
        assertEquals(0, scaleGlassesLevelToPhone(0, 0, 16, 15))
        assertEquals(15, scaleGlassesLevelToPhone(16, 0, 16, 15))
        assertEquals(8, scaleGlassesLevelToPhone(8, 0, 16, 15))
        assertEquals(9, scaleGlassesLevelToPhone(10, 0, 16, 15))
        assertEquals(5, scaleGlassesLevelToPhone(5, 0, 16, 15))

        // Non-zero glasses minimum (e.g. 3..200) and out-of-range clamping.
        assertEquals(0, scaleGlassesLevelToPhone(3, 3, 200, 15))
        assertEquals(15, scaleGlassesLevelToPhone(200, 3, 200, 15))
        assertEquals(7, scaleGlassesLevelToPhone(101, 3, 200, 15))
        assertEquals(8, scaleGlassesLevelToPhone(102, 3, 200, 15))
        assertEquals(0, scaleGlassesLevelToPhone(-5, 3, 200, 15))
        assertEquals(15, scaleGlassesLevelToPhone(250, 3, 200, 15))

        // Degenerate ranges return 0 safely.
        assertEquals(0, scaleGlassesLevelToPhone(10, 0, 16, 0))
        assertEquals(0, scaleGlassesLevelToPhone(10, 0, 16, -1))
        assertEquals(0, scaleGlassesLevelToPhone(5, 5, 5, 15))
    }

    @Test fun promptOnlyDialogOfferedOnlyOnConnectedReadFailureWithoutGateConflicts() {
        assertTrue(
            shouldOfferPromptOnlyDialog(
                readFailed = true,
                connected = true,
                gateBlocked = false,
                gatePopupOpen = false,
            ),
        )
        assertFalse(
            shouldOfferPromptOnlyDialog(
                readFailed = false,
                connected = true,
                gateBlocked = false,
                gatePopupOpen = false,
            ),
        )
        assertFalse(
            shouldOfferPromptOnlyDialog(
                readFailed = true,
                connected = false,
                gateBlocked = false,
                gatePopupOpen = false,
            ),
        )
        assertFalse(
            shouldOfferPromptOnlyDialog(
                readFailed = true,
                connected = true,
                gateBlocked = true,
                gatePopupOpen = false,
            ),
        )
        assertFalse(
            shouldOfferPromptOnlyDialog(
                readFailed = true,
                connected = true,
                gateBlocked = false,
                gatePopupOpen = true,
            ),
        )
    }

    @Test fun matchesGlassesA2dpMediaOutputCaseInsensitively() {
        val a2dp = 8
        val sco = 7
        val glassesMac = "AA:BB:CC:DD:EE:FF"
        val earbudsMac = "11:22:33:44:55:66"

        assertTrue(isGlassesA2dpOutput(listOf(a2dp to "aa:bb:cc:dd:ee:ff"), a2dp, glassesMac))
        assertFalse(isGlassesA2dpOutput(listOf(sco to glassesMac), a2dp, glassesMac))
        assertFalse(isGlassesA2dpOutput(listOf(a2dp to earbudsMac), a2dp, glassesMac))
        assertFalse(isGlassesA2dpOutput(emptyList(), a2dp, glassesMac))
    }
}
