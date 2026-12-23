package com.fersaiyan.cyanbridge.shared.ui

import com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag
import com.fersaiyan.cyanbridge.shared.settings.LocalizedPromptDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.fersaiyan.cyanbridge.shared.ai.ChatMessage as AiChatMessage
import com.fersaiyan.cyanbridge.shared.chat.ChatMessage
import com.fersaiyan.cyanbridge.shared.chat.ChatRole
import com.fersaiyan.cyanbridge.shared.chat.ChatThread
import com.fersaiyan.cyanbridge.shared.chat.ChatThreadSummary
import com.fersaiyan.cyanbridge.shared.chat.ChatThreadUiState
import com.fersaiyan.cyanbridge.shared.chat.ChatAttachmentsUiState
import com.fersaiyan.cyanbridge.shared.chat.ChatComposerUiState
import com.fersaiyan.cyanbridge.shared.billing.ProSubscriptionAction
import com.fersaiyan.cyanbridge.shared.billing.ProSubscriptionUiState
import com.fersaiyan.cyanbridge.shared.billing.unavailableProSubscriptionStatus
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.navigation.SharedSubscriptionRoute
import com.fersaiyan.cyanbridge.shared.navigation.closeSubscription
import com.fersaiyan.cyanbridge.shared.navigation.openSubscription
import com.fersaiyan.cyanbridge.shared.persistence.ChatEntity
import com.fersaiyan.cyanbridge.shared.persistence.ChatMessageEntity
import com.fersaiyan.cyanbridge.shared.persistence.NoteEntity
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.platform.NativePluginSettingsPlatform
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginSupport
import com.fersaiyan.cyanbridge.shared.plugins.SharedNativePlugins
import com.fersaiyan.cyanbridge.shared.plugins.settings.ErrandBrainSettingsViewModel
import com.fersaiyan.cyanbridge.shared.plugins.settings.HandsFreeTranslatorSettingsViewModel
import com.fersaiyan.cyanbridge.shared.plugins.settings.LiveCaptionRelaySettingsViewModel
import com.fersaiyan.cyanbridge.shared.plugins.settings.MeetingSparkNotesSettingsViewModel
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettingsViewModel
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.HandsFreeTranslatorSettingsScreen
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.LiveCaptionRelaySettingsScreen
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.MeetingSparkNotesSettingsScreen
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.PluginVoicesUi
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.RemindMeSettingsScreen
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.WalkingAidSettingsScreen
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginCardData
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.plugins.PluginTimeWindow
import com.fersaiyan.cyanbridge.shared.recordings.MeetingRecordingUiState
import com.fersaiyan.cyanbridge.shared.recordings.RecordingItem
import com.fersaiyan.cyanbridge.shared.recordings.SyncedMediaItem
import com.fersaiyan.cyanbridge.shared.accessibility.AccessibleMode
import com.fersaiyan.cyanbridge.shared.accessibility.VisionAssistancePreferences
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.settings.SettingsSection
import com.fersaiyan.cyanbridge.shared.settings.MemoryPrivacyMode
import com.fersaiyan.cyanbridge.shared.settings.MemorySourceType
import com.fersaiyan.cyanbridge.shared.platform.CyanBridgeServices
import com.fersaiyan.cyanbridge.shared.platform.SharedMediaHooks
import com.fersaiyan.cyanbridge.shared.ui.plugins.PublishPluginScreen
import com.fersaiyan.cyanbridge.shared.plugins.PublishPluginUiState
import com.fersaiyan.cyanbridge.shared.plugins.CommunityPluginCardData
import com.fersaiyan.cyanbridge.shared.platform.SharedPluginsHooks
import com.fersaiyan.cyanbridge.shared.platform.SharedSettingsHooks
import com.fersaiyan.cyanbridge.shared.platform.SharedVoiceModelState
import com.fersaiyan.cyanbridge.shared.platform.SharedVoiceProfileState
import androidx.compose.runtime.collectAsState
import com.fersaiyan.cyanbridge.shared.recordings.TranscriptDialogUiState
import com.fersaiyan.cyanbridge.shared.recordings.TranscriptionProgressUiState
import com.fersaiyan.cyanbridge.shared.platform.SharedRecordingsHooks
import com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences
import com.fersaiyan.cyanbridge.shared.notes.NoteSummary
import com.fersaiyan.cyanbridge.shared.platform.createPlatformPreferences
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatThreadScreen
import com.fersaiyan.cyanbridge.shared.ui.chat.NotesChatsScreen
import com.fersaiyan.cyanbridge.shared.ui.chat.NotesChatsTab
import com.fersaiyan.cyanbridge.shared.ui.plugins.CommunityPluginsScreen
import com.fersaiyan.cyanbridge.shared.ui.pro.ProSubscriptionScreen
import com.fersaiyan.cyanbridge.shared.ui.recordings.RecordingsScreen
import com.fersaiyan.cyanbridge.shared.ui.recordings.SyncedMediaGalleryScreen
import com.fersaiyan.cyanbridge.shared.ui.settings.SettingsScreenActions
import com.fersaiyan.cyanbridge.shared.ui.settings.SettingsUiState
import com.fersaiyan.cyanbridge.shared.ui.settings.SettingsScreen
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import kotlinx.coroutines.launch
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

