package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

/** Gemini Live-only visual refresh mode. Zero keeps the initial image only. */
object GeminiLiveVisionPreferences {
    // The UI still persists 2 for backward compatibility with the existing dashboard state,
    // but it is now a mode sentinel: 0 = only first image, 2 = every significant speech turn.
    // There is no time-based cooldown in the every-turn mode.
    // 3 = live video: the glasses stream continuously and the newest frame is sent when speech starts.
    // 21..25 = continuous (base 20 avoids the legacy 5/10/15 cadences): the glasses stream and the newest changed frame is sent every
    // (value - CONTINUOUS_BASE) seconds while the session is active, speaking or not.
    // The interval is encoded in the same value so the dashboard keeps a single action/preference.
    val continuousIntervalOptionsSeconds = (MIN_CONTINUOUS_INTERVAL_SECONDS..MAX_CONTINUOUS_INTERVAL_SECONDS).toList()
    val delayOptionsSeconds = listOf(0, 2, LIVE_VIDEO) + continuousIntervalOptionsSeconds.map { continuousValue(it) }
    private val legacyDelaySeconds = listOf(5, 10, 15)

    fun imageDelaySeconds(context: Context): Int {
        val stored = AssistantPrefs.GeminiLive.imageDelaySeconds[context]
        if (stored in delayOptionsSeconds) return stored
        // Migrates 5/10/15 from older builds to the new "every turn" mode.
        if (stored in legacyDelaySeconds) return 2
        return DEFAULT_IMAGE_DELAY_SECONDS
    }

    fun setImageDelaySeconds(context: Context, seconds: Int): Int {
        val normalized = when (seconds) {
            in delayOptionsSeconds -> seconds
            in legacyDelaySeconds -> 2
            else -> DEFAULT_IMAGE_DELAY_SECONDS
        }
        AssistantPrefs.GeminiLive.imageDelaySeconds[context] = normalized
        return normalized
    }

    /** Live video or continuous mode: keep the glasses' stream open for the whole session. */
    fun liveVideoEnabled(context: Context): Boolean = imageDelaySeconds(context).let {
        it == LIVE_VIDEO || isContinuousValue(it)
    }

    /** Continuous mode interval in milliseconds, or null when continuous mode is off. */
    fun continuousIntervalMs(context: Context): Long? =
        continuousIntervalSeconds(imageDelaySeconds(context))?.let { it * 1_000L }

    fun automaticRefreshIntervalMs(context: Context): Long? =
        if (imageDelaySeconds(context) > 0) 0L else null

    fun isContinuousValue(value: Int): Boolean =
        value in continuousValue(MIN_CONTINUOUS_INTERVAL_SECONDS)..continuousValue(MAX_CONTINUOUS_INTERVAL_SECONDS)

    fun continuousValue(intervalSeconds: Int): Int =
        CONTINUOUS_BASE + intervalSeconds.coerceIn(MIN_CONTINUOUS_INTERVAL_SECONDS, MAX_CONTINUOUS_INTERVAL_SECONDS)

    fun continuousIntervalSeconds(value: Int): Int? =
        if (isContinuousValue(value)) value - CONTINUOUS_BASE else null

    private const val DEFAULT_IMAGE_DELAY_SECONDS = 0
    const val LIVE_VIDEO = 3
    const val CONTINUOUS_BASE = 20
    const val MIN_CONTINUOUS_INTERVAL_SECONDS = 1
    const val MAX_CONTINUOUS_INTERVAL_SECONDS = 5
    const val DEFAULT_CONTINUOUS_INTERVAL_SECONDS = 2
}
