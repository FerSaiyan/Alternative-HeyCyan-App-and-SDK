package com.fersaiyan.cyanbridge.shared.ui

import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.chat.ChatAppearanceMenuAction
import com.fersaiyan.cyanbridge.shared.chat.ChatProviderKind
import com.fersaiyan.cyanbridge.shared.chat.ChatRepository
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.notes.NoteSource
import com.fersaiyan.cyanbridge.shared.persistence.NoteEntity
import com.fersaiyan.cyanbridge.shared.platform.CyanBridgeServices
import com.fersaiyan.cyanbridge.shared.platform.SharedChatHooks
import com.fersaiyan.cyanbridge.shared.platform.SharedMediaHooks
import com.fersaiyan.cyanbridge.shared.platform.platformUtcOffsetMinutes
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.Pref
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatAppearanceMenuDialog
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatListEffect
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatListSource
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatListViewModel
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatThreadArgs
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatThreadBackend
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatThreadEffect
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatThreadScreen
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatThreadViewModel
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatVoiceRecorder
import com.fersaiyan.cyanbridge.shared.ui.chat.NotesChatsScreen
import com.fersaiyan.cyanbridge.shared.ui.chat.RecentChatRule
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppAlert
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogAction
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppTapList
import com.fersaiyan.cyanbridge.shared.ui.knowledge.SharedKnowledgeDestination
import com.fersaiyan.cyanbridge.shared.ui.knowledge.SharedObsidianNoteStore
import com.fersaiyan.cyanbridge.shared.ui.knowledge.rememberObsidianNoteTexts
import com.fersaiyan.cyanbridge.shared.ui.notes.MarkdownNoteEditorScreen
import com.fersaiyan.cyanbridge.shared.ui.notes.NoteEditorEvent
import com.fersaiyan.cyanbridge.shared.ui.notes.NoteEditorStore
import com.fersaiyan.cyanbridge.shared.ui.notes.NoteEditorViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

// Preset bubble colors cycled by the appearance menu (ARGB).
private val USER_BUBBLE_COLORS = listOf(0xFF1E6A7A, 0xFF3A5BA0, 0xFF6B4FA0, 0xFF2E7D32, 0xFFB3261E, 0xFF8B5000)
    .map { it.toInt() }
private val ASSISTANT_BUBBLE_COLORS = listOf(0xFFE3EEF0, 0xFFE8E0F0, 0xFFF3E9DC, 0xFFE2F0E3, 0xFFF0E0E0, 0xFFEDEDED)
    .map { it.toInt() }

/** The chat a destination shows ([args] as Android's chat screen extras); [key] makes every opening a fresh screen. */
private data class OpenChat(val args: ChatThreadArgs, val key: Long)

/** The note being edited: an app note, or a Markdown file of the connected Obsidian vault. */
private sealed interface EditingNote {
    data class App(val note: NoteEntity, val isNew: Boolean) : EditingNote
    data class Obsidian(val externalId: String, val name: String) : EditingNote
}

private const val DAY_MS = 86_400_000L

/**
 * Chats and notes for hosts that render shared destinations (iOS), with Android's flow: the Chats tab reopens the
 * latest chat while its user wrote in the last 30 minutes, otherwise it starts a new chat; the chat's back
 * button leads to the list. [chats], [listSource], [backend], [recorder] and [now] are replaced in tests.
 */
