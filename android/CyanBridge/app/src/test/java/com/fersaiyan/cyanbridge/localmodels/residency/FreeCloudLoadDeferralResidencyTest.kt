package com.fersaiyan.cyanbridge.localmodels.residency

import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelPreloadPolicy
import com.fersaiyan.cyanbridge.localmodels.residency.ModelResidencyPolicy.Companion.TRIM_BACKGROUND
import com.fersaiyan.cyanbridge.localmodels.residency.ModelResidencyPolicy.Companion.TRIM_RUNNING_LOW
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudLoadDeferral
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadiness
import com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoice
import com.fersaiyan.cyanbridge.shared.localmodels.WeakPhoneChoiceSource
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner decisions 2026-12-08: free cloud questions chosen on the weak-phone screen or with the Settings switch defer
 * every question-only load of
 * the local model (residency warm on connect / foreground / exclusive release, the Tick re-prime, the question-time
 * preload) until the day's free questions are used up; the limit signal warms at once. Every other user: unchanged.
 */
class FreeCloudLoadDeferralResidencyTest {
    private val policy = ModelResidencyPolicy()

    private val popupCloud = FreeCloudLoadDeferral.Inputs(
        choice = WeakPhoneChoice.CLOUD,
        source = WeakPhoneChoiceSource.POPUP,
        limitReachedToday = false,
        readiness = LocalModelReadiness.Ready,
    )

    /** The users the owner listed as "nowhere else", plus the deferring ones and the post-limit state. */
    private val users: List<Pair<String, FreeCloudLoadDeferral.Inputs>> = listOf(
        "popup cloud (defers)" to popupCloud,
        "popup cloud, limit reached today" to popupCloud.copy(limitReachedToday = true),
        "never saw the popup" to popupCloud.copy(choice = null, source = null),
        "popup: on-phone AI anyway" to popupCloud.copy(choice = WeakPhoneChoice.LOCAL),
        "Settings switch: cloud (defers)" to popupCloud.copy(source = WeakPhoneChoiceSource.SETTINGS),
        "Settings switch: cloud, limit reached today" to popupCloud.copy(source = WeakPhoneChoiceSource.SETTINGS, limitReachedToday = true),
        "Settings switch: on-phone AI" to popupCloud.copy(choice = WeakPhoneChoice.LOCAL, source = WeakPhoneChoiceSource.SETTINGS),
        "cloud chosen before the source was recorded" to popupCloud.copy(source = null),
        "Pro user" to popupCloud.copy(proActive = true),
        "no-model free cloud" to popupCloud.copy(readiness = LocalModelReadiness.NotSelected),
        "remote OpenAI" to popupCloud.copy(remoteOpenAiActive = true),
    )

    /** Residency states that exercise warm, re-prime, idle, memory and exclusive-hold rules. */
    private val unloaded = ResidencyInputs(
        eligible = true, loaded = false, cachesHeld = false, glassesConnected = true,
        processCached = false, busy = false, idleMs = 0, memLow = false, appVisible = true,
        backend = ResidencyBackend.OTHER, ramTierGb = 4.0,
    )
    private val loadedCpu = unloaded.copy(loaded = true, cachesHeld = true, backend = ResidencyBackend.CPU)
    private val states: List<Pair<String, ResidencyInputs>> = listOf(
        "unloaded, glasses connected" to unloaded,
        "unloaded, glasses off, app visible" to unloaded.copy(glassesConnected = false),
        "loaded, prompt cache lost" to loadedCpu.copy(decisionCacheHeld = false),
        "loaded and primed" to loadedCpu.copy(decisionCacheHeld = true),
        "loaded, idle past 15 min, connected" to loadedCpu.copy(idleMs = Long.MAX_VALUE),
        "loaded, idle past 15 min, disconnected" to loadedCpu.copy(glassesConnected = false, idleMs = Long.MAX_VALUE),
        "loaded, memory low" to loadedCpu.copy(memLow = true),
        "loaded, cached process" to loadedCpu.copy(processCached = true, appVisible = false),
        "chat/plugin model (not eligible)" to loadedCpu.copy(eligible = false, idleMs = Long.MAX_VALUE),
        "oral-lesion bench holds the memory" to loadedCpu.copy(exclusiveHold = true),
        "in a question" to loadedCpu.copy(sinceQuestionMs = 1_000),
    )
    private val events = listOf(
        ResidencyEvent.GlassesConnected,
        ResidencyEvent.AppForeground,
        ResidencyEvent.ExclusiveReleased,
        ResidencyEvent.GlassesDisconnected,
        ResidencyEvent.AppBackground,
        ResidencyEvent.TrimMemory(TRIM_RUNNING_LOW),
        ResidencyEvent.TrimMemory(TRIM_BACKGROUND),
        ResidencyEvent.Tick,
    )

    @Test fun everyUserExceptTheCloudChoiceKeepsTodaysResidency() {
        for ((user, inputs) in users) {
            val deferred = FreeCloudLoadDeferral.defers(inputs)
            assertEquals(user, user.endsWith("(defers)"), deferred)
            if (deferred) continue
            for ((state, s) in states) for (e in events) {
                // Today's decision = the same inputs without the new field.
                assertEquals("$user / $state / $e", policy.decide(e, s), policy.decide(e, s.copy(loadDeferred = deferred)))
            }
        }
    }

