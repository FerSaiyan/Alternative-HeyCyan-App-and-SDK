package com.fersaiyan.cyanbridge.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the rate popup shows before a Play Store update (owner 2026-12-11, Google Play policy). */
class RatePromptTest {
    private val day = 24L * 60 * 60 * 1000
    private val now = 1_800_000_000_000L

    private fun ask(fromPlay: Boolean = true, reviewed: Boolean = false, snoozedAt: Long = 0L, snoozedVersion: String = "", update: String = "2.7.0") =
        RatePrompt.shouldAsk(fromPlay, reviewed, snoozedAt, snoozedVersion, update, now)

    @Test
    fun onlyPlayInstallsThatHaveNotSeenGooglesCard() {
        assertTrue(ask())
        // Sideloaded / GitHub builds: Google's card cannot show, the store opens directly.
        assertFalse(ask(fromPlay = false))
        // Google's card was launched once: never again.
        assertFalse(ask(reviewed = true))
    }

    @Test
    fun remindMeLaterWaitsForALaterUpdateAndTwoWeeks() {
        assertFalse(ask(snoozedAt = now - 30 * day, snoozedVersion = "2.7.0"))
        assertFalse(ask(snoozedAt = now - 13 * day, snoozedVersion = "2.6.0"))
        assertTrue(ask(snoozedAt = now - 14 * day, snoozedVersion = "2.6.0"))
    }
}