@Composable
internal fun SharedChatsDestination(
    onDestinationSelected: (AppDestination) -> Unit,
    chats: ChatRepository = SharedChatStore,
    listSource: ChatListSource = SharedChatListSource,
    backend: ChatThreadBackend = SharedChatBackend,
    recorder: ChatVoiceRecorder = SharedChatRecorder,
    now: () -> Long = ::sharedNowMillis,
) {
    val viewModel = rememberScreenViewModel(Unit) { ChatListViewModel(listSource) }
    var openChat by remember { mutableStateOf<OpenChat?>(null) }
    var entryResolved by remember { mutableStateOf(false) }
    var editingNote by remember { mutableStateOf<EditingNote?>(null) }
    var showKnowledge by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun openNewChat(args: ChatThreadArgs = ChatThreadArgs()) {
        openChat = OpenChat(args, now())
    }

    LaunchedEffect(Unit) {
        // A deep link (screenshot harness) names the chat; otherwise Android's 30-minute rule.
        val deepLink = SharedChatHooks.initialThreadId.also { SharedChatHooks.initialThreadId = null }
        val chatId = deepLink ?: runCatching { RecentChatRule.chatToReopen(chats, now()) }.getOrNull()
        openChat = OpenChat(ChatThreadArgs(chatId = chatId), now())
        entryResolved = true
    }
    DisposableEffect(viewModel) {
        viewModel.onStart()
        viewModel.refresh()
        onDispose { viewModel.onStop() }
    }
    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                ChatListEffect.ChatDeleted -> AppDialogs.toast(getString(Res.string.i18n_chats_chat_deleted))
                ChatListEffect.PromptLocalModelSetup -> promptLocalModelSetup(
                    title = getString(Res.string.i18n_chats_install_local_title),
                    message = getString(Res.string.i18n_chats_install_local_message),
                )
                ChatListEffect.ChooseNewChat -> chooseNewChat(backend, scope, now, ::openNewChat)
            }
        }
    }

    if (!entryResolved) return

    if (showKnowledge) {
        SharedKnowledgeDestination(onBack = {
            showKnowledge = false
            viewModel.refresh()
        })
        return
    }

    editingNote?.let { note ->
        val close = {
            editingNote = null
            viewModel.refresh()
        }
        when (note) {
            is EditingNote.App -> SharedNoteEditorDestination(
                key = note.note.id,
                createStore = { SharedNoteStore(note.note, note.isNew) },
                onClose = close,
            )
            is EditingNote.Obsidian -> {
                val texts = rememberObsidianNoteTexts()
                SharedNoteEditorDestination(
                    key = note.externalId,
                    createStore = { SharedObsidianNoteStore(note.externalId, note.name, texts) },
                    onClose = close,
                )
            }
        }
        return
    }

    openChat?.let { chat ->
        SharedChatThreadDestination(
            chat = chat,
            chats = chats,
            backend = backend,
            recorder = recorder,
            now = now,
            onOpenChatList = {
                openChat = null
                viewModel.refresh()
            },
            onNewChat = { openNewChat() },
            onDestinationSelected = onDestinationSelected,
        )
        return
    }

    NotesChatsScreen(
        selectedTab = viewModel.selectedTab,
        onTabSelected = { viewModel.selectedTab = it },
        threads = viewModel.threads,
        pendingDelete = viewModel.pendingDelete,
        notes = viewModel.notes,
        formatTimestamp = sharedTimestampFormatter(),
        onOpenThread = { openChat = OpenChat(ChatThreadArgs(chatId = it.id), now()) },
        onRequestDelete = { viewModel.pendingDelete = it },
        onConfirmDelete = viewModel::confirmDelete,
        onDismissDelete = { viewModel.pendingDelete = null },
        onNewChat = viewModel::newChat,
        onOpenNote = { summary ->
            val externalId = summary.externalId
            if (summary.source == NoteSource.OBSIDIAN && externalId != null) {
                editingNote = EditingNote.Obsidian(externalId, summary.title.ifBlank { "Obsidian note.md" })
            } else {
                scope.launch {
                    CyanBridgeServices.notesRepository.getAllNotes().firstOrNull { it.summaryId() == summary.id }
                        ?.let { editingNote = EditingNote.App(it, isNew = false) }
                }
            }
        },
        onNewNote = {
            val created = now()
            editingNote = EditingNote.App(
                NoteEntity(id = "note-$created", title = "", content = "", createdAt = created, updatedAt = created, source = "manual"),
                isNew = true,
            )
        },
        onChatAppearance = { viewModel.appearanceMenuVisible = true },
        // Notes ▸ settings: the Obsidian / Markdown vault (Android KnowledgeIntegrationsDestination).
        onOpenNotesSettings = { showKnowledge = true },
        onDestinationSelected = onDestinationSelected,
        showNavigationBar = false,
    )

    if (viewModel.appearanceMenuVisible) {
        ChatAppearanceMenuDialog(
            modelOptionLabel = null,
            onDismissRequest = { viewModel.appearanceMenuVisible = false },
            onAction = { action ->
                viewModel.appearanceMenuVisible = false
                scope.launch { applyChatAppearanceAction(action) }
            },
        )
    }
}

