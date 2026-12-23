package com.fersaiyan.cyanbridge.localagent.dailysummary

import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs.DailySummary
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis

object DailySummaryPrefs {
    /**
     * Simple regen rate-limit to avoid accidental hammering of the relay endpoint.
     */
    const val MIN_REGENERATE_INTERVAL_MS: Long = 2 * 60 * 1000L

    fun getLastGeneratedAtMs(date: String): Long =
        DailySummary.lastGeneratedAtMs[date.trim()].get()

    fun setLastGeneratedAtMs(date: String, tsMs: Long) {
        DailySummary.lastGeneratedAtMs[date.trim()].set(tsMs)
        DailySummary.lastCaptureProcessedAtMs[date.trim()].set(tsMs)
    }

    /**
     * Returns the timestamp up to which captures have been processed for this date.
     * Used for incremental summarization - only captures AFTER this timestamp are fed to the model.
     */
    fun getLastCaptureProcessedAtMs(date: String): Long =
        DailySummary.lastCaptureProcessedAtMs[date.trim()].get()

    /**
     * Sets the capture processing watermark for incremental updates.
     * Normally set automatically when summary is generated.
     */
    fun setLastCaptureProcessedAtMs(date: String, tsMs: Long) {
        DailySummary.lastCaptureProcessedAtMs[date.trim()].set(tsMs)
    }

    fun remainingCooldownMs(date: String, nowMs: Long = platformCurrentTimeMillis()): Long {
        val last = getLastGeneratedAtMs(date)
        val elapsed = nowMs - last
        return (MIN_REGENERATE_INTERVAL_MS - elapsed).coerceAtLeast(0L)
    }
}
