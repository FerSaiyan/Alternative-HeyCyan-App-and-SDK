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
    // the default mode and is not rewritten.
    val delayOptionsSeconds = listOf(EVERY_TURN, LIVE_VIDEO)
    private val legacyDelaySeconds = listOf(5, 10, 15)

    fun imageDelaySeconds(context: Context): Int {
        val pref = AssistantPrefs.GeminiLive.imageDelaySeconds
        // Only the dashboard selector writes this key, so an unset key means the user never chose.
        val stored = if (pref.isSet(context)) pref[context] else null
        // MoYoung glasses lose their microphone while they stream video, so there video has to be picked.
        if (stored != LIVE_VIDEO && DeviceProfileStore.selectedClass(context) == DeviceClass.MOYOUNG_W620) return EVERY_TURN
        return resolve(stored)
    }

    /** The mode for a [stored] choice (null: never chosen, so [DEFAULT_MODE]). */
    fun resolve(stored: Int?): Int = when (stored) {
        null -> DEFAULT_MODE
        in delayOptionsSeconds -> stored
        // Migrates 5/10/15 from older builds to the new "every turn" mode.
        in legacyDelaySeconds -> EVERY_TURN
        else -> DEFAULT_MODE
    }

    fun setImageDelaySeconds(context: Context, seconds: Int): Int {
        val normalized = when (seconds) {
            in delayOptionsSeconds -> seconds
            in legacyDelaySeconds -> EVERY_TURN
            else -> DEFAULT_MODE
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

    /** Until the user picks a mode, for all glasses but MoYoung. Without a video stream they send a photo on each speech turn. */
    private const val DEFAULT_MODE = LIVE_VIDEO
}
