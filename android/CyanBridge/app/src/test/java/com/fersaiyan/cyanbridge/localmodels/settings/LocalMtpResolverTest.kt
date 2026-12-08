package com.fersaiyan.cyanbridge.localmodels.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalMtpResolverTest {
    @Test
    fun unsupportedModelNeverEnablesMtp() {
        assertFalse(LocalMtpResolver.resolve(LocalMtpMode.AUTO, supported = false, cachedRecommendation = true))
        assertFalse(LocalMtpResolver.resolve(LocalMtpMode.ON, supported = false, cachedRecommendation = null))
    }

    @Test
    fun automaticEnablesCompatibleModelBeforeBenchmark() {
        assertTrue(LocalMtpResolver.resolve(LocalMtpMode.AUTO, supported = true, cachedRecommendation = null))
    }

    @Test
    fun automaticUsesCachedBenchmarkRecommendation() {
        assertFalse(LocalMtpResolver.resolve(LocalMtpMode.AUTO, supported = true, cachedRecommendation = false))
        assertTrue(LocalMtpResolver.resolve(LocalMtpMode.AUTO, supported = true, cachedRecommendation = true))
    }

    @Test
    fun explicitModesOverrideBenchmarkRecommendation() {
        assertTrue(LocalMtpResolver.resolve(LocalMtpMode.ON, supported = true, cachedRecommendation = false))
        assertFalse(LocalMtpResolver.resolve(LocalMtpMode.OFF, supported = true, cachedRecommendation = true))
    }

    @Test
    fun mtpIsNeverUsedOnCpu() {
        assertFalse(LocalMtpResolver.resolve(LocalMtpMode.AUTO, supported = true, cachedRecommendation = null, backend = LocalComputeBackend.CPU))
        assertFalse(LocalMtpResolver.resolve(LocalMtpMode.AUTO, supported = true, cachedRecommendation = true, backend = LocalComputeBackend.CPU))
        assertFalse(LocalMtpResolver.resolve(LocalMtpMode.ON, supported = true, cachedRecommendation = null, backend = LocalComputeBackend.CPU))
        assertFalse(LocalMtpResolver.usedOn(LocalComputeBackend.CPU))
    }

    @Test
    fun gpuAndNpuKeepTheSetting() {
        assertTrue(LocalMtpResolver.resolve(LocalMtpMode.AUTO, supported = true, cachedRecommendation = null, backend = LocalComputeBackend.GPU))
        assertTrue(LocalMtpResolver.resolve(LocalMtpMode.ON, supported = true, cachedRecommendation = false, backend = LocalComputeBackend.NPU_EXPERIMENTAL))
        assertFalse(LocalMtpResolver.resolve(LocalMtpMode.OFF, supported = true, cachedRecommendation = true, backend = LocalComputeBackend.GPU))
        // GPU MTP switch (question_routing/gpu_mtp off): AUTO is off on the GPU, NPU unchanged, explicit ON still on.
        assertFalse(LocalMtpResolver.resolve(LocalMtpMode.AUTO, supported = true, cachedRecommendation = true, backend = LocalComputeBackend.GPU, gpuAutoOn = false))
        assertTrue(LocalMtpResolver.resolve(LocalMtpMode.AUTO, supported = true, cachedRecommendation = null, backend = LocalComputeBackend.NPU_EXPERIMENTAL, gpuAutoOn = false))
        assertTrue(LocalMtpResolver.resolve(LocalMtpMode.ON, supported = true, cachedRecommendation = null, backend = LocalComputeBackend.GPU, gpuAutoOn = false))
        assertTrue(LocalMtpResolver.usedOn(LocalComputeBackend.GPU))
        assertTrue(LocalMtpResolver.usedOn(LocalComputeBackend.NPU_EXPERIMENTAL))
    }
}
