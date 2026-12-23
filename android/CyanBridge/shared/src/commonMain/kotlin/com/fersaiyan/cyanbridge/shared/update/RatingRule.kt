package com.fersaiyan.cyanbridge.shared.update

/** When the store's rating card may be asked for (owner 2026-12-11); the store itself never says whether anyone rated. */
object RatingRule {
    const val SNOOZE_MS = 14L * 24 * 60 * 60 * 1000

    fun shouldAsk(
        /** From the platform's store: its card works only for those installs. */
        installedFromStore: Boolean,
        reviewed: Boolean,
        snoozedAt: Long,
        snoozedVersion: String,
        updateVersion: String,
        now: Long,
    ): Boolean {
        if (!installedFromStore || reviewed) return false
        if (snoozedAt == 0L) return true
        return updateVersion != snoozedVersion && now - snoozedAt >= SNOOZE_MS
    }
}
