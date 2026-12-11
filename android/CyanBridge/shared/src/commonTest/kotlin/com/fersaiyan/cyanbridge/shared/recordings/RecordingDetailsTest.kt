package com.fersaiyan.cyanbridge.shared.recordings

import com.fersaiyan.cyanbridge.shared.recordings.RecordingDetails.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RecordingDetailsTest {
    @Test
    fun shortRecordingsKeepTheirSecondsAndLongerOnesRoundToMinutes() {
        assertEquals(Duration.Seconds(36), RecordingDetails.duration(36))
        assertEquals(Duration.Minutes(1), RecordingDetails.duration(60))
        assertEquals(Duration.Minutes(2), RecordingDetails.duration(90))
        assertEquals(Duration.Hours(1, 5), RecordingDetails.duration(3_900))
    }

    @Test
    fun internalCodesAreMappedOrHidden() {
        assertEquals(RecordingDetails.Source.PHONE_MIC, RecordingDetails.source("PHONE_MIC"))
        assertNull(RecordingDetails.sourceText("PHONE_MIC"))
        assertNull(RecordingDetails.sourceText("SOME_NEW_SOURCE"))
        assertEquals("iPhone Microphone", RecordingDetails.sourceText("iPhone Microphone"))
        assertNull(RecordingDetails.deviceName("UNKNOWN", "BLUETOOTH_MIC"))
        assertNull(RecordingDetails.deviceName("HEY_CYAN", "PHONE_MIC"))
        assertEquals("HeyCyan", RecordingDetails.deviceName("HEY_CYAN", "BLUETOOTH_MIC"))
        assertNull(RecordingDetails.stopReason("user"))
        assertEquals(RecordingDetails.StopReason.TIMER, RecordingDetails.stopReason("timer"))
        // A meeting recorded from the glasses' own microphone stream says so, with the glasses' name.
        assertEquals(RecordingDetails.Source.GLASSES_MIC, RecordingDetails.source("GLASSES_MIC"))
        assertEquals("Mentra Live", RecordingDetails.deviceName("MENTRA_LIVE", "GLASSES_MIC"))
        assertEquals(RecordingDetails.StopReason.INTERRUPTED, RecordingDetails.stopReason("microphone_lost"))
    }
}
