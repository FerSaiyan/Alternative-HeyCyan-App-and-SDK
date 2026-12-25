package com.fersaiyan.cyanbridge.shared.devices

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The server catalogue is a hint source only; the advertised service UUID stays authoritative. */
class GlassesNameHintsTest {
    @AfterTest fun reset() = GlassesNameHints.resetToBuiltin()

    @Test
    fun unambiguousNamesHintTheirFamily() {
        // EyeVue field names never say "EyeVue"; an EyeVue-only model prefix hints EyeVue.
        assertEquals(DeviceClass.EYEVUE, GlassesNameHints.hintedFamily("S3CY02"))
        assertEquals(DeviceClass.EYEVUE, GlassesNameHints.hintedFamily("E900-301E"))
        assertEquals(DeviceClass.HEY_CYAN, GlassesNameHints.hintedFamily("M02S_CA12"))
        assertEquals(DeviceClass.HEY_CYAN, GlassesNameHints.hintedFamily("SKY A1"))
        assertEquals(DeviceClass.HEY_CYAN, GlassesNameHints.hintedFamily("SKY AI Glasses A1"))
        assertEquals(DeviceClass.HEY_CYAN, GlassesNameHints.hintedFamily("AG-A1"))
        assertNull(GlassesNameHints.hintedFamily("Totally Unknown Buds"))
    }

    @Test
    fun namesThatCollideWithTheHeyCyanListDeferToTheProbe() {
        // "AG19" starts like HeyCyan's "AG1", "CY02" like "CY0": ambiguous by name, so aa12 decides at probe time.
        assertNull(GlassesNameHints.hintedFamily("AG19-6972"))
        assertNull(GlassesNameHints.hintedFamily("CY02-1234"))
    }

    @Test
    fun serverCatalogueExtendsHintsAndKeepsEyeVueBuiltin() {
        val catalog = GlassesCatalog.parse(
            """{"version":"abc","families":{
                 "HEY_CYAN":{"namePrefixes":["NEWHC","M02S"]},
                 "EYEVUE":{"namePrefixes":["E900"]}}}""",
        )
        assertEquals("abc", catalog?.version)
        GlassesNameHints.update(catalog!!)
        assertTrue(GlassesNameHints.matches(DeviceClass.HEY_CYAN, "NEWHC-1"))
        assertEquals(DeviceClass.EYEVUE, GlassesNameHints.hintedFamily("E900-301E"))
        // The built-in EyeVue prefixes survive a server update that lists only some of them.
        assertEquals(DeviceClass.EYEVUE, GlassesNameHints.hintedFamily("S3CY02"))
        // A non-catalogue body leaves the hints unchanged.
        assertNull(GlassesCatalog.parse("not json"))
        assertNull(GlassesCatalog.parse("""{"families":{}}"""))
    }

    @Test
    fun aNameHintProbesRatherThanWarnsWhenAnotherFamilyIsChosen() {
        // A name hint is weaker than an advert: choosing HeyCyan for an EyeVue-named unit probes (aa12 decides),
        // it does not warn on the name alone.
        assertEquals(ScanCheck(ScanCheckAction.PROBE), PairingScanCheck.decide(DeviceClass.HEY_CYAN, PairingScanCheck.evidence("S3CY02")))
        assertEquals(ScanCheck(ScanCheckAction.PROBE), PairingScanCheck.decide(DeviceClass.EYEVUE, PairingScanCheck.evidence("S3CY02")))
    }
}
