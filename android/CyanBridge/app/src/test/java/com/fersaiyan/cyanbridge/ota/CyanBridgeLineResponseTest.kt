package com.fersaiyan.cyanbridge.ota

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Parsing of `GET /api/firmware/cyanbridge-line` replies (org.json needs Robolectric). */
@RunWith(RobolectricTestRunner::class)
class CyanBridgeLineResponseTest {
    private val installed = FirmwareIdentity("A02S_V2.0", "A02S_2.00.20_261015")
    private val sha = "13a9356e6dfece20cc78a25362a1c5bfb255da76710d2cc241cf0bd102ab148e"

    private fun body(
        hw: String = "A02S_V2.0",
        base: String = "A02S_2.00.20_261015",
        target: String = "A02S_2.00.91_261204",
        filename: String = "A02S_2.00.91_261204.bin",
        sha256: String = sha,
        size: Long = 985475,
        downloadUrl: String? = null,
    ) = """{"available":true,"ble_hardware_version":"$hw","base_ble_firmware_version":"$base",
        "target_ble_firmware_version":"$target","filename":"$filename","sha256":"$sha256","size_bytes":$size
        ${downloadUrl?.let { ""","download_url":"$it","expires_at":"2026-12-04T20:55:02.150Z"""" } ?: ""}}"""

    private fun parse(status: Int, json: String, download: Boolean = false, debugBuild: Boolean = false) =
        parseCyanBridgeLineResponse(status, json, installed, requireDownloadUrl = download, debugBuild = debugBuild)

    @Test
    fun `an exact offer is available`() {
        val result = parse(200, body()) as CyanBridgeLineLookup.Available
        assertEquals(
            CyanBridgeLineOffer(
                hardwareVersion = "A02S_V2.0",
                baseFirmwareVersion = "A02S_2.00.20_261015",
                targetFirmwareVersion = "A02S_2.00.91_261204",
                filename = "A02S_2.00.91_261204.bin",
                sha256 = sha,
                sizeBytes = 985475,
            ),
            result.offer,
        )
    }

    @Test
    fun `not available, rate limited and errors stay quiet`() {
        assertEquals(
            CyanBridgeLineLookup.NotAvailable,
            parse(200, """{"available":false,"ble_hardware_version":"A02S_V2.0","ble_firmware_version":"X"}"""),
        )
        assertEquals(CyanBridgeLineLookup.RateLimited, parse(429, """{"error":"rate_limited"}"""))
        assertTrue(parse(500, "") is CyanBridgeLineLookup.Failed)
        assertTrue(parse(200, "<html>") is CyanBridgeLineLookup.Failed)
    }

    @Test
    fun `offers for other hardware or another installed build are refused`() {
        assertTrue(parse(200, body(hw = "M02S_V2.0")) is CyanBridgeLineLookup.Failed)
        assertTrue(parse(200, body(base = "A02S_2.00.19_250101")) is CyanBridgeLineLookup.Failed)
        assertTrue(parse(200, body(target = "")) is CyanBridgeLineLookup.Failed)
        assertTrue(parse(200, body(target = "A02S_2.00.20_261015")) is CyanBridgeLineLookup.Failed)
    }

    @Test
    fun `file name, sha256 and size must be sane`() {
        assertTrue(parse(200, body(filename = "../evil.bin")) is CyanBridgeLineLookup.Failed)
        assertTrue(parse(200, body(filename = "A02S.swu")) is CyanBridgeLineLookup.Failed)
        assertTrue(parse(200, body(sha256 = "abc")) is CyanBridgeLineLookup.Failed)
        assertTrue(parse(200, body(size = 0)) is CyanBridgeLineLookup.Failed)
        assertTrue(parse(200, body(size = CyanBridgeLineChip.BLUETOOTH.maxImageBytes + 1)) is CyanBridgeLineLookup.Failed)
        assertTrue(parse(200, body(filename = "A02S_2.00.91_261204.BIN")) is CyanBridgeLineLookup.Available)
    }

