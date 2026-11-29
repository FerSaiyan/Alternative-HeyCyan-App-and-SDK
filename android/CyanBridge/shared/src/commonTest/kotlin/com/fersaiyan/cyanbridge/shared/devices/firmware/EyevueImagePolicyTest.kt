package com.fersaiyan.cyanbridge.shared.devices.firmware

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class EyevueImagePolicyTest {
    private val glasses = FamilyGlassesFirmware(CustomizationFamily.EYEVUE, "S3CY02", "1.3.6", batteryPercent = 80)
    private val known = FamilyFirmwareRules.knownEyevueImages.first { it.modelCode == "S3CY02" }

    @Test
    fun catalogIdentityMustMatchConnectedModelAndFileSize() {
        val candidate = candidate(ByteArray(known.size.toInt()), sha256 = known.sha256)
        assertEquals(FirmwareCheck.Accepted(known.version, notNewer = true), FamilyFirmwareRules.check(candidate, glasses))
        assertIs<FirmwareCheck.Refused>(FamilyFirmwareRules.check(candidate, glasses.copy(modelCode = "S3S100")))
        assertIs<FirmwareCheck.Refused>(FamilyFirmwareRules.check(candidate, glasses.copy(modelCode = null)))
        assertIs<FirmwareCheck.Refused>(FamilyFirmwareRules.check(candidate(ByteArray(32), sha256 = known.sha256), glasses))
    }

    @Test
    fun uncataloguedStandaloneAndOfficialImagesAreRefused() {
        for (origin in listOf(FirmwareOrigin.FILE, FirmwareOrigin.OFFICIAL)) {
            assertIs<FirmwareCheck.Refused>(FamilyFirmwareRules.check(candidate(envelope(), origin), glasses))
        }
    }

    @Test
    fun bundleRequiresAMatchingKnownBaseVersion() {
        for (base in listOf(null, "", "1.4.3")) {
            assertIs<FirmwareCheck.Refused>(
                FamilyFirmwareRules.check(candidate(envelope(), FirmwareOrigin.BUNDLE, base = base), glasses),
            )
        }
        assertIs<FirmwareCheck.Refused>(
            FamilyFirmwareRules.check(candidate(envelope(), FirmwareOrigin.BUNDLE, base = "1.3.6"), glasses.copy(firmwareVersion = null)),
        )
        assertEquals(
            FirmwareCheck.Accepted("1.3.5", notNewer = true),
            FamilyFirmwareRules.check(candidate(envelope(), FirmwareOrigin.BUNDLE, base = "1.3.6", target = "1.3.5"), glasses),
        )
    }

    @Test
    fun bundleRejectsTruncationMissingEndMarkerAndWrongExtension() {
        val valid = envelope()
        for (bytes in listOf(ByteArray(0), ByteArray(16), valid.copyOf(valid.size - 1), valid.also { it[it.size - 16] = 0 })) {
            assertIs<FirmwareCheck.Refused>(FamilyFirmwareRules.check(candidate(bytes, FirmwareOrigin.BUNDLE, base = "1.3.6"), glasses))
        }
        assertIs<FirmwareCheck.Refused>(
            FamilyFirmwareRules.check(candidate(envelope(), FirmwareOrigin.BUNDLE, base = "1.3.6", name = "wrong.bin"), glasses),
        )
    }

    @Test
    fun aBundleCannotOverrideCatalogModelOrVersion() {
        val candidate = candidate(ByteArray(known.size.toInt()), FirmwareOrigin.BUNDLE, "1.3.6", known.sha256, target = "9.0")
        assertEquals(FirmwareCheck.Accepted(known.version, notNewer = true), FamilyFirmwareRules.check(candidate, glasses))
        assertIs<FirmwareCheck.Refused>(FamilyFirmwareRules.check(candidate, glasses.copy(modelCode = "S3S100")))
    }

    private fun envelope(): ByteArray = ByteArray(10_000).also {
        "JLUFW".encodeToByteArray().copyInto(it, it.size - 16)
    }

    private fun candidate(
        bytes: ByteArray,
        origin: FirmwareOrigin = FirmwareOrigin.FILE,
        base: String? = null,
        sha256: String = "0".repeat(64),
        target: String? = null,
        name: String = "firmware.ufw",
    ) = FirmwareCandidate(CustomizationFamily.EYEVUE, name, bytes, sha256, origin, base, target)
}