/**
 * Shared top-level destinations used by the iOS KMP host.
 *
 * Android keeps its mature Activity presenters for now. The iOS host uses this
 * route so the shared screens are real destinations rather than placeholders.
 * Platform repositories and AI services remain behind CyanBridgeServices.
 */
@Composable
fun SharedDestinationScreen(
    destination: AppDestination,
    onDestinationSelected: (AppDestination) -> Unit,
    onOpenAppearance: () -> Unit = {},
    proSubscriptionState: ProSubscriptionUiState = ProSubscriptionUiState(),
    onProSubscriptionAction: (ProSubscriptionAction) -> String = ::unavailableProSubscriptionStatus,
    /** The host's own Pro screens (account sign-in, status, models); null shows the unavailable placeholder. */
    proSubscriptionContent: (@Composable (onBack: () -> Unit) -> Unit)? = null,
) {
    var subscriptionRoute by remember(destination) {
        mutableStateOf(SharedSubscriptionRoute.SETTINGS)
    }

    when (destination) {
        AppDestination.CHATS -> SharedChatsDestination(onDestinationSelected)
        AppDestination.MEDIA -> SharedMediaDestination(onDestinationSelected)
        AppDestination.PLUGINS -> if (SharedPluginsHooks.comingSoon) {
            com.fersaiyan.cyanbridge.shared.ui.plugins.PluginsComingSoonScreen()
        } else {
            SharedPluginsDestination(onDestinationSelected)
        }
        AppDestination.SETTINGS -> when (subscriptionRoute) {
            SharedSubscriptionRoute.SETTINGS -> SharedSettingsDestination(
                onDestinationSelected = onDestinationSelected,
                onOpenAppearance = onOpenAppearance,
                onOpenSubscription = {
                    subscriptionRoute = subscriptionRoute.openSubscription()
                },
            )
            SharedSubscriptionRoute.PRO_SUBSCRIPTION -> {
                val onBack = { subscriptionRoute = subscriptionRoute.closeSubscription() }
                if (proSubscriptionContent != null) {
                    proSubscriptionContent(onBack)
                } else {
                    SharedProSubscriptionDestination(
                        initialState = proSubscriptionState,
                        onSubscriptionAction = onProSubscriptionAction,
                        onBack = onBack,
                    )
                }
            }
        }
        AppDestination.GLASSES -> Unit
    }
}

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun SharedMediaDestination(onDestinationSelected: (AppDestination) -> Unit) {
    val scope = rememberCoroutineScope()
    val formatTimestamp = sharedTimestampFormatter()
    var mediaItems by remember { mutableStateOf<List<SyncedMediaItem>>(emptyList()) }
    var showGallery by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            if (CyanBridgeServices.isInitialized()) {
                mediaItems = CyanBridgeServices.mediaRecordRepository.getAll()
                    .sortedByDescending { it.downloadedAt }
                    .map { record ->
                    SyncedMediaItem(
                        id = record.id.hashCode().toLong(),
                        displayName = record.filename,
                        contentUriString = record.filePath,
                        isVideo = record.mimeType.startsWith("video/"),
                    )
                }
            }
        }
    }

    val recordings = SharedRecordingsHooks.provider
    var sessions by remember { mutableStateOf<List<RecordingItem>>(emptyList()) }
    var transcribingId by remember { mutableStateOf<Long?>(null) }
    var transcriptionProgress by remember { mutableStateOf<TranscriptionProgressUiState?>(null) }
    var transcriptDialog by remember { mutableStateOf<TranscriptDialogUiState?>(null) }
    // Transcripts kept only for this visit while Settings ▸ Transcripts ▸ Store transcripts is off (Android:
    // RecordingsViewModel.ephemeralTranscripts).
    val ephemeralTranscripts = remember { mutableMapOf<Long, String>() }
    val meetingState = recordings?.meetingState?.collectAsState()?.value ?: MeetingRecordingUiState()
    val playingId = recordings?.playingId?.collectAsState()?.value
    // Meeting notes transcribe a recording in the background after it stops; its card shows that, then the result.
    val processingId = recordings?.processingId?.collectAsState()?.value
    val revision = recordings?.revision?.collectAsState()?.value ?: 0
    var openNote by remember { mutableStateOf<NoteEntity?>(null) }

    fun refreshRecordings() {
        scope.launch { sessions = recordings?.recordings().orEmpty() }
    }

    LaunchedEffect(Unit) { refresh() }
    LaunchedEffect(meetingState.isRecording, processingId, revision) { refreshRecordings() }

    openNote?.let { note ->
        SharedNoteEditorDestination(
            key = note.id,
            createStore = { SharedNoteStore(note, isNew = false) },
            onClose = {
                openNote = null
                refreshRecordings()
            },
        )
        return
    }

    if (showGallery) {
        SyncedMediaGalleryScreen(
            mediaItems = mediaItems,
            isLoading = false,
             folderHint = stringResource(Res.string.media_folder_hint),
            loadThumbnail = { path: String -> SharedMediaHooks.loadThumbnail?.invoke(path) },
            onNavigateBack = { showGallery = false },
            onRefresh = ::refresh,
            onOpenMedia = { item -> SharedMediaHooks.openMedia?.invoke(item.contentUriString) },
            onShareItems = { items -> SharedMediaHooks.shareMedia?.invoke(items.map { it.contentUriString }) },
            onDeleteItems = { items ->
                scope.launch {
                    val paths = items.map { it.contentUriString }
                    SharedMediaHooks.deleteMediaFiles?.invoke(paths)
                    val repository = CyanBridgeServices.mediaRecordRepository
                    repository.getAll()
                        .filter { it.filePath in paths }
                        .forEach { repository.delete(it.id) }
                    refresh()
                }
            },
        )
    } else {
        RecordingsScreen(
            sessions = sessions,
            isLoading = false,
            recentSyncedMedia = mediaItems.take(4),
            playingSessionId = playingId,
            transcribingSessionId = transcribingId ?: processingId,
            meetingRecording = meetingState,
            transcriptionProgress = transcriptionProgress,
            transcriptDialog = transcriptDialog,
             formatTimestamp = formatTimestamp,
            loadThumbnail = { path: String -> SharedMediaHooks.loadThumbnail?.invoke(path) },
            onOpenSyncedMedia = { showGallery = true },
            onOpenSyncedMediaItem = { item ->
                SharedMediaHooks.openMedia?.invoke(item.contentUriString) ?: run { showGallery = true }
            },
            onPlay = { item -> recordings?.togglePlayback(item.id) },
            onOpenNote = { item ->
                val id = item.noteId ?: return@RecordingsScreen
                scope.launch {
                    openNote = CyanBridgeServices.notesRepository.getNote(id)
                    if (openNote == null) refreshRecordings()
                }
            },
            onTranscribe = { item ->
                val provider = recordings ?: return@RecordingsScreen
                if (transcribingId != null || processingId != null) return@RecordingsScreen
                transcribingId = item.id
                scope.launch {
                    runCatching {
                        provider.transcribe(item.id) { message ->
                            transcriptionProgress = TranscriptionProgressUiState(title = item.title, message = message)
                        }
                    }.onSuccess { text ->
                        ephemeralTranscripts[item.id] = text
                        transcriptDialog = TranscriptDialogUiState(title = item.title, text = text)
                    }.onFailure { error ->
                        transcriptDialog = TranscriptDialogUiState(
                            title = item.title,
                            text = error.message ?: getString(Res.string.i18n_app_transcription_failed),
                        )
                    }
                    transcriptionProgress = null
                    transcribingId = null
                    refreshRecordings()
                }
            },
            onViewTranscript = { item ->
                scope.launch {
                    val stored = recordings?.transcript(item.id)?.takeIf { it.isNotBlank() }
                    val text = stored ?: ephemeralTranscripts[item.id]
                    if (text.isNullOrBlank()) {
                        AppDialogs.toast(getString(Res.string.i18n_recordings_no_transcription_yet))
                        return@launch
                    }
                    transcriptDialog = TranscriptDialogUiState(
                        title = item.title,
                        text = if (stored == null && !MemoryPrefs.Privacy.transcriptStorageEnabled.get()) {
                            getString(Res.string.i18n_recordings_transcript_storage_off_note, text)
                        } else {
                            text
                        },
                    )
                }
            },
            onStopMeetingCapture = {
                recordings?.stopMeetingCapture()
                refreshRecordings()
            },
            onDeleteItems = { items ->
                val deleted = recordings?.delete(items.map { it.id }).orEmpty()
                refreshRecordings()
                deleted
            },
            onDismissTranscript = { transcriptDialog = null },
            onDestinationSelected = onDestinationSelected,
            showNavigationBar = false,
        )
    }
}

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun SharedPluginsDestination(onDestinationSelected: (AppDestination) -> Unit) {
    val scope = rememberCoroutineScope()
    val pluginsPlatform = SharedPluginsHooks.platform
    val enabledIds = pluginsPlatform?.enabledPluginIds?.collectAsState()?.value.orEmpty()
    val available = pluginsPlatform?.availablePluginIds.orEmpty()
    var communityPlugins by remember { mutableStateOf<List<CommunityPluginCardData>>(emptyList()) }
    var isRefreshing by remember { mutableStateOf(false) }
    var selectedWindow by remember { mutableStateOf(PluginTimeWindow.ALL_TIME) }
    var publishState by remember { mutableStateOf<PublishPluginUiState?>(null) }
    var settingsPluginId by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        val hooks = pluginsPlatform ?: return
        if (isRefreshing) return
        isRefreshing = true
        scope.launch {
            communityPlugins = runCatching { hooks.fetchCommunityPlugins() }.getOrDefault(communityPlugins)
            isRefreshing = false
        }
    }

    LaunchedEffect(Unit) { refresh() }

    publishState?.let { state ->
        SharedPublishPluginDestination(
            state = state,
            onStateChange = { publishState = it },
            onClose = { publishState = null },
        )
        return
    }

    val settings = pluginsPlatform?.nativePluginSettings
    settingsPluginId?.let { id ->
        if (settings != null) {
            SystemBackHandler { settingsPluginId = null }
            NativePluginSettingsDestination(
                id,
                settings,
                onBack = { settingsPluginId = null },
                // Settings has the voice profile (enrollment) section.
                onSetUpVoiceProfile = { onDestinationSelected(AppDestination.SETTINGS) },
            )
            return
        }
    }

    // Android CommunityPluginsDestination's native cards, in its order (SharedNativePlugins), for the plugins this
    // platform runs.
    val selectedClass = pluginsPlatform?.selectedGlasses
    val hasCamera = NativePluginSupport.hasPluginCamera(selectedClass)
    val noCamera = stringResource(Res.string.plugin_card_walking_aid_no_camera, (selectedClass ?: DeviceClass.UNKNOWN).displayName())
    val cards = listOf(
        NativePluginCardData(
            id = NativePluginIds.WALKING_AID,
            title = stringResource(SharedNativePlugins.name(NativePluginIds.WALKING_AID)),
            description = if (hasCamera) stringResource(Res.string.plugin_card_walking_aid_description) else noCamera,
            badge = "Accessibility",
            enabled = hasCamera && NativePluginIds.WALKING_AID in enabledIds,
            hasSettings = settings != null,
            isAvailable = hasCamera,
        ),
        NativePluginCardData(
            id = NativePluginIds.MEETING_SPARK_NOTES,
            title = stringResource(SharedNativePlugins.name(NativePluginIds.MEETING_SPARK_NOTES)),
            description = stringResource(Res.string.plugin_card_meeting_description),
            badge = "Productivity",
            enabled = NativePluginIds.MEETING_SPARK_NOTES in enabledIds,
            hasSettings = settings != null,
        ),
        NativePluginCardData(
            id = NativePluginIds.LIVE_CAPTION_RELAY,
            title = stringResource(SharedNativePlugins.name(NativePluginIds.LIVE_CAPTION_RELAY)),
            description = stringResource(Res.string.plugin_card_captions_description),
            badge = "Accessibility",
            enabled = NativePluginIds.LIVE_CAPTION_RELAY in enabledIds,
            hasSettings = settings != null,
        ),
        NativePluginCardData(
            id = NativePluginIds.HANDS_FREE_TRANSLATOR,
            title = stringResource(SharedNativePlugins.name(NativePluginIds.HANDS_FREE_TRANSLATOR)),
            description = stringResource(Res.string.plugin_card_translator_description),
            badge = "Language",
            enabled = NativePluginIds.HANDS_FREE_TRANSLATOR in enabledIds,
            hasSettings = settings != null,
        ),
        NativePluginCardData(
            id = NativePluginIds.ERRAND_BRAIN,
            title = stringResource(SharedNativePlugins.name(NativePluginIds.ERRAND_BRAIN)),
            description = stringResource(Res.string.plugin_ios_remind_me_description),
            badge = "Planner",
            enabled = NativePluginIds.ERRAND_BRAIN in enabledIds,
            hasSettings = settings != null,
        ),
        NativePluginSupport.supported(selectedClass, NativePluginIds.VISUAL_DIARY).let { takesPictures ->
            NativePluginCardData(
                id = NativePluginIds.VISUAL_DIARY,
                title = stringResource(SharedNativePlugins.name(NativePluginIds.VISUAL_DIARY)),
                description = if (takesPictures) {
                    stringResource(Res.string.ios_more_diary_description)
                } else {
                    stringResource(Res.string.ios_more_diary_no_camera, (selectedClass ?: DeviceClass.UNKNOWN).displayName())
                },
                badge = "Memory",
                enabled = takesPictures && NativePluginIds.VISUAL_DIARY in enabledIds,
                hasSettings = settings?.visualDiary != null,
                isAvailable = takesPictures,
            )
        },
    ).associateBy { it.id }
    val comingSoon = pluginsPlatform?.comingSoonPluginIds.orEmpty()
    val comingSoonText = stringResource(Res.string.ios_plugin_coming_soon)
    val nativePlugins = SharedNativePlugins.shown(available + comingSoon).mapNotNull(cards::get).map { card ->
        if (card.id in comingSoon) {
            card.copy(description = comingSoonText, enabled = false, hasSettings = false, isAvailable = false)
        } else {
            card
        }
    }

    CommunityPluginsScreen(
        plugins = communityPlugins,
        selectedWindow = selectedWindow,
        isRefreshing = isRefreshing,
        onWindowSelected = { selectedWindow = it },
        onRefresh = ::refresh,
        onOpenCommunityPlugin = { plugin ->
            (plugin.taskerNetLink ?: plugin.downloadUrl)?.let { link -> pluginsPlatform?.openLink(link) }
        },
        onPublishPlugin = { publishState = PublishPluginUiState() },
        onDestinationSelected = onDestinationSelected,
        nativePlugins = nativePlugins,
        onOpenNativePluginSettings = { id -> settingsPluginId = id },
        onToggleNativePlugin = { id, enabled -> pluginsPlatform?.setPluginEnabled(id, enabled) },
        showNavigationBar = false,
    )
}

