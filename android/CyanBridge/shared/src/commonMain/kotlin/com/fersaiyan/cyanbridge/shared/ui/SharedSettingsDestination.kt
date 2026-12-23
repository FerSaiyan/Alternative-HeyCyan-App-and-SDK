package com.fersaiyan.cyanbridge.shared.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.shared.accessibility.AccessibleMode
import com.fersaiyan.cyanbridge.shared.accessibility.VisionAssistancePreferences
import com.fersaiyan.cyanbridge.shared.assistant.QuestionRoutingSetting
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.platform.SharedBackupCounts
import com.fersaiyan.cyanbridge.shared.platform.SharedRecordingsHooks
import com.fersaiyan.cyanbridge.shared.platform.SharedSettingsHooks
import com.fersaiyan.cyanbridge.shared.platform.SharedVoiceModelState
import com.fersaiyan.cyanbridge.shared.platform.SharedVoiceProfileState
import com.fersaiyan.cyanbridge.shared.platform.createPlatformPreferences
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.settings.LocalizedPromptDefaults
import com.fersaiyan.cyanbridge.shared.settings.MemoryPrivacyMode
import com.fersaiyan.cyanbridge.shared.settings.MemorySourceType
import com.fersaiyan.cyanbridge.shared.settings.QuestionRoutingMode
import com.fersaiyan.cyanbridge.shared.settings.SettingsSection
import com.fersaiyan.cyanbridge.shared.settings.SettingsSectionPrefs
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogAction
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.ui.settings.DebugReportDialogs
import com.fersaiyan.cyanbridge.shared.ui.settings.SettingsScreen
import com.fersaiyan.cyanbridge.shared.ui.settings.SettingsScreenActions
import com.fersaiyan.cyanbridge.shared.ui.settings.SettingsUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

/**
 * Settings for hosts that render the shared destinations (iOS), with Android SettingsDestination's behaviour:
 * sections remembered (all open but Accessibility at first), the meeting-recording banner, the memory vault and
 * data actions with Android's confirmations and notices, and the same Material 3 dialogs.
 */
@Composable
internal fun SharedSettingsDestination(
    onDestinationSelected: (AppDestination) -> Unit,
    onOpenAppearance: () -> Unit,
    onOpenSubscription: () -> Unit,
) {
    var expandedSections by remember { mutableStateOf(SettingsSectionPrefs.load()) }
    var settingsState by remember { mutableStateOf(loadSharedSettings()) }
    val actions = remember(onDestinationSelected, onOpenAppearance, onOpenSubscription) {
        SharedSettingsScreenActions(
            onDestinationSelected = onDestinationSelected,
            onOpenAppearance = onOpenAppearance,
            onOpenSubscription = onOpenSubscription,
            currentState = { settingsState },
            updateState = { next ->
                settingsState = next
                saveSharedSettings(next)
            },
            reload = { settingsState = loadSharedSettings().withMeetingFrom(settingsState) },
        )
    }

    // The meeting recorder's state drives the "Recording in progress" banner and its Stop button (Android: the
    // MeetingCaptureService state broadcast).
    val meeting = SharedRecordingsHooks.provider?.meetingState?.collectAsState()?.value
    LaunchedEffect(meeting) {
        settingsState = settingsState.copy(
            meetingRecording = meeting?.isRecording == true,
            meetingCaptureSource = meeting?.takeIf { it.isRecording }?.captureSource,
        )
    }

    // Settings ▸ Voice profile (iOS): reload whenever the platform reports a change (enrolled, deleted, model ready).
    val voiceProfile = SharedSettingsHooks.voiceProfile
    val voiceRevision = voiceProfile?.revision ?: 0
    val voiceTexts = VoiceProfileTexts(
        none = stringResource(Res.string.settings_voice_profile_status_none),
        enrolled = stringResource(Res.string.settings_voice_profile_status_enrolled),
        ready = stringResource(Res.string.settings_voice_profile_status_model_ready),
        missing = stringResource(Res.string.settings_voice_profile_status_model_missing),
        downloading = stringResource(Res.string.settings_voice_profile_status_model_downloading),
    )
    LaunchedEffect(voiceProfile, voiceRevision, voiceTexts) {
        settingsState = settingsState.withVoiceProfile(voiceProfile?.state(), voiceTexts)
    }

    SettingsScreen(
        state = settingsState,
        expandedSections = expandedSections,
        onToggleSection = { section -> expandedSections = SettingsSectionPrefs.toggle(expandedSections, section) },
        actions = actions,
        showNavigationBar = false,
        voiceShortcuts = SharedSettingsHooks.platform?.voiceShortcuts,
    )
}

