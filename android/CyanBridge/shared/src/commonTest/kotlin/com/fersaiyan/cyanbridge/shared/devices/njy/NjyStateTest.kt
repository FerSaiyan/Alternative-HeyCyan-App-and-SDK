package com.fersaiyan.cyanbridge.shared.devices.njy

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class NjyStateTest {
    private val connected = NjyState(link = NjyLink.CONNECTED, deviceAddress = "26:08:20:91:1A:2B")

    @Test
    fun batteryHeartbeatUpdatesOnlyTheBattery() {
        val state = connected.copy(firmware = "NJ-W0A-0.2.3").after(NjyMessage.Battery(61))

        assertEquals(61, state.batteryPercent)
        assertEquals("NJ-W0A-0.2.3", state.firmware)
    }

    @Test
    fun deviceInfoCarriesBatteryAndFirmware() {
        val state = connected.after(NjyMessage.DeviceInfo(batteryPercent = 73, firmware = "NJ-W0A-0.2.3"))

        assertEquals(73, state.batteryPercent)
        assertEquals("NJ-W0A-0.2.3", state.firmware)
    }

    @Test
    fun mediaCountsAreShownOnceReported() {
        assertNull(connected.mediaCountsLabel)

        val state = connected.after(NjyMessage.MediaCount(photos = 2, videos = 1, audios = 0))

        assertEquals("2 photos / 1 videos / 0 audio", state.mediaCountsLabel)
    }

    @Test
    fun transferMessagesLeaveTheStateAlone() {
        assertEquals(connected, connected.after(NjyMessage.P2pStarted(success = true)))
        assertEquals(connected, connected.after(NjyMessage.MediaUrl("http://192.168.6.1:80/files/")))
    }

    @Test
    fun cameraModeTellsWhichRecordingRuns() {
        val video = connected.after(NjyMessage.CameraMode(3))
        val audio = connected.after(NjyMessage.CameraMode(8))
        val photo = connected.after(NjyMessage.CameraMode(2))

        assertEquals(true to false, video.isRecordingVideo to video.isRecordingAudio)
        assertEquals(false to true, audio.isRecordingVideo to audio.isRecordingAudio)
        assertEquals(false to false, photo.isRecordingVideo to photo.isRecordingAudio)
        assertEquals(false, video.after(NjyMessage.CameraMode(0)).isRecordingVideo)
    }

    @Test
    fun anErrorReplacesTheConnectionLabel() {
        assertEquals("Microwear W AI connected", connected.connectionLabel)
        assertEquals("Connecting to Microwear W AI", NjyState(link = NjyLink.CONNECTING).connectionLabel)
        assertEquals("Bluetooth is off", NjyState(lastError = "Bluetooth is off").connectionLabel)
    }
}
