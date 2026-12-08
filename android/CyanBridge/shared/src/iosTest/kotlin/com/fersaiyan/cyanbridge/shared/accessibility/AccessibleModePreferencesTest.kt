package com.fersaiyan.cyanbridge.shared.accessibility

import com.fersaiyan.cyanbridge.shared.platform.createPlatformPreferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Accessible mode's setup question on real preferences (NSUserDefaults); moved from commonTest AccessibleModeLogicTest. */
class AccessibleModePreferencesTest {
    private fun prefs(name: String) = createPlatformPreferences("accessible_mode_test_$name").also { it.clear() }

    @Test
    fun setupAsksEveryoneOnceThenOnlyScreenReaderUsers() {
        val fresh = prefs("ask")
        assertTrue(UsagePurposePreferences.shouldAsk(fresh, setupCompleted = false, screenReaderRunning = false))
        assertTrue(UsagePurposePreferences.shouldAsk(fresh, setupCompleted = false, screenReaderRunning = true))
        // Users who finished setup in an older version are not stopped, unless a screen reader is on.
        assertFalse(UsagePurposePreferences.shouldAsk(fresh, setupCompleted = true, screenReaderRunning = false))
        assertTrue(UsagePurposePreferences.shouldAsk(fresh, setupCompleted = true, screenReaderRunning = true))

        UsagePurposePreferences.choose(fresh, UsagePurpose.STANDARD)
        assertFalse(UsagePurposePreferences.shouldAsk(fresh, setupCompleted = false, screenReaderRunning = true))
        assertFalse(UsagePurposePreferences.shouldAsk(fresh, setupCompleted = true, screenReaderRunning = true))
    }

    @Test
    fun eachPurposeSetsVisionAssistance() {
        val expected = mapOf(
            UsagePurpose.BLIND to true,
            UsagePurpose.LOW_VISION to true,
            UsagePurpose.STANDARD to false,
            UsagePurpose.NOT_SAID to false,
        )
        expected.forEach { (purpose, enabled) ->
            val store = prefs("purpose_${purpose.name}")
            UsagePurposePreferences.choose(store, purpose)
            assertEquals(purpose, UsagePurposePreferences.purpose(store))
            assertEquals(enabled, VisionAssistancePreferences.isEnabled(store), purpose.name)
        }
    }

    @Test
    fun initialSelectionNeverChoosesForASightedUser() {
        val store = prefs("initial")
        assertNull(UsagePurposePreferences.initialSelection(store, screenReaderRunning = false))
        assertEquals(UsagePurpose.BLIND, UsagePurposePreferences.initialSelection(store, screenReaderRunning = true))
        UsagePurposePreferences.choose(store, UsagePurpose.LOW_VISION)
        assertEquals(UsagePurpose.LOW_VISION, UsagePurposePreferences.initialSelection(store, screenReaderRunning = true))
        assertNull(UsagePurpose.fromRaw("SOMETHING_ELSE"))
    }
}
