package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Wire details from the AQC vendor app (Prism Pro 1.0.0.24); a change here breaks real glasses. */
class AqcHotspotProtocolTest {
    @Test
    fun commandBytes() {
        assertContentEquals(byteArrayOf(2, 1, 4, 2), AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT)
        assertContentEquals(byteArrayOf(2, 1, 4, 1), AqcHotspotProtocol.TRANSFER_MODE_WIFI_DIRECT)
        assertContentEquals(byteArrayOf(2, 1, 9), AqcHotspotProtocol.EXIT_TRANSFER_MODE)
        assertEquals("123456789", AqcHotspotProtocol.HOTSPOT_PASSWORD)
    }

    @Test
    fun hotspotSsid() {
        val mac = "AA:BB:CC:DD:A9:5F"
        listOf(
            "M08T_A95F" to "M08T_AABBCCDDA95F", // vendor suffix = last 4 MAC digits: dropped
            "M08T_1234" to "M08T_1234_AABBCCDDA95F", // other suffix: kept
            "AIMB-G2pro_A95F" to "AIMB-G2pro_AABBCCDDA95F",
            "NILOX_SMART_A95F" to "NILOX_SMART_AABBCCDDA95F", // 3+ parts: only the suffix goes
            "Glasses" to "Glasses_AABBCCDDA95F",
            "ABCDEFGHIJKLMNOPQRSTUVWXYZ" to "ABCDEFGHIJKLMNOPQRST_AABBCCDDA95F", // name cut to 20
        ).forEach { (name, ssid) -> assertEquals(ssid, AqcHotspotProtocol.hotspotSsid(name, mac), name) }
    }

    @Test
    fun fileList() {
        val body = """{"file_list":[{"c":"1","f":"storage/sd0/C/DCIM/1/IMG_0001.jpg","h":1080,"w":1920},
            {"f":" storage/sd0/C/DCIM/1/VID_0002.mp4 "},{"f":""},{"x":1}]}"""
        assertEquals(
            listOf("storage/sd0/C/DCIM/1/IMG_0001.jpg", "storage/sd0/C/DCIM/1/VID_0002.mp4"),
            AqcHotspotProtocol.parseFileList(body),
        )
        assertEquals(emptyList(), AqcHotspotProtocol.parseFileList("""{"file_list":[]}"""))
        assertNull(AqcHotspotProtocol.parseFileList("IMG_0001.jpg\nVID_0002.mp4"))
        assertEquals(
            "http://192.168.1.1:80/storage/sd0/C/DCIM/1/IMG_0001.jpg",
            AqcHotspotProtocol.fileUrl("192.168.1.1", "/storage/sd0/C/DCIM/1/IMG_0001.jpg"),
        )
    }

    @Test
    fun hotspotAnnouncement() {
        val ssid = "CY 01_0211223344AB".encodeToByteArray()
        val psk = "123456789".encodeToByteArray()
        val payload = byteArrayOf(2, 1, 4, 1, ssid.size.toByte(), 0, psk.size.toByte(), 0) + ssid + psk
        assertEquals(
            AqcHotspotProtocol.HotspotCredentials("CY 01_0211223344AB", "123456789"),
            AqcHotspotProtocol.parseHotspotAnnouncement(payload),
        )
        assertNull(AqcHotspotProtocol.parseHotspotAnnouncement(byteArrayOf(2, 1, 4, 1))) // plain acknowledgement
        assertNull(AqcHotspotProtocol.parseHotspotAnnouncement(payload.copyOf(payload.size - 1))) // truncated
        assertNull(AqcHotspotProtocol.parseHotspotAnnouncement(byteArrayOf(2, 1, 4, 1, 4, 0, 3, 0) + "ssid".encodeToByteArray() + "abc".encodeToByteArray()))
        assertContentEquals(byteArrayOf(2, 1, 4, 2, 2), AqcHotspotProtocol.TRANSFER_MODE_HOTSPOT_24GHZ)
    }

    @Test
    fun aqcFirmware() {
        assertTrue(AqcHotspotProtocol.isAqcFirmware("AQC14M08_1.00.09_261017"))
        assertTrue(AqcHotspotProtocol.isAqcFirmware(" AQC01G2PRO_2.00.05_260730"))
        assertFalse(AqcHotspotProtocol.isAqcFirmware("A02S_5.40.14_261021"))
        assertFalse(AqcHotspotProtocol.isAqcFirmware(null))
    }
}
