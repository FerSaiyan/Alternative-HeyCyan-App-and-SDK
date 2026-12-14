package com.fersaiyan.cyanbridge.shared.devices.njy

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Byte-exact vectors captured from MActive Pro 2.0.8 talking to a Microwear W AI 3 Pro (firmware NJ-W0A-0.2.3). */
class NjyProtocolTest {
    private fun hex(text: String): ByteArray = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun parseSingle(frameHex: String): NjyMessage? {
        val frames = NjyFrameDecoder().append(hex(frameHex))

        assertEquals(1, frames.size)

        return NjyProtocol.parse(frames.single())
    }

    @Test
    fun requestsMatchTheCapturedFrames() {
        assertContentEquals(hex("BC0101010000"), NjyProtocol.deviceInfoRequest())
        assertContentEquals(hex("BC0C02010606"), NjyProtocol.mediaCountRequest())
        assertContentEquals(hex("BC0C02010A0A"), NjyProtocol.p2pStatusRequest())
        assertContentEquals(hex("BC0C02010505"), NjyProtocol.mediaEnd())
    }

    @Test
    fun captureCommandsMatchTheCapturedFrames() {
        assertContentEquals(hex("BC0B02010909"), NjyProtocol.capture(NjyCaptureAction.PHOTO))
        assertContentEquals(hex("BC0B02010A0A"), NjyProtocol.capture(NjyCaptureAction.VIDEO_START))
        assertContentEquals(hex("BC0B02010B0B"), NjyProtocol.capture(NjyCaptureAction.VIDEO_STOP))
        assertContentEquals(hex("BC0B02010D0D"), NjyProtocol.capture(NjyCaptureAction.AUDIO_START))
        assertContentEquals(hex("BC0B02010E0E"), NjyProtocol.capture(NjyCaptureAction.AUDIO_STOP))
    }

    @Test
    fun assistantStopMatchesTheCapturedFrames() {
        val frames = NjyProtocol.assistantStop()

        assertEquals(2, frames.size)
        assertContentEquals(hex("BC0302010202"), frames[0])
        assertContentEquals(hex("BC0302010505"), frames[1])
    }

    @Test
    fun parsesTheButtonThatCallsTheAssistant() {
        val pressed = parseSingle("BC0303010101")

        assertEquals(NjyMessage.ButtonPressed(button = 1), pressed)
        assertTrue((pressed as NjyMessage.ButtonPressed).callsAssistant)
    }

    @Test
    fun anotherButtonDoesNotCallTheAssistant() {
        val pressed = parseSingle("BC0303010202") as NjyMessage.ButtonPressed

        assertEquals(2, pressed.button)
        assertTrue(!pressed.callsAssistant)
    }

    @Test
    fun setTimeMatchesTheCapturedFrame() {
        val brasiliaOffsetSeconds = -3 * 60 * 60

        assertContentEquals(
            hex("BC11020901070C1F6BD0D5FFFF41"),
            NjyProtocol.setTime(epochSeconds = 1_797_196_807L, utcOffsetSeconds = brasiliaOffsetSeconds),
        )
    }

    @Test
    fun startP2pPadsTheNameAndThePassword() {
        val expected = hex(
            "BC0C0242024169476C6173734C41535331413242" + "00".repeat(17) +
                "4161313233343536" + "00".repeat(25) + "96",
        )

        assertContentEquals(expected, NjyProtocol.startP2p("AiGlassLASS1A2B", NjyProtocol.P2P_PASSWORD))
    }

    @Test
    fun fileDownloadedCarriesTheFileName() {
        assertContentEquals(
            hex("BC0C02160932303230303130313030313135303939302E6A7067C7"),
            NjyProtocol.fileDownloaded("20200101001150990.jpg"),
        )
    }

    @Test
    fun p2pNameUsesTheLastFourAddressDigits() {
        assertEquals("AiGlassLASS1A2B", NjyProtocol.p2pName("26:08:20:91:1A:2B"))
        assertEquals("AiGlassLASS1A2B", NjyProtocol.p2pName("26:08:20:91:1a:2b"))
    }

    @Test
    fun parsesTheBatteryHeartbeat() {
        assertEquals(NjyMessage.Battery(61), parseSingle("BC0703013D3D"))
    }

    @Test
    fun parsesTheMediaCount() {
        assertEquals(NjyMessage.MediaCount(1, 1, 1), parseSingle("BC0C030D0601000000010000000100000009"))
        assertEquals(NjyMessage.MediaCount(0, 0, 0), parseSingle("BC0C030D0600000000000000000000000006"))
    }

    @Test
    fun parsesTheP2pStartResult() {
        assertEquals(NjyMessage.P2pStarted(true), parseSingle("BC0C0302020103"))
    }

    @Test
    fun parsesTheMediaUrl() {
        val frame = "BC0C032B04C0A80601500000002F66696C65732F" + "00".repeat(27) + "34"

        assertEquals(NjyMessage.MediaUrl("http://192.168.6.1:80/files/"), parseSingle(frame))
    }

    @Test
    fun parsesTheCameraMode() {
        assertEquals(NjyMessage.CameraMode(4), parseSingle("BC11030603040000000007"))
        assertNull(parseSingle("BC11030FFD4157010000000600014B5F4F4B00E1"))
    }

    @Test
    fun parsesTheDeviceInfo() {
        val firmware = "NJ-W0A-0.2.3".encodeToByteArray()
        val payload = byteArrayOf(0x3A) + firmware + ByteArray(200 - 1 - firmware.size)
        val checksum = (payload.sumOf { it.toInt() and 0xFF } and 0xFF).toByte()
        val frame = hex("BC0103C8") + payload + checksum

        val frames = NjyFrameDecoder().append(frame)

        assertEquals(NjyMessage.DeviceInfo(58, "NJ-W0A-0.2.3"), NjyProtocol.parse(frames.single()))
    }

    @Test
    fun unknownCommandsParseToNull() {
        assertNull(parseSingle("BC0A03010101"))
    }

    @Test
    fun decoderJoinsAFrameSplitAcrossNotifications() {
        val decoder = NjyFrameDecoder()

        assertTrue(decoder.append(hex("BC0C030D060100")).isEmpty())

        val frames = decoder.append(hex("0000010000000100000009"))

        assertEquals(NjyMessage.MediaCount(1, 1, 1), NjyProtocol.parse(frames.single()))
    }

    @Test
    fun decoderSplitsTwoFramesInOneNotification() {
        val frames = NjyFrameDecoder().append(hex("BC0703013D3D" + "BC0C0302020103"))

        assertEquals(
            listOf(NjyMessage.Battery(61), NjyMessage.P2pStarted(true)),
            frames.map(NjyProtocol::parse),
        )
    }

    @Test
    fun decoderSkipsGarbageBeforeTheMagicByte() {
        val frames = NjyFrameDecoder().append(hex("00FF" + "BC0703013D3D"))

        assertEquals(NjyMessage.Battery(61), NjyProtocol.parse(frames.single()))
    }

    @Test
    fun decoderDropsAFrameWithABadChecksumAndRecovers() {
        val decoder = NjyFrameDecoder()

        assertTrue(decoder.append(hex("BC0703013D00")).isEmpty())

        val frames = decoder.append(hex("BC0703013D3D"))

        assertEquals(NjyMessage.Battery(61), NjyProtocol.parse(frames.single()))
    }
}
