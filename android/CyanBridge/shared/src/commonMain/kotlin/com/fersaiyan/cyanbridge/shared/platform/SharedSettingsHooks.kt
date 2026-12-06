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

    /** Whether this host offers Gemini Live (iOS does not yet). */
    val geminiLiveAvailable: Boolean get() = true

    /** The voice shortcuts listed in Settings (iOS); null hides the section. */
    val voiceShortcuts: com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutBook? get() = null
}

object SharedSettingsHooks {
    var platform: SharedSettingsPlatform? = null
}
