package com.fersaiyan.cyanbridge.localmodels.residency

import com.fersaiyan.cyanbridge.localmodels.residency.ModelResidencyPolicy.Companion.TRIM_BACKGROUND
import com.fersaiyan.cyanbridge.localmodels.residency.ModelResidencyPolicy.Companion.TRIM_RUNNING_CRITICAL
import com.fersaiyan.cyanbridge.localmodels.residency.ModelResidencyPolicy.Companion.TRIM_RUNNING_LOW
import com.fersaiyan.cyanbridge.localmodels.residency.ModelResidencyPolicy.Companion.TRIM_UI_HIDDEN
import com.fersaiyan.cyanbridge.localmodels.settings.LocalBackendDefaults
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Owner decisions 2026-12-07 (residency on by default, CPU/NPU/GPU rules, idle timeouts). */
class ModelResidencyPolicyTest {
    private val policy = ModelResidencyPolicy()
    private val idle = ResidencyInputs(
        eligible = true, loaded = false, cachesHeld = false, glassesConnected = false,
        processCached = false, busy = false, idleMs = 0, memLow = false, appVisible = true,
        backend = ResidencyBackend.OTHER, ramTierGb = 8.0,
    )
    private val cpu = idle.copy(loaded = true, cachesHeld = true, backend = ResidencyBackend.CPU, ramTierGb = 4.0)
    private val npu = cpu.copy(backend = ResidencyBackend.NPU, ramTierGb = 12.0)
    private val gpu8 = cpu.copy(backend = ResidencyBackend.GPU, ramTierGb = 8.0)
    private val gpu6 = cpu.copy(backend = ResidencyBackend.GPU, ramTierGb = 6.0)
    private val disconnectedLimit = ResidencyTimeouts.DISCONNECTED_IDLE_UNLOAD_MS

    @Test fun timeoutsAreTheOwnerValues() {
        assertNull(ResidencyTimeouts.CONNECTED_IDLE_UNLOAD_MS)
        assertEquals(15 * 60_000L, ResidencyTimeouts.DISCONNECTED_IDLE_UNLOAD_MS)
        assertEquals(8.0, ModelResidencyPolicy.GPU_RESIDENT_MIN_RAM_GB, 0.0)
        assertEquals(LocalBackendDefaults.GPU_DEFAULT_MIN_RAM_GB, ModelResidencyPolicy.GPU_RESIDENT_MIN_RAM_GB, 0.0)
    }

