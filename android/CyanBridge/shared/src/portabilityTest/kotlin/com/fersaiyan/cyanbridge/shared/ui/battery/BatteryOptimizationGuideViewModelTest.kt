package com.fersaiyan.cyanbridge.shared.ui.battery

import com.fersaiyan.cyanbridge.shared.platform.createPlatformPreferences
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BatteryOptimizationGuideViewModelTest {
    @Test fun continueWithoutTheExemptionDoesNotBringTheGuideBackRightAway() {
        val store = createPlatformPreferences("battery_guide_test_continue").also { it.clear() }
        assertTrue(BatteryOptimizationGuideViewModel.shouldShow(store) { false })
        BatteryOptimizationGuideViewModel(store) { false }.onContinue()
        // Before 2026-12-08 the guide showed again after setup, on the glasses screen.
        assertFalse(BatteryOptimizationGuideViewModel.shouldShow(store) { false })
    }
}
