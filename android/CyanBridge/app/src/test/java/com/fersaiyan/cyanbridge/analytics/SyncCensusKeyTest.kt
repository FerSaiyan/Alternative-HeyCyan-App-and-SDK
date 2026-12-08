package com.fersaiyan.cyanbridge.analytics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SyncCensusKeyTest {
    @Test
    fun countsQueuedBy260StillUpload() {
        val parsed = AnalyticsClient.parseSyncCountKey("HOTSPOT|HEY_CYAN|failure|1")!!
        assertEquals("HOTSPOT", parsed.flow)
        assertEquals("HEY_CYAN", parsed.family)
        assertEquals("failure", parsed.outcome)
        assertEquals(true, parsed.hotspotFallback)
        assertEquals("", parsed.purpose)
        assertEquals("", parsed.stage)
    }

    @Test
    fun keysCarryPurposeAndStage() {
        val parsed = AnalyticsClient.parseSyncCountKey("CUSTOM|HEY_CYAN|failure|1|image_question|photo_before_list")!!
        assertEquals("image_question", parsed.purpose)
        assertEquals("photo_before_list", parsed.stage)
        assertEquals(true, parsed.hotspotFallback)
        // 6-part keys (2.6.1 development builds) carry no firmware.
        assertEquals("", parsed.firmware)
    }

    @Test
    fun keysCarryTheGlassesFirmware() {
        val parsed = AnalyticsClient.parseSyncCountKey("HOTSPOT|HEY_CYAN|success|1|full_sync||A02S_5.40.91_261204")!!
        assertEquals("full_sync", parsed.purpose)
        assertEquals("", parsed.stage)
        assertEquals("A02S_5.40.91_261204", parsed.firmware)
        assertEquals("", AnalyticsClient.parseSyncCountKey("HOTSPOT|HEY_CYAN|failure|1")!!.firmware)
    }

    @Test
    fun malformedKeysAreDropped() {
        assertNull(AnalyticsClient.parseSyncCountKey("HOTSPOT|HEY_CYAN|failure"))
        assertNull(AnalyticsClient.parseSyncCountKey("a|b|c|d|e"))
    }

    @Test
    fun stageTokensMatchTheWebsiteRule() {
        assertEquals("join_timeout_guessed_name", AnalyticsClient.censusToken(" Join_Timeout_Guessed_Name "))
        assertEquals("error_255x", AnalyticsClient.censusToken("error_255|x"))
        assertEquals(40, AnalyticsClient.censusToken("a".repeat(60)).length)
        assertEquals("", AnalyticsClient.censusToken("|||"))
    }
}
