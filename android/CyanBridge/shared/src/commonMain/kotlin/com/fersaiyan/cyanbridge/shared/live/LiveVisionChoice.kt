package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

/**
 * The "Live images" choice, stored where Android keeps it (AssistantPrefs.GeminiLive.imageDelaySeconds). Port of
 * Android 2.6.0's GeminiLiveVisionPreferences: 2 = a fresh image every time the wearer speaks, 3 = live video. "Only
 * the first image" (0) is no longer offered: an unset key or a stored 0 reads as live video, the default for all
 * glasses, and is not rewritten. Where the iPhone has no video, [photoSettings] says which photos replace it.
 */
object LiveVisionChoice {
    /** Retired "only the first image"; kept so older callers compile. It now reads as [VIDEO]. */
    const val ONLY_FIRST = 0
    const val EVERY_TURN = 2
    const val VIDEO = 3

    /** The choices offered (Android delayOptionsSeconds). */
    val OPTIONS = listOf(EVERY_TURN, VIDEO)

    /** Older Android builds stored a delay of 5, 10 or 15 s; they meant "every turn". */
    private val LEGACY_DELAYS = setOf(5, 10, 15)

    /** The mode for a [stored] choice (null: never chosen, so live video). */
    fun resolve(stored: Int?): Int = when (stored) {
        null -> VIDEO
        in OPTIONS -> stored
        // Migrates 5/10/15 from older builds to "every turn".
        in LEGACY_DELAYS -> EVERY_TURN
        else -> VIDEO
    }

    /** What a value means when stored (Android setImageDelaySeconds): unknown values and the retired 0 become live video. */
    fun normalize(value: Int): Int = when (value) {
        in OPTIONS -> value
        in LEGACY_DELAYS -> EVERY_TURN
        else -> VIDEO
    }

    /** The current mode. */
    fun stored(): Int = resolve(chosen())

    /**
     * Live on the iPhone opens the glasses' video: with HeyCyan and EyeVue by default, with other glasses only when the
     * user picked it. The iPhone has to join their Wi-Fi first, and when that fails Live starts up to a minute late.
     */
    fun opensVideo(deviceClass: DeviceClass): Boolean = opensVideo(chosen(), deviceClass)

    internal fun opensVideo(stored: Int?, deviceClass: DeviceClass): Boolean =
        stored == VIDEO || (resolve(stored) == VIDEO && deviceClass in VIDEO_BY_DEFAULT)

    /** The photos Live takes when it has no video: each speech turn on HeyCyan and EyeVue, as Android; else [settings]. */
    fun photoSettings(deviceClass: DeviceClass): LiveVisionSettings = photoSettings(stored(), deviceClass)

    internal fun photoSettings(mode: Int, deviceClass: DeviceClass): LiveVisionSettings =
        settings(if (deviceClass in VIDEO_BY_DEFAULT) EVERY_TURN else mode)

    private val VIDEO_BY_DEFAULT = setOf(DeviceClass.HEY_CYAN, DeviceClass.EYEVUE)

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
