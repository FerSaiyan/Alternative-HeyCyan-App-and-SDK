package com.fersaiyan.cyanbridge.shared.devices.eyevue

import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareFileException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A small self-made camera-chip container: the same layout and checksums as the real images. */
internal object CameraImageFixture {
    private val HEADER_ID = byteArrayOf(
        0x07, 0x2E, 0x01, 0xD6.toByte(), 0xBC.toByte(), 0x10, 0x91.toByte(), 0x4F,
        0xB2.toByte(), 0x8A.toByte(), 0x35, 0x2F, 0x82.toByte(), 0x26, 0x1A, 0x50,
    )

    /** Two partitions (ids 1 and 6); id 6 carries [sensorTags] and its own zero-sum word at +0x10. */
    fun build(sensorTags: List<String> = listOf("sen_ov13855"), appSize: Int = 0x400): ByteArray {
        val p1 = 0x100
        val p1Size = 0x40
        val p6 = 0x200
        val image = ByteArray(p6 + appSize)
        HEADER_ID.copyInto(image, 0)
        putU32(image, 0x14, 0x80)
        putU32(image, 0x18, 2)
        putU32(image, 0x1C, image.size.toLong())
        putU32(image, 0x80, p1.toLong()); putU32(image, 0x84, p1Size.toLong()); putU32(image, 0x88, 1)
        putU32(image, 0x8C, p6.toLong()); putU32(image, 0x90, appSize.toLong()); putU32(image, 0x94, 6)
        for (i in 0 until p1Size) image[p1 + i] = (i * 7).toByte()
        var at = p6 + 0x40
        for (tag in sensorTags) {
            (tag + "\u0000").encodeToByteArray().copyInto(image, at)
            at += 0x20
        }
        for (i in at until image.size) image[i] = (i * 13).toByte()
        sealInner(image, p6, appSize)
        sealOuter(image)
        return image
    }

    fun sealInner(image: ByteArray, from: Int, size: Int) {
        image[from + 0x10] = 0; image[from + 0x11] = 0
        val fix = (-EyevueCameraImage.positionSum(image, from, from + size)) and 0xFFFF
        image[from + 0x10] = fix.toByte(); image[from + 0x11] = (fix shr 8).toByte()
    }

    fun sealOuter(image: ByteArray) {
        image[0x24] = 0; image[0x25] = 0
        val fix = (-EyevueCameraImage.positionSum(image, 0, image.size)) and 0xFFFF
        image[0x24] = fix.toByte(); image[0x25] = (fix shr 8).toByte()
    }

    private fun putU32(b: ByteArray, o: Int, v: Long) {
        for (k in 0 until 4) b[o + k] = (v shr (8 * k)).toByte()
    }
}

class EyevueCameraFirmwareTest {
    private val image = CameraImageFixture.build()

