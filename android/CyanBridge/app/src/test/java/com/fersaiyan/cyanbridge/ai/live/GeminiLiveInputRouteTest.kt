package com.fersaiyan.cyanbridge.ai.live

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class GeminiLiveInputRouteTest {
    @Test
    fun `EyeVue still modes use the BLE mic and live video keeps SCO`() {
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.EYEVUE, 0, vendorPcm = false))
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.EYEVUE, 2, vendorPcm = false))
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.EYEVUE, 3, vendorPcm = false))
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.HEY_CYAN, 2, vendorPcm = false))
        assertEquals(GeminiLiveInput.GLASSES_BLE_MIC, GeminiLiveInputRoute.select(DeviceClass.HEY_CYAN, 3, vendorPcm = false, override = "ble"))
        assertEquals(GeminiLiveInput.GLASSES_BLE_MIC, GeminiLiveInputRoute.select(DeviceClass.EYEVUE, 3, vendorPcm = false, override = "ble"))
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.EYEVUE, 2, vendorPcm = false, override = "sco"))
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.TUNEBUDS, 0, vendorPcm = false))
        assertEquals(GeminiLiveInput.VENDOR_PCM, GeminiLiveInputRoute.select(DeviceClass.MENTRA_LIVE, 2, vendorPcm = true))
    }

    @Test
    fun `MoYoung Live listens through the glasses' stream unless told to use the headset`() {
        assertEquals(GeminiLiveInput.GLASSES_BLE_MIC, GeminiLiveInputRoute.select(DeviceClass.MOYOUNG_W620, 2, vendorPcm = false))
        assertEquals(GeminiLiveInput.PHONE_HEADSET, GeminiLiveInputRoute.select(DeviceClass.MOYOUNG_W620, 2, vendorPcm = false, override = "sco"))
        // Live video takes their stream away.
        assertEquals(GeminiLiveInput.PHONE_MIC, GeminiLiveInputRoute.select(DeviceClass.MOYOUNG_W620, 3, vendorPcm = false))
    }

    @Test
    fun `live video is the default only until the user chooses`() {
        assertEquals(3, GeminiLiveVisionPreferences.resolve(null))
        assertEquals(3, GeminiLiveVisionPreferences.resolve(0))
        assertEquals(2, GeminiLiveVisionPreferences.resolve(2))
        assertEquals(2, GeminiLiveVisionPreferences.resolve(10))
    }

    @Test
    fun `echo gate silences the reply's echo but lets louder speech through`() {
        var now = 0L
        val gate = PlaybackEchoGate(clock = { now })
        val echo = tone(1_000)
        assertArrayEquals(echo, gate.filter(echo)) // Nothing playing.
        gate.onPlayback(durationMs = 1_000)
        assertArrayEquals(ByteArray(echo.size), gate.filter(echo))
        val speech = tone(8_000)
        assertArrayEquals(speech, gate.filter(speech))
        now = 1_000 + 500
        assertArrayEquals(echo, gate.filter(echo)) // Played out plus the tail.
    }

    private fun tone(amplitude: Int) = ByteArray(640) { i -> if (i % 4 < 2) (if (i % 2 == 0) amplitude and 0xFF else amplitude shr 8).toByte() else 0 }
}