/** Android ChatListDestination.showNewChatTypePicker: a normal chat or a daily review chat. */
private suspend fun chooseNewChat(
    backend: ChatThreadBackend,
    scope: CoroutineScope,
    now: () -> Long,
    open: (ChatThreadArgs) -> Unit,
) {
    val review = backend.dailyReview ?: return open(ChatThreadArgs())
    val choice = AppDialogs.list(
        title = getString(Res.string.i18n_chats_new_chat_title),
        items = listOf(getString(Res.string.i18n_chats_normal_chat), getString(Res.string.i18n_chats_daily_review_chat)),
        dismissLabel = null,
    ) ?: return
    when (choice) {
        0 -> open(ChatThreadArgs())
        1 -> chooseDailyReviewDate(review.retentionDays().coerceIn(1, 365), scope, now, open)
    }
}

/** Day number (days since 1970-01-01) of [epochMillis] in the device's time zone. */
private fun localEpochDay(epochMillis: Long): Long =
    (epochMillis + platformUtcOffsetMinutes(epochMillis) * 60_000L).floorDiv(DAY_MS)

/** `yyyy-MM-dd` of a day number (proleptic Gregorian, H. Hinnant's civil_from_days). */
internal fun formatEpochDay(epochDay: Long): String {
    val z = epochDay + 719_468L
    val era = z.floorDiv(146_097L)
    val doe = z - era * 146_097L
    val yoe = (doe - doe / 1_460L + doe / 36_524L - doe / 146_096L) / 365L
    val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
    val mp = (5L * doy + 2L) / 153L
    val day = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
    val month = (if (mp < 10L) mp + 3L else mp - 9L).toInt()
    val year = (yoe + era * 400L + if (month <= 2) 1L else 0L).toInt()
    return "${year.toString().padStart(4, '0')}-${month.toString().padStart(2, '0')}-${day.toString().padStart(2, '0')}"
}

private fun dailyReviewArgs(date: String, lookbackDays: Int) = ChatThreadArgs(
    // The review protocol finds the date in this title ("Daily review (yyyy-MM-dd)"), so it stays in English.
    createThreadTitle = "Daily review ($date)",
    dailyReview = true,
    dailyReviewDate = date,
    dailyReviewLookbackDays = lookbackDays,
)

/** Android ChatListDestination.showDailyReviewDateChooser: the last week, Today, or a calendar. */
private suspend fun chooseDailyReviewDate(
    retentionDays: Int,
    scope: CoroutineScope,
    now: () -> Long,
    open: (ChatThreadArgs) -> Unit,
) {
    val today = localEpochDay(now())
    val dates = (0 until retentionDays.coerceAtMost(7)).map { formatEpochDay(today - it) }
    val labels = dates.mapIndexed { index, date ->
        val human = when (index) {
            0 -> getString(Res.string.i18n_chats_review_today)
            1 -> getString(Res.string.i18n_chats_review_yesterday)
            else -> getString(Res.string.i18n_chats_review_days_ago, index)
        }
        "$human ($date)"
    }
    val items = labels + getString(Res.string.i18n_chats_review_pick_other)
    val title = getString(Res.string.i18n_chats_review_date_title)
    val openCalendar = getString(Res.string.i18n_chats_review_open_calendar)
    val cancel = getString(Res.string.action_cancel)
    val todayLabel = getString(Res.string.i18n_chats_review_today)
    val ok = getString(Res.string.i18n_ios_app_ok)
    fun showCalendar() = showDailyReviewDatePicker(retentionDays, today, ok, cancel) { open(dailyReviewArgs(it, retentionDays)) }
    AppDialogs.show { close ->
        AppAlert(
            title = title,
            message = null,
            confirm = AppDialogAction(openCalendar) { showCalendar() },
            dismiss = AppDialogAction(cancel),
            neutral = AppDialogAction(todayLabel) { open(dailyReviewArgs(dates.first(), retentionDays)) },
            close = close,
            body = {
                AppTapList(items) { index ->
                    close()
                    if (index in dates.indices) open(dailyReviewArgs(dates[index], retentionDays)) else showCalendar()
                }
            },
        )
    }
}

