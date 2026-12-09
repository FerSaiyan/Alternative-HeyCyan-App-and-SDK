package com.fersaiyan.cyanbridge.shared.platform

/**
 * Platform hooks behind the shared Settings screen. The iOS host installs them;
 * Android keeps its own Settings screen (SettingsDestination) and leaves them unset.
 */
interface SharedSettingsPlatform {
    fun openAppLanguageSettings()

    /** Label of the chosen app language, shown on the Settings language card. */
    fun appLanguageLabel(): String

    /** Opens the provider configuration behind the "Local" AI option. */
    fun openLocalModels()
    fun exportLocalData()
    fun importLocalData()
    fun importChatGptData()
    fun importClaudeData()
    fun clearLocalData()
    fun sendDebugLogs()
    fun stopMeetingCapture()

    /** True when a vault passphrase is stored. */
    fun vaultHasPassphrase(): Boolean

    /** Prompts for a new passphrase; returns true when one was saved. */
    suspend fun setVaultPassphrase(): Boolean
    suspend fun clearVaultPassphrase(): Boolean

    /** Prompts for the passphrase when one is set; returns true when unlocked. */
    suspend fun unlockVault(): Boolean

    /** Whether this host offers Gemini Live (both hosts do; a host without it leaves this false). */
    val geminiLiveAvailable: Boolean get() = true

    /** Live's third image choice is a photo every 30 s instead of video (iOS: no glasses video stream). */
    val geminiLivePeriodicPhotos: Boolean get() = false

    /** The voice shortcuts listed in Settings (iOS); null hides the section. */
    val voiceShortcuts: com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutBook? get() = null

    /** Settings ▸ "Keep AI ready while glasses are connected" (iOS: IosModelResidency); false hides the switch. */
    val keepAiReadyAvailable: Boolean get() = false

    /** The switch's state (default on, AssistantPrefs.QuestionRouting.keepAiReady). */
    fun keepAiReady(): Boolean = true

    fun setKeepAiReady(enabled: Boolean) = Unit
    /** Settings ▸ Glasses controls (the controls guide); hosts without it leave this false. */
    val glassesControlsAvailable: Boolean get() = false

    fun openGlassesControls() = Unit
}

/** The voice model behind "Answer only my voice", as Settings shows it. */
enum class SharedVoiceModelState { INSTALLED, DOWNLOADING, MISSING }

/** Settings ▸ Voice profile, as the platform sees it now. */
data class SharedVoiceProfileState(
    val enrolled: Boolean,
    /** Enrollment date, formatted by the platform (medium date). */
    val enrolledOn: String?,
    val modelName: String,
    val model: SharedVoiceModelState,
    val filterEnabled: Boolean,
    /** Size of the speaker model when it can be downloaded now (enrolled, not installed, not downloading). */
    val downloadSize: String?,
)

/**
 * Settings ▸ Voice profile on hosts that use the shared Settings screen (iOS). Android keeps its own
 * SettingsDestination and leaves [SharedSettingsHooks.voiceProfile] unset.
 */
interface SharedVoiceProfileSettings {
    /** Compose state, bumped when the profile, the switch or the model changes, so Settings reloads [state]. */
    val revision: Int

    fun state(): SharedVoiceProfileState

    fun openEnrollment()

    fun setFilterEnabled(enabled: Boolean)

    /** Asks with the given texts, then deletes; true when deleted. */
    suspend fun delete(title: String, message: String, confirm: String, cancel: String): Boolean

    fun downloadModel()
}

object SharedSettingsHooks {
    var platform: SharedSettingsPlatform? = null
    var voiceProfile: SharedVoiceProfileSettings? = null
}