    @Test fun warmsOnConnectOrForegroundWhenUnloaded() {
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.GlassesConnected, idle))
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.GlassesConnected, idle.copy(appVisible = false)))
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.AppForeground, idle))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.GlassesConnected, cpu))
        // Loaded by something else (or caches released): prime it.
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.GlassesConnected, cpu.copy(cachesHeld = false)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.AppForeground, cpu.copy(cachesHeld = false, busy = true)))
        // An explicitly chosen GPU on a 6 GB phone is still warmed on connect.
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.GlassesConnected, gpu6.copy(loaded = false, cachesHeld = false)))
    }

    @Test fun noWarmWhenMemoryIsLowOrNotEligible() {
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.GlassesConnected, idle.copy(memLow = true)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.AppForeground, idle.copy(eligible = false)))
        // Not eligible (questions go elsewhere): never warmed, not even to re-prime on a Tick.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, cpu.copy(eligible = false, glassesConnected = true, decisionCacheHeld = false)))
    }

    @Test fun aModelLoadedByAPluginOrTheChatIsManagedToo() {
        // Questions go elsewhere (e.g. Pro), the chat or a plugin loaded the local model: idle timeout and memory rules apply.
        val plugin = cpu.copy(eligible = false)
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, plugin.copy(idleMs = Long.MAX_VALUE)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, plugin.copy(idleMs = 1_000)))
        // No connected-glasses exemption: the glasses' questions do not use this model.
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, plugin.copy(glassesConnected = true, idleMs = Long.MAX_VALUE)))
        assertEquals(ResidencyAction.ReleaseCaches, policy.decide(ResidencyEvent.Tick, plugin.copy(memLow = true)))
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.TrimMemory(TRIM_BACKGROUND), plugin))
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, plugin.copy(processCached = true)))
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, gpu6.copy(eligible = false, appVisible = false)))
    }

    @Test fun tickRePrimesTheQuestionsCacheAfterAnotherTurnTookIt() {
        val connected = gpu8.copy(glassesConnected = true, appVisible = false, idleMs = 5_000)
        // A plugin turn closed the spare: the decision key is not held although another cache may be.
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.Tick, connected.copy(decisionCacheHeld = false)))
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.Tick, connected.copy(cachesHeld = false, decisionCacheHeld = false)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, connected.copy(decisionCacheHeld = true)))
        // Not while busy, low on memory, or within the retry interval of the last warm.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, connected.copy(decisionCacheHeld = false, busy = true)))
        assertEquals(ResidencyAction.ReleaseCaches, policy.decide(ResidencyEvent.Tick, connected.copy(decisionCacheHeld = false, memLow = true)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, connected.copy(decisionCacheHeld = false, sinceWarmMs = 30_000)))
        // Without glasses the idle rules apply; connect / foreground warm as before.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, connected.copy(glassesConnected = false, appVisible = true, decisionCacheHeld = false)))
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.AppForeground, connected.copy(decisionCacheHeld = false)))
    }

    @Test fun exclusiveHoldUnloadsAndBlocksWarmingUntilReleased() {
        val held = gpu8.copy(glassesConnected = true, exclusiveHold = true)
        for (e in listOf(ResidencyEvent.GlassesConnected, ResidencyEvent.AppForeground, ResidencyEvent.Tick, ResidencyEvent.ExclusiveReleased)) {
            assertEquals("$e", ResidencyAction.Unload, policy.decide(e, held))
            assertEquals("$e", ResidencyAction.None, policy.decide(e, held.copy(loaded = false, cachesHeld = false)))
        }
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, held.copy(busy = true)))
        // Released: warmed again where the usual rules allow (glasses connected or the app visible).
        val after = idle.copy(glassesConnected = true, appVisible = false)
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.ExclusiveReleased, after))
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.ExclusiveReleased, idle))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.ExclusiveReleased, idle.copy(appVisible = false)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.ExclusiveReleased, after.copy(memLow = true)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.ExclusiveReleased, after.copy(eligible = false)))
    }

    @Test fun glassesConnectedHasNoIdleTimeoutOnAnyBackend() {
        for (s in listOf(cpu, npu, gpu8, gpu6)) {
            val connected = s.copy(glassesConnected = true, appVisible = false, idleMs = Long.MAX_VALUE)
            assertEquals("$s", ResidencyAction.None, policy.decide(ResidencyEvent.Tick, connected))
            // Memory pressure still frees memory: caches first, then the engine.
            assertEquals(ResidencyAction.ReleaseCaches, policy.decide(ResidencyEvent.Tick, connected.copy(memLow = true)))
            assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, connected.copy(memLow = true, cachesHeld = false)))
        }
    }

    @Test fun disconnectedIdleTimeoutForAllBackendsButNotWhileARequestRuns() {
        for (s in listOf(cpu, npu, gpu8, gpu6)) {
            assertEquals("$s", ResidencyAction.None, policy.decide(ResidencyEvent.Tick, s.copy(idleMs = disconnectedLimit - 1)))
            assertEquals("$s", ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, s.copy(idleMs = disconnectedLimit)))
            assertEquals("$s", ResidencyAction.None, policy.decide(ResidencyEvent.Tick, s.copy(idleMs = Long.MAX_VALUE, busy = true)))
        }
    }

    @Test fun gpuStaysResidentFromEightGigabytesOrWhileVisible() {
        val hidden = { s: ResidencyInputs -> s.copy(appVisible = false, idleMs = 60_000) }
        // From the 8 GB tier (and CPU/NPU anywhere): the idle timeout applies in the background too.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, hidden(gpu8)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, hidden(gpu8.copy(ramTierGb = 12.0))))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, hidden(cpu)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, hidden(npu.copy(ramTierGb = 6.0))))
        // Below it: only while the app is visible, unless glasses are connected (then only memory pressure).
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, hidden(gpu6)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, gpu6.copy(idleMs = 60_000)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, hidden(gpu6).copy(glassesConnected = true)))
        // Unknown RAM (0) does not count as below the tier.
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, hidden(gpu6.copy(ramTierGb = 0.0))))
    }

    @Test fun foregroundServicePresentKeepsTheModelAbsentUnloadsIt() {
        // Glasses connected, app in the background: the glasses foreground service keeps the process uncached.
        val withService = cpu.copy(glassesConnected = true, appVisible = false, processCached = false, idleMs = Long.MAX_VALUE)
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, withService))
        // Refused (or the setting is off): the process is cached and gives the model back.
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, withService.copy(processCached = true)))
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.TrimMemory(TRIM_BACKGROUND), withService.copy(processCached = true)))
    }

    @Test fun backgroundTrimUnloadsUnlessARequestRuns() {
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.TrimMemory(TRIM_BACKGROUND), cpu.copy(glassesConnected = true)))
        assertEquals(ResidencyAction.ReleaseCaches, policy.decide(ResidencyEvent.TrimMemory(TRIM_BACKGROUND), cpu.copy(busy = true)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.TrimMemory(TRIM_UI_HIDDEN), cpu))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.TrimMemory(TRIM_BACKGROUND), idle))
    }

    @Test fun runningLevelsReleaseCachesFirst() {
        assertEquals(ResidencyAction.ReleaseCaches, policy.decide(ResidencyEvent.TrimMemory(TRIM_RUNNING_LOW), cpu))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.TrimMemory(TRIM_RUNNING_LOW), cpu.copy(cachesHeld = false)))
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.TrimMemory(TRIM_RUNNING_CRITICAL), cpu))
        assertEquals(ResidencyAction.ReleaseCaches, policy.decide(ResidencyEvent.TrimMemory(TRIM_RUNNING_CRITICAL), cpu.copy(glassesConnected = true)))
    }

    @Test fun hybridVisionGoesFirstAndOnItsOwnIdleTimeout() {
        val hybrid = cpu.copy(visionReleasable = true, visionIdleMs = 0)
        assertEquals(15 * 60_000L, ResidencyTimeouts.VISION_IDLE_RELEASE_MS)
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, hybrid.copy(glassesConnected = true)))
        // Its own idle timeout, with glasses connected too (the CPU text model stays).
        val visionIdle = hybrid.copy(visionIdleMs = ResidencyTimeouts.VISION_IDLE_RELEASE_MS)
        assertEquals(ResidencyAction.ReleaseVision, policy.decide(ResidencyEvent.Tick, visionIdle.copy(glassesConnected = true)))
        // Memory pressure: vision first, then caches, then the engine.
        assertEquals(ResidencyAction.ReleaseVision, policy.decide(ResidencyEvent.Tick, hybrid.copy(memLow = true)))
        assertEquals(ResidencyAction.ReleaseVision, policy.decide(ResidencyEvent.TrimMemory(TRIM_RUNNING_LOW), hybrid))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, hybrid.copy(memLow = true, busy = true)))
        // A runtime that cannot release vision alone (stock LiteRT-LM 0.20): unchanged rules.
        assertEquals(ResidencyAction.ReleaseCaches, policy.decide(ResidencyEvent.Tick, visionIdle.copy(visionReleasable = false, memLow = true)))
    }

    @Test fun lowMemoryTickReleasesCachesThenUnloads() {
        assertEquals(ResidencyAction.ReleaseCaches, policy.decide(ResidencyEvent.Tick, cpu.copy(memLow = true)))
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, cpu.copy(memLow = true, cachesHeld = false)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, cpu.copy(memLow = true, busy = true)))
    }

    @Test fun nothingIsReleasedOrUnloadedDuringAGlassesQuestion() {
        val grace = ResidencyTimeouts.QUESTION_GRACE_MS
        assertEquals(60_000L, grace)
        // Device Run a35_5 (2026-12-07): full GPU on the A35, no glasses link, app not visible; a Tick between the photo
        // prefill and the answer (no request running) unloaded the engine and the question got no answer.
        val a35Gpu = gpu6.copy(cachesHeld = false, appVisible = false, idleMs = 10, visionReleasable = true)
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, a35Gpu))
        val asking = a35Gpu.copy(sinceQuestionMs = 1_000)
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, asking))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, a35Gpu.copy(questionPartHeld = true)))
        // Also under memory pressure and on trims: the question's photo part and its answer come first.
        for (s in listOf(asking, a35Gpu.copy(questionPartHeld = true, sinceQuestionMs = Long.MAX_VALUE))) {
            assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, s.copy(memLow = true, memCritical = true)))
            for (level in listOf(TRIM_RUNNING_LOW, TRIM_RUNNING_CRITICAL, TRIM_BACKGROUND)) {
                assertEquals("$level", ResidencyAction.None, policy.decide(ResidencyEvent.TrimMemory(level), s.copy(cachesHeld = true)))
            }
        }
        // Once the grace is over, the usual rules again.
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, a35Gpu.copy(sinceQuestionMs = grace)))
        // Warming (connect / foreground) is not affected.
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.GlassesConnected, idle.copy(sinceQuestionMs = 0)))
    }

    @Test fun nearLowMemoryReleasesPartsAndUnloadsOnlyWhenTheSystemIsLow() {
        val connected = gpu6.copy(glassesConnected = true, appVisible = false, idleMs = Long.MAX_VALUE)
        // Near the system's threshold (threshold + margin): vision, then caches, then nothing more.
        val near = connected.copy(memLow = true, memCritical = false)
        assertEquals(ResidencyAction.ReleaseVision, policy.decide(ResidencyEvent.Tick, near.copy(visionReleasable = true)))
        assertEquals(ResidencyAction.ReleaseCaches, policy.decide(ResidencyEvent.Tick, near))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.Tick, near.copy(cachesHeld = false)))
        // Below it (ActivityManager lowMemory): the engine goes.
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, near.copy(cachesHeld = false, memCritical = true)))
        // Unknown level (null): as before, memLow unloads after the caches.
        assertEquals(ResidencyAction.Unload, policy.decide(ResidencyEvent.Tick, near.copy(cachesHeld = false, memCritical = null)))
        // Warming waits only for the system's low level.
        val unloaded = idle.copy(glassesConnected = true)
        assertEquals(ResidencyAction.Warm, policy.decide(ResidencyEvent.GlassesConnected, unloaded.copy(memLow = true, memCritical = false)))
        assertEquals(ResidencyAction.None, policy.decide(ResidencyEvent.GlassesConnected, unloaded.copy(memLow = true, memCritical = true)))
    }
}