/** Android showDailyReviewDatePicker: an M3 date picker limited to the screen-OCR retention window. */
@OptIn(ExperimentalMaterial3Api::class)
private fun showDailyReviewDatePicker(
    retentionDays: Int,
    todayEpochDay: Long,
    okLabel: String,
    cancelLabel: String,
    onPicked: (String) -> Unit,
) {
    // The M3 picker works in UTC midnights; a local calendar day maps to the same UTC date.
    val todayUtc = todayEpochDay * DAY_MS
    val minUtc = (todayEpochDay - (retentionDays - 1)) * DAY_MS
    val minYear = formatEpochDay(todayEpochDay - (retentionDays - 1)).substringBefore('-').toInt()
    val maxYear = formatEpochDay(todayEpochDay).substringBefore('-').toInt()
    AppDialogs.show { close ->
        val state = rememberDatePickerState(
            initialSelectedDateMillis = todayUtc,
            yearRange = minYear..maxYear,
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis in minUtc..todayUtc
                override fun isSelectableYear(year: Int) = year in minYear..maxYear
            },
        )
        DatePickerDialog(
            onDismissRequest = close,
            confirmButton = {
                TextButton(
                    onClick = {
                        val millis = state.selectedDateMillis ?: return@TextButton
                        close()
                        onPicked(formatEpochDay(millis.floorDiv(DAY_MS)))
                    },
                    enabled = state.selectedDateMillis != null,
                    modifier = Modifier.heightIn(min = 48.dp),
                    shapes = ButtonDefaults.shapes(),
                ) { Text(okLabel) }
            },
            dismissButton = {
                TextButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp), shapes = ButtonDefaults.shapes()) {
                    Text(cancelLabel)
                }
            },
        ) {
            DatePicker(state = state)
        }
    }
}

/** Android promptLocalModelSetup: Not now / Configure (opens the local model configuration). */
private suspend fun promptLocalModelSetup(title: String, message: String) {
    val configure = AppDialogs.confirm(
        title = title,
        message = message,
        confirmLabel = getString(Res.string.i18n_chats_configure),
        cancelLabel = getString(Res.string.pro_not_now),
    )
    if (configure) SharedChatHooks.models?.openModelSettings()
}

