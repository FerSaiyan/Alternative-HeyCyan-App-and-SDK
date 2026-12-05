package com.fersaiyan.cyanbridge.ota

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Parsing of `GET /api/firmware/cyanbridge-line` replies (org.json needs Robolectric). */
@RunWith(RobolectricTestRunner::class)
class CyanBridgeLineResponseTest {
    private val installed = BleFirmwareIdentity("A02S_V2.0", "A02S_2.00.20_261015")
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
        assertTrue(parse(200, body(size = MAX_CYANBRIDGE_LINE_IMAGE_BYTES + 1)) is CyanBridgeLineLookup.Failed)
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

    @Test
    fun `log summaries never carry the signed url`() {
        val offer = (parse(200, body(downloadUrl = "https://storage.example.com/a.bin?token=secret"), download = true)
            as CyanBridgeLineLookup.Available)
        assertTrue("secret" !in offer.summary())
    }
}