    @Test
    fun protocolFramesMatchTheVendorApp() {
        // 99 + '1' (Wi-Fi Direct): CRC = (0x63 + 0x31) & 0xFF = 0x94.
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x03, 0x63, 0x31, 0x94.toByte()),
            EyevueCameraUpdateProtocol.buildEnterCameraUpdatePacket(),
        )
        // 101 + [1, 3, 6]: CRC = 0x65 + 1 + 3 + 6 = 0x6F.
        assertContentEquals(
            byteArrayOf(0xAB.toByte(), 0x55, 0x00, 0x05, 0x65, 1, 3, 6, 0x6F),
            EyevueCameraUpdateProtocol.buildCameraVersionPacket("1.3.6"),
        )
        assertNull(EyevueCameraUpdateProtocol.buildCameraVersionPacket("1.3.x"))
        assertNull(EyevueCameraUpdateProtocol.buildCameraVersionPacket("1.300.6"))
        assertContentEquals(EyevueProtocol.buildFinishTransferPacket(), EyevueCameraUpdateProtocol.buildEndWifiModePacket())
        assertEquals("http://192.168.49.207/?custom=1&cmd=5001&par=1", EyevueCameraUpdateProtocol.uploadUrl())

        val decoder = EyevueFrameDecoder()
        val ok = decoder.append(byteArrayOf(0xAC.toByte(), 0x55, 0x00, 0x03, 0x96.toByte(), 0x01, 0x97.toByte())).single()
        val failed = decoder.append(byteArrayOf(0xAC.toByte(), 0x55, 0x00, 0x03, 0x96.toByte(), 0x00, 0x96.toByte())).single()
        assertEquals(true, EyevueCameraUpdateProtocol.parseCameraUpdateResult(ok))
        assertEquals(false, EyevueCameraUpdateProtocol.parseCameraUpdateResult(failed))
        assertNull(EyevueCameraUpdateProtocol.parseCameraUpdateResult(EyevueFrame(0x25, byteArrayOf(1))))

        val info = EyevueFrame(EyevueProtocol.CMD_GET_DEVICE_INFO, byteArrayOf(1, 3, 6, 1, 3, 2, 2))
        assertEquals("1.3.2", EyevueCameraUpdateProtocol.parseCameraFirmwareVersion(info))
        assertNull(EyevueCameraUpdateProtocol.parseCameraFirmwareVersion(EyevueFrame(EyevueProtocol.CMD_GET_DEVICE_INFO, byteArrayOf(1, 3, 6, 0, 0, 0, 2))))

        assertTrue(EyevueCameraUpdateProtocol.supportsProject("S3"))
        listOf(null, "", "SK1", "T2").forEach { assertTrue(!EyevueCameraUpdateProtocol.supportsProject(it), "project $it") }
    }

    @Test
    fun aValidImageIsReadWithItsCameraClass() {
        val info = EyevueCameraImage.inspect(image)
        assertEquals(EyevueCameraImageInfo(image.size, 2, EyevueCameraClass.OV13855), info)
        assertEquals(EyevueCameraClass.IMX386, EyevueCameraImage.cameraClass(CameraImageFixture.build(listOf("sen_imx386"))))
        assertNull(EyevueCameraImage.cameraClass(CameraImageFixture.build(listOf("sen_imx386", "sen_ov13855"))))
        assertNull(EyevueCameraImage.cameraClass(CameraImageFixture.build(emptyList())))
    }

    @Test
    fun damagedOrForeignImagesAreRefused() {
        fun refusedWith(expected: String, bytes: ByteArray) {
            val error = assertFailsWith<FirmwareFileException> { EyevueCameraImage.inspect(bytes) }
            assertTrue(error.message.orEmpty().contains(expected), "${error.message} should mention $expected")
        }
        refusedWith("not an EyeVue camera firmware", image.copyOf().also { it[0] = 0 })
        refusedWith("size does not match", image.copyOf(image.size - 2))
        refusedWith("checksum", image.copyOf().also { it[0x300] = (it[0x300] + 1).toByte() })
        // Only the outer checksum resealed: the application's own checksum still catches the change.
        refusedWith("application is damaged", image.copyOf().also { it[0x300] = (it[0x300] + 1).toByte(); CameraImageFixture.sealOuter(it) })
        // Overlapping partitions.
        refusedWith("partition table", image.copyOf().also { it[0x8D] = 0x01; CameraImageFixture.sealOuter(it) })
        refusedWith("larger than the glasses accept", ByteArray(EyevueCameraImage.MAX_IMAGE_BYTES + 2))
        refusedWith("too small", ByteArray(16))
    }

    private val sha = "a".repeat(64)
    private val spec = EyevueCameraImageSpec(sha, image.size.toLong(), "OV13855", "S3CY02", "1.3.6")
    private val target = EyevueCameraTarget("S3", "S3CY02", "1.3.6", null, 80, null)

    @Test
    fun theChecksAcceptOnlyTheGlassesTheImageWasBuiltFor() {
        assertIs<EyevueCameraCheck.Accepted>(EyevueCameraInstallCheck.check(image, sha, spec, target))
        // Unknown camera version and class are not refusals; the model code and battery are required.
        assertIs<EyevueCameraCheck.Accepted>(EyevueCameraInstallCheck.check(image, sha, spec, target.copy(cameraVersion = null)))
        assertIs<EyevueCameraCheck.Accepted>(EyevueCameraInstallCheck.check(image, sha.uppercase(), spec.copy(baseCameraVersion = null), target))

        val refusals = mapOf(
            "incomplete" to EyevueCameraInstallCheck.check(image.copyOf(image.size - 2), sha, spec, target),
            "sha256" to EyevueCameraInstallCheck.check(image, "b".repeat(64), spec, target),
            "does not match its description" to EyevueCameraInstallCheck.check(image, sha, spec.copy(cameraClass = "IMX386"), target),
            "unknown camera" to EyevueCameraInstallCheck.check(image, sha, spec.copy(cameraClass = "GC2053"), target),
            "does not say which camera" to EyevueCameraInstallCheck.check(image, sha, spec.copy(cameraClass = null), target),
            "have a IMX386 camera" to EyevueCameraInstallCheck.check(image, sha, spec, target.copy(cameraClass = EyevueCameraClass.IMX386)),
            "does not say which EyeVue model" to EyevueCameraInstallCheck.check(image, sha, spec.copy(baseModelCode = null), target),
            "did not report their model" to EyevueCameraInstallCheck.check(image, sha, spec, target.copy(modelCode = null)),
            "but these glasses are S3Q1" to EyevueCameraInstallCheck.check(image, sha, spec, target.copy(modelCode = "S3Q1")),
            "cannot update the camera of this EyeVue model" to EyevueCameraInstallCheck.check(image, sha, spec, target.copy(project = "SK")),
            "built for camera firmware 1.3.6, but the glasses run 1.3.7" to
                EyevueCameraInstallCheck.check(image, sha, spec, target.copy(cameraVersion = "1.3.7")),
            "Stop the recording" to EyevueCameraInstallCheck.check(image, sha, spec, target.copy(busyReason = "Stop the recording on the glasses first.")),
            "at least 50% first (now 49%)" to EyevueCameraInstallCheck.check(image, sha, spec, target.copy(batteryPercent = 49)),
            "battery level" to EyevueCameraInstallCheck.check(image, sha, spec, target.copy(batteryPercent = null)),
            "cannot tell which camera" to CameraImageFixture.build(emptyList()).let { noSensor ->
                EyevueCameraInstallCheck.check(noSensor, sha, spec.copy(size = noSensor.size.toLong()), target)
            },
            "checksum" to EyevueCameraInstallCheck.check(image.copyOf().also { it[0x300] = 0x55 }, sha, spec, target),
        )
        refusals.forEach { (expected, result) ->
            val refused = assertIs<EyevueCameraCheck.Refused>(result, expected)
            assertTrue(refused.reason.contains(expected), "'${refused.reason}' should mention '$expected'")
        }
        assertEquals("S3CY02", EyevueCameraInstallCheck.normalizeModel("s3-cy02"))
        assertNull(EyevueCameraInstallCheck.modelMismatch("S3CY02", "s3cy02"))
        assertNull(EyevueCameraInstallCheck.modelMismatch(null, "S3Q1"))
        assertTrue(EyevueCameraInstallCheck.modelMismatch("S3CY02", "S3Q1")!!.contains("model S3CY02"))
    }

    @Test
    fun bundleOrderFollowsTheManifestOrTheVendorDefault() {
        assertEquals(
            listOf(EyevueBundlePart.CAMERA, EyevueBundlePart.BLUETOOTH),
            EyevueBundleOrder.resolve(emptyList(), hasBluetooth = true, hasCamera = true),
        )
        assertEquals(
            listOf(EyevueBundlePart.BLUETOOTH, EyevueBundlePart.CAMERA),
            EyevueBundleOrder.resolve(listOf("ble", "wifi"), hasBluetooth = true, hasCamera = true),
        )
        assertEquals(listOf(EyevueBundlePart.CAMERA), EyevueBundleOrder.resolve(listOf("wifi"), hasBluetooth = false, hasCamera = true))
        assertEquals(listOf(EyevueBundlePart.BLUETOOTH), EyevueBundleOrder.resolve(emptyList(), hasBluetooth = true, hasCamera = false))
        assertFailsWith<IllegalArgumentException> { EyevueBundleOrder.resolve(listOf("ble"), hasBluetooth = true, hasCamera = true) }
        assertFailsWith<IllegalArgumentException> { EyevueBundleOrder.resolve(listOf("wifi", "wifi"), hasBluetooth = false, hasCamera = true) }
        assertFailsWith<IllegalArgumentException> { EyevueBundleOrder.resolve(listOf("ble", "dsp"), hasBluetooth = true, hasCamera = false) }
    }
}
