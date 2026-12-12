package com.fersaiyan.cyanbridge.ui

import com.fersaiyan.cyanbridge.ui.nav.NavScreen
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import android.content.Context
import android.os.Bundle
import android.widget.Toast
import com.fersaiyan.cyanbridge.ui.nav.viewModels
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.chat.ChatStore
import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeIntegrationPrefs
import com.fersaiyan.cyanbridge.integrations.knowledge.ObsidianMarkdownCodec
import com.fersaiyan.cyanbridge.integrations.knowledge.SafKnowledgeRepository
import com.fersaiyan.cyanbridge.localagent.dailyfacts.DailyFactsReviewThreadStore
import com.fersaiyan.cyanbridge.memoryvault.MemoryModeManager
import com.fersaiyan.cyanbridge.shared.chat.ChatRole
import com.fersaiyan.cyanbridge.shared.chat.ChatThreadSummary
import com.fersaiyan.cyanbridge.shared.chat.ChatTitles
import com.fersaiyan.cyanbridge.shared.notes.NoteSource
import com.fersaiyan.cyanbridge.shared.notes.NoteSummary
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatAppearanceMenuDialog
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatListEffect
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatListSource
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatListViewModel
import com.fersaiyan.cyanbridge.shared.ui.chat.NotesChatsScreen
import com.fersaiyan.cyanbridge.shared.ui.chat.NotesChatsTab
import com.fersaiyan.cyanbridge.ui.chat.ChatAppearanceMenu
import com.fersaiyan.cyanbridge.ui.chat.chatModelInfo
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveAlert
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.fersaiyan.cyanbridge.ui.main.openAppDestination
import com.fersaiyan.cyanbridge.ui.main.putChatExtras
import com.fersaiyan.cyanbridge.ui.main.recentChatIntent
import com.fersaiyan.cyanbridge.ui.notes.NoteEditorDestination
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ChatListDestination : NavScreen() {
    private val viewModel by viewModels<ChatListViewModel> {
        viewModelFactory {
            initializer {
                val initialTab = intent.getStringExtra(EXTRA_INITIAL_TAB)
                    ?.let { runCatching { NotesChatsTab.valueOf(it) }.getOrNull() } ?: NotesChatsTab.CHATS
                ChatListViewModel(StoredChatList(applicationContext), initialTab)
            }
        }
    }
    private val appearanceMenu = ChatAppearanceMenu(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            viewModel.effects.collect { effect ->
                when (effect) {
                    ChatListEffect.ChatDeleted ->
                        Toast.makeText(this@ChatListDestination, getString(R.string.chat_deleted), Toast.LENGTH_SHORT).show()
                    ChatListEffect.PromptLocalModelSetup -> promptLocalModelSetup()
                    ChatListEffect.ChooseNewChat -> showNewChatTypePicker()
                }
            }
        }
        setContent {
            val vm = viewModel
            NotesChatsScreen(
                selectedTab = vm.selectedTab,
                onTabSelected = { vm.selectedTab = it },
                threads = vm.threads,
                pendingDelete = vm.pendingDelete,
                notes = vm.notes,
                formatTimestamp = { millis ->
                    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(millis))
                },
                onOpenThread = { startActivity(AppRoute.CHAT_THREAD.intent(this).putChatExtras(this, it.id)) },
                onRequestDelete = { vm.pendingDelete = it },
                onConfirmDelete = vm::confirmDelete,
                onDismissDelete = { vm.pendingDelete = null },
                onNewChat = vm::newChat,
                onOpenNote = ::openNote,
                onNewNote = { startActivity(AppRoute.NOTE_EDITOR.intent(this)) },
                onChatAppearance = { vm.appearanceMenuVisible = true },
                onOpenNotesSettings = { startActivity(AppRoute.KNOWLEDGE_INTEGRATIONS.intent(this)) },
                onDestinationSelected = { openAppDestination(it) { recentChatIntent(withDailyReview = true) } },
            )
            if (vm.appearanceMenuVisible) {
                ChatAppearanceMenuDialog(
                    modelOptionLabel = null,
                    onDismissRequest = { vm.appearanceMenuVisible = false },
                    onAction = { action ->
                        vm.appearanceMenuVisible = false
                        appearanceMenu.handle(action)
                    },
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onStart()
    }

    override fun onStop() {
        super.onStop()
        viewModel.onStop()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refresh()
    }

    private fun openNote(note: NoteSummary) {
        startActivity(AppRoute.NOTE_EDITOR.intent(this).apply {
            if (note.source == NoteSource.OBSIDIAN) {
                putExtra(NoteEditorDestination.EXTRA_OBSIDIAN_URI, note.externalId)
                putExtra(NoteEditorDestination.EXTRA_OBSIDIAN_NAME, note.title)
            } else {
                putExtra(NoteEditorDestination.EXTRA_NOTE_ID, note.id)
            }
        })
    }

    private fun promptLocalModelSetup() {
        ExpressiveDialogs.alert(
            activity,
            title = "Install a local model",
            message = "Local Models is selected, but no local model is installed. Configure a model to start a new chat.",
            dismiss = ExpressiveDialogs.Action("Not now"),
            confirm = ExpressiveDialogs.Action("Configure") {
                startActivity(AppRoute.LOCAL_MODELS.intent(this))
            },
        )
    }

    private fun showNewChatTypePicker() {
        ExpressiveDialogs.list(
            activity,
            title = "Start a new chat",
            items = listOf("Normal chat", "Daily review chat"),
            onSelect = { which ->
                when (which) {
                    0 -> startActivity(AppRoute.CHAT_THREAD.intent(this))
                    1 -> showDailyReviewDateChooser()
                }
            },
            dismiss = null,
        )
    }

    private fun showDailyReviewDateChooser() {
        val retentionDays = MemoryModeManager.getScreenOcrRetentionDays(this).coerceIn(1, 365)
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val cal = noonToday()
        val dateOptions = (0 until retentionDays.coerceAtMost(7)).map { i ->
            fmt.format((cal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -i) }.time)
        }
        val labels = dateOptions.mapIndexed { i, date ->
            val human = when (i) {
                0 -> "Today"
                1 -> "Yesterday"
                else -> "${i} days ago"
            }
            "$human ($date)"
        }
        val todayDate = fmt.format(cal.time)

        val items = labels + "Pick another date..."
        // setItems plus a positive button: the list helper has no confirm slot, so the list is drawn here.
        ExpressiveDialogs.show(activity) { close ->
            ExpressiveAlert(
                title = "Daily review date",
                message = null,
                confirm = ExpressiveDialogs.Action("Open calendar") { showDailyReviewDatePicker(retentionDays) },
                dismiss = ExpressiveDialogs.Action("Cancel"),
                neutral = ExpressiveDialogs.Action("Today") { startDailyReviewChat(todayDate, retentionDays) },
                cancelable = true,
                close = close,
                body = {
                    Column {
                        items.forEachIndexed { which, item ->
                            Text(
                                text = item,
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .clickable(role = Role.Button) {
                                        close()
                                        if (which in dateOptions.indices) {
                                            startDailyReviewChat(dateOptions[which], retentionDays)
                                        } else {
                                            showDailyReviewDatePicker(retentionDays)
                                        }
                                    }
                                    .padding(vertical = 12.dp),
                            )
                        }
                    }
                },
            )
        }
    }

    @OptIn(ExperimentalMaterial3Api::class)
    private fun showDailyReviewDatePicker(retentionDays: Int) {
        val now = noonToday()
        val min = (now.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -(retentionDays - 1)) }
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        // The M3 picker works in UTC midnights; the local calendar day maps to the same UTC date.
        val utc = TimeZone.getTimeZone("UTC")
        fun utcMidnight(local: Calendar): Long = Calendar.getInstance(utc).apply {
            clear()
            set(local.get(Calendar.YEAR), local.get(Calendar.MONTH), local.get(Calendar.DAY_OF_MONTH))
        }.timeInMillis
        val todayUtc = utcMidnight(now)
        val minUtc = utcMidnight(min)
        val okLabel = getString(android.R.string.ok)
        val cancelLabel = getString(android.R.string.cancel)

        ExpressiveDialogs.show(activity) { close ->
            val state = rememberDatePickerState(
                initialSelectedDateMillis = todayUtc,
                yearRange = min.get(Calendar.YEAR)..now.get(Calendar.YEAR),
                selectableDates = object : SelectableDates {
                    override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis in minUtc..todayUtc
                    override fun isSelectableYear(year: Int) =
                        year in min.get(Calendar.YEAR)..now.get(Calendar.YEAR)
                },
            )
            DatePickerDialog(
                onDismissRequest = close,
                confirmButton = {
                    TextButton(
                        onClick = {
                            val millis = state.selectedDateMillis ?: return@TextButton
                            close()
                            val utcPicked = Calendar.getInstance(utc).apply { timeInMillis = millis }
                            val picked = Calendar.getInstance().apply {
                                set(
                                    utcPicked.get(Calendar.YEAR),
                                    utcPicked.get(Calendar.MONTH),
                                    utcPicked.get(Calendar.DAY_OF_MONTH),
                                    12, 0, 0,
                                )
                                set(Calendar.MILLISECOND, 0)
                            }
                            startDailyReviewChat(fmt.format(Date(picked.timeInMillis)), retentionDays)
                        },
                        enabled = state.selectedDateMillis != null,
                        modifier = Modifier.heightIn(min = 48.dp),
                        shapes = ButtonDefaults.shapes(),
                    ) { Text(okLabel) }
                },
                dismissButton = {
                    TextButton(
                        onClick = close,
                        modifier = Modifier.heightIn(min = 48.dp),
                        shapes = ButtonDefaults.shapes(),
                    ) { Text(cancelLabel) }
                },
            ) {
                DatePicker(state = state)
            }
        }
    }

    private fun noonToday(): Calendar = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 12)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }

    private fun startDailyReviewChat(date: String, lookbackDays: Int) {
        startActivity(
            AppRoute.CHAT_THREAD.intent(this)
                .putExtra(ChatThreadDestination.EXTRA_CREATE_THREAD_TITLE, "Daily review ($date)")
                .putExtra(ChatThreadDestination.EXTRA_DAILY_FACTS_REVIEW, true)
                .putExtra(ChatThreadDestination.EXTRA_DAILY_FACTS_DATE, date)
                .putExtra(ChatThreadDestination.EXTRA_DAILY_FACTS_LOOKBACK_DAYS, lookbackDays),
        )
    }

    companion object {
        const val EXTRA_INITIAL_TAB = "initial_tab"
    }
}

