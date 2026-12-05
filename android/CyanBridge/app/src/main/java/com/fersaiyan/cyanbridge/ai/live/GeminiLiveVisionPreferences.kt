package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.isSet
import com.fersaiyan.cyanbridge.shared.prefs.set

/** Gemini Live-only visual refresh mode: a still on every speech turn, or live video. */
object GeminiLiveVisionPreferences {
    // The stored value is a mode sentinel: 2 = a new photo on every significant speech turn (no
    // time-based cooldown), 3 = live video: the glasses stream continuously and the newest frame is
    // sent when speech starts. 0 ("only the first image") is no longer offered; a stored 0 reads as
    // the glasses' default mode and is not rewritten.
    val delayOptionsSeconds = listOf(EVERY_TURN, LIVE_VIDEO)
    private val legacyDelaySeconds = listOf(5, 10, 15)

    fun imageDelaySeconds(context: Context): Int {
        val pref = AssistantPrefs.GeminiLive.imageDelaySeconds
        // Only the dashboard selector writes this key, so an unset key means the user never chose.
        val stored = if (pref.isSet(context)) pref[context] else null
        return resolve(stored, DeviceProfileStore.selectedClass(context))
    }

    /** The mode for a [stored] choice (null: never chosen) with [deviceClass] selected. */
    fun resolve(stored: Int?, deviceClass: DeviceClass): Int = when (stored) {
        null, 0 -> defaultMode(deviceClass)
        in delayOptionsSeconds -> stored
        // Migrates 5/10/15 from older builds to the new "every turn" mode.
        in legacyDelaySeconds -> EVERY_TURN
        else -> defaultMode(deviceClass)
    }

    /**
     * Until the user picks a mode. HeyCyan: a still on every speech turn, because its 1.5 Mbit/s
     * stream crowds out the headset (SCO) voice beyond about a metre. Everyone else: live video.
     */
    fun defaultMode(deviceClass: DeviceClass): Int =
        if (deviceClass == DeviceClass.HEY_CYAN) EVERY_TURN else LIVE_VIDEO

    fun setImageDelaySeconds(context: Context, seconds: Int): Int {
        val normalized = when (seconds) {
            in delayOptionsSeconds -> seconds
            in legacyDelaySeconds -> EVERY_TURN
            else -> LIVE_VIDEO
        }
        AssistantPrefs.GeminiLive.imageDelaySeconds[context] = normalized
        return normalized
    }

    /** Live video mode: keep the glasses' stream open and send its newest frame on each speech start. */
    fun liveVideoEnabled(context: Context): Boolean = imageDelaySeconds(context) == LIVE_VIDEO

    fun automaticRefreshIntervalMs(context: Context): Long? =
        if (imageDelaySeconds(context) > 0) 0L else null

    const val EVERY_TURN = 2
    const val LIVE_VIDEO = 3
}
