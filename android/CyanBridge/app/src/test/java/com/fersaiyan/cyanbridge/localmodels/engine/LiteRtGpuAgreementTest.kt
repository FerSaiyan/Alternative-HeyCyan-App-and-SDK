package com.fersaiyan.cyanbridge.localmodels.engine

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class LiteRtGpuAgreementTest {
    private val cpu = listOf(FloatArray(100) { 0.5f + it * 0.01f })

    @Test
    fun closeOutputsAgree() {
        assertNull(LiteRtGpu.outputDisagreement(cpu, listOf(FloatArray(100) { 0.5f + it * 0.01f + 0.001f })))
    }

    @Test
    fun nanOrInfinityFromTheGpuIsRejected() {
        // fp16 overflow on a GPU gives NaN / Inf; NaN made both old comparisons false, so the GPU was kept.
        assertNotNull(LiteRtGpu.outputDisagreement(cpu, listOf(cpu[0].copyOf().also { it[3] = Float.NaN })))
        assertNotNull(LiteRtGpu.outputDisagreement(cpu, listOf(cpu[0].copyOf().also { it[7] = Float.POSITIVE_INFINITY })))
    }

    @Test
    fun wrongOutputsDisagree() {
        assertNotNull(LiteRtGpu.outputDisagreement(cpu, listOf(FloatArray(100) { if (it % 2 == 0) 1f else -1f })))
    }
}
