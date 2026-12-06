package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

/**
 * The "Live images" choice, stored where Android keeps it (AssistantPrefs.GeminiLive.imageDelaySeconds, Android
 * GeminiLiveVisionPreferences): 0 only the first image (default), 2 a fresh image every time the wearer speaks,
 * 3 live video. iOS cannot open the glasses' video, so 3 becomes a photo every 30 s ([LiveVisionMode.INTERVAL]).
 */
object LiveVisionChoice {
    const val ONLY_FIRST = 0
    const val EVERY_TURN = 2
    const val VIDEO = 3

    /** Older Android builds stored a delay of 5, 10 or 15 s; they meant "every turn". */
    private val LEGACY_DELAYS = setOf(5, 10, 15)

    fun normalize(value: Int): Int = when (value) {
        ONLY_FIRST, EVERY_TURN, VIDEO -> value
        in LEGACY_DELAYS -> EVERY_TURN
        else -> ONLY_FIRST
    }

    fun stored(): Int = normalize(AssistantPrefs.GeminiLive.store()[AssistantPrefs.GeminiLive.imageDelaySeconds])

    fun save(value: Int): Int = normalize(value).also { AssistantPrefs.GeminiLive.store()[AssistantPrefs.GeminiLive.imageDelaySeconds] = it }

    fun settings(value: Int): LiveVisionSettings = when (normalize(value)) {
        EVERY_TURN -> LiveVisionSettings(mode = LiveVisionMode.EVERY_TURN)
        VIDEO -> LiveVisionSettings(mode = LiveVisionMode.INTERVAL)
        else -> LiveVisionSettings(mode = LiveVisionMode.OPENING)
    }
}