private fun SettingsUiState.withMeetingFrom(previous: SettingsUiState) =
    copy(meetingRecording = previous.meetingRecording, meetingCaptureSource = previous.meetingCaptureSource)

@OptIn(ExperimentalResourceApi::class)
internal class SharedSettingsScreenActions(
    private val onDestinationSelected: (AppDestination) -> Unit,
    private val onOpenAppearance: () -> Unit,
    private val onOpenSubscription: () -> Unit,
    private val currentState: () -> SettingsUiState,
    private val updateState: (SettingsUiState) -> Unit,
    private val reload: () -> Unit,
    private val scope: CoroutineScope = MainScope(),
) : SettingsScreenActions {
    private val platform get() = SharedSettingsHooks.platform

    private fun update(transform: (SettingsUiState) -> SettingsUiState) {
        updateState(transform(currentState()))
    }

    private fun toast(text: String, long: Boolean = false) = AppDialogs.toast(text, long)

    override fun onDestinationSelected(destination: AppDestination) = onDestinationSelected.invoke(destination)
    override fun openAppearance() = onOpenAppearance.invoke()
    override fun openSubscription() = onOpenSubscription.invoke()

    /** Android: ExpressiveDialogs.singleChoice "Choose app language"; tapping a language applies it. */
    override fun openAppLanguageSelection() {
        val hooks = platform ?: return
        scope.launch {
            val languages = hooks.appLanguages
            val systemDefault = getString(Res.string.language_system_default)
            val labels = languages.map { if (it.label == SYSTEM_DEFAULT_LANGUAGE_LABEL) systemDefault else it.label }
            val chosen = AppDialogs.singleChoice(
                title = getString(Res.string.i18n_settings_language_title),
                items = labels,
                initialIndex = languages.indexOfFirst { it.id == hooks.selectedAppLanguageId }.coerceAtLeast(0),
            ) ?: return@launch
            hooks.selectAppLanguage(languages[chosen].id)
            reload()
        }
    }

    override fun setDefaultImageQuestion(question: String) = update { it.copy(defaultImageQuestion = question) }
    override fun resetDefaultImageQuestion() = update {
        it.copy(defaultImageQuestion = LocalizedPromptDefaults.imageQuestion(platformLanguageTag()))
    }

    override fun setMemoryMode(mode: MemoryPrivacyMode) {
        if (!currentState().isProSubscribed && mode != MemoryPrivacyMode.PRIVATE_LOCAL) {
            scope.launch { toast(getString(Res.string.i18n_settings_memory_mode_requires_pro)) }
            return
        }
        update { it.copy(memoryMode = mode) }
    }

    override fun setMemorySync(source: MemorySourceType, enabled: Boolean) = update { state ->
        when (source) {
            MemorySourceType.EXPLICIT_USER_FACT -> state.copy(syncExplicit = enabled)
            MemorySourceType.AUTO_DAILY_FACT -> state.copy(syncDaily = enabled)
            MemorySourceType.SCREEN_OCR -> state.copy(syncOcr = enabled)
            MemorySourceType.DERIVED_SUMMARY -> state.copy(syncDerived = enabled)
            else -> state
        }
    }

    override fun deletePassiveCapture() {
        scope.launch {
            val confirmed = AppDialogs.confirm(
                title = getString(Res.string.i18n_settings_delete_ocr_title),
                message = getString(Res.string.i18n_settings_delete_ocr_message),
                confirmLabel = getString(Res.string.action_delete),
                cancelLabel = getString(Res.string.action_cancel),
            )
            if (!confirmed) return@launch
            platform?.deletePassiveCapture()
            toast(getString(Res.string.i18n_settings_delete_ocr_done))
            reload()
        }
    }

    override fun lockVault() {
        val vault = platform?.vault ?: return
        scope.launch {
            vault.lock()
            toast(getString(Res.string.i18n_settings_vault_locked_toast))
            reload()
        }
    }

    override fun unlockVault() {
        val vault = platform?.vault ?: return
        scope.launch {
            if (vault.requiresPassphrase()) {
                val passphrase = askPassphrase(getString(Res.string.settings_unlock_vault)) ?: return@launch
                val unlocked = vault.unlockWithPassphrase(passphrase)
                toast(getString(if (unlocked) Res.string.i18n_settings_vault_unlocked_toast else Res.string.i18n_settings_vault_invalid_passphrase))
            } else {
                val unlocked = vault.unlockWithDevice()
                toast(getString(if (unlocked) Res.string.i18n_settings_vault_unlocked_toast else Res.string.i18n_settings_vault_unlock_failed))
            }
            reload()
        }
    }

    override fun setVaultPassphrase() {
        val vault = platform?.vault ?: return
        scope.launch {
            val passphrase = askPassphrase(getString(Res.string.settings_set_vault_passphrase)) ?: return@launch
            val set = vault.setPassphrase(passphrase)
            toast(
                getString(if (set) Res.string.i18n_settings_vault_passphrase_set else Res.string.i18n_settings_vault_passphrase_set_failed),
                long = true,
            )
            reload()
        }
    }

    override fun clearVaultPassphrase() {
        val vault = platform?.vault ?: return
        scope.launch {
            vault.clearPassphrase()
            toast(getString(Res.string.i18n_settings_vault_passphrase_cleared))
            reload()
        }
    }

    override fun resetVault() {
        val vault = platform?.vault ?: return
        scope.launch {
            val confirmed = AppDialogs.confirm(
                title = getString(Res.string.i18n_settings_vault_reset_title),
                message = getString(Res.string.i18n_settings_vault_reset_message),
                confirmLabel = getString(Res.string.i18n_settings_vault_reset_action),
                cancelLabel = getString(Res.string.action_cancel),
            )
            if (!confirmed) return@launch
            vault.reset()
            toast(getString(Res.string.i18n_settings_vault_reset_done), long = true)
            reload()
        }
    }

    /** Android showPassphraseDialog: a hidden field with Cancel / OK; an empty entry is refused with a notice. */
    private suspend fun askPassphrase(title: String): String? {
        val input = AppDialogs.textInput(
            title = title,
            placeholder = getString(Res.string.i18n_ios_vault_passphrase),
            confirmLabel = getString(Res.string.i18n_ios_app_ok),
            cancelLabel = getString(Res.string.action_cancel),
            secure = true,
        ) ?: return null
        if (input.isBlank()) {
            toast(getString(Res.string.i18n_settings_vault_passphrase_empty))
            return null
        }
        return input
    }

    override fun setTranscriptStorageEnabled(enabled: Boolean) = update { it.copy(transcriptStorageEnabled = enabled) }
    override fun setRedactNamesEnabled(enabled: Boolean) = update { it.copy(redactNamesEnabled = enabled) }
    override fun setIncludeFullTranscriptionEnabled(enabled: Boolean) = update { it.copy(includeFullTranscriptionInExports = enabled) }

    override fun exportLocalData() {
        val hooks = platform ?: return
        scope.launch {
            runCatching { hooks.exportLocalData(onStarted = { toast(getString(Res.string.i18n_settings_exporting)) }) }
                .onSuccess { counts -> counts?.let { toast(it.format(Res.string.i18n_settings_export_complete), long = true) } }
                .onFailure { error -> toast(getString(Res.string.i18n_settings_export_failed, error.message.toString()), long = true) }
        }
    }

    override fun importLocalData() {
        val hooks = platform ?: return
        scope.launch {
            val confirmed = AppDialogs.confirm(
                title = getString(Res.string.i18n_settings_import_title),
                message = getString(Res.string.i18n_settings_import_message),
                confirmLabel = getString(Res.string.i18n_settings_import_action),
                cancelLabel = getString(Res.string.action_cancel),
            )
            if (!confirmed) return@launch
            val backup = hooks.pickBackupFile() ?: return@launch
            toast(getString(Res.string.i18n_settings_importing))
            runCatching { hooks.importLocalData(backup) }
                .onSuccess { counts ->
                    reload()
                    toast(counts.format(Res.string.i18n_settings_import_complete), long = true)
                }
                .onFailure { error -> toast(getString(Res.string.i18n_settings_import_failed, error.message.toString()), long = true) }
        }
    }

    private suspend fun SharedBackupCounts.format(resource: org.jetbrains.compose.resources.StringResource): String =
        getString(resource, threadCount, messageCount, memoryFileCount, recordingFileCount, vaultItemCount)

    override fun importChatGptData() { platform?.importChatGptData() }
    override fun importClaudeData() { platform?.importClaudeData() }

    override fun clearLocalData() {
        val hooks = platform ?: return
        scope.launch {
            val confirmed = AppDialogs.confirm(
                title = getString(Res.string.i18n_settings_clear_title),
                message = getString(Res.string.i18n_settings_clear_message),
                confirmLabel = getString(Res.string.i18n_settings_clear_action),
                cancelLabel = getString(Res.string.action_cancel),
            )
            if (!confirmed) return@launch
            toast(getString(Res.string.i18n_settings_clearing))
            val result = hooks.clearLocalData()
            val message = if (result.errors.isEmpty()) {
                getString(Res.string.i18n_settings_cleared, result.deletedFiles)
            } else {
                getString(Res.string.i18n_settings_cleared_warnings, result.errors.joinToString())
            }
            toast(message, long = true)
            reload()
        }
    }

    override fun sendDebugLogs() {
        val hooks = platform ?: return
        DebugReportDialogs.showVoluntaryReport(hooks, scope)
    }

    override fun stopMeetingCapture() {
        platform?.stopMeetingCapture() ?: SharedRecordingsHooks.provider?.stopMeetingCapture()
    }

    override fun setProviderType(type: AgentProviderType) = update { it.copy(providerType = type) }
    override fun openTaskerIntegrations() = Unit
    override fun openLocalModels() { platform?.openLocalModels() }
    override fun setKeepAiReady(enabled: Boolean) {
        platform?.setKeepAiReady(enabled)
        update { it.copy(keepAiReady = enabled) }
    }
    override fun openGlassesControls() { platform?.openGlassesControls() }
    override fun openDailySummary() { platform?.openDailySummary() }
    override fun setVisionAssistanceEnabled(enabled: Boolean) {
        // Stored apart from the other shared settings so an unrelated save never turns UNSET into DISABLED.
        AccessibleMode.setEnabled(enabled)
        update { it.copy(visionAssistanceEnabled = enabled) }
    }

    // Settings ▸ Question routing (Android SettingsDestination.setQuestionRoutingMode): the key both apps read.
    override fun setQuestionRoutingMode(mode: QuestionRoutingMode) {
        QuestionRoutingSetting.setMode(mode)
        update { it.copy(questionRoutingMode = mode) }
    }

    // Settings ▸ Voice profile: the platform keeps the profile; the screen reloads on its revision.
    override fun openVoiceEnrollment() { SharedSettingsHooks.voiceProfile?.openEnrollment() }
    override fun setAnswerOnlyMyVoice(enabled: Boolean) {
        SharedSettingsHooks.voiceProfile?.setFilterEnabled(enabled)
        update { it.copy(voiceFilterEnabled = enabled) }
    }
    override fun downloadVoiceModel() { SharedSettingsHooks.voiceProfile?.downloadModel() }
    override fun deleteVoiceProfile() {
        val voice = SharedSettingsHooks.voiceProfile ?: return
        scope.launch {
            voice.delete(
                title = getString(Res.string.settings_voice_profile_delete_title),
                message = getString(Res.string.settings_voice_profile_delete_body),
                confirm = getString(Res.string.settings_voice_profile_delete_confirm),
                cancel = getString(Res.string.action_cancel),
            )
        }
    }
}

