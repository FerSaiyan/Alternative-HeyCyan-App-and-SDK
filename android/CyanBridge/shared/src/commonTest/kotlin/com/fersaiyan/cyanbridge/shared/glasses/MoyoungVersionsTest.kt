package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MoyoungVersionsTest {
    @Test
    fun aLabelIsReadBack() {
        val both = MoyoungVersions("MOY-ABC1-1.0.4", "2.0.7")
        assertEquals("Firmware: MOY-ABC1-1.0.4\nCamera: 2.0.7", both.label)
        assertEquals(both, MoyoungVersions.parse(both.label))

        val firmwareOnly = MoyoungVersions("MOY-ABC1-1.0.4", null)
        assertEquals("Firmware: MOY-ABC1-1.0.4", firmwareOnly.label)
        assertEquals(firmwareOnly, MoyoungVersions.parse(firmwareOnly.label))
    }

    @Test
    fun anEmptyCameraVersionIsNotKnown() {
        // The iOS bridge writes the line also when the camera chip answered nothing.
        assertEquals(MoyoungVersions("1.0.4", null), MoyoungVersions.parse("Firmware: 1.0.4\nCamera: "))
    }

    @Test
    fun nothingWithoutAFirmwareVersion() {
        assertNull(MoyoungVersions.parse(""))
        assertNull(MoyoungVersions.parse("Firmware: \nCamera: 2.0.7"))
        assertNull(MoyoungVersions.of(null, "2.0.7"))
    }
}
