package com.fersaiyan.cyanbridge.shared.devices.firmware

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FirmwareBatteryRuleTest {
    @Test
    fun fiftyPercentForEveryUpdate() {
        assertTrue(FirmwareBatteryRule.allows(50))
        assertTrue(FirmwareBatteryRule.allows(100))
        assertFalse(FirmwareBatteryRule.allows(49))
        assertEquals("Charge the glasses to at least 50% before updating (now 12%).", FirmwareBatteryRule.refusal(12))
        assertNull(FirmwareBatteryRule.check(50))
        assertEquals(FirmwareBatteryRule.refusal(49), FirmwareBatteryRule.check(49))
        assertTrue("did not report" in FirmwareBatteryRule.check(null)!!, "an unknown level refuses too")
    }

    @Test
    fun everyFamilyUsesTheSameMinimum() {
        for (family in CustomizationFamily.entries) {
            assertEquals(FirmwareBatteryRule.MIN_PERCENT, FamilyFirmwareRules.minBatteryPercent(family), family.name)
        }
    }
}
