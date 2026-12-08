package com.fersaiyan.cyanbridge.localmodels.readiness

import com.fersaiyan.cyanbridge.localmodels.residency.ModelResidencyPolicy
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyAction
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyEvent
import com.fersaiyan.cyanbridge.localmodels.residency.ResidencyInputs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * moto g05 release check 2026-12-08, bug A: with the app opened on an unprepared model, the residency warm loaded it
 * first, the preparation then deferred and the warm's load recorded the fingerprint, so the speed probe (and the
 * weak-phone screen) never ran. The probe must run exactly once per preparation fingerprint, whatever loaded the model.
 *
 * [Phone] drives the real decisions (PreparationPlan, PreparationActivity, PreparationFingerprint, ModelResidencyPolicy)
 * the way LocalModelReadinessMonitor, ModelDownloadForegroundService.prepareForThisPhone, ModelResidency and
 * LocalChatSessionManager.ensureModelLoaded call them.
 */
class PreparationEntryPathsTest {
    private class Phone(var appVersion: Long = 43, var glassesConnected: Boolean = false, var appVisible: Boolean = false) {
        var now = 1_000L
        val activity = PreparationActivity { now }
        val policy = ModelResidencyPolicy()
        val modelPath = "/data/models/gemma-4-E2B-it.litertlm"
        var stored: String? = null
        var loaded: String? = null
        var primed = false
        var cachesPresent = false
        var probes = 0
        var loads = 0
        val attempted = mutableSetOf<String>()

        fun current() = PreparationFingerprint(appVersion, "0.20.0+patched", "CPU", "AUTO", adrenoWeightCache = false, hybridVision = false)

        fun inputs() = ResidencyInputs(
            eligible = true, loaded = loaded != null, cachesHeld = primed, glassesConnected = glassesConnected,
            processCached = false, busy = false, idleMs = 0, memLow = false, appVisible = appVisible,
            preparing = activity.pending,
        )

        /** LocalChatSessionManager.ensureModelLoaded by anyone: writes the caches, records no fingerprint (bug A). */
        fun load(path: String = modelPath) {
            if (loaded == path) return
            loaded = path
            loads++
            primed = false
            if (path == modelPath) cachesPresent = true
        }

        fun unload() {
            loaded = null
            primed = false
        }

        /** ModelResidency.handle: a Warm loads (no-op when loaded) and primes. */
        fun residency(event: ResidencyEvent): ResidencyAction {
            val action = policy.decide(event, inputs())
            when (action) {
                ResidencyAction.Warm -> {
                    load()
                    primed = true
                }
                ResidencyAction.Unload -> unload()
                else -> Unit
            }
            return action
        }

        /** LocalModelReadinessMonitor.prepareInBackgroundIfNeeded (app open, model unload). */
        fun backgroundPrepare(): Boolean {
            val c = current()
            val key = c.encode()
            val starts = PreparationPlan.startsInBackground(
                serviceIdle = true, loadDeferred = false, loadedModelPath = loaded, modelPath = modelPath,
                stored = stored, current = c, cachesPresent = cachesPresent, alreadyAttempted = key in attempted,
            )
            if (!starts) return false
            attempted += key
            activity.requested()
            return true
        }

        /** ModelDownloadForegroundService.prepareForThisPhone (the download path calls it directly). */
        fun runPreparation(onLoaded: () -> Unit = {}) {
            activity.started()
            var kept = false
            try {
                val start = PreparationPlan.start(loaded, modelPath)
                if (start == PreparationPlan.Start.DEFER) return
                load()
                onLoaded()
                primed = true // CPU + patched runtime: the preparation primes the spoken system turn
                probes++
                stored = current().encode()
                val unload = PreparationPlan.unloadAfter(
                    start = start, onlyOurs = true, loadedModelPath = loaded, modelPath = modelPath,
                    requestRunning = false, residencyKeeps = policy.keepsPreparedModel(inputs()),
                )
                if (unload) unload()
                kept = !unload && loaded == modelPath
            } finally {
                activity.finished()
                if (kept) residency(ResidencyEvent.PreparationFinished)
            }
        }

        /** The app comes to the front: residency's AppForeground and MainActivity's onAppOpened, in either order. */
        fun openApp(warmFirst: Boolean) {
            appVisible = true
            if (warmFirst) {
                residency(ResidencyEvent.AppForeground)
                if (backgroundPrepare()) runPreparation()
            } else {
                val requested = backgroundPrepare()
                residency(ResidencyEvent.AppForeground)
                if (requested) runPreparation()
            }
        }
    }

    @Test fun `fresh download - prepared once, a later warm and app open do not probe again`() {
        val phone = Phone(appVisible = true)
        // The download service prepares right after the download (no background request).
        phone.runPreparation()
        assertEquals(1, phone.probes)
        // The app is in front: the model stays loaded for residency instead of an unload and an 18 s reload.
        assertEquals(phone.modelPath, phone.loaded)
        assertEquals(1, phone.loads)
        phone.openApp(warmFirst = true)
        phone.openApp(warmFirst = false)
        assertEquals(1, phone.probes)
        assertEquals(1, phone.loads)
    }

    @Test fun `app opened before the preparation - residency warm first`() {
        val phone = Phone()
        phone.openApp(warmFirst = true)
        // Before the fix the warm's load recorded the fingerprint and the preparation deferred: no probe.
        assertEquals(1, phone.probes)
        assertEquals(phone.current().encode(), phone.stored)
        assertEquals(phone.modelPath, phone.loaded)
        assertEquals(1, phone.loads)
        phone.openApp(warmFirst = true)
        assertEquals(1, phone.probes)
    }

