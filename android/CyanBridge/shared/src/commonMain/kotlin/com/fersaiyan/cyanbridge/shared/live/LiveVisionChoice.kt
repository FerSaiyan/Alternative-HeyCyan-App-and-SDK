package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

/**
 * The "Live images" choice, stored where Android keeps it (AssistantPrefs.GeminiLive.imageDelaySeconds). Port of
 * Android 2.6.0's GeminiLiveVisionPreferences: 2 = a fresh image every time the wearer speaks, 3 = live video. "Only
 * the first image" (0) is no longer offered: an unset key or a stored 0 reads as the glasses' default
 * ([defaultMode]: HeyCyan every turn, everyone else live video) and is not rewritten. Without the glasses' video on
 * iOS, 3 becomes a photo every 30 s ([LiveVisionMode.INTERVAL]).
 */
object LiveVisionChoice {
    /** Retired "only the first image"; kept so older callers compile. It now reads as [defaultMode]. */
    const val ONLY_FIRST = 0
    const val EVERY_TURN = 2
    const val VIDEO = 3

    /** The choices offered (Android delayOptionsSeconds). */
    val OPTIONS = listOf(EVERY_TURN, VIDEO)

    /** Older Android builds stored a delay of 5, 10 or 15 s; they meant "every turn". */
    private val LEGACY_DELAYS = setOf(5, 10, 15)

    /** The mode for a [stored] choice (null: never chosen) with [deviceClass] selected. */
    fun resolve(stored: Int?, deviceClass: DeviceClass): Int = when (stored) {
        null, ONLY_FIRST -> defaultMode(deviceClass)
        in OPTIONS -> stored
        // Migrates 5/10/15 from older builds to "every turn".
        in LEGACY_DELAYS -> EVERY_TURN
        else -> defaultMode(deviceClass)
    }

    /**
     * Until the user picks a mode. HeyCyan: a still on every speech turn (on Android its 1.5 Mbit/s stream crowds out
     * the headset voice). Everyone else: live video (here a photo every 30 s).
     */
    fun defaultMode(deviceClass: DeviceClass): Int = if (deviceClass == DeviceClass.HEY_CYAN) EVERY_TURN else VIDEO

    /** What a value means when stored (Android setImageDelaySeconds): unknown values and the retired 0 become live video. */
    fun normalize(value: Int): Int = when (value) {
        in OPTIONS -> value
        in LEGACY_DELAYS -> EVERY_TURN
        else -> VIDEO
    }

    /**
     * The current mode. [deviceClass]: the selected glasses (iOS: HeyCyan unless told otherwise, the only family whose
     * AI photos Live uses there).
     */
    fun stored(deviceClass: DeviceClass = DeviceClass.HEY_CYAN): Int = resolve(chosen(), deviceClass)

    /**
     * The user picked live video themselves. Only then does Live on the iPhone open the glasses' video: it has to join
     * their Wi-Fi first, and when that fails Live starts up to a minute late. As a mere default, 3 means a photo every
     * 30 s there.
     */
    fun videoPicked(): Boolean = chosen() == VIDEO

    // Only the selectors write this key, so an unset key means the user never chose.
    private fun chosen(): Int? {
        val store = AssistantPrefs.GeminiLive.store()
        val pref = AssistantPrefs.GeminiLive.imageDelaySeconds
        return if (pref.isSet(store)) store[pref] else null
    }

    fun save(value: Int): Int = normalize(value).also { AssistantPrefs.GeminiLive.store()[AssistantPrefs.GeminiLive.imageDelaySeconds] = it }

    fun settings(value: Int): LiveVisionSettings = when (value) {
        EVERY_TURN -> LiveVisionSettings(mode = LiveVisionMode.EVERY_TURN)
        VIDEO -> LiveVisionSettings(mode = LiveVisionMode.INTERVAL)
        else -> settings(normalize(value))
    }
}
