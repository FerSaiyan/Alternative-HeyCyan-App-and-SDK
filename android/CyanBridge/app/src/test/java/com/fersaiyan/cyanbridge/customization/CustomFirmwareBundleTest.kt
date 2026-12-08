package com.fersaiyan.cyanbridge.customization

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.customization.GlassesFirmwareInfo
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueBundlePart
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraImageSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CustomFirmwareBundleTest {
    private val swu = ByteArray(300) { 1 }
    private val bin = ByteArray(200) { 2 }
    private val heyCyan = GlassesFirmwareInfo(CustomizationFamily.HEYCYAN, "W610", "AC707N", "2.0.1", "V821", "1.2.3")

    private fun zip(manifest: String, files: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            (files + (CustomFirmwareBundleReader.MANIFEST to manifest.toByteArray())).forEach { (name, data) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(data)
                zip.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private val swuSha = CustomFirmwareBundleReader.sha256Hex(swu)

    private fun manifest(binSha: String = CustomFirmwareBundleReader.sha256Hex(bin), baseBle: String = "2.0.1", wifiFw: String = "1.2.3") = """
        {"format":"cyanbridge-custom-firmware","format_version":1,"device_family":"heycyan",
         "base_ble_firmware_version":"$baseBle","base_wifi_firmware_version":"1.2.3",
         "files":[{"role":"ble","name":"fw.bin","sha256":"$binSha"}],
         "wifi":{"channel":"led","wifi_hardware_version":"V821","wifi_firmware_version":"$wifiFw","sha256":"$swuSha","size":300}}
    """.trimIndent()

    @Test
    fun heyCyanZipCarriesTheBinAndNamesTheCatalogSwu() {
        val bundle = CustomFirmwareBundleReader.read("custom.zip", zip(manifest(), mapOf("fw.bin" to bin)))

        assertEquals(CustomizationFamily.HEYCYAN, bundle.family)
        assertArrayEquals(bin, bundle.ble?.bytes)
        assertNull(bundle.wifi)
        assertEquals(WifiCatalogRef("led", "V821", "1.2.3", swuSha, 300), bundle.wifiCatalog)
        assertNull(CustomFirmwareBundleReader.mismatch(bundle, heyCyan))
        val otherWifi = CustomFirmwareBundleReader.read("c.zip", zip(manifest(wifiFw = "1.2.4"), mapOf("fw.bin" to bin)))
        assertTrue(CustomFirmwareBundleReader.mismatch(otherWifi, heyCyan)!!.contains("Wi-Fi part is for V821 1.2.4"))
    }

    @Test
    fun heyCyanBuildThatLeavesTheWifiChipAloneIsBluetoothOnly() {
        val bleOnly = manifest().substringBefore(",\n \"wifi\"") + ",\"install\":{\"order\":[\"ble\"],\"wifi_unchanged\":true}}"
        val bundle = CustomFirmwareBundleReader.read("custom.zip", zip(bleOnly, mapOf("fw.bin" to bin)))

        assertTrue(bundle.wifiUnchanged)
        assertNull(bundle.wifi)
        assertNull(bundle.wifiCatalog)
        assertNull(CustomFirmwareBundleReader.mismatch(bundle, heyCyan))
        // A Wi-Fi reference means the Wi-Fi chip changes: the .swu is still required.
        assertTrue(!CustomFirmwareBundleReader.read("c.zip", zip(manifest(), mapOf("fw.bin" to bin))).wifiUnchanged)
    }

    @Test
    fun damagedFilesWrongBaseAndMissingPartsAreRefused() {
        val cases = mapOf(
            "damaged" to { CustomFirmwareBundleReader.read("c.zip", zip(manifest(binSha = "0".repeat(64)), mapOf("fw.bin" to bin))) },
            "unchanged but also names a Wi-Fi file" to {
                CustomFirmwareBundleReader.read("c.zip", zip(manifest().dropLast(1) + ",\"install\":{\"wifi_unchanged\":true}}", mapOf("fw.bin" to bin)))
            },
            "not a CyanBridge" to { CustomFirmwareBundleReader.read("c.zip", zip("""{"format":"other"}""", emptyMap())) },
        )
        cases.forEach { (expected, read) ->
            val error = runCatching { read() }.exceptionOrNull()
            assertTrue("$expected: ${error?.message}", error?.message.orEmpty().contains(expected))
        }
        val otherBase = CustomFirmwareBundleReader.read("c.zip", zip(manifest(baseBle = "2.0.0"), mapOf("fw.bin" to bin)))
        assertTrue(CustomFirmwareBundleReader.mismatch(otherBase, heyCyan)!!.contains("built for Bluetooth firmware 2.0.0"))
        val eyevue = CustomFirmwareBundleReader.read("EYEVUE_custom.ufw", ByteArray(10))
        assertTrue(CustomFirmwareBundleReader.mismatch(eyevue, heyCyan)!!.contains("for EyeVue glasses"))
        assertEquals(listOf(EyevueBundlePart.BLUETOOTH), eyevue.eyevueOrder)
    }

    private val ufw = ByteArray(120) { 3 }
    private val cam = ByteArray(400) { 4 }

    private fun eyevueManifest(
        files: String,
        order: String? = """["wifi","ble"]""",
        model: String? = "S3CY02",
        camera: String? = "1.3.6",
    ) = buildString {
        append("""{"format":"cyanbridge-custom-firmware","format_version":1,"device_family":"eyevue",""")
        append(""""base_ble_firmware_version":"1.3.6","firmware_version":"1.3.6",""")
        model?.let { append(""""base_model_code":"$it",""") }
        camera?.let { append(""""base_camera_firmware_version":"$it",""") }
        order?.let { append(""""install":{"order":$it},""") }
        append(""""files":[$files]}""")
    }

    private fun bleEntry() = """{"role":"ble","name":"EYEVUE_S3CY02_1.3.6_ble.ufw","sha256":"${CustomFirmwareBundleReader.sha256Hex(ufw)}","size":120}"""
    private fun camEntry(size: Int = 400, cameraClass: String? = "OV13855", name: String = "EYEVUE_S3CY02_1.3.6_wifi_ledoff.bin") =
        """{"role":"wifi","name":"$name","sha256":"${CustomFirmwareBundleReader.sha256Hex(cam)}","size":$size""" +
            (cameraClass?.let { ""","camera_class":"$it"""" } ?: "") + "}"

    private fun eyevueZip(manifest: String, withBle: Boolean = true, camName: String = "EYEVUE_S3CY02_1.3.6_wifi_ledoff.bin") =
        zip(manifest, buildMap { if (withBle) put("EYEVUE_S3CY02_1.3.6_ble.ufw", ufw); put(camName, cam) })

    @Test
    fun eyevueBundleCarriesTheCameraImageWithWhatItIsFor() {
        val bundle = CustomFirmwareBundleReader.read("eyevue.zip", eyevueZip(eyevueManifest("${bleEntry()},${camEntry()}")))

        assertArrayEquals(ufw, bundle.ble?.bytes)
        assertNotNull(bundle.camera)
        val camera = bundle.camera!!
        assertArrayEquals(cam, camera.bytes)
        assertEquals(
            EyevueCameraImageSpec(CustomFirmwareBundleReader.sha256Hex(cam), 400, "OV13855", "S3CY02", "1.3.6"),
            camera.spec,
        )
        assertEquals(listOf(EyevueBundlePart.CAMERA, EyevueBundlePart.BLUETOOTH), bundle.eyevueOrder)
        assertEquals("S3CY02", bundle.baseModelCode)
        assertEquals("1.3.6", bundle.cameraVersionAfter)
        assertNull(bundle.wifi)
        // The manifest's own order is kept.
        val bleFirst = CustomFirmwareBundleReader.read("e.zip", eyevueZip(eyevueManifest("${bleEntry()},${camEntry()}", order = """["ble","wifi"]""")))
        assertEquals(listOf(EyevueBundlePart.BLUETOOTH, EyevueBundlePart.CAMERA), bleFirst.eyevueOrder)
        // No order: the vendor order (camera chip first).
        val noOrder = CustomFirmwareBundleReader.read("e.zip", eyevueZip(eyevueManifest("${bleEntry()},${camEntry()}", order = null)))
        assertEquals(listOf(EyevueBundlePart.CAMERA, EyevueBundlePart.BLUETOOTH), noOrder.eyevueOrder)
    }

    @Test
    fun eyevueCameraOnlyBundleHasNoBluetoothImage() {
        val bundle = CustomFirmwareBundleReader.read("e.zip", eyevueZip(eyevueManifest(camEntry(), order = """["wifi"]"""), withBle = false))

        assertNull(bundle.ble)
        assertEquals(listOf(EyevueBundlePart.CAMERA), bundle.eyevueOrder)
        val error = runCatching { bundle.requireBle() }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("no Bluetooth image"))
    }

    @Test
    fun eyevueCameraImagesWithoutTheirDescriptionAreRefused() {
        val cases = mapOf(
            "does not say which camera" to { eyevueZip(eyevueManifest("${bleEntry()},${camEntry(cameraClass = null)}")) },
            "unknown camera" to { eyevueZip(eyevueManifest("${bleEntry()},${camEntry(cameraClass = "GC2053")}")) },
            "which EyeVue model" to { eyevueZip(eyevueManifest("${bleEntry()},${camEntry()}", model = null)) },
            "is incomplete" to { eyevueZip(eyevueManifest("${bleEntry()},${camEntry(size = 401)}")) },
            "must be a .bin" to { eyevueZip(eyevueManifest("${bleEntry()},${camEntry(name = "cam.swu")}"), camName = "cam.swu") },
            "install order does not match" to { eyevueZip(eyevueManifest("${bleEntry()},${camEntry()}", order = """["ble"]""")) },
            "no EyeVue image" to { zip(eyevueManifest("", order = null), emptyMap()) },
        )
        cases.forEach { (expected, bytes) ->
            val error = runCatching { CustomFirmwareBundleReader.read("e.zip", bytes()) }.exceptionOrNull()
            assertTrue("$expected: ${error?.message}", error?.message.orEmpty().contains(expected))
        }
        // HeyCyan and TuneBuds bundles still need their Bluetooth image.
        val heyCyanWithoutBle = manifest().replace("""{"role":"ble","name":"fw.bin","sha256":"${CustomFirmwareBundleReader.sha256Hex(bin)}"}""", "")
        val error = runCatching { CustomFirmwareBundleReader.read("c.zip", zip(heyCyanWithoutBle, emptyMap())) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty(), error?.message.orEmpty().contains("no Bluetooth image"))
    }
}