/** Localized Settings ▸ Voice profile status lines (same texts as Android's voice_profile_status_*). */
private data class VoiceProfileTexts(
    val none: String,
    val enrolled: String,
    val ready: String,
    val missing: String,
    val downloading: String,
)

/** Android SettingsDestination.voiceProfileStatus: "Set up on <date>." plus the model line, or "Not set up.". */
private fun SettingsUiState.withVoiceProfile(voice: SharedVoiceProfileState?, texts: VoiceProfileTexts): SettingsUiState {
    if (voice == null) return copy(voiceProfileAvailable = false)
    val status = if (!voice.enrolled) {
        texts.none
    } else {
        val modelLine = when (voice.model) {
            SharedVoiceModelState.INSTALLED -> texts.ready
            SharedVoiceModelState.DOWNLOADING -> texts.downloading
            SharedVoiceModelState.MISSING -> texts.missing
        }.replace("%1\$s", voice.modelName)
        texts.enrolled.replace("%1\$s", voice.enrolledOn.orEmpty()) + "\n" + modelLine
    }
    return copy(
        voiceProfileAvailable = true,
        voiceProfileEnrolled = voice.enrolled,
        voiceProfileStatus = status,
        voiceFilterEnabled = voice.filterEnabled,
        voiceModelDownloadSize = voice.downloadSize,
    )
}

