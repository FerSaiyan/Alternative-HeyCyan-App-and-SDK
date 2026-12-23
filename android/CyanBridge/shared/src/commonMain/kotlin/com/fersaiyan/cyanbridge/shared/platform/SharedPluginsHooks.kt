package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.plugins.CommunityPluginCardData
import com.fersaiyan.cyanbridge.shared.plugins.RemindMeList
import com.fersaiyan.cyanbridge.shared.plugins.settings.NativePluginHost
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettingsPlatform
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.PluginVoicesUi
import kotlinx.coroutines.flow.StateFlow

/**
 * Native plugin runtime and community catalog for the shared Plugins destination.
 * The iOS host installs it; Android keeps its own Plugins screen (CommunityPluginsDestination).
 */
interface SharedPluginsPlatform {
    /** Native plugin ids this platform can run. */
    val availablePluginIds: Set<String>

    /** Native plugins whose card only says that they are coming: they cannot be switched on here yet. */
    val comingSoonPluginIds: Set<String> get() = emptySet()

    /** The plugins switched on in Plugins (their catalog flag; Android CommunityPluginPrefs.isNativePluginEnabled). */
    val enabledPluginIds: StateFlow<Set<String>>

    fun setPluginEnabled(id: String, enabled: Boolean)
    suspend fun fetchCommunityPlugins(): List<CommunityPluginCardData>
    fun openLink(url: String)
    suspend fun publishPlugin(title: String, author: String, description: String, category: String, link: String): Boolean

    /** The selected glasses, for the cards' camera check (null: nothing selected yet). */
    val selectedGlasses: DeviceClass? get() = null

    /** The settings screens of the native plugins; null when the platform has none. */
    val nativePluginSettings: NativePluginSettingsPlatform? get() = null
}

/** What the shared native plugin settings screens need from the platform (Android: each settings destination). */
interface NativePluginSettingsPlatform : NativePluginHost {
    /** "Keep running until I stop it" was changed: a running session gets or loses its auto-stop. */
    fun setKeepRunning(pluginId: String, keep: Boolean)

    /** The glasses-tab shortcut slot changed: the dashboard card follows it. */
    fun shortcutChanged()

    /** The "Voices" card of a voice plugin (null: not shown). */
    suspend fun voices(pluginId: String): PluginVoicesUi?

    fun summarizeLatestMeeting()

    /** Which transcriber meetings use here (empty: no line). */
    fun meetingTranscriberLabel(): String = ""

    /** Pro is the provider: the translator, captions and meeting screens offer the speech-to-text choice. */
    fun offersProSpeechChoice(): Boolean = false

    /** Parakeet's files are on this device for the app language (meetings with Parakeet chosen run it here). */
    fun meetingParakeetOnDevice(): Boolean = false

    val remindMe: RemindMeList

    /** A reminder's time in the platform's short format. */
    fun formatTime(ms: Long): String

    fun walkingAidSettings(): WalkingAidSettingsPlatform

    fun startWalkingAid()

    fun stopWalkingAid()

    /** Where the user tells Walking Aid which car to look for (iPhone); null: the ride app's notification does. */
    val rideInput: RideInput? get() = null

    /** Visual Diary on hosts that keep its schedule themselves (iPhone); null: the platform has its own screen. */
    val visualDiary: VisualDiaryHost? get() = null
}

/** The ride's car, entered by the user. */
interface RideInput {
    /** False when [text] holds no whole plate: nothing changed then. */
    fun enter(text: String): Boolean
    fun paste(): Boolean
    fun forget()

    /** The car being looked for, with its plate spelled; null when there is none (any more). */
    suspend fun current(): String?
}

/** Visual Diary's settings on a host without Tasker ([com.fersaiyan.cyanbridge.plugins.visualdiary.VisualDiarySchedule]). */
interface VisualDiaryHost {
    /** What it does now, in the app language. */
    val status: StateFlow<String>

    /** The interval or the switch changed. */
    fun settingsChanged()

    fun takeNow()
}

object SharedPluginsHooks {
    var platform: SharedPluginsPlatform? = null

    /** The Plugins tab shows "coming soon" and no plugin runs or is offered by voice (iOS 2.6.1). */
    var comingSoon: Boolean = false
}
