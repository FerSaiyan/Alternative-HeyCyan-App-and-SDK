package com.fersaiyan.cyanbridge.localmodels.device

import kotlin.test.Test
import kotlin.test.assertEquals

class RamTierTest {
    private fun tier(gb: Double) = RamTier.fromReportedGb(gb)

    @Test fun deviceRunPhonesMapToTheirAdvertisedSize() {
        // 4 GB phones
        assertEquals(4.0, tier(3.75)); assertEquals(4.0, tier(3.9))
        // 6 GB: A35 5.30 GiB (5.69 GB), others up to 5.85
        assertEquals(6.0, tier(5.3)); assertEquals(6.0, tier(5.69)); assertEquals(6.0, tier(5.85))
        // 8 GB: edge 30 7.21 GiB (7.74 GB)
        assertEquals(8.0, tier(7.2)); assertEquals(8.0, tier(7.57)); assertEquals(8.0, tier(7.74))
        // 12 GB: Fold6 10.86 GiB (11.66 GB)
        assertEquals(12.0, tier(10.9)); assertEquals(12.0, tier(11.66))
    }

    @Test fun neverRoundsAWholeTierUp() {
        assertEquals(6.0, tier(6.0))
        assertEquals(8.0, tier(8.0))
        // whole GiB read as decimal GB
        assertEquals(6.0, tier(6.44)); assertEquals(8.0, tier(8.59)); assertEquals(12.0, tier(12.88)); assertEquals(16.0, tier(17.18))
    }

    @Test fun advertisedSizeWinsAndUnknownIsZero() {
        assertEquals(8.0, RamTier.fromBytes(totalBytes = 7_740_000_000L, advertisedBytes = 8L * 1024 * 1024 * 1024))
        assertEquals(12.0, RamTier.fromBytes(totalBytes = 11_660_000_000L))
        assertEquals(12.0, RamTier.fromBytes(totalBytes = 11_660_000_000L, advertisedBytes = 0L))
        assertEquals(0.0, RamTier.fromBytes(totalBytes = 0L))
        // Device Run: Fold6 12 GiB advertised / 10.86 GiB usable, edge 30 8 / 7.21, moto g05 4 GB / 3.62 GiB.
        val gib = 1024L * 1024 * 1024
        assertEquals(12.0, RamTier.fromBytes((10.86 * gib).toLong(), 12 * gib))
        assertEquals(8.0, RamTier.fromBytes((7.21 * gib).toLong(), 8 * gib))
        assertEquals(4.0, RamTier.fromBytes((3.62 * gib).toLong(), 4_000_000_000L))
        // Galaxy A35 (6 GB) advertises 8 GiB (with Samsung's RAM Plus) but has 5.30 GiB usable: a 6 GB phone.
        assertEquals(6.0, RamTier.fromBytes((5.30 * gib).toLong(), 8 * gib))
        assertEquals(0.0, tier(0.0))
    }
}