/**
 * Settings that Android keeps in its own files (memory mode and sync switches in memory_mode_prefs, transcript
 * privacy in privacy_settings) used to be kept by the iOS screen in cyanbridge_shared_settings. They move to
 * Android's files once, so the features that read them and the Android-format backup see the same values.
 */
internal fun migrateSharedSettingsToAndroidFiles(
    shared: PlatformPreferences = AppPrefs.SharedSettings.store(),
    memoryMode: PlatformPreferences = MemoryPrefs.MemoryMode.store(),
    privacy: PlatformPreferences = MemoryPrefs.Privacy.store(),
    vaultLock: PlatformPreferences = MemoryPrefs.VaultLock.store(),
) {
    fun copyBoolean(from: com.fersaiyan.cyanbridge.shared.prefs.Pref<Boolean>, to: com.fersaiyan.cyanbridge.shared.prefs.Pref<Boolean>, target: PlatformPreferences) {
        if (from.isSet(shared) && !to.isSet(target)) to.write(target, from.read(shared))
        from.remove(shared)
    }
    val oldMode = AppPrefs.SharedSettings.memoryMode
    if (oldMode.isSet(shared)) {
        val modePref = MemoryPrefs.MemoryMode.mode
        if (!memoryMode.contains("mode")) modePref.write(memoryMode, MemoryPrivacyMode.fromRaw(oldMode.read(shared)))
        oldMode.remove(shared)
    }
    copyBoolean(AppPrefs.SharedSettings.syncExplicit, MemoryPrefs.MemoryMode.syncExplicit, memoryMode)
    copyBoolean(AppPrefs.SharedSettings.syncDaily, MemoryPrefs.MemoryMode.syncDaily, memoryMode)
    copyBoolean(AppPrefs.SharedSettings.syncOcr, MemoryPrefs.MemoryMode.syncOcr, memoryMode)
    copyBoolean(AppPrefs.SharedSettings.syncDerived, MemoryPrefs.MemoryMode.syncDerived, memoryMode)
    copyBoolean(AppPrefs.SharedSettings.transcriptStorage, MemoryPrefs.Privacy.transcriptStorageEnabled, privacy)
    copyBoolean(AppPrefs.SharedSettings.redactNames, MemoryPrefs.Privacy.redactNamesEnabled, privacy)
    copyBoolean(AppPrefs.SharedSettings.fullTranscriptExports, MemoryPrefs.Privacy.includeFullTranscriptionInExports, privacy)
    // The vault lock moved to memory_vault_lock_state with the real lock (Android VaultLockStateManager).
    copyBoolean(AppPrefs.SharedSettings.vaultLocked, MemoryPrefs.VaultLock.locked, vaultLock)
}