    @Test
    fun `download replies need an https url`() {
        assertTrue(parse(200, body(), download = true) is CyanBridgeLineLookup.Failed)
        assertTrue(parse(200, body(downloadUrl = "http://example.com/a.bin"), download = true) is CyanBridgeLineLookup.Failed)
        val ok = parse(200, body(downloadUrl = "https://storage.example.com/a.bin?token=t"), download = true)
        assertEquals("https://storage.example.com/a.bin?token=t", (ok as CyanBridgeLineLookup.Available).offer.downloadUrl)
        // Debug builds may use the local test stack.
        assertTrue(parse(200, body(downloadUrl = "http://10.0.2.2:3100/a.bin"), download = true, debugBuild = true) is CyanBridgeLineLookup.Available)
    }

    private val stockCamera = "WIFIAM01G1_1.00.28_2603031800"

    private fun camera(
        installed: String = stockCamera,
        hw: String = "WIFIAM01G1_V9.2",
        base: String = installed,
        target: String = "WIFIAM01G1_1.00.91_2603031800",
        filename: String = "WIFIAM01G1_1.00.91.swu",
        size: Long = 20_000_000,
    ) = parseCyanBridgeLineResponse(
        200,
        """{"available":true,"wifi_hardware_version":"$hw","base_wifi_firmware_version":"$base",
        "target_wifi_firmware_version":"$target","filename":"$filename","sha256":"$sha","size_bytes":$size}""",
        FirmwareIdentity("WIFIAM01G1_V9.2", installed), requireDownloadUrl = false, chip = CyanBridgeLineChip.CAMERA,
    )

    @Test
    fun `camera offers follow the same rules with their own fields, name and size`() {
        val offer = (camera() as CyanBridgeLineLookup.Available).offer
        assertEquals(stockCamera, offer.baseFirmwareVersion)
        assertEquals("WIFIAM01G1_1.00.91_2603031800", offer.targetFirmwareVersion)
        assertTrue(camera(size = 32L * 1024 * 1024) is CyanBridgeLineLookup.Available)
        assertTrue(camera(size = 32L * 1024 * 1024 + 1) is CyanBridgeLineLookup.Failed)
        assertTrue(camera(hw = "WIFIAM01G2_V9.2") is CyanBridgeLineLookup.Failed)
        assertTrue(camera(base = "WIFIAM01G1_1.00.23_2510111600") is CyanBridgeLineLookup.Failed)
        for (name in listOf("a.bin", "../a.swu", "a b.swu", "a?x=1.swu", ".a.swu", "ä.swu", ".swu")) {
            assertTrue(name, camera(filename = name) is CyanBridgeLineLookup.Failed)
        }
        // Neither chip's reply passes for the other's.
        assertTrue(parse(200, body(filename = "a.swu")) is CyanBridgeLineLookup.Failed)
        assertTrue(
            parseCyanBridgeLineResponse(200, body(), installed, requireDownloadUrl = false, chip = CyanBridgeLineChip.CAMERA)
                is CyanBridgeLineLookup.Failed,
        )
    }

    @Test
    fun `glasses with our camera firmware can be offered any other build of it`() {
        val ours = "WIFIAM01G1_1.00.92_2603031800"
        for (target in listOf("WIFIAM01G1_1.00.93_2603031800", "WIFIAM01G1_1.00.92_2612231200", "WIFIAM01G1_1.00.91_2603031800")) {
            assertTrue(target, camera(installed = ours, target = target) is CyanBridgeLineLookup.Available)
        }
        assertTrue(camera(installed = ours, target = ours) is CyanBridgeLineLookup.Failed)
        // "Later" was said for the build that was installed then.
        assertTrue(
            CyanBridgeLinePolicy.snoozeKey("AA:BB:CC:DD:EE:FF", ours) !=
                CyanBridgeLinePolicy.snoozeKey("AA:BB:CC:DD:EE:FF", "WIFIAM01G1_1.00.92_2612231200"),
        )
    }

    @Test
    fun `log summaries never carry the signed url`() {
        val offer = (parse(200, body(downloadUrl = "https://storage.example.com/a.bin?token=secret"), download = true)
            as CyanBridgeLineLookup.Available)
        assertTrue("secret" !in offer.summary())
    }
}
