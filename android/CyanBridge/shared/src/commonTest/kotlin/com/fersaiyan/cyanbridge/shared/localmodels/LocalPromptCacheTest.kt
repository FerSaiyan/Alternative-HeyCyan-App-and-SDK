package com.fersaiyan.cyanbridge.shared.localmodels

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class LocalPromptCacheTest {
    private val longSystem = "Decide the route. ".repeat(40)
    private val spoken = PromptCacheRequest(longSystem, hasAudio = true)

    @Test
    fun cpuClonesAndGpuOrNpuKeepASpare() {
        assertEquals(PromptCacheMode.CLONE_ROOT, LocalPromptCache.mode(LocalCacheBackend.CPU, "gemma-4-E2B-it.litertlm", spoken))
        assertEquals(PromptCacheMode.SPARE, LocalPromptCache.mode(LocalCacheBackend.GPU, "gemma-4-E2B-it.litertlm", spoken))
        assertEquals(PromptCacheMode.SPARE, LocalPromptCache.mode(LocalCacheBackend.NPU, "gemma-4-E2B-it_Qualcomm_SM8650.litertlm", spoken))
        // A typed question with the long system turn: the CPU root serves it, no spare on the GPU.
        val typed = spoken.copy(hasAudio = false)
        assertEquals(PromptCacheMode.CLONE_ROOT, LocalPromptCache.mode(LocalCacheBackend.CPU, "gemma.litertlm", typed))
        assertEquals(PromptCacheMode.FRESH, LocalPromptCache.mode(LocalCacheBackend.GPU, "gemma.litertlm", typed))
    }

    @Test
    fun recurrentStateModelsNeverReuseATurn() {
        listOf("Qwen3.5-2B-it.litertlm", "/models/qwen3_5-vl.litertlm", "LFM2-1.2B.litertlm", "lfm2-vl.litertlm").forEach {
            assertTrue(LocalPromptCache.hasRecurrentState(it), it)
            assertEquals(PromptCacheMode.FRESH, LocalPromptCache.mode(LocalCacheBackend.CPU, it, spoken), it)
            assertEquals(PromptCacheMode.FRESH, LocalPromptCache.mode(LocalCacheBackend.GPU, it, spoken), it)
        }
        listOf("gemma-4-E2B-it.litertlm", "Qwen3-4B.litertlm", "qwen2.5-1.5b.litertlm", null).forEach {
            assertFalse(LocalPromptCache.hasRecurrentState(it), it.toString())
        }
    }

    @Test
    fun shortSystemTurnsPhotosAndDecideOnceStayFresh() {
        val short = PromptCacheRequest("You are a helpful assistant.", hasAudio = true)
        assertEquals(PromptCacheMode.FRESH, LocalPromptCache.mode(LocalCacheBackend.CPU, "gemma.litertlm", short))
        val photo = spoken.copy(imageCount = 1)
        assertEquals(PromptCacheMode.FRESH, LocalPromptCache.mode(LocalCacheBackend.CPU, "gemma.litertlm", photo))
        assertEquals(PromptCacheMode.FRESH, LocalPromptCache.mode(LocalCacheBackend.GPU, "gemma.litertlm", photo))
        val decidedPhoto = photo.copy(photoDecided = true)
        assertEquals(PromptCacheMode.CLONE_ROOT, LocalPromptCache.mode(LocalCacheBackend.CPU, "gemma.litertlm", decidedPhoto))
        assertEquals(PromptCacheMode.SPARE, LocalPromptCache.mode(LocalCacheBackend.GPU, "gemma.litertlm", decidedPhoto))
        assertEquals(PromptCacheMode.FRESH, LocalPromptCache.mode(LocalCacheBackend.GPU, "gemma.litertlm", spoken.copy(decideOnce = true)))
        // Off, or a runtime that cannot clone.
        assertEquals(PromptCacheMode.FRESH, LocalPromptCache.mode(LocalCacheBackend.CPU, "gemma.litertlm", spoken, enabled = false))
        assertEquals(PromptCacheMode.FRESH, LocalPromptCache.mode(LocalCacheBackend.CPU, "gemma.litertlm", spoken, cloneAvailable = false))
    }

    @Test
    fun theKeyFollowsTheSystemTurnAndSampler() {
        val base = LocalPromptCache.key(longSystem, 40, 0.92, 0.7, -1)
        assertEquals(base, LocalPromptCache.key("  $longSystem\n", 40, 0.92, 0.7, -1))
        assertNotEquals(base, LocalPromptCache.key(longSystem + "x", 40, 0.92, 0.7, -1))
        assertNotEquals(base, LocalPromptCache.key(longSystem, 40, 0.92, 0.2, -1))
        assertNotEquals(base, LocalPromptCache.key(longSystem, 40, 0.92, 0.7, -1, decideOnce = true))
    }
}
