package com.fersaiyan.cyanbridge.shared.media.rtsp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LiveVideoProfileTest {
    /** The limits checked against the real camera firmware in the emulator (add.340): anything else gets 451. */
    @Test
    fun acceptsWhatTheGlassesAccept() {
        assertTrue(LiveVideoProfile.WALKING_AID.isAccepted)
        listOf("1600x1200@30/1500000", "1600x1200@15/1000000", "640x480@5/300000").forEach {
            assertEquals(it, LiveVideoProfile.decode(it)?.encode())
        }
        listOf("640x360@5/300000", "800x600@5/300000", "1920x1440@5/300000", "640x480@0/300000", "640x480@31/300000",
            "640x480@5/99999", "640x480@30/1500001", "1600x1200@1/1500000", "junk", "", null).forEach {
            assertNull(LiveVideoProfile.decode(it), "$it")
        }
        for (size in LiveVideoProfile.SIZES) for (fps in LiveVideoProfile.FRAME_RATES) for (bitrate in LiveVideoProfile.BITRATES_BPS) {
            assertTrue(LiveVideoProfile.BALANCED.with(size, fps, bitrate).isAccepted, "$size $fps $bitrate")
        }
    }

    @Test
    fun lowersTheBitrateWhenTheFrameRateCannotCarryIt() {
        val full = LiveVideoProfile(1600, 1200, 30, 1_500_000)
        assertEquals("1600x1200@15/1000000", full.with(fps = 15).encode())
        assertEquals("1600x1200@2/500000", full.with(fps = 2).encode())
    }

    @Test
    fun readsTheGlassesReply() {
        val reply = "cb-livectl: 1\r\nfps: 15\r\nbitrate: 700000\r\ngop: 20\r\nresolution: 960x720\r\nstate: 2\r\n"
        val profile = LiveVideoControl.parseProfile(reply.encodeToByteArray())
        assertEquals(20, profile?.keyframeInterval)
        assertTrue(LiveVideoProfile.SHARP.sameStreamAs(profile))
        assertFalse(LiveVideoProfile.STEADY.sameStreamAs(profile))
        assertNull(LiveVideoControl.parseProfile("20170726".encodeToByteArray()), "stock firmware")
    }

    @Test
    fun cyanBridgeCameraVersionsAre91To99() {
        for (version in listOf("WIFIAM01G1_1.00.91_2612231200", " WIFIAM01G1_1.00.99_1 ", "WIFIA02_2.10.95")) {
            assertTrue(LiveVideoRule.isCyanBridgeCamera(version), version)
        }
        for (version in listOf("", "WIFIAM01G1_1.00.28_2603031800", "WIFIAM01G1_1.00.90_1", "WIFIAM01G1_1.00.100_1", "WIFIAM01G1_1.91.00_1",
            "WIFIAM01G1_1.00.9_1", "WIFIAM01G1_1.00.910_1", "WIFIAM01G1", "1.00.91", "WIFIAM01G1_1.00.28_1.00.91")) {
            assertFalse(LiveVideoRule.isCyanBridgeCamera(version), version)
        }
        assertTrue(LiveVideoProfile.GEMINI_LIVE.isAccepted)
        assertEquals("640x480@15/300000", LiveVideoProfile.GEMINI_LIVE.encode())
    }
}
