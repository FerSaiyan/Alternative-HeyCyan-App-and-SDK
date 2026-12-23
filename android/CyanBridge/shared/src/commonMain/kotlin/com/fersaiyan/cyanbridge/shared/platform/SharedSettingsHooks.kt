package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticReport

/**
 * Platform hooks behind the shared Settings screen. The iOS host installs them;
 * Android keeps its own Settings screen (SettingsDestination) and leaves them unset.
 */
interface SharedSettingsPlatform {
    /** The app languages offered by Settings ▸ Language, in order (the shared M3 picker lists them). */
    val appLanguages: List<SharedAppLanguage>

    /** Id of the chosen [appLanguages] entry. */
    val selectedAppLanguageId: String

    fun selectAppLanguage(id: String)

    /** Label of the chosen app language, shown on the Settings language card. */
    fun appLanguageLabel(): String

    /** Opens the provider configuration behind the "Local" AI option. */
    fun openLocalModels()

    /**
     * Writes Android's backup ZIP (calling [onStarted] once the work begins) and lets the user save it where they
     * choose; null when the user cancelled. Throws when the backup could not be written.
     */
    suspend fun exportLocalData(onStarted: suspend () -> Unit): SharedBackupCounts?

    /** Lets the user choose a backup file; null when cancelled. */
    suspend fun pickBackupFile(): ByteArray?

    /** Replaces the local data with [backup] (Android semantics: clear everything, then restore). */
    suspend fun importLocalData(backup: ByteArray): SharedBackupCounts
    fun importChatGptData()
    fun importClaudeData()

    /** Android LocalDataClearer: chats, notes, recordings, memory files, vault and privacy settings. */
    suspend fun clearLocalData(): SharedClearResult

    /** The contact email the log report form starts with (the Pro account email), or empty. */
    fun debugReportContactEmail(): String

    /** Builds the support report exactly as it will be sent (shown by Preview). */
    suspend fun buildDebugReport(issueType: String, note: String, contactEmail: String): DiagnosticReport

    /** Posts [report] to the relay's `/logs/submit`; the server's log id. */
    suspend fun sendDebugReport(report: DiagnosticReport): Result<String>

    /** "Email instead": hands the report file to the system share sheet; false when it could not be written. */
    suspend fun emailDebugReport(issueType: String, note: String, contactEmail: String, report: DiagnosticReport): Boolean

    fun stopMeetingCapture()

    /** Settings ▸ Memory Privacy ▸ vault controls (Android VaultLockStateManager). */
    val vault: SharedVaultControl

    /** Deletes local OCR snapshots and their search index artifacts (Android LocalAgentMemoryStore). */
    suspend fun deletePassiveCapture()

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

    /** Settings ▸ Memory ▸ Daily summary (Android opens it from AutoDiary); hosts without it leave this false. */
    val dailySummaryAvailable: Boolean get() = false

    fun openDailySummary() = Unit
}

/** One entry of Settings ▸ Language; [label] is SYSTEM_DEFAULT_LANGUAGE_LABEL for the system language. */
data class SharedAppLanguage(val id: String, val label: String)

/** What Export / Import moved (Android LocalDataBackupManager's result, as its toast reports it). */
data class SharedBackupCounts(
    val threadCount: Int,
    val messageCount: Int,
    val memoryFileCount: Int,
    val recordingFileCount: Int,
    val vaultItemCount: Int,
)

/** Android LocalDataClearer.Result. */
data class SharedClearResult(val deletedFiles: Int, val errors: List<String>)

/**
 * The memory vault's lock (Android VaultLockStateManager + VaultKeyManager): a master key unwrapped with the
 * device or, once a passphrase is set, with the passphrase.
 */
interface SharedVaultControl {
    fun isLocked(): Boolean
    fun requiresPassphrase(): Boolean
    suspend fun lock()

    /** False when a passphrase is required or the device key is unavailable. */
    suspend fun unlockWithDevice(): Boolean
    suspend fun unlockWithPassphrase(passphrase: String): Boolean

    /** Needs the vault unlocked (or unlockable with the device); locks it afterwards. */
    suspend fun setPassphrase(passphrase: String): Boolean
    suspend fun clearPassphrase()

    /** Removes encrypted memory payloads, policy metadata, sync queue state and lock keys; plain files stay. */
    suspend fun reset()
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
