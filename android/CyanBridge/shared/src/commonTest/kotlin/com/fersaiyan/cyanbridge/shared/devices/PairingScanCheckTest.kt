package com.fersaiyan.cyanbridge.shared.devices

import kotlin.test.Test
import kotlin.test.assertEquals

/** The connection-free pairing decision, on scan rows seen in support reports. */
class PairingScanCheckTest {
    private val eyevueService = "0000aa12-0000-1000-8000-00805f9b34fb"
    private val moyoungService = "0000fea8-0000-1000-8000-00805f9b34fb"

    private fun check(chosen: DeviceClass, name: String?, services: List<String> = emptyList(), companyIds: Set<Int> = emptySet()) =
        PairingScanCheck.decide(chosen, PairingScanCheck.evidence(name, services, companyIds))

    @Test
    fun decisions() {
        listOf<Triple<DeviceClass, String?, ScanCheck>>(
            // HeyCyan model names are proof enough: no probe (AQC is read from the firmware after connecting).
            Triple(DeviceClass.HEY_CYAN, "M02S_CA12", ScanCheck(ScanCheckAction.CONNECT)),
            Triple(DeviceClass.HEY_CYAN, "CY 01_84CA", ScanCheck(ScanCheckAction.CONNECT)),
            // Vendor-list names are only hints: probe.
            Triple(DeviceClass.HEY_CYAN, "M08T_A95F", ScanCheck(ScanCheckAction.PROBE)),
            Triple(DeviceClass.HEY_CYAN, "Some new glasses", ScanCheck(ScanCheckAction.PROBE)),
            // Chosen as Meta / MYVU but they look like camera glasses of another family: warn at once.
            Triple(DeviceClass.META_RAYBAN, "M08T_A95F", ScanCheck(ScanCheckAction.WARN, DeviceClass.HEY_CYAN)),
            Triple(DeviceClass.MEIZU_MYVU, "M02S_CA12", ScanCheck(ScanCheckAction.WARN, DeviceClass.HEY_CYAN)),
            Triple(DeviceClass.MEIZU_MYVU, "xk one Pro", ScanCheck(ScanCheckAction.WARN, DeviceClass.TUNEBUDS)),
            Triple(DeviceClass.META_RAYBAN, "Ray-Ban Meta 1A2B", ScanCheck(ScanCheckAction.CONNECT)),
            // 13 support reports: other brands chosen as Meta. Nothing in the row says so, so their services are checked.
            Triple(DeviceClass.META_RAYBAN, "Galaxy Buds3", ScanCheck(ScanCheckAction.PROBE)),
            Triple(DeviceClass.META_RAYBAN, "Some new glasses", ScanCheck(ScanCheckAction.PROBE)),
            Triple(DeviceClass.META_RAYBAN, null, ScanCheck(ScanCheckAction.PROBE)),
            Triple(DeviceClass.MEIZU_MYVU, "MYVU 0436", ScanCheck(ScanCheckAction.CONNECT)),
        ).forEach { (chosen, name, expected) -> assertEquals(expected, check(chosen, name), "$chosen / $name") }

        // Advert services and the TuneBuds manufacturer id are proof.
        assertEquals(ScanCheck(ScanCheckAction.CONNECT), check(DeviceClass.EYEVUE, null, listOf(eyevueService)))
        assertEquals(ScanCheck(ScanCheckAction.CONNECT), check(DeviceClass.TUNEBUDS, "AI Glasses", companyIds = setOf(0x475A)))
        assertEquals(ScanCheck(ScanCheckAction.WARN, DeviceClass.MOYOUNG_W620), check(DeviceClass.HEY_CYAN, "M08E", listOf(moyoungService)))
        assertEquals(ScanCheck(ScanCheckAction.WARN, DeviceClass.EYEVUE), check(DeviceClass.TUNEBUDS, "x", listOf(eyevueService)))
    }

    /** log_mx2atz9q: "Pair Meta glasses" replaced a working HeyCyan BV200; the button now asks first. */
    @Test
    fun savedGlassesBeforeMetaSetup() {
        fun saved(mac: String, family: DeviceClass) = DeviceProfile(mac, "BV200_1A2B", family, family, userOverridden = false)
        listOf(
            null to null,
            saved("AA:BB:CC:DD:EE:FF", DeviceClass.HEY_CYAN) to DeviceClass.HEY_CYAN,
            saved("AA:BB:CC:DD:EE:FF", DeviceClass.TUNEBUDS) to DeviceClass.TUNEBUDS,
            saved("META_DAT", DeviceClass.HEY_CYAN) to null,
            saved("AA:BB:CC:DD:EE:FF", DeviceClass.META_RAYBAN) to null,
            saved("AA:BB:CC:DD:EE:FF", DeviceClass.UNKNOWN) to null,
        ).forEach { (profile, expected) -> assertEquals(expected, PairingScanCheck.savedGlassesBeforeMetaSetup(profile, "META_DAT"), "$profile") }
    }
}