/** One native plugin's settings screen (Android: its settings destination), drawn from commonMain. */
@Composable
private fun NativePluginSettingsDestination(
    pluginId: String,
    platform: NativePluginSettingsPlatform,
    onBack: () -> Unit,
    onSetUpVoiceProfile: () -> Unit,
) {
    val catalog = remember { PluginPrefs.Community.store() }
    // Pro: the plugins that hear speech offer the cloud speech-to-text model choice.
    val proSpeech = remember {
        if (platform.offersProSpeechChoice()) {
            com.fersaiyan.cyanbridge.shared.ui.plugins.settings.ProSpeechChoice(com.fersaiyan.cyanbridge.shared.prefs.ProPrefs.Ai.store())
        } else {
            null
        }
    }
    when (pluginId) {
        NativePluginIds.LIVE_CAPTION_RELAY -> {
            val viewModel = remember { LiveCaptionRelaySettingsViewModel(PluginPrefs.LiveCaptionRelay.store(), catalog, platform) }
            var voices by remember { mutableStateOf<PluginVoicesUi?>(null) }
            LaunchedEffect(viewModel.state.sourceLanguage) { voices = platform.voices(pluginId) }
            LiveCaptionRelaySettingsScreen(
                viewModel = viewModel,
                onBack = onBack,
                onKeepRunningChange = { platform.setKeepRunning(pluginId, it) },
                onShortcutChanged = platform::shortcutChanged,
                voices = voices,
                onSetUpVoiceProfile = onSetUpVoiceProfile,
                proSpeech = proSpeech,
            )
        }
        NativePluginIds.HANDS_FREE_TRANSLATOR -> {
            val viewModel = remember { HandsFreeTranslatorSettingsViewModel(PluginPrefs.HandsFreeTranslator.store(), catalog, platform) }
            var voices by remember { mutableStateOf<PluginVoicesUi?>(null) }
            val state = viewModel.state
            LaunchedEffect(state.sourceLanguage, state.targetLanguage, state.autoDetect) { voices = platform.voices(pluginId) }
            HandsFreeTranslatorSettingsScreen(
                viewModel = viewModel,
                onBack = onBack,
                onKeepRunningChange = { platform.setKeepRunning(pluginId, it) },
                onShortcutChanged = platform::shortcutChanged,
                voices = voices,
                onSetUpVoiceProfile = onSetUpVoiceProfile,
                proSpeech = proSpeech,
            )
        }
        NativePluginIds.MEETING_SPARK_NOTES -> {
            val viewModel = remember {
                MeetingSparkNotesSettingsViewModel(
                    PluginPrefs.MeetingSparkNotes.store(),
                    catalog,
                    platform,
                    summarizeCurrentMeeting = platform::summarizeLatestMeeting,
                    transcriberLabel = platform::meetingTranscriberLabel,
                )
            }
            MeetingSparkNotesSettingsScreen(
                viewModel,
                onBack,
                onShortcutChanged = platform::shortcutChanged,
                proSpeech = proSpeech,
                parakeetOnDevice = remember { platform.meetingParakeetOnDevice() },
            )
        }
        NativePluginIds.ERRAND_BRAIN -> {
            val viewModel = remember { ErrandBrainSettingsViewModel(PluginPrefs.ErrandBrain.store(), catalog, platform) }
            RemindMeSettingsScreen(viewModel, platform.remindMe, platform::formatTime, onBack)
        }
        NativePluginIds.WALKING_AID -> {
            val viewModel = remember { WalkingAidSettingsViewModel(PluginPrefs.WalkingAid.store(), catalog, platform.walkingAidSettings()) }
            WalkingAidSettingsScreen(
                vm = viewModel,
                onBack = onBack,
                onKeepRunningChange = { platform.setKeepRunning(pluginId, it) },
                onShortcutChanged = platform::shortcutChanged,
                ride = platform.rideInput,
            )
        }
        NativePluginIds.VISUAL_DIARY -> platform.visualDiary?.let { diary ->
            val viewModel = remember { com.fersaiyan.cyanbridge.shared.plugins.settings.VisualDiarySettingsViewModel(PluginPrefs.VisualDiary.store(), catalog, platform) }
            com.fersaiyan.cyanbridge.shared.ui.plugins.settings.VisualDiarySettingsScreen(viewModel, diary, onBack)
        } ?: onBack()
        else -> onBack()
    }
}

