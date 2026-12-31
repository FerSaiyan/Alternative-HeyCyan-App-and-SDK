package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MoyoungLiveUrlTest {
    @Test
    fun offersTheAddressWithAndWithoutTheSlashTheSdkAdds() {
        val both = listOf("rtsp://192.168.169.1:8554/live", "rtsp://192.168.169.1:8554/live/")
        assertEquals(both, MoyoungLiveUrl.candidates("rtsp://192.168.169.1:8554/live/"))
        assertEquals(both, MoyoungLiveUrl.candidates(" rtsp://192.168.169.1:8554/live "))
        assertEquals(listOf("rtsp://192.168.169.1/"), MoyoungLiveUrl.candidates("rtsp://192.168.169.1"))
        assertNull(MoyoungLiveUrl.candidates("http://192.168.169.1/"))
        assertNull(MoyoungLiveUrl.candidates("rtsp://"))
    }

    @Test
    fun oneWakeSendsManyPiecesOfSpeech() {
        val wake = MoyoungWake()
        // The later pieces keep the pause open, however long the dialogue is.
        assertEquals(listOf(true, false, false, false, true), listOf(0L, 100L, 2_900L, 5_500L, 8_500L).map(wake::isNew))
    }
}
