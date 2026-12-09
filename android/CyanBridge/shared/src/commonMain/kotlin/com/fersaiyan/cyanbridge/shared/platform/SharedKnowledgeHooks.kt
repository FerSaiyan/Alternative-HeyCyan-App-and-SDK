package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeImportResult
import com.fersaiyan.cyanbridge.shared.notes.NoteSummary
import com.fersaiyan.cyanbridge.shared.ui.knowledge.KnowledgeVaultBackend

/**
 * Notes ▸ Obsidian sync on hosts that render the shared destinations (iOS). Android keeps its own
 * KnowledgeIntegrationsDestination (Storage Access Framework, WorkManager) and leaves [SharedKnowledgeHooks.platform] unset.
 *
 * Notes in the vault are addressed by an [NoteSummary.externalId] the platform chooses (iOS: the path inside the vault).
 */
interface SharedKnowledgePlatform {
    /** Folder access and indexing behind KnowledgeIntegrationsScreen. */
    val backend: KnowledgeVaultBackend

    /** False where the overnight note enrichment (Android NightlyNoteEnricher) does not run; the switch is then disabled. */
    val cloudEnrichmentAvailable: Boolean

    /**
     * Opens the system folder picker. Returns the access token to pass to KnowledgeIntegrationsViewModel.connectExisting
     * or createUnder, or null when the user cancelled.
     */
    suspend fun pickFolder(): String?

    /** A vault is stored (Android: KnowledgeIntegrationPrefs.obsidianVault != null). */
    fun isVaultConnected(): Boolean

    /** The vault's Markdown notes, newest first (Android ChatListDestination externalNotes); empty without access. */
    suspend fun obsidianNotes(): List<NoteSummary>

    /** The note's Markdown; throws with a readable message when it cannot be read. */
    suspend fun readNote(externalId: String): String

    /**
     * Writes [markdown] into the vault's CyanBridge folder (a new note) or over [existingExternalId], renaming the file
     * when [title] changed. Returns the note's id afterwards.
     */
    suspend fun saveNote(existingExternalId: String?, title: String, markdown: String): String

    /** Re-indexes the vault (Android KnowledgeImportCoordinator.syncObsidian); null when none is connected. */
    suspend fun syncVault(): KnowledgeImportResult?

    /**
     * Stands in for Android's 12-hour KnowledgeSyncWorker: syncs in the background when periodic sync is on, a vault is
     * connected and the last sync is older than 12 hours. Call it when the app or the notes list opens.
     */
    fun syncIfDue()
}

object SharedKnowledgeHooks {
    var platform: SharedKnowledgePlatform? = null
}
