package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The iOS port of Android 2.6.0's hotspot transfer steps (HeyCyanHotspotSync / HeyCyanHotspotAnnouncement). */
class IosHeyCyanHotspotTest {
    /** `[BC, opcode, len LE16, crc LE16, payload]`; the parser does not check the CRC (QCSDK already did). */
    private fun frame(opcode: Int, payload: ByteArray): ByteArray =
        byteArrayOf(0xBC.toByte(), opcode.toByte(), payload.size.toByte(), (payload.size shr 8).toByte(), 0x12, 0x34) + payload

    private fun announcementPayload(ssid: String, psk: String): ByteArray {
        val s = ssid.encodeToByteArray()
        val p = psk.encodeToByteArray()
        return byteArrayOf(2, 1, 4, 1, s.size.toByte(), 0, p.size.toByte(), 0) + s + p
    }

    @Test
    fun serialFramesNeedTheWholeDeclaredPayload() {
        val whole = frame(0x41, byteArrayOf(2, 1, 4))
        val parsed = HeyCyanSerialFrame.parse(whole)!!
        assertEquals(0x41, parsed.opcode)
        assertContentEquals(byteArrayOf(2, 1, 4), parsed.payload)
        assertNull(HeyCyanSerialFrame.parse(whole.copyOf(whole.size - 1)), "a frame still arriving in pieces")
        assertNull(HeyCyanSerialFrame.parse(byteArrayOf(0xBC.toByte(), 0x41, 0, 0)), "shorter than a header")
        assertNull(HeyCyanSerialFrame.parse(byteArrayOf(0x4B, 0x41, 0, 0, 0, 0)), "not a 0xBC frame")
    }

    @Test
    fun theDelayedTransferReplyAnnouncesTheHotspot() {
        // Longer than a 20-byte notify: only the joined frame (onSerialFrame) carries the password.
        val reply = frame(0x41, announcementPayload("M08T_AABBCCDDA95F", "123456789"))
        assertTrue(reply.size > 20)
        assertEquals(
            AqcHotspotProtocol.HotspotCredentials("M08T_AABBCCDDA95F", "123456789"),
            HeyCyanSerialFrame.parse(reply)!!.hotspotAnnouncement(),
        )
        assertNull(HeyCyanSerialFrame.parse(frame(0x41, byteArrayOf(2, 1, 4, 2)))!!.hotspotAnnouncement(), "the acknowledgement")
        assertNull(
            HeyCyanSerialFrame.parse(frame(0x73, announcementPayload("M08T_AABBCCDDA95F", "123456789")))!!.hotspotAnnouncement(),
            "only command 0x41 announces",
        )
    }

    @Test
    fun aType8DeviceNotifyCarriesTheGlassesIp() {
        val notify = frame(0x73, byteArrayOf(0x08, 192.toByte(), 168.toByte(), 31, 1))
        assertEquals("192.168.31.1", HeyCyanSerialFrame.parse(notify)!!.notifiedGlassesIp())
        assertNull(HeyCyanSerialFrame.parse(frame(0x73, byteArrayOf(0x09, 0xFF.toByte())))!!.notifiedGlassesIp(), "Wi-Fi error notify")
        assertNull(HeyCyanSerialFrame.parse(frame(0x41, byteArrayOf(0x08, 192.toByte(), 168.toByte(), 31, 1)))!!.notifiedGlassesIp())
    }

    @Test
    fun onlyAnnouncementsAfterTheCommandCount() = runTest {
        var now = 1_000L
        val announcements = HotspotAnnouncements(clock = { now })
        val credentials = AqcHotspotProtocol.HotspotCredentials("CY 01_0211223344AB", "123456789")
        announcements.onAnnouncement(credentials)
        assertEquals(credentials, announcements.since(1_000L))
        assertNull(announcements.since(1_001L), "an announcement from an earlier transfer")

        now = 5_000L
        val sentAt = now
        var awaited: AqcHotspotProtocol.HotspotCredentials? = null
        val waiter = launch { awaited = announcements.await(sentAt, timeoutMs = 6_000L) }
        advanceTimeBy(1_000L)
        assertNull(awaited)
        now = 6_000L
        announcements.onAnnouncement(credentials)
        waiter.join()
        assertEquals(credentials, awaited)

        assertNull(announcements.await(sinceMs = 7_000L, timeoutMs = 6_000L), "no announcement within 6 s")
    }