internal fun loadSharedSettings(): SettingsUiState {
    migrateSharedSettingsToAndroidFiles()
    val preferences = createPlatformPreferences(SHARED_SETTINGS_PREFS)
    val vault = SharedSettingsHooks.platform?.vault
    val memoryMode = MemoryPrefs.MemoryMode.store()
    val privacy = MemoryPrefs.Privacy.store()
    return SettingsUiState(
        // The Pro entitlement the host stored (iOS: after account sign-in).
        isProSubscribed = ProPrefs.Subscription.let { pro ->
            val expiresAt = pro.expiresAt.get()
            pro.isSubscribed.get() && (expiresAt <= 0L || expiresAt > platformCurrentTimeMillis())
        },
        proPlan = ProPrefs.Subscription.plan.get(),
        geminiLiveAvailable = SharedSettingsHooks.platform?.geminiLiveAvailable ?: true,
        geminiLivePeriodicPhotos = SharedSettingsHooks.platform?.geminiLivePeriodicPhotos ?: false,
        appLanguageLabel = SharedSettingsHooks.platform?.appLanguageLabel() ?: SettingsUiState().appLanguageLabel,
        providerType = AgentProviderType.entries.firstOrNull { it.name == preferences.getString("provider_type", "") }
            ?: AgentProviderType.LOCAL_AGENT,
        memoryMode = MemoryPrefs.MemoryMode.mode.read(memoryMode),
        syncExplicit = MemoryPrefs.MemoryMode.syncExplicit.read(memoryMode),
        syncDaily = MemoryPrefs.MemoryMode.syncDaily.read(memoryMode),
        syncOcr = MemoryPrefs.MemoryMode.syncOcr.read(memoryMode),
        syncDerived = MemoryPrefs.MemoryMode.syncDerived.read(memoryMode),
        vaultLocked = vault?.isLocked() ?: MemoryPrefs.VaultLock.locked.get(),
        vaultRequiresPassphrase = vault?.requiresPassphrase() ?: MemoryPrefs.VaultKeys.requiresPassphrase.get(),
        transcriptStorageEnabled = MemoryPrefs.Privacy.transcriptStorageEnabled.read(privacy),
        redactNamesEnabled = MemoryPrefs.Privacy.redactNamesEnabled.read(privacy),
        includeFullTranscriptionInExports = MemoryPrefs.Privacy.includeFullTranscriptionInExports.read(privacy),
        defaultImageQuestion = sharedDefaultImageQuestion(),
        visionAssistanceEnabled = VisionAssistancePreferences.isEnabled(VisionAssistancePreferences.store()),
        // "Keep AI ready while glasses are connected" where the host keeps the model resident (iOS), without Android's
        // notification.
        keepAiReadyAvailable = SharedSettingsHooks.platform?.keepAiReadyAvailable ?: false,
        keepAiReady = SharedSettingsHooks.platform?.keepAiReady() ?: true,
        keepAiReadyNotification = false,
        // SMART / Classic, as on Android (shadow mode stays a debug-only Android choice).
        questionRoutingAvailable = true,
        questionRoutingMode = QuestionRoutingSetting.mode(),
        // Settings ▸ Glasses controls (the controls guide).
        glassesControlsAvailable = SharedSettingsHooks.platform?.glassesControlsAvailable ?: false,
        dailySummaryAvailable = SharedSettingsHooks.platform?.dailySummaryAvailable ?: false,
        // Screen capture and the memory exports that read these switches are Android's.
        passiveCaptureAvailable = false,
        transcriptExportOptionsAvailable = false,
    )
}

internal fun saveSharedSettings(state: SettingsUiState) {
    val preferences = createPlatformPreferences(SHARED_SETTINGS_PREFS)
    preferences.putString("provider_type", state.providerType.name)
    preferences.putString("default_image_question", state.defaultImageQuestion)
    val memoryMode = MemoryPrefs.MemoryMode.store()
    MemoryPrefs.MemoryMode.mode.write(memoryMode, state.memoryMode)
    MemoryPrefs.MemoryMode.syncExplicit.write(memoryMode, state.syncExplicit)
    MemoryPrefs.MemoryMode.syncDaily.write(memoryMode, state.syncDaily)
    MemoryPrefs.MemoryMode.syncOcr.write(memoryMode, state.syncOcr)
    MemoryPrefs.MemoryMode.syncDerived.write(memoryMode, state.syncDerived)
    val privacy = MemoryPrefs.Privacy.store()
    MemoryPrefs.Privacy.transcriptStorageEnabled.write(privacy, state.transcriptStorageEnabled)
    MemoryPrefs.Privacy.redactNamesEnabled.write(privacy, state.redactNamesEnabled)
    MemoryPrefs.Privacy.includeFullTranscriptionInExports.write(privacy, state.includeFullTranscriptionInExports)
}
