package com.fersaiyan.cyanbridge.shared.devices.firmware

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/** The answers MoYoung's Android SDK reads (docs/OTA_FIRMWARE_SOURCES.md); the server itself was never asked. */
class MoyoungOfficialFirmwareTest {
    private val md5 = "0c25e19e6f3d7f074e6bc2ef807d2302"
    private val url = "https://cdn.example.com/fw/MOY-A253-0.0.9.ufw"

    private fun answer(
        version: String = "MOY-A253-0.0.9",
        file: String = url,
        chip: Int = 1,
        upgrade: String = "true",
        checksum: String = md5,
        size: Int = 1_000,
    ) = """{"status":"ok","data":{"firmware_ver":"$version","firmware_file":"$file","firmware_md5":"$checksum","firmware_size":$size,"firmware_num":$chip,"has_upgrade":$upgrade,"type":0}}"""

    private fun offer(body: String, firmware: String = "MOY-A253-0.0.8", camera: String? = "MOY-A253-0.1.0") =
        MoyoungOfficialFirmware.parseOffer(body, firmware, camera)

    @Test
    fun asksWithBothVersionsAsMoyoungsAppDoes() {
        assertEquals(
            """{"mac":"C8:05:04:03:02:01","fw1_ver":"MOY-A253-0.0.8","fw2_ver":"MOY"}""",
            MoyoungOfficialFirmware.requestBody("C8:05:04:03:02:01", "MOY-A253-0.0.8", null),
        )
    }

    @Test
    fun offersNewerFirmwareForTheChipItIsFor() {
        assertEquals(MoyoungOtaOffer("MOY-A253-0.0.9", url, md5, 1_000, cameraChip = false), offer(answer()))
        assertEquals(true, offer(answer(version = "MOY-A253-0.1.1", chip = 2))?.cameraChip)
        assertNull(offer(answer(upgrade = "false")))
        assertNull(offer(answer(upgrade = "null")))
        assertNull(offer("""{"status":"ok","data":null}"""))
    }

    @Test
    fun refusesWhatItCannotVerifyOrWhatIsForOtherGlasses() {
        val refused = listOf(
            "<html>",
            """{"status":"error"}""",
            answer(version = "MOY-A033-0.0.9"),
            answer(version = "0.0.9"),
            answer(version = "MOY-A253"),
            answer(version = "MOY-A253-0.0.8"),
            answer(version = "MOY-A253-0.0.7"),
            // Newer than the main chip's, older than the camera chip's.
            answer(version = "MOY-A253-0.0.9", chip = 2),
            answer(chip = 3),
            answer(checksum = ""),
            answer(size = 0),
            answer(file = "http://cdn.example.com/fw.ufw"),
        )
        refused.forEach { body -> assertFailsWith<IllegalArgumentException>(body) { offer(body) } }
        assertFailsWith<IllegalArgumentException> { offer(answer(chip = 2), camera = null) }
    }

    @Test
    fun versionsAreComparedByNumber() {
        assertNull(MoyoungOfficialFirmware.refusal("MOY-A073-0.0.10", "MOY-A073-0.0.9"))
        assertEquals("MOY-A073", MoyoungOfficialFirmware.modelOf("MOY-A073-0.1.0"))
        assertEquals("0.1.0", MoyoungOfficialFirmware.numberOf("MOY-A073-0.1.0"))
        assertNull(MoyoungOfficialFirmware.modelOf("0.1.0"))
    }

    @Test
    fun onlyTheVendorsFirmwareIsInstalled() {
        val glasses = FamilyGlassesFirmware(
            CustomizationFamily.MOYOUNG, "MOY-A253", "MOY-A253-0.0.8", 80, identity = GlassesIdentity(cameraVersion = "MOY-A253-0.1.0"),
        )
        fun check(origin: FirmwareOrigin = FirmwareOrigin.OFFICIAL, cameraChip: Boolean = false) = FamilyFirmwareRules.check(
            FirmwareCandidate(
                CustomizationFamily.MOYOUNG, "fw.ufw", ByteArray(8) { 1 }, "", origin, targetVersion = "MOY-A253-0.0.9", cameraChip = cameraChip,
            ),
            glasses,
        )
        assertIs<FirmwareCheck.Accepted>(check())
        // Older than what the camera chip runs.
        assertIs<FirmwareCheck.Refused>(check(cameraChip = true))
        assertIs<FirmwareCheck.Refused>(check(origin = FirmwareOrigin.FILE))
        assertEquals(false, FamilyFirmwareRules.takesFiles(CustomizationFamily.MOYOUNG))
    }
}