@Composable
private fun SharedPublishPluginDestination(
    state: PublishPluginUiState,
    onStateChange: (PublishPluginUiState) -> Unit,
    onClose: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val categories = listOf("Productivity", "Accessibility", "Memory", "Media", "Other")
    val requiredError = stringResource(Res.string.i18n_app_field_required)
    val httpsLinkError = stringResource(Res.string.i18n_app_use_https_link)
    val serverUnavailableError = stringResource(Res.string.i18n_app_server_unavailable)
    PublishPluginScreen(
        state = state,
        categories = categories,
        onTitleChanged = { onStateChange(state.copy(title = it, titleError = null)) },
        onAuthorChanged = { onStateChange(state.copy(author = it, authorError = null)) },
        onDescriptionChanged = { onStateChange(state.copy(description = it, descriptionError = null)) },
        onCategorySelected = { onStateChange(state.copy(category = it)) },
        onTaskerNetLinkChanged = { onStateChange(state.copy(taskerNetLink = it, taskerNetLinkError = null)) },
        onSubmit = {
            val checked = state.copy(
                titleError = requiredError.takeIf { state.title.isBlank() },
                authorError = requiredError.takeIf { state.author.isBlank() },
                descriptionError = requiredError.takeIf { state.description.isBlank() },
                taskerNetLinkError = httpsLinkError.takeIf { !state.taskerNetLink.trim().startsWith("https://") },
            )
            if (listOf(checked.titleError, checked.authorError, checked.descriptionError, checked.taskerNetLinkError).any { it != null }) {
                onStateChange(checked)
                return@PublishPluginScreen
            }
            val hooks = SharedPluginsHooks.platform ?: return@PublishPluginScreen
            onStateChange(checked.copy(isSubmitting = true))
            scope.launch {
                val sent = hooks.publishPlugin(
                    title = state.title.trim(),
                    author = state.author.trim(),
                    description = state.description.trim(),
                    category = state.category.ifBlank { categories.last() },
                    link = state.taskerNetLink.trim(),
                )
                if (sent) onClose() else onStateChange(checked.copy(isSubmitting = false, taskerNetLinkError = serverUnavailableError))
            }
        },
        onNavigateBack = onClose,
    )
}

