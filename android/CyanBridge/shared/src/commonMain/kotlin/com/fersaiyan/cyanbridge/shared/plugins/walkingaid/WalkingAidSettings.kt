package com.fersaiyan.cyanbridge.shared.plugins.walkingaid

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs.WalkingAid
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set

/** Independent of the camera source: the same frames can drive alerts or scene exploration. */
enum class WalkingAidMode {
    WALKING, EXPLORE;
}

enum class WalkingAidVideoMode {
    PERIODIC_PHOTOS, HEYCYAN_VIDEO, EYEVUE_VIDEO, META_VIDEO, MENTRA_VIDEO, TUNEBUDS_VIDEO, MOYOUNG_VIDEO;

    fun supports(device: DeviceClass, sdk: Int): Boolean = when (this) {
        PERIODIC_PHOTOS -> true
        HEYCYAN_VIDEO -> device == DeviceClass.HEY_CYAN
        EYEVUE_VIDEO -> device == DeviceClass.EYEVUE && sdk >= 29
        META_VIDEO -> device == DeviceClass.META_RAYBAN
        // The phone joins the glasses' hotspot with a WifiNetworkSpecifier (Android 10+).
        MENTRA_VIDEO -> device == DeviceClass.MENTRA_LIVE && sdk >= 29
        // The glasses join the phone's local-only hotspot (Android 8+).
        TUNEBUDS_VIDEO -> device == DeviceClass.TUNEBUDS && sdk >= 26
        // The phone joins the glasses' access point, as for Mentra Live.
        MOYOUNG_VIDEO -> device == DeviceClass.MOYOUNG_W620 && sdk >= 29
    }

    /** Live video over the glasses' own Wi-Fi, which needs the nearby Wi-Fi devices permission. */
    val overGlassesWifi: Boolean get() = this != PERIODIC_PHOTOS && this != META_VIDEO

    companion object {
        /** The live video of [device] where it has one (someone walking covers 7 m between photos 5 s apart), else photos. */
        fun defaultFor(device: DeviceClass, sdk: Int): WalkingAidVideoMode =
            entries.firstOrNull { it != PERIODIC_PHOTOS && it.supports(device, sdk) } ?: PERIODIC_PHOTOS
    }
}

data class WalkingAidReadinessResult(
    val isReady: Boolean,
    val yoloReady: Boolean,
    val depthReady: Boolean,
    val llmReady: Boolean,
    val requiresProForCloud: Boolean,
    val missingDetails: List<String>,
)

/** The Walking Aid preferences stored in an encoded form: the modes and the translated attention focus. */
object WalkingAidSettings {
    const val MODEL_TYPE_YOLO11 = "yolo11"
    const val MODEL_TYPE_YOLO_WORLD = "yolo_world"
    private const val MAX_FOCUS_CHARS = 500

    /** The source the user chose, or [WalkingAidVideoMode.defaultFor] when none was chosen or it is another glasses' video. */
    fun videoMode(store: PlatformPreferences, device: DeviceClass, sdk: Int): WalkingAidVideoMode =
        WalkingAidVideoMode.entries.firstOrNull { it.name == store[WalkingAid.videoMode] }?.takeIf { it.supports(device, sdk) }
            ?: WalkingAidVideoMode.defaultFor(device, sdk)

    fun mode(store: PlatformPreferences): WalkingAidMode =
        WalkingAidMode.entries.firstOrNull { it.name == store[WalkingAid.mode] } ?: WalkingAidMode.WALKING

    /** The user's own words; older installs kept a comma-separated watch list instead. */
    fun focusDescription(store: PlatformPreferences): String =
        store[WalkingAid.focusDescription] ?: store[WalkingAid.watchlistTerms]

    /** Saves the user's words, dropping a cached translation of different words. */
    fun setFocusDescription(store: PlatformPreferences, description: String) {
        val normalized = description.trim().take(MAX_FOCUS_CHARS)
        val translatedOriginal = store[WalkingAid.focusTranslationOriginal]
        store[WalkingAid.focusDescription] = normalized
        if (translatedOriginal != normalized) {
            WalkingAid.focusTranslationOriginal.remove(store)
            WalkingAid.focusTranslationSource.remove(store)
            WalkingAid.focusTranslationEnglish.remove(store)
        }
    }

    fun cachedFocusTranslation(store: PlatformPreferences, original: String, source: String): String? {
        if (store[WalkingAid.focusTranslationOriginal] != original.trim().take(MAX_FOCUS_CHARS)) return null
        if (!store[WalkingAid.focusTranslationSource].equals(source, ignoreCase = true)) return null
        return store[WalkingAid.focusTranslationEnglish]?.takeIf { it.isNotBlank() }
    }

    fun setCachedFocusTranslation(store: PlatformPreferences, original: String, source: String, english: String) {
        val normalizedOriginal = original.trim().take(MAX_FOCUS_CHARS)
        store[WalkingAid.focusDescription] = normalizedOriginal
        store[WalkingAid.stateModelSource] = source
        store[WalkingAid.focusTranslationOriginal] = normalizedOriginal
        store[WalkingAid.focusTranslationSource] = source
        store[WalkingAid.focusTranslationEnglish] = english.trim()
    }

    /** The English focus the detector rules use: the cached translation, else the user's words. */
    fun modelFocusDescription(store: PlatformPreferences): String {
        val original = focusDescription(store).trim()
        return cachedFocusTranslation(store, original, store[WalkingAid.stateModelSource]) ?: original
    }
}
