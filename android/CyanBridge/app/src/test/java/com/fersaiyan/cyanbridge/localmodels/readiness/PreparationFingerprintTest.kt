package com.fersaiyan.cyanbridge.localmodels.readiness

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend
import com.fersaiyan.cyanbridge.localmodels.settings.LocalGenerationSettings
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.settings.LocalMtpMode
import com.fersaiyan.cyanbridge.localmodels.settings.LocalMtpSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting
import com.fersaiyan.cyanbridge.shared.prefs.set
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The preparation step writes the caches with what question loads use, and is redone when that changes. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class PreparationFingerprintTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val entry = LocalModelCatalogRepository.findById("gemma4-e2b-it-litert")!!
    private val model = InstalledLocalModel(
        id = "gemma4-e2b-it-litert", catalogId = entry.id, displayName = "Gemma 4 E2B", fileName = "gemma-4-E2B-it.litertlm",
        absolutePath = "/data/models/gemma-4-E2B-it.litertlm", sizeBytes = 2_588_147_712L, sha256 = null, quantization = null,
        promptTemplateId = null, sourceUrl = null, licenseTermsNote = null, importedAtMs = 0L,
    )

    @Test fun prepareAndQuestionLoadsUseTheSameInputs() {
        LocalModelSettingsRepository.saveForModel(context, model.id, LocalGenerationSettings.defaultsFor(entry).copy(computeBackend = LocalComputeBackend.GPU, computeBackendExplicit = true))
        // prepareForThisPhone and LocalModelsProvider.prepareSelectedModel both take loadInputs and ensureModelLoaded,
        // which resolves effectiveSettings: the same settings reach the engine.
        val prepare = LocalChatSessionManager.loadInputs(context, model)
        val question = LocalChatSessionManager.loadInputs(context, model)
        assertEquals(prepare, question)
        assertEquals(
            LocalChatSessionManager.effectiveSettings(context, model, prepare.settings),
            LocalChatSessionManager.effectiveSettings(context, model, question.settings),
        )
        assertEquals(LocalModelReadinessMonitor.fingerprint(context, model), LocalModelReadinessMonitor.fingerprint(context, model))
    }

    @Test fun fingerprintChangesWithEveryCacheInput() {
        LocalModelSettingsRepository.saveForModel(context, model.id, LocalGenerationSettings.defaultsFor(entry).copy(computeBackend = LocalComputeBackend.GPU, computeBackendExplicit = true))
        val gpu = LocalModelReadinessMonitor.fingerprint(context, model)
        assertEquals("GPU", gpu.backend)
        // Backend switch.
        LocalModelSettingsRepository.saveForModel(context, model.id, LocalGenerationSettings.defaultsFor(entry).copy(computeBackend = LocalComputeBackend.CPU, computeBackendExplicit = true))
        val cpu = LocalModelReadinessMonitor.fingerprint(context, model)
        assertNotEquals(gpu.encode(), cpu.encode())
        // Hybrid vision only matters on the CPU.
        QuestionRouting.hybridVision[context] = true
        assertNotEquals(cpu.encode(), LocalModelReadinessMonitor.fingerprint(context, model).encode())
        QuestionRouting.hybridVision[context] = false
        // MTP mode and the GPU MTP default.
        LocalModelSettingsRepository.saveForModel(context, model.id, LocalGenerationSettings.defaultsFor(entry).copy(computeBackend = LocalComputeBackend.GPU, computeBackendExplicit = true))
        LocalMtpSettingsRepository.setMode(context, model.id, LocalMtpMode.OFF)
        assertNotEquals(gpu.encode(), LocalModelReadinessMonitor.fingerprint(context, model).encode())
        LocalMtpSettingsRepository.setMode(context, model.id, LocalMtpMode.AUTO)
        // GPU MTP default off since 2026-12-07: turning it on changes the fingerprint.
        QuestionRouting.gpuMtp[context] = true
        assertNotEquals(gpu.encode(), LocalModelReadinessMonitor.fingerprint(context, model).encode())
        QuestionRouting.gpuMtp[context] = false
        assertEquals(gpu, LocalModelReadinessMonitor.fingerprint(context, model))
        // App update / runtime.
        assertNotEquals(gpu.encode(), gpu.copy(appVersion = gpu.appVersion + 1).encode())
        assertNotEquals(gpu.encode(), gpu.copy(runtime = gpu.runtime + "+patched").encode())
        assertNotEquals(gpu.encode(), gpu.copy(adrenoWeightCache = !gpu.adrenoWeightCache).encode())
    }

    @Test fun backgroundPreparationRules() {
        val fp = PreparationFingerprint(42, "0.20.0", "GPU", "AUTO", adrenoWeightCache = false, hybridVision = false)
        // Never prepared, skipped or deferred: prepare.
        assertTrue(PreparationFingerprint.needsPreparation(null, fp, cachesPresent = true))
        // Same inputs and caches there: nothing to do; the cache folder cleared: prepare again.
        assertFalse(PreparationFingerprint.needsPreparation(fp.encode(), fp, cachesPresent = true))
        assertTrue(PreparationFingerprint.needsPreparation(fp.encode(), fp, cachesPresent = false))
        // Something changed (app update here): prepare again.
        assertTrue(PreparationFingerprint.needsPreparation(fp.copy(appVersion = 41).encode(), fp, cachesPresent = true))
        // A failed preparation is not retried until something changes.
        assertFalse(PreparationFingerprint.needsPreparation(PreparationFingerprint.FAILED_PREFIX + fp.encode(), fp, cachesPresent = false))
        assertTrue(PreparationFingerprint.needsPreparation(PreparationFingerprint.FAILED_PREFIX + fp.copy(backend = "CPU").encode(), fp, cachesPresent = false))
    }
}
