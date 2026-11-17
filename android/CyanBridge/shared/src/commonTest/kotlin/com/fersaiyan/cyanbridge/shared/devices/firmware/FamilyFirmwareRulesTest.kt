package com.fersaiyan.cyanbridge.shared.devices.firmware

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareChecksums.crc16Ccitt
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareChecksums.crc32NoFinalXor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The EyeVue `.ufw` / TuneBuds `.fot` checks and the model rules, on small containers built
 * here with the same fields and checksums as the vendor files (no vendor firmware in the repo).
 */
class FamilyFirmwareRulesTest {
    private val tuneBuds = FamilyGlassesFirmware(CustomizationFamily.TUNEBUDS, "XK One Pro", "0.1.0.6", batteryPercent = 80)

    @Test
    fun fotContainerChecksAndBundleRule() {
        val bundle = { bytes: ByteArray -> tuneBudsFile(bytes, FirmwareOrigin.BUNDLE, base = "0.1.0.6") }
        assertIs<FirmwareCheck.Accepted>(FamilyFirmwareRules.check(bundle(fot()), tuneBuds))
        listOf(
            "header crc" to fot().also { it[0x30] = 1 },
            "payload crc" to fot().also { it[0x210] = (it[0x210] + 1).toByte() },
            "trailer crc" to fot().also { it[it.size - 1] = 9 },
            "length" to fot().copyOf(0x300),
        ).forEach { (what, bytes) ->
            assertIs<FirmwareCheck.Refused>(FamilyFirmwareRules.check(bundle(bytes), tuneBuds), what)
        }
        // A bare .fot names no model; only the bundle (built from the glasses' firmware) is installed.
        assertIs<FirmwareCheck.Refused>(FamilyFirmwareRules.check(tuneBudsFile(fot(), FirmwareOrigin.FILE), tuneBuds))
        assertIs<FirmwareCheck.Refused>(
            FamilyFirmwareRules.check(tuneBudsFile(fot(), FirmwareOrigin.BUNDLE, base = "0.1.0.5"), tuneBuds),
        )
    }

    @Test
    fun blockersAndVersions() {
        val ready = FamilyFirmwareRules.blockers(true, 80, CustomizationFamily.EYEVUE, glassesBusy = false, audioBusy = false)
        assertTrue(ready.isEmpty())
        assertEquals(
            setOf(FamilyOtaBlocker.NOT_CONNECTED, FamilyOtaBlocker.BATTERY_LOW, FamilyOtaBlocker.GLASSES_BUSY, FamilyOtaBlocker.AUDIO_BUSY),
            FamilyFirmwareRules.blockers(false, 49, CustomizationFamily.TUNEBUDS, glassesBusy = true, audioBusy = true),
        )
        assertTrue(FamilyFirmwareRules.blockers(true, null, CustomizationFamily.EYEVUE, false, false).isEmpty())
        assertEquals(0, FamilyFirmwareRules.compareVersions("1.3.6", "1.3.6.0"))
        assertTrue(FamilyFirmwareRules.compareVersions("1.4.3", "1.3.10") > 0)
        assertTrue(FamilyFirmwareRules.compareVersions("1.3.9", "1.3.10") < 0)
    }

    private fun tuneBudsFile(bytes: ByteArray, origin: FirmwareOrigin, base: String? = null) =
        FirmwareCandidate(CustomizationFamily.TUNEBUDS, "fw.fot", bytes, "0".repeat(64), origin, base)

    companion object {
        /** A `.fot` with a 512-byte payload and a 64-byte trailer. */
        fun fot(): ByteArray {
            val raw = ByteArray(0x200 + 512 + 64) { if (it >= 0x200) (it * 13).toByte() else 0 }
            "POT".encodeToByteArray().copyInto(raw, 0)
            put32(raw, 4, (raw.size - 8).toLong())
            put32(raw, 8, 0xCFC6CEC9)
            TuneBudsFot.CHIP.encodeToByteArray().copyInto(raw, 0x10)
            put32(raw, 0x54, 0xC1D4C1C4)
            put32(raw, 0x5C, 0x200)
            put32(raw, 0x60, 512)
            put32(raw, 0x74, 0x400)
            put32(raw, 0x78, 64)
            put32(raw, 0x7C, crc32NoFinalXor(raw, 0x400, raw.size))
            put32(raw, 0x88, crc32NoFinalXor(raw, 0x200, 0x400))
            put16(raw, 0xFE, crc16Ccitt(raw, 0, 0xFE, init = 0xFFFF))
            return raw
        }

        private fun put16(b: ByteArray, o: Int, v: Int) {
            b[o] = v.toByte()
            b[o + 1] = (v shr 8).toByte()
        }

        private fun put32(b: ByteArray, o: Int, v: Long) {
            for (i in 0 until 4) b[o + i] = (v shr (8 * i)).toByte()
        }
    }
}
