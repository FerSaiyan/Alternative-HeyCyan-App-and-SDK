package com.fersaiyan.cyanbridge.shared.ui.knowledge

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.fersaiyan.cyanbridge.integrations.knowledge.ObsidianManagedDraft
import com.fersaiyan.cyanbridge.integrations.knowledge.ObsidianMarkdownCodec
import com.fersaiyan.cyanbridge.shared.format.formatLocalDateTime
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_choose_vault_help_ios
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_cloud_enrichment_unavailable_ios
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_note_saved
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_periodic_sync_desc_ios
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_reconnect_before_saving
import com.fersaiyan.cyanbridge.shared.notes.NoteSource
import com.fersaiyan.cyanbridge.shared.platform.SharedKnowledgeHooks
import com.fersaiyan.cyanbridge.shared.platform.SharedKnowledgePlatform
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.ui.SystemBackHandler
import com.fersaiyan.cyanbridge.shared.ui.notes.NoteDraft
import com.fersaiyan.cyanbridge.shared.ui.notes.NoteEditorStore
import com.fersaiyan.cyanbridge.shared.ui.notes.NoteStoreUnavailable
import com.fersaiyan.cyanbridge.shared.ui.rememberScreenViewModel
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * Notes ▸ Obsidian sync for hosts that render the shared destinations (iOS; Android opens
 * KnowledgeIntegrationsDestination): the shared screen over [SharedKnowledgeHooks.platform], with the system folder
 * picker for "Connect existing vault" and for the parent of a new vault.
 */
@Composable
fun SharedKnowledgeDestination(onBack: () -> Unit) {
    val platform = SharedKnowledgeHooks.platform
    if (platform == null) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val viewModel = rememberScreenViewModel(platform) { KnowledgeIntegrationsViewModel(platform.backend) }
    val scope = rememberCoroutineScope()
    SystemBackHandler(onBack = onBack)
    KnowledgeIntegrationsScreen(
        viewModel = viewModel,
        onChooseExisting = { scope.launch { platform.pickFolder()?.let(viewModel::connectExisting) } },
        onCreateNew = { scope.launch { platform.pickFolder()?.let(viewModel::createUnder) } },
        onBack = onBack,
        vaultHelpText = stringResource(Res.string.i18n_knowledge_choose_vault_help_ios),
        periodicSyncDescription = stringResource(Res.string.i18n_knowledge_periodic_sync_desc_ios),
        cloudEnrichmentUnavailableReason = if (platform.cloudEnrichmentAvailable) {
            null
        } else {
            stringResource(Res.string.i18n_knowledge_cloud_enrichment_unavailable_ios)
        },
    )
}

/** The note editor's messages for a vault note (Android ObsidianNoteStore). */
data class ObsidianNoteTexts(
    val saved: String = "Obsidian note saved",
    val reconnectBeforeSaving: String = "Reconnect the Obsidian vault before saving",
)

/** [ObsidianNoteTexts] in the app language. */
@Composable
fun rememberObsidianNoteTexts(): ObsidianNoteTexts {
    val saved = stringResource(Res.string.i18n_knowledge_note_saved)
    val reconnect = stringResource(Res.string.i18n_knowledge_reconnect_before_saving)
    return remember(saved, reconnect) { ObsidianNoteTexts(saved, reconnect) }
}

/**
 * A Markdown file in the connected Obsidian vault (Android ui/notes ObsidianNoteStore): front matter and title are
 * parsed on load, and saving renders CyanBridge's managed Markdown, renames the file when the title changed and
 * re-indexes the vault. [fallbackName] names the note when the file has no `# ` title.
 */
class SharedObsidianNoteStore(
    externalId: String,
    private val fallbackName: String,
    private val texts: ObsidianNoteTexts = ObsidianNoteTexts(),
    private val platform: SharedKnowledgePlatform? = SharedKnowledgeHooks.platform,
    private val now: () -> String = { formatLocalDateTime(platformCurrentTimeMillis()) },
) : NoteEditorStore {
    /** The note's id in the vault; a title change renames the file and so changes it. */
    var externalId: String = externalId
        private set

    private var createdAt: String? = null

    override val isNew = false

    override val savedMessage: String get() = texts.saved

    override suspend fun load(): NoteDraft {
        val vault = platform ?: throw NoteStoreUnavailable(texts.reconnectBeforeSaving)
        val draft = ObsidianMarkdownCodec.parse(fallbackName, vault.readNote(externalId))
        createdAt = draft.createdAt
        return NoteDraft(draft.title, draft.tags, draft.body, NoteSource.OBSIDIAN)
    }

    override suspend fun save(draft: NoteDraft): NoteDraft {
        val vault = platform?.takeIf { it.isVaultConnected() } ?: throw NoteStoreUnavailable(texts.reconnectBeforeSaving)
        val stamp = now()
        val cleanTitle = draft.title.trim().ifBlank { "Untitled note" }
        val markdown = ObsidianMarkdownCodec.render(
            ObsidianManagedDraft(title = cleanTitle, tags = draft.tags, body = draft.body, createdAt = createdAt),
            now = stamp,
        )
        externalId = vault.saveNote(externalId, cleanTitle, markdown)
        vault.syncVault()
        createdAt = createdAt ?: stamp
        return draft.copy(title = cleanTitle, tags = ObsidianMarkdownCodec.normalizeTags(draft.tags).joinToString(", "))
    }
}