/** Chats from [ChatStore], notes from Room and the connected Obsidian vault. */
private class StoredChatList(private val context: Context) : ChatListSource {
    override suspend fun threads() = ChatStore.listNonEmptyThreads().map { thread ->
        val title = ChatTitles.forDisplay(thread.title) {
            ChatStore.listMessages(thread.id).firstOrNull { it.role == ChatRole.USER }?.content
        }
        ChatThreadSummary(thread.id, title, thread.updatedAt)
    }

    override fun appNotes() = MyApplication.notesRepository.getAllNotes().map { notes ->
        notes.map {
            val meeting = it.transcript != null || it.durationSec != null || it.deviceClass != null
            NoteSummary(it.id, it.title, it.summary, it.createdAt, if (meeting) NoteSource.MEETING else NoteSource.APP)
        }
    }

    override suspend fun externalNotes(): List<NoteSummary> {
        val vault = KnowledgeIntegrationPrefs.obsidianVault(context)
        if (vault == null || !SafKnowledgeRepository.hasPersistedTreePermission(context, vault.permissionTreeUri, writable = false)) {
            return emptyList()
        }
        return withContext(Dispatchers.IO) {
            SafKnowledgeRepository.listObsidianNotes(context, vault.permissionTreeUri, vault.rootDocumentId).mapNotNull { entry ->
                runCatching {
                    val draft = ObsidianMarkdownCodec.parse(entry.name, SafKnowledgeRepository.readObsidianNote(context, entry.uri))
                    val externalId = entry.uri.toString()
                    NoteSummary(
                        id = externalId.hashCode().toLong(),
                        title = draft.title,
                        summary = draft.body,
                        createdAt = entry.lastModified.takeIf { it > 0 } ?: 0L,
                        source = NoteSource.OBSIDIAN,
                        externalId = externalId,
                    )
                }.getOrNull()
            }
        }
    }

    override suspend fun deleteThread(id: String) {
        ChatStore.deleteThread(id)
        DailyFactsReviewThreadStore.remove(context, id)
    }

    override fun modelInfo() = chatModelInfo(context)
}