    @Test fun theCloudChoiceNeverWarmsOrReprimes() {
        for ((state, s) in states) for (e in events) {
            val action = policy.decide(e, s.copy(loadDeferred = true))
            assertTrue("$state / $e -> $action", action != ResidencyAction.Warm)
        }
        // Concretely: glasses connect and app open no longer load; a lost prompt cache is not primed again.
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.GlassesConnected, unloaded))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.GlassesConnected, unloaded.copy(loadDeferred = true)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.AppForeground, unloaded.copy(loadDeferred = true)))
        val lost = loadedCpu.copy(decisionCacheHeld = false)
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.Tick, lost))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, lost.copy(loadDeferred = true)))
    }

    @Test fun aDeferredModelStillLoadedIsUnloadedByTheUsualRules() {
        // Next UTC day: a model loaded after yesterday's limit has no connected-glasses exemption and idles out after
        // 15 min like a plugin's model; memory and the cached-process rules are as before.
        val stale = loadedCpu.copy(loadDeferred = true)
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, stale.copy(idleMs = 60_000)))
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, stale.copy(idleMs = ResidencyTimeouts.DISCONNECTED_IDLE_UNLOAD_MS)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, loadedCpu.copy(idleMs = Long.MAX_VALUE, decisionCacheHeld = true)))
        assertEquals(ResidencyAction.ReleaseCaches, policy.decide(ResidencyEvent.Tick, stale.copy(memLow = true)))
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.TrimMemory(TRIM_BACKGROUND), stale))
        // Never mid-question.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, stale.copy(idleMs = Long.MAX_VALUE, sinceQuestionMs = 1_000)))
    }

    @Test fun choosingCloudUnloadsThePreparationsModel() {
        val loaded = loadedCpu.copy(loadDeferred = true)
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.LoadDeferred, loaded))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.LoadDeferred, loaded.copy(busy = true)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.LoadDeferred, loaded.copy(sinceQuestionMs = 1_000)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.LoadDeferred, unloaded.copy(loadDeferred = true)))
        // Without the deferral (e.g. a Pro user) the event does nothing.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.LoadDeferred, loadedCpu))
    }

    @Test fun theDailyLimitSignalWarmsAtOnce() {
        // The signal is posted only when the load was deferred until it; the inputs then no longer defer.
        val after = FreeCloudLoadDeferral.defers(popupCloud.copy(limitReachedToday = true))
        assertFalse(after)
        assertTrue(FreeCloudLoadDeferral.warmsOnDailyLimit(popupCloud))
        assertTrue(FreeCloudLoadDeferral.warmsOnDailyLimit(popupCloud.copy(source = WeakPhoneChoiceSource.SETTINGS)))
        assertFalse(FreeCloudLoadDeferral.defers(popupCloud.copy(source = WeakPhoneChoiceSource.SETTINGS, limitReachedToday = true)))
        for (glasses in listOf(true, false)) for (visible in listOf(true, false)) {
            val s = unloaded.copy(glassesConnected = glasses, appVisible = visible, loadDeferred = after)
            assertEquals("glasses=$glasses visible=$visible", ResidencyAction.Warm, policy.decide(ResidencyEvent.FreeCloudLimitReached, s))
        }
        // Loaded but not primed: primed. Already primed: nothing. Low memory, busy or not eligible: nothing.
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.FreeCloudLimitReached, loadedCpu.copy(decisionCacheHeld = false)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.FreeCloudLimitReached, loadedCpu.copy(decisionCacheHeld = true)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.FreeCloudLimitReached, unloaded.copy(memLow = true)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.FreeCloudLimitReached, unloaded.copy(busy = true)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.FreeCloudLimitReached, unloaded.copy(eligible = false)))
        // The oral-lesion bench's exclusive hold still wins.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.FreeCloudLimitReached, unloaded.copy(exclusiveHold = true)))
    }

    @Test fun theDayRolloverDefersAgain() {
        val day1 = "2026-12-08"
        val day2 = "2026-12-09"
        for (source in WeakPhoneChoiceSource.entries) theDayRolloverDefersAgain(source, day1, day2)
    }

    private fun theDayRolloverDefersAgain(source: WeakPhoneChoiceSource, day1: String, day2: String) {
        fun inputsOn(today: String) = popupCloud.copy(source = source, limitReachedToday = FreeCloudLoadDeferral.limitReachedOn(day1, today))
        // Day 1 after the limit: connect warms.
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.GlassesConnected, unloaded.copy(loadDeferred = FreeCloudLoadDeferral.defers(inputsOn(day1)))))
        // Day 2: deferred again.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.GlassesConnected, unloaded.copy(loadDeferred = FreeCloudLoadDeferral.defers(inputsOn(day2)))))
    }

    @Test fun questionTimePreloadOnlyStopsForTheCloudChoice() {
        for ((user, inputs) in users) {
            val deferred = FreeCloudLoadDeferral.defers(inputs)
            for (provider in AgentProviderType.entries) for (mode in GlassesAssistantMode.entries) for (remote in listOf(false, true)) for (has in listOf(false, true)) {
                val today = LocalModelPreloadPolicy.shouldPreload(mode, provider, remote, has)
                val now = LocalModelPreloadPolicy.shouldPreload(mode, provider, remote, has, loadDeferred = deferred)
                if (deferred) assertFalse("$user $provider $mode", now) else assertEquals("$user $provider $mode", today, now)
            }
        }
    }
}
