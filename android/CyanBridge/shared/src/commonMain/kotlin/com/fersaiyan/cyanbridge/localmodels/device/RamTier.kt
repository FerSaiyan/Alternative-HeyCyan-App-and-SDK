package com.fersaiyan.cyanbridge.localmodels.device

/**
 * The phone's RAM as advertised (4, 6, 8, 12 GB ...). Every RAM comparison in the app uses this: the GPU default
 * (LocalBackendDefaults), the catalog's minRamGb, the onboarding model choices, model residency and the "x GB RAM"
 * the app shows.
 *
 * Phones report less than they advertise (Device Run, /proc/meminfo MemTotal in GiB): 4 GB -> 3.75-3.9,
 * 6 GB -> 5.3-5.85, 8 GB -> 7.2-7.74, 12 GB (Fold6) -> 10.9. Android 14+ also reports the advertised size itself
 * (ActivityManager.MemoryInfo.advertisedMem), which the Android side passes as [advertisedBytes].
 */
object RamTier {
    /** The sizes phones are sold with. */
    val STANDARD_GB = doubleArrayOf(1.0, 2.0, 3.0, 4.0, 6.0, 8.0, 12.0, 16.0, 18.0, 24.0, 32.0, 48.0, 64.0)

    /**
     * How far above a tier a reported size may be and still be that tier: sizes are read as decimal GB, so a phone
     * whose RAM is a whole number of GiB reads up to 1024^3 / 10^9 = 1.074 times its tier (6 GiB = 6.44 GB stays 6).
     */
    const val ABOVE_TIER_TOLERANCE = 1.08

    private const val DECIMAL_GB = 1_000_000_000.0

    /**
     * Rounds [reportedGb] UP to the next standard tier (7.2 -> 8, 10.9 -> 12, 5.3 -> 6), never past a tier it
     * already reaches (6.0 -> 6, not 8). 0 for an unknown size.
     */
    fun fromReportedGb(reportedGb: Double): Double {
        if (reportedGb <= 0.0) return 0.0
        return STANDARD_GB.firstOrNull { tier -> reportedGb <= tier * ABOVE_TIER_TOLERANCE } ?: STANDARD_GB.last()
    }

    /**
     * The usable size is at least this share of a believable advertised size (kernel carve-outs take ~10 %:
     * Fold6 0.91, edge 30 0.90, moto g05 0.97). The Galaxy A35 (SM-A356U1, a 6 GB phone) advertises 8 GiB with
     * 5.3 GiB usable (0.66; Samsung counts its "RAM Plus" swap), so a lower share is not used.
     */
    const val MIN_USABLE_SHARE_OF_ADVERTISED = 0.8

    /**
     * The tier from the advertised size when the platform knows it ([advertisedBytes] > 0) and the usable size
     * [totalBytes] agrees with it, else from [totalBytes].
     */
    fun fromBytes(totalBytes: Long, advertisedBytes: Long = 0L): Double = when {
        advertisedBytes > 0L && (totalBytes <= 0L || totalBytes >= advertisedBytes * MIN_USABLE_SHARE_OF_ADVERTISED) ->
            fromReportedGb(advertisedBytes / DECIMAL_GB)
        totalBytes > 0L -> fromReportedGb(totalBytes / DECIMAL_GB)
        else -> 0.0
    }
}
