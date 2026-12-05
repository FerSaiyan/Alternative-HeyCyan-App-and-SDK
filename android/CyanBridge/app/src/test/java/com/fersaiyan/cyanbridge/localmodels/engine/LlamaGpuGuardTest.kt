package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.shared.prefs.AgentPrefs
import com.fersaiyan.cyanbridge.shared.prefs.clear
import com.fersaiyan.cyanbridge.shared.prefs.set
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LlamaGpuGuardTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val version get() = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode

    @Before
    fun clear() {
        AgentPrefs.LlamaGpu.clear(context)
    }

    @Test
    fun aStoredGpuSettingAloneDoesNotTurnVulkanOn() {
        assertFalse(LlamaGpuGuard.optedIn(context))
        assertFalse(LlamaGpuGuard.usable(context))
        LlamaGpuGuard.optIn(context)
        assertTrue(LlamaGpuGuard.optedIn(context))
        assertEquals(LlamaGpuGuard.packaged, LlamaGpuGuard.usable(context))
    }

    @Test
    fun aMarkerLeftByADeadProcessBlocksTheGpuUntilTheUserOptsInAgain() {
        LlamaGpuGuard.optIn(context)
        // What a process killed by the GPU driver mid-step leaves behind.
        AgentPrefs.LlamaGpu.inFlightVersion[context] = version
        assertTrue(LlamaGpuGuard.blocked(context))
        assertFalse(LlamaGpuGuard.usable(context))
        assertTrue(LlamaGpuGuard.blocked(context)) // stays blocked on later checks

        LlamaGpuGuard.optIn(context)
        assertFalse(LlamaGpuGuard.blocked(context))
    }

    @Test
    fun aMarkerFromAnOlderAppVersionDoesNotBlock() {
        AgentPrefs.LlamaGpu.inFlightVersion[context] = version - 1
        assertFalse(LlamaGpuGuard.blocked(context))
    }

    @Test
    fun handledFailuresAndTheRunningStepAreNotCrashes() {
        LlamaGpuGuard.optIn(context)
        runCatching { LlamaGpuGuard.attempt(context) { error("vkCreateDevice failed") } }
        assertFalse(LlamaGpuGuard.blocked(context))
        // While a step runs in this process, its own marker is not a crash.
        val duringStep = LlamaGpuGuard.attempt(context) { LlamaGpuGuard.blocked(context) }
        assertFalse(duringStep)
        assertFalse(LlamaGpuGuard.blocked(context))
    }
}
