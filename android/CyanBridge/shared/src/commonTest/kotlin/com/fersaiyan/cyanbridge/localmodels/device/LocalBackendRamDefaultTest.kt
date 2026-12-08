package com.fersaiyan.cyanbridge.localmodels.device

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The CPU/GPU default both platforms use (owner 2026-12-07: CPU below the 8 GB tier). */
class LocalBackendRamDefaultTest {
    @Test
    fun belowEightGigabytesModelsStartOnTheCpu() {
        assertEquals(8.0, LocalBackendRamDefault.GPU_DEFAULT_MIN_RAM_GB)
        assertFalse(LocalBackendRamDefault.gpuByDefault(4.0))
        assertFalse(LocalBackendRamDefault.gpuByDefault(6.0))
        assertTrue(LocalBackendRamDefault.gpuByDefault(8.0))
        assertTrue(LocalBackendRamDefault.gpuByDefault(12.0))
    }

    @Test
    fun anUnknownSizeKeepsTheGpu() {
        assertTrue(LocalBackendRamDefault.gpuByDefault(0.0))
    }

    @Test
    fun iPhoneMemoryReadingsRoundToTheirTier() {
        // NSProcessInfo.physicalMemory, read as decimal GB: iPhone 13 (4 GB), 15 (6 GB), 16 / 16e (8 GB).
        assertFalse(LocalBackendRamDefault.gpuByDefault(RamTier.fromBytes(3_878_000_000L)))
        assertFalse(LocalBackendRamDefault.gpuByDefault(RamTier.fromBytes(6_073_000_000L)))
        assertTrue(LocalBackendRamDefault.gpuByDefault(RamTier.fromBytes(7_971_000_000L)))
    }
}
