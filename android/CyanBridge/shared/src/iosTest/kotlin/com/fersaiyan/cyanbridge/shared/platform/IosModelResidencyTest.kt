package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.localmodels.residency.ModelResidencyPolicy
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyAction
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyBackend
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyTimeouts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** "Keep AI ready while glasses are connected" on iOS: the shared policy over what iOS can tell (iosResidencyInputs). */
class IosModelResidencyTest {
    private val policy = ModelResidencyPolicy()

    private fun inputs(
        eligible: Boolean = true,
        loaded: Boolean = false,
        connected: Boolean = false,
        background: Boolean = false,
        busy: Boolean = false,
        idleMs: Long = 0L,
        memoryWarning: Boolean = false,
        onGpu: Boolean = false,
        ramGb: Double = 6.0,
        primed: Boolean = false,
        sinceWarmMs: Long = Long.MAX_VALUE,
        sinceQuestionMs: Long = Long.MAX_VALUE,
        loadDeferred: Boolean = false,
    ) = iosResidencyInputs(
        eligible = eligible,
        loaded = loaded,
        glassesConnected = connected,
        inBackground = background,
        busy = busy,
        idleMs = idleMs,
        memoryWarning = memoryWarning,
        onGpu = onGpu,
        ramTierGb = ramGb,
        questionTurnPrimed = primed,
        sinceWarmMs = sinceWarmMs,
        sinceQuestionMs = sinceQuestionMs,
        loadDeferred = loadDeferred,
    )

    @Test
    fun glassesConnectingOrTheAppOpeningLoadsAndPrimesTheModel() {
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.GlassesConnected, inputs()))
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.AppForeground, inputs()))
        // Loaded and primed: nothing to do; loaded by a question without the primed turn: prime it.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.GlassesConnected, inputs(loaded = true, primed = true)))
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.GlassesConnected, inputs(loaded = true, primed = false)))
        // Questions that do not use the on-device model (Pro, a remote server, no model): nothing loads.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.GlassesConnected, inputs(eligible = false)))
    }

    @Test
    fun withGlassesConnectedTheModelStaysAlsoInTheBackground() {
        val connected = inputs(loaded = true, connected = true, background = true, primed = true, idleMs = 60 * 60_000L)
        assertFalse(connected.processCached)
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, connected))
        // A GPU engine below 8 GB stays too while glasses are connected.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, connected.copy(backend = ResidencyBackend.GPU)))
    }

    @Test
    fun withoutGlassesABackgroundAppGivesTheModelBack() {
        // iOS suspends it; holding gigabytes there makes it jetsam's first pick (Android: a cached process).
        val background = inputs(loaded = true, background = true, primed = true)
        assertTrue(background.processCached)
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, background))
        // Never during a glasses question (photo -> recording -> answer leaves gaps without a request).
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, background.copy(sinceQuestionMs = 5_000L)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, background.copy(busy = true)))
    }

    @Test
    fun inFrontWithoutGlassesTheModelIdlesOutAfterFifteenMinutes() {
        val front = inputs(loaded = true, primed = true)
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, front.copy(idleMs = 14 * 60_000L)))
        assertEquals(
            ResidencyAction.Unload,
            policy.decide(ResidencyEvent.Tick, front.copy(idleMs = ResidencyTimeouts.DISCONNECTED_IDLE_UNLOAD_MS)),
        )
    }

    @Test
    fun aMemoryWarningUnloadsUnlessAQuestionRuns() {
        val warned = inputs(loaded = true, connected = true, memoryWarning = true, primed = true)
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, warned))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, warned.copy(sinceQuestionMs = 1_000L)))
        // Warming waits for memory to recover.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.GlassesConnected, inputs(memoryWarning = true)))
    }

    @Test
    fun aLostPrimedTurnIsPrimedAgainWhileGlassesAreConnected() {
        val lost = inputs(loaded = true, connected = true, primed = false, sinceWarmMs = 3 * 60_000L)
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.Tick, lost))
        // Not more often than every two minutes.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, lost.copy(sinceWarmMs = 60_000L)))
    }

    @Test
    fun freeCloudChosenOverTheModelDefersItsLoad() {
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.GlassesConnected, inputs(loadDeferred = true)))
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.FreeCloudLimitReached, inputs()))
    }

    @Test
    fun theIosMappingReportsWhatIosCanTell() {
        val gpu = inputs(loaded = true, onGpu = true, primed = true)
        assertEquals(ResidencyBackend.GPU, gpu.backend)
        assertEquals(ResidencyBackend.CPU, inputs(loaded = true).backend)
        assertEquals(ResidencyBackend.OTHER, inputs(loaded = false, onGpu = true).backend)
        // The runtime cannot release its primed turn on its own.
        assertFalse(gpu.cachesHeld)
        assertTrue(gpu.decisionHeld)
        assertFalse(inputs(loaded = false, primed = true).decisionHeld)
        assertTrue(inputs(memoryWarning = true).memCriticalOrLow)
        assertFalse(inputs(background = true).appVisible)
    }
}
