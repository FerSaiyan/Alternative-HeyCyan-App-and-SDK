package com.fersaiyan.cyanbridge.localmodels.settings

import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.engine.LlamaCppLocalInferenceEngine
import org.junit.Assert.assertEquals
import org.junit.Test

class LocalGenerationSettingsTest {
    @Test
    fun everyProfileStartsWithEditableSpeechFirstPrompt() {
        LocalModelPerformanceProfile.entries.forEach { profile ->
            val settings = LocalGenerationSettings.defaultsFor(entry = null, profile = profile)
            assertEquals(LocalGenerationSettings.DEFAULT_SYSTEM_PROMPT, settings.systemPromptOverride)
        }
    }

    @Test
    fun legacyEightWordDefaultMigratesWithoutReplacingCustomPrompts() {
        assertEquals(
            LocalGenerationSettings.DEFAULT_SYSTEM_PROMPT,
            LocalGenerationSettings.migrateDefaultSystemPrompt(
                LocalGenerationSettings.LEGACY_EIGHT_WORD_SYSTEM_PROMPT,
            ),
        )
        assertEquals("Custom prompt", LocalGenerationSettings.migrateDefaultSystemPrompt("Custom prompt"))
    }

    @Test
    fun npuOnlyCatalogModelsDefaultToTheNpuAndLiteRt() {
        val npu = LocalGenerationSettings.defaultsFor(LocalModelCatalogRepository.findById("gemma4-e2b-it-npu"))
        assertEquals(LocalComputeBackend.NPU_EXPERIMENTAL, npu.computeBackend)
        assertEquals(LocalModelRuntime.LITERT, npu.modelRuntime)
        assertEquals(4096, npu.contextSize)
        val gpu = LocalGenerationSettings.defaultsFor(LocalModelCatalogRepository.findById("gemma4-e2b-it-litert"))
        assertEquals(LocalComputeBackend.GPU, gpu.computeBackend)
    }

    @Test
    fun ggufModelsDefaultToTheCpuWhileTheLlamaBuildHasNoGpuBackend() {
        val gguf = LocalGenerationSettings.defaultsFor(LocalModelCatalogRepository.findById("qwen3.5-0.8b-q4"))
        assertEquals(LocalModelRuntime.LLAMA_CPP, gguf.modelRuntime)
        val expected = if (LlamaCppLocalInferenceEngine.GPU_AVAILABLE) LocalComputeBackend.GPU else LocalComputeBackend.CPU
        assertEquals(expected, gguf.computeBackend)
    }
}