    @Test fun `app opened before the preparation - preparation requested first, residency waits`() {
        val phone = Phone()
        phone.appVisible = true
        assertTrue(phone.backgroundPrepare())
        // Requested and not yet running: no warm (it would load the model before the preparation).
        assertEquals(ResidencyAction.None, phone.residency(ResidencyEvent.AppForeground))
        assertNull(phone.loaded)
        phone.runPreparation(onLoaded = {
            // While it runs: glasses connecting or a Tick change nothing.
            phone.glassesConnected = true
            assertEquals(ResidencyAction.None, phone.residency(ResidencyEvent.GlassesConnected))
            assertEquals(ResidencyAction.None, phone.residency(ResidencyEvent.Tick))
        })
        assertEquals(1, phone.probes)
        assertEquals(1, phone.loads)
        assertEquals(phone.modelPath, phone.loaded)
        assertFalse(phone.activity.pending)
    }

    @Test fun `a warm does not record the fingerprint`() {
        val phone = Phone(glassesConnected = true)
        assertEquals(ResidencyAction.Warm, phone.residency(ResidencyEvent.GlassesConnected))
        assertEquals(phone.modelPath, phone.loaded)
        assertNull(phone.stored)
        // The next app open still prepares, on the loaded model.
        phone.openApp(warmFirst = true)
        assertEquals(1, phone.probes)
        assertEquals(1, phone.loads)
    }

    @Test fun `app update - the version in the fingerprint changes, probed once again`() {
        val phone = Phone(appVersion = 42, appVisible = true)
        phone.runPreparation()
        assertEquals(1, phone.probes)
        // Update: the process restarts with nothing loaded, the caches are still on disk.
        phone.unload()
        phone.appVersion = 43
        phone.openApp(warmFirst = true)
        assertEquals(2, phone.probes)
        assertEquals(phone.current().encode(), phone.stored)
        phone.openApp(warmFirst = false)
        assertEquals(2, phone.probes)
    }

    @Test fun `app update - the preparation was requested before residency`() {
        val phone = Phone(appVersion = 42)
        phone.runPreparation()
        phone.unload()
        phone.appVersion = 43
        phone.openApp(warmFirst = false)
        assertEquals(2, phone.probes)
        assertEquals(phone.modelPath, phone.loaded)
    }

    @Test fun `imported model - loaded by a question at the press before any preparation`() {
        val phone = Phone(glassesConnected = true)
        phone.load() // the question loads it; questions never wait for the preparation
        assertNull(phone.stored)
        phone.openApp(warmFirst = true)
        assertEquals(1, phone.probes)
        assertEquals(1, phone.loads)
    }

    @Test fun `imported model - another model loaded defers it until that one is unloaded`() {
        val phone = Phone(appVisible = true)
        phone.load("/data/models/qwen.litertlm")
        assertFalse(phone.backgroundPrepare())
        assertEquals(PreparationPlan.Start.DEFER, PreparationPlan.start(phone.loaded, phone.modelPath))
        phone.unload()
        // LocalModelReadinessMonitor.onModelUnloaded
        assertTrue(phone.backgroundPrepare())
        phone.runPreparation()
        assertEquals(1, phone.probes)
    }

    @Test fun `download finished while the app was closed - no glasses, the preparation unloads`() {
        val phone = Phone()
        phone.runPreparation()
        assertEquals(1, phone.probes)
        assertNull(phone.loaded)
        phone.openApp(warmFirst = true)
        assertEquals(1, phone.probes)
        assertEquals(phone.modelPath, phone.loaded)
    }

    @Test fun `download finished while the app was closed - glasses connected keep it loaded`() {
        val phone = Phone(glassesConnected = true)
        phone.runPreparation(onLoaded = {
            assertEquals(ResidencyAction.None, phone.residency(ResidencyEvent.GlassesConnected))
        })
        assertEquals(1, phone.probes)
        assertEquals(phone.modelPath, phone.loaded)
        assertEquals(1, phone.loads)
        phone.openApp(warmFirst = true)
        assertEquals(1, phone.probes)
    }

    @Test fun `a lost preparation request stops blocking residency`() {
        val phone = Phone(appVisible = true)
        assertTrue(phone.backgroundPrepare())
        assertTrue(phone.activity.pending)
        phone.now += PreparationActivity.REQUEST_TIMEOUT_MS
        assertFalse(phone.activity.pending)
        assertEquals(ResidencyAction.Warm, phone.residency(ResidencyEvent.AppForeground))
        // Declined by the service: no wait either.
        phone.activity.requested()
        phone.activity.declined()
        assertFalse(phone.activity.pending)
    }

    @Test fun `the free cloud load deferral still holds back the background preparation`() {
        val phone = Phone()
        assertFalse(
            PreparationPlan.startsInBackground(
                serviceIdle = true, loadDeferred = true, loadedModelPath = null, modelPath = phone.modelPath,
                stored = null, current = phone.current(), cachesPresent = false, alreadyAttempted = false,
            ),
        )
        // Nor does the preparation keep a model whose questions go to free cloud.
        val deferred = phone.inputs().copy(loadDeferred = true, appVisible = true)
        assertFalse(phone.policy.keepsPreparedModel(deferred))
        assertTrue(PreparationPlan.unloadAfter(PreparationPlan.Start.LOAD, true, phone.modelPath, phone.modelPath, false, residencyKeeps = false))
        // A model loaded before the preparation is never unloaded by it.
        assertFalse(PreparationPlan.unloadAfter(PreparationPlan.Start.ON_LOADED_MODEL, true, phone.modelPath, phone.modelPath, false, residencyKeeps = false))
    }
}