@OptIn(ExperimentalResourceApi::class)
@Composable
private fun SharedProSubscriptionDestination(
    initialState: ProSubscriptionUiState,
    onSubscriptionAction: (ProSubscriptionAction) -> String,
    onBack: () -> Unit,
) {
    var state by remember(initialState) { mutableStateOf(initialState) }
    val unavailableSubscriptionStatus = stringResource(Res.string.shared_chat_unavailable)

    fun reportUnavailableAction(action: ProSubscriptionAction) {
        state = state.copy(
            status = onSubscriptionAction(action),
        )
    }

    ProSubscriptionScreen(
        state = state,
        restoreNotFoundEmail = null,
        restoreLogsSending = false,
        onPlanSelected = { plan -> state = state.copy(selectedPlan = plan) },
        onSubscribeWithGooglePlay = { reportUnavailableAction(ProSubscriptionAction.SUBSCRIBE) },
        onSubscribeOnWebsite = { reportUnavailableAction(ProSubscriptionAction.SUBSCRIBE) },
        onCheckoutUnavailable = { reportUnavailableAction(ProSubscriptionAction.SUBSCRIBE) },
        onRestoreExistingSubscription = { reportUnavailableAction(ProSubscriptionAction.SUBSCRIBE) },
        onDismissRestoreNotFound = {},
        onSendRestoreFailureLogs = {},
        onDonate = { reportUnavailableAction(ProSubscriptionAction.DONATE) },
        onCancelSubscription = {
            state = state.copy(
                 status = unavailableSubscriptionStatus,
            )
        },
        onBack = onBack,
    )
}