@Composable
private fun SharedChatThreadDestination(
    chat: OpenChat,
    chats: ChatRepository,
    backend: ChatThreadBackend,
    recorder: ChatVoiceRecorder,
    now: () -> Long,
    onOpenChatList: () -> Unit,
    onNewChat: () -> Unit,
    onDestinationSelected: (AppDestination) -> Unit,
) {
    val viewModel = rememberScreenViewModel(chat) { ChatThreadViewModel(chats, backend, recorder, now) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(viewModel) {
        viewModel.openOnce(chat.args)
        viewModel.effects.collect { effect ->
            when (effect) {
                is ChatThreadEffect.Message -> AppDialogs.toast(effect.message.text, effect.message.long)
                ChatThreadEffect.PromptLocalModelSetup -> promptLocalModelSetup(
                    title = getString(Res.string.chat_local_model_required),
                    message = getString(Res.string.i18n_chats_local_required_message),
                )
                is ChatThreadEffect.LocalModelNeedsSetup ->
                    promptLocalModelSetup(title = getString(Res.string.chat_local_model_required), message = effect.message)
                // iOS asks for the microphone when recording starts (SharedChatRecorder.hasPermission is true).
                ChatThreadEffect.RequestMicrophonePermission -> Unit
                // The failure was already shown as a notice; iOS has no on-device runtime log prompt.
                is ChatThreadEffect.LocalGenerationFailed -> Unit
            }
        }
    }
    SystemBackHandler(onBack = onOpenChatList)
    ChatThreadScreen(
        state = viewModel.state,
        messages = viewModel.visibleMessages,
        composer = viewModel.composer,
        attachments = viewModel.attachments,
        modelBadge = viewModel.modelBadge,
        dailySummaryProgress = viewModel.dailySummaryProgress,
        dailyReviewQueueStatus = viewModel.dailyReviewQueueStatus,
        userBubbleColor = viewModel.userBubbleColor,
        assistantBubbleColor = viewModel.assistantBubbleColor,
        wallpaper = viewModel.wallpaper,
        isThinking = viewModel.isThinking,
        onOpenChatList = onOpenChatList,
        onChatAppearance = { viewModel.appearanceMenuVisible = true },
        onComposerTextChanged = viewModel::updateComposerText,
        onPrimaryAction = viewModel::onPrimaryAction,
        onAttachImage = {
            val pick = SharedChatHooks.pickImage ?: return@ChatThreadScreen
            scope.launch { pick()?.let { viewModel.addImageAttachment(attachPickedImage(it)) } }
        },
        onRecordAudio = viewModel::onRecordAudio,
        onClearAttachments = viewModel::clearAttachments,
        onDestinationSelected = { destination ->
            if (destination == AppDestination.CHATS) {
                // Android chatsTabIntent: stay on this chat while its user wrote in the last 30 minutes.
                scope.launch {
                    val stay = viewModel.chatId?.let { RecentChatRule.wroteRecently(chats, it, now()) } == true
                    if (!stay) onNewChat()
                }
            } else {
                onDestinationSelected(destination)
            }
        },
        showNavigationBar = false,
    )

    if (viewModel.appearanceMenuVisible) {
        ChatAppearanceMenuDialog(
            modelOptionLabel = viewModel.modelInfo.changeModelLabel,
            onDismissRequest = { viewModel.appearanceMenuVisible = false },
            onAction = { action ->
                viewModel.appearanceMenuVisible = false
                scope.launch {
                    if (action == ChatAppearanceMenuAction.CHANGE_MODEL) {
                        changeModel(viewModel)
                    } else {
                        applyChatAppearanceAction(action)
                        viewModel.refreshAppearance()
                    }
                }
            },
        )
    }
}

/** Android ChatThreadDestination.showModelPickerForProvider. */
private suspend fun changeModel(viewModel: ChatThreadViewModel) {
    val models = SharedChatHooks.models
    when (viewModel.modelInfo.kind) {
        ChatProviderKind.REMOTE_OPENAI -> models?.openModelSettings()
        ChatProviderKind.LOCAL -> if (models != null) pickLocalModel(models, viewModel)
        ChatProviderKind.RELAY -> if (models != null) pickRelayModel(models, viewModel)
        ChatProviderKind.OTHER -> AppDialogs.toast(getString(Res.string.i18n_chats_model_unsupported))
    }
}

private suspend fun pickLocalModel(models: com.fersaiyan.cyanbridge.shared.platform.SharedChatModels, viewModel: ChatThreadViewModel) {
    val installed = models.installedLocalModels()
    if (installed.isEmpty()) {
        promptLocalModelSetup(
            title = getString(Res.string.chat_local_model_required),
            message = getString(Res.string.i18n_chats_local_required_message),
        )
        return
    }
    val selectedId = models.selectedLocalModelId()
    val labels = installed.map { if (it.id == selectedId) getString(Res.string.i18n_chats_model_current, it.label) else it.label }
    val picked = AppDialogs.list(
        title = getString(Res.string.i18n_chats_select_local_model),
        items = labels,
        dismissLabel = getString(Res.string.action_cancel),
    )?.let(installed::getOrNull) ?: return
    models.selectLocalModel(picked.id)
    viewModel.refreshModel()
    AppDialogs.toast(getString(Res.string.i18n_chats_using_model, picked.label))
}

private suspend fun pickRelayModel(models: com.fersaiyan.cyanbridge.shared.platform.SharedChatModels, viewModel: ChatThreadViewModel) {
    val current = models.relayModelId()
    val options = linkedMapOf("auto" to "auto")
    models.relayModels().forEach { option ->
        val id = option.id.trim()
        if (id.isNotBlank() && !options.containsKey(id)) options[id] = option.label.trim().ifBlank { id }
    }
    if (current.isNotBlank() && !options.containsKey(current)) options[current] = current
    val entries = options.entries.toList()
    val labels = entries.map { (id, label) ->
        if (id.equals(current, ignoreCase = true)) getString(Res.string.i18n_chats_model_current, label) else label
    }
    val (pickedId, pickedLabel) = AppDialogs.list(
        title = getString(Res.string.i18n_chats_select_relay_model),
        items = labels,
        dismissLabel = getString(Res.string.action_cancel),
    )?.let(entries::getOrNull)?.toPair() ?: return
    models.setRelayModel(pickedId)
    viewModel.refreshModel()
    AppDialogs.toast(getString(Res.string.i18n_chats_relay_model_set, pickedLabel))
}

@OptIn(ExperimentalResourceApi::class)
@Composable
internal fun SharedNoteEditorDestination(key: String, createStore: () -> NoteEditorStore, onClose: () -> Unit) {
    val viewModel = rememberScreenViewModel(key) { NoteEditorViewModel(createStore()) }
    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is NoteEditorEvent.Message -> AppDialogs.toast(event.message.text, event.message.long)
                NoteEditorEvent.Saved, NoteEditorEvent.Close -> onClose()
            }
        }
    }

    fun exportText(): String = listOfNotNull(
        viewModel.title.takeIf { it.isNotBlank() }?.let { "# $it" },
        viewModel.body.text,
    ).joinToString("\n\n")

    SystemBackHandler(onBack = onClose)
    MarkdownNoteEditorScreen(
        screenTitle = stringResource(if (viewModel.isNew) Res.string.notes_new_title else Res.string.notes_edit_title),
        title = viewModel.title,
        tags = viewModel.tags,
        body = viewModel.body,
        sourceLabel = stringResource(
            when (viewModel.source) {
                NoteSource.MEETING -> Res.string.notes_source_meeting
                NoteSource.OBSIDIAN -> Res.string.notes_source_obsidian
                else -> Res.string.notes_source_app
            },
        ),
        isSaving = viewModel.isSaving,
        onTitleChange = { viewModel.title = it },
        onTagsChange = { viewModel.tags = it },
        onBodyChange = { viewModel.body = it },
        onSave = viewModel::save,
        onCopy = { SharedChatHooks.copyText?.invoke(exportText()) },
        onShare = { SharedChatHooks.shareText?.invoke(exportText()) },
        onBack = onClose,
    )
}