    @Test
    fun theDerivedSsidIsUsedOnlyWhenTheNameConfirmsTheClassicAddress() {
        assertEquals("M08T_AABBCCDDA95F", HeyCyanHotspotPlan.derivedSsid("M08T_A95F", "aa:bb:cc:dd:a9:5f"))
        assertEquals("NILOX_SMART_AABBCCDDA95F", HeyCyanHotspotPlan.derivedSsid("NILOX_SMART_A95F", "AABBCCDDA95F"))
        assertNull(HeyCyanHotspotPlan.derivedSsid("M08T_1234", "AA:BB:CC:DD:A9:5F"), "suffix from another address")
        assertNull(HeyCyanHotspotPlan.derivedSsid("Glasses", "AA:BB:CC:DD:A9:5F"), "no suffix to check")
        assertNull(HeyCyanHotspotPlan.derivedSsid("M08T_A95F", null), "QCSDK reported no address")
        assertNull(HeyCyanHotspotPlan.derivedSsid("M08T_A95F", "6A3C1F22-6C4E-4A5B-9C7D-0E1F2A3B4C5D"), "a peripheral UUID")
        assertNull(HeyCyanHotspotPlan.derivedSsid(null, "AA:BB:CC:DD:A9:5F"))
    }

    @Test
    fun candidatesFollowTheReportedAddressesThenTheGateways() {
        assertEquals(
            listOf("192.168.31.3", "192.168.31.1", "192.168.43.1", "192.168.4.1", "3.192.168.31", "192.168.7.1"),
            HeyCyanHotspotPlan.ipCandidates("3.192.168.31", notifiedIp = null, guessedGateway = "192.168.7.1"),
        )
        assertEquals(
            listOf("192.168.31.1", "10.0.0.9", "192.168.43.1", "192.168.4.1"),
            HeyCyanHotspotPlan.ipCandidates("192.168.31.1", notifiedIp = "10.0.0.9", guessedGateway = "192.168.31.1"),
        )
        assertEquals(
            listOf("192.168.31.1", "192.168.43.1", "192.168.4.1"),
            HeyCyanHotspotPlan.ipCandidates(null, notifiedIp = "not an ip", guessedGateway = null),
        )
    }

    @Test
    fun theGatewayIsTheFirstHostOfThePhonesSubnet() {
        assertEquals("192.168.31.1", HeyCyanHotspotPlan.gatewayGuess("192.168.31.57", "255.255.255.0"))
        assertEquals("172.20.10.1", HeyCyanHotspotPlan.gatewayGuess("172.20.10.4", "255.255.255.240"))
        assertEquals("10.8.0.1", HeyCyanHotspotPlan.gatewayGuess("10.8.3.7", "255.255.0.0"))
        assertEquals("192.168.4.1", HeyCyanHotspotPlan.gatewayGuess("192.168.4.20", null), "/24 when the mask is unknown")
        assertNull(HeyCyanHotspotPlan.gatewayGuess("192.168.4.1", "255.255.255.0"), "the phone is the gateway")
        assertNull(HeyCyanHotspotPlan.gatewayGuess("169.254.3.4", "255.255.0.0"), "no DHCP lease yet")
        assertNull(HeyCyanHotspotPlan.gatewayGuess(null, null))
    }

    @Test
    fun onlyC11M10AFirmwareGetsThe24GhzRetry() {
        assertTrue(HeyCyanHotspotPlan.isFiveGhzHotspotFirmware("C11M10A_1.00.12_260910", null))
        assertTrue(HeyCyanHotspotPlan.isFiveGhzHotspotFirmware(null, " c11m10a_wifi"))
        assertFalse(HeyCyanHotspotPlan.isFiveGhzHotspotFirmware("AQC14M08_1.00.09_261017", "A02S_5.40.14_261021"))
        assertFalse(HeyCyanHotspotPlan.isFiveGhzHotspotFirmware(null, null))
    }
}