internal const val SHARED_SETTINGS_PREFS = "cyanbridge_shared_settings"

/** The image-question prompt from Settings, shared by chat attachments and glasses image questions. */
internal fun sharedDefaultImageQuestion(): String =
    createPlatformPreferences(SHARED_SETTINGS_PREFS)
        .getString("default_image_question", "")
        .takeUnless(LocalizedPromptDefaults::isDefaultImageQuestion)
        // Untouched defaults follow the app language (English system → English text, and so on).
        ?: LocalizedPromptDefaults.imageQuestion(platformLanguageTag())

internal fun ChatMessageEntity.toSharedMessage(): ChatMessage = ChatMessage(
    id = id,
    chatId = chatId,
    role = if (role.equals("user", ignoreCase = true)) ChatRole.USER else ChatRole.ASSISTANT,
    content = content,
    createdAt = timestamp,
)

@OptIn(ExperimentalResourceApi::class)
@Composable
internal fun sharedTimestampFormatter(): (Long) -> String {
    val unknown = stringResource(Res.string.time_unknown)
    val justNow = stringResource(Res.string.time_just_now)
    val minutesAgo = stringResource(Res.string.time_minutes_ago)
    val hoursAgo = stringResource(Res.string.time_hours_ago)
    val daysAgo = stringResource(Res.string.time_days_ago)
    return { timestamp ->
        formatSharedTimestamp(timestamp, unknown, justNow, minutesAgo, hoursAgo, daysAgo)
    }
}

private fun formatSharedTimestamp(
    timestamp: Long,
    unknown: String,
    justNow: String,
    minutesAgo: String,
    hoursAgo: String,
    daysAgo: String,
): String {
    if (timestamp <= 0L) return unknown
    val ageSeconds = ((platformCurrentTimeMillis() - timestamp) / 1000L).coerceAtLeast(0L)
    return when {
        ageSeconds < 60L -> justNow
        ageSeconds < 60L * 60L -> minutesAgo.replace("%1\$d", (ageSeconds / 60L).toString())
        ageSeconds < 24L * 60L * 60L -> hoursAgo.replace("%1\$d", (ageSeconds / (60L * 60L)).toString())
        else -> daysAgo.replace("%1\$d", (ageSeconds / (24L * 60L * 60L)).toString())
    }
}

internal fun sharedNowMillis(): Long = platformCurrentTimeMillis()