/** Chat appearance persisted for the iOS host (Android keeps its own in ChatAppearancePrefs). */
internal data class ChatAppearance(
    val userBubbleColor: Int?,
    val assistantBubbleColor: Int?,
    val hasWallpaper: Boolean,
) {
    companion object {
        private val prefs = AppPrefs.SharedChatAppearance

        fun load() = ChatAppearance(
            userBubbleColor = prefs.userBubble.get().takeIf { it != -1 }?.let(USER_BUBBLE_COLORS::getOrNull),
            assistantBubbleColor = prefs.assistantBubble.get().takeIf { it != -1 }
                ?.let(ASSISTANT_BUBBLE_COLORS::getOrNull),
            hasWallpaper = prefs.wallpaper.get(),
        )

        fun cycle(pref: Pref<Int>, size: Int) {
            pref.set((pref.get() + 1) % size)
        }

        fun setWallpaper(enabled: Boolean) = prefs.wallpaper.set(enabled)

        fun reset() = prefs.store().clear()
    }
}

private suspend fun applyChatAppearanceAction(action: ChatAppearanceMenuAction) {
    when (action) {
        ChatAppearanceMenuAction.CHANGE_USER_BUBBLE_COLOR -> ChatAppearance.cycle(AppPrefs.SharedChatAppearance.userBubble, USER_BUBBLE_COLORS.size)
        ChatAppearanceMenuAction.CHANGE_ASSISTANT_BUBBLE_COLOR ->
            ChatAppearance.cycle(AppPrefs.SharedChatAppearance.assistantBubble, ASSISTANT_BUBBLE_COLORS.size)
        ChatAppearanceMenuAction.CHOOSE_WALLPAPER -> {
            val image = SharedChatHooks.pickImage?.invoke() ?: return
            if (SharedMediaHooks.saveDocument?.invoke(WALLPAPER_FILE, image) != null) ChatAppearance.setWallpaper(true)
        }
        ChatAppearanceMenuAction.REMOVE_WALLPAPER -> ChatAppearance.setWallpaper(false)
        ChatAppearanceMenuAction.RESET_APPEARANCE -> ChatAppearance.reset()
        // Handled by the chat screen (changeModel); the chat list offers no model option, as on Android.
        ChatAppearanceMenuAction.CHANGE_MODEL -> Unit
    }
}
