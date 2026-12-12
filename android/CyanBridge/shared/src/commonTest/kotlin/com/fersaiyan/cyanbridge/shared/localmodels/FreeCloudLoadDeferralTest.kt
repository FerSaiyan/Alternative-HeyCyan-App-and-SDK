package com.fersaiyan.cyanbridge.shared.localmodels

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Owner decisions 2026-12-08: "Use free cloud questions" chosen on the weak-phone screen or with the Settings switch
 * defers the local model's load, until the day's free cloud questions are used up. Every other path keeps today's loading.
 */
class FreeCloudLoadDeferralTest {
    private val popupCloud = FreeCloudLoadDeferral.Inputs(
        choice = WeakPhoneChoice.CLOUD,
        source = WeakPhoneChoiceSource.POPUP,
        limitReachedToday = false,
        readiness = LocalModelReadiness.Ready,
    )

    private data class Case(val name: String, val inputs: FreeCloudLoadDeferral.Inputs, val defers: Boolean)

    private val cases = listOf(
        Case("popup cloud, model ready", popupCloud, true),
        Case("popup cloud, model preparing", popupCloud.copy(readiness = LocalModelReadiness.Preparing), true),
        Case("popup cloud, today's free questions used up", popupCloud.copy(limitReachedToday = true), false),
        Case("never saw the popup", popupCloud.copy(choice = null, source = null), false),
        Case("popup: on-phone AI anyway", popupCloud.copy(choice = WeakPhoneChoice.LOCAL), false),
        Case("Settings switch: cloud", popupCloud.copy(source = WeakPhoneChoiceSource.SETTINGS), true),
        Case("Settings switch: cloud, today's free questions used up", popupCloud.copy(source = WeakPhoneChoiceSource.SETTINGS, limitReachedToday = true), false),
        Case("Settings switch: cloud, Pro user", popupCloud.copy(source = WeakPhoneChoiceSource.SETTINGS, proActive = true), false),
        Case("Settings switch: cloud, remote OpenAI server", popupCloud.copy(source = WeakPhoneChoiceSource.SETTINGS, remoteOpenAiActive = true), false),
        Case("Settings switch: cloud, Tasker provider", popupCloud.copy(source = WeakPhoneChoiceSource.SETTINGS, taskerProvider = true), false),
        Case("Settings switch: cloud, no model selected", popupCloud.copy(source = WeakPhoneChoiceSource.SETTINGS, readiness = LocalModelReadiness.NotSelected), false),
        Case("Settings switch: on-phone AI", popupCloud.copy(choice = WeakPhoneChoice.LOCAL, source = WeakPhoneChoiceSource.SETTINGS), false),
        Case("setup speed warning: cloud (as the popup)", popupCloud.copy(source = WeakPhoneChoiceSource.ONBOARDING), true),
        Case("setup speed warning: on-phone AI", popupCloud.copy(choice = WeakPhoneChoice.LOCAL, source = WeakPhoneChoiceSource.ONBOARDING), false),
        Case("cloud chosen before the source was recorded", popupCloud.copy(source = null), false),
        Case("Pro user who chose cloud on the popup", popupCloud.copy(proActive = true), false),
        Case("remote OpenAI server", popupCloud.copy(remoteOpenAiActive = true), false),
        Case("Tasker provider", popupCloud.copy(taskerProvider = true), false),
        Case("no model selected (no-model free cloud)", popupCloud.copy(readiness = LocalModelReadiness.NotSelected), false),
        Case("model downloading (no-model free cloud)", popupCloud.copy(readiness = LocalModelReadiness.Downloading(40)), false),
        Case("model verifying", popupCloud.copy(readiness = LocalModelReadiness.Verifying), false),
        Case("download failed", popupCloud.copy(readiness = LocalModelReadiness.Failed("x", retryable = true)), false),
        Case("phone unsupported", popupCloud.copy(readiness = LocalModelReadiness.Unsupported), false),
        Case("readiness unknown", popupCloud.copy(readiness = null), false),
    )

    @Test
    fun theCloudChoiceFromThePopupOrSettingsDefers() {
        cases.forEach { c -> assertEquals(c.defers, FreeCloudLoadDeferral.defers(c.inputs), c.name) }
    }

    @Test
    fun deferringNeverChangesWhereQuestionsGo() {
        // The deferral is a subset of the weak-phone free cloud routing: whenever it holds, questions go to free cloud.
        cases.filter { it.defers }.forEach { c ->
            assertTrue(FreeCloudFallback.routes(c.inputs.readiness, c.inputs.choice, c.inputs.limitReachedToday), c.name)
        }
        // The Settings switch routes and defers exactly like the popup.
        val settings = popupCloud.copy(source = WeakPhoneChoiceSource.SETTINGS)
        assertEquals(
            FreeCloudFallback.routes(popupCloud.readiness, popupCloud.choice, false),
            FreeCloudFallback.routes(settings.readiness, settings.choice, false),
        )
        assertEquals(FreeCloudLoadDeferral.defers(popupCloud), FreeCloudLoadDeferral.defers(settings))
    }

    @Test
    fun theDailyLimitSignalWarmsOnlyWhenTheLoadWasDeferred() {
        cases.forEach { c ->
            // The inputs before the signal was stored: warm exactly when the deferral held until then.
            assertEquals(c.defers, FreeCloudLoadDeferral.warmsOnDailyLimit(c.inputs), c.name)
        }
        // After the signal the same phone no longer defers (until the next UTC day).
        assertFalse(FreeCloudLoadDeferral.defers(popupCloud.copy(limitReachedToday = true)))
    }

    @Test
    fun theNextUtcDayDefersAgain() {
        val day1 = "2026-12-08"
        val day2 = "2026-12-09"
        val reachedDay1 = FreeCloudLoadDeferral.limitReachedOn(storedDay = day1, todayUtc = day1)
        val reachedDay2 = FreeCloudLoadDeferral.limitReachedOn(storedDay = day1, todayUtc = day2)
        assertTrue(reachedDay1)
        assertFalse(reachedDay2)
        for (source in WeakPhoneChoiceSource.entries) {
            val chosen = popupCloud.copy(source = source)
            // Limit stored on day 1: no deferral for the rest of day 1.
            assertFalse(FreeCloudLoadDeferral.defers(chosen.copy(limitReachedToday = reachedDay1)), source.key)
            // Day 2 (UTC): the stored day is yesterday's, so the load is deferred again.
            assertTrue(FreeCloudLoadDeferral.defers(chosen.copy(limitReachedToday = reachedDay2)), source.key)
        }
        // Never reached.
        assertFalse(FreeCloudLoadDeferral.limitReachedOn(storedDay = "", todayUtc = day2))
    }

    @Test
    fun sourceKeys() {
        assertEquals(WeakPhoneChoiceSource.POPUP, WeakPhoneChoiceSource.fromKey("popup"))
        assertEquals(WeakPhoneChoiceSource.SETTINGS, WeakPhoneChoiceSource.fromKey("settings"))
        assertEquals(null, WeakPhoneChoiceSource.fromKey(""))
    }
}
