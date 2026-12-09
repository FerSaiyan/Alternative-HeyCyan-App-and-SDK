package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.data.local.iosAppDatabase
import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeChunkStore
import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeDocument
import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeImportResult
import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeSource
import com.fersaiyan.cyanbridge.integrations.knowledge.ObsidianMarkdownCodec
import com.fersaiyan.cyanbridge.integrations.knowledge.RoomKnowledgeChunkStore
import com.fersaiyan.cyanbridge.integrations.knowledge.SharedKnowledgeIndex
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_access_lost
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_create_folder_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_create_managed_folder_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_folder_exists
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_needs_parent_access
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_note_unreadable
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_write_access_lost
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_knowledge_write_failed
import com.fersaiyan.cyanbridge.shared.notes.NoteSource
import com.fersaiyan.cyanbridge.shared.notes.NoteSummary
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs.Knowledge
import com.fersaiyan.cyanbridge.shared.ui.knowledge.KnowledgeVaultBackend
import kotlinx.cinterop.BooleanVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import platform.Foundation.NSURL
import platform.Foundation.NSURLBookmarkResolutionWithoutUI
import platform.UIKit.UIDocumentPickerDelegateProtocol
import platform.UIKit.UIDocumentPickerViewController
import platform.UniformTypeIdentifiers.UTTypeFolder
import platform.darwin.NSObject
import kotlin.coroutines.resume
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Folders chosen in the document picker, kept as access tokens: the URL's bookmark (implicitly security-scoped on iOS),
 * base64, behind [TOKEN_PREFIX] so it is never mistaken for an Android content URI restored from a backup.
 */
@OptIn(ExperimentalForeignApi::class, ExperimentalEncodingApi::class)
internal object IosFolderBookmarks {
    const val TOKEN_PREFIX = "ios-bookmark:"

    fun isToken(value: String?): Boolean = value?.startsWith(TOKEN_PREFIX) == true

    /** A token for [url]. Call it while the picker's URL is fresh: the bookmark carries its security scope. */
    fun tokenFor(url: NSURL): String? {
        val scoped = url.startAccessingSecurityScopedResource()
        try {
            val data = url.bookmarkDataWithOptions(0uL, null, null, null) ?: return null
            return TOKEN_PREFIX + Base64.encode(data.toKotlinBytes())
        } finally {
            if (scoped) url.stopAccessingSecurityScopedResource()
        }
    }

    /** The folder's URL now, plus a fresh token when the bookmark went stale (moved, renamed). */
    class Resolved(val url: NSURL, val refreshedToken: String?)

    fun resolve(token: String): Resolved? {
        if (!isToken(token)) return null
        val bytes = runCatching { Base64.decode(token.removePrefix(TOKEN_PREFIX)) }.getOrNull() ?: return null
        return memScoped {
            val stale = alloc<BooleanVar>()
            val url = NSURL.URLByResolvingBookmarkData(bytes.toNSData(), NSURLBookmarkResolutionWithoutUI, null, stale.ptr, null)
            url?.let { Resolved(it, if (stale.value) tokenFor(it) else null) }
        }
    }

    /**
     * Runs [block] with the folder's path while its security scope is held (start and stop always balanced). Null when
     * the token no longer resolves to a folder path.
     */
    fun <T> withAccess(token: String, onRefreshed: (String) -> Unit = {}, block: (path: String) -> T): T? {
        val resolved = resolve(token) ?: return null
        resolved.refreshedToken?.let(onRefreshed)
        val url = resolved.url
        val path = url.path ?: return null
        val scoped = url.startAccessingSecurityScopedResource()
        try {
            return block(path)
        } finally {
            if (scoped) url.stopAccessingSecurityScopedResource()
        }
    }
}

/**
 * Notes ▸ Obsidian sync on iOS (Android: KnowledgeIntegrationsDestination + SafKnowledgeRepository +
 * KnowledgeImportCoordinator.syncObsidian + KnowledgeSyncWorker). The vault is a folder chosen in the document picker:
 * MemoryPrefs.Knowledge.obsidianTreeUri keeps its bookmark token (for a vault CyanBridge created, the parent folder's),
 * obsidianRootDocumentId the vault folder's name inside that parent, as Android keeps the parent tree and the vault's
 * document id. Notes are addressed by their path inside the vault.
 *
 * Not on iOS: the overnight cloud tag enrichment (Android NightlyNoteEnricher), so [cloudEnrichmentAvailable] is false,
 * and background work; periodic sync runs when the app or the notes list opens ([syncIfDue]).
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosKnowledgeIntegration(
    private val chunks: () -> KnowledgeChunkStore = { RoomKnowledgeChunkStore(iosAppDatabase.memoryChunkDao()) },
) : SharedKnowledgePlatform {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val syncMutex = Mutex()
    private var periodicSyncRunning = false
    private var pickerDelegate: FolderPickerDelegate? = null

    override val cloudEnrichmentAvailable: Boolean = false

    override val backend: KnowledgeVaultBackend = object : KnowledgeVaultBackend {
        override fun hasWritableAccess(treeUri: String): Boolean =
            withFolder(treeUri) { IosVaultFiles.isWritableDirectory(it) } == true

        // iOS keeps the bookmark's access; there is nothing to persist beyond checking it still works.
        override fun persistAccess(treeUri: String): Boolean = hasWritableAccess(treeUri)

        override fun displayNameOf(treeUri: String): String? =
            IosFolderBookmarks.resolve(treeUri)?.url?.lastPathComponent?.takeIf { it.isNotBlank() }

        override suspend fun createVault(parentTreeUri: String, name: String): String {
            val created: String? = withContext(Dispatchers.IO) {
                try {
                    withFolder(parentTreeUri) { parent -> IosVaultFiles.createVault(parent, name) }
                } catch (refused: VaultFileException) {
                    val message = if (refused is VaultFileException.NotWritable) {
                        getString(Res.string.i18n_knowledge_needs_parent_access)
                    } else {
                        localized(refused)
                    }
                    throw IllegalStateException(message, refused)
                }
            }
            if (created == null) throw IllegalStateException(getString(Res.string.i18n_knowledge_needs_parent_access))
            Knowledge.obsidianTreeUri.set(parentTreeUri)
            Knowledge.obsidianRootDocumentId.set(created)
            Knowledge.obsidianDisplayName.set(created)
            return created
        }

        override suspend fun sync(): String? = syncVault()?.summary()

        override fun scheduleSync() = syncIfDue()
    }

    override suspend fun pickFolder(): String? = suspendCancellableCoroutine { continuation ->
        val presenter = IosMediaPlatform.topViewController()
        if (presenter == null) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        val picker = UIDocumentPickerViewController(forOpeningContentTypes = listOf(UTTypeFolder), asCopy = false)
        picker.allowsMultipleSelection = false
        // Android opens the picker at the connected vault.
        storedToken()?.let(IosFolderBookmarks::resolve)?.url?.let { picker.directoryURL = it }
        val delegate = FolderPickerDelegate { url ->
            pickerDelegate = null
            val token = url?.let(IosFolderBookmarks::tokenFor)
            if (continuation.isActive) continuation.resume(token)
        }
        pickerDelegate = delegate // UIDocumentPickerViewController holds its delegate weakly.
        picker.delegate = delegate
        presenter.presentViewController(picker, animated = true, completion = null)
    }

    override fun isVaultConnected(): Boolean = storedToken() != null

    override suspend fun obsidianNotes(): List<NoteSummary> = withContext(Dispatchers.IO) {
        withVaultRoot { root ->
            IosVaultFiles.listMarkdown(root).mapNotNull { entry ->
                val text = IosVaultFiles.readText(entry.path) ?: return@mapNotNull null
                val draft = ObsidianMarkdownCodec.parse(entry.name, text)
                NoteSummary(
                    id = entry.relativePath.hashCode().toLong(),
                    title = draft.title,
                    summary = draft.body,
                    createdAt = entry.lastModified,
                    source = NoteSource.OBSIDIAN,
                    externalId = entry.relativePath,
                )
            }
        }.orEmpty()
    }

    override suspend fun readNote(externalId: String): String = withContext(Dispatchers.IO) {
        withVaultRoot { root ->
            externalId.takeIf { isSafeRelativePath(it) }?.let { IosVaultFiles.readText("$root/$it") }
        } ?: throw IllegalStateException(getString(Res.string.i18n_knowledge_note_unreadable))
    }

    override suspend fun saveNote(existingExternalId: String?, title: String, markdown: String): String =
        withContext(Dispatchers.IO) {
            val existing = existingExternalId?.takeIf { isSafeRelativePath(it) }
            val saved = try {
                withVaultRoot { root -> IosVaultFiles.saveNote(root, existing, title, markdown) }
            } catch (refused: VaultFileException) {
                throw IllegalStateException(localized(refused), refused)
            }
            saved ?: throw IllegalStateException(getString(Res.string.i18n_knowledge_write_access_lost))
        }

    override suspend fun syncVault(): KnowledgeImportResult? = syncMutex.withLock {
        if (!isVaultConnected()) return@withLock null
        val now = platformCurrentTimeMillis()
        val documents = withContext(Dispatchers.IO) {
            withVaultRoot { root ->
                IosVaultFiles.listMarkdown(root).mapNotNull { entry ->
                    val text = IosVaultFiles.readText(entry.path) ?: return@mapNotNull null
                    KnowledgeDocument(
                        source = KnowledgeSource.OBSIDIAN,
                        sourceId = entry.relativePath,
                        title = entry.name.removeSuffix(".md"),
                        text = text,
                        updatedAtMs = entry.lastModified.takeIf { it > 0 } ?: now,
                        userAuthoredText = text,
                    )
                }
            }
        } ?: throw IllegalStateException(getString(Res.string.i18n_knowledge_access_lost))
        val indexed = SharedKnowledgeIndex.replaceSource(chunks(), KnowledgeSource.OBSIDIAN, documents, now)
        KnowledgeImportResult(KnowledgeSource.OBSIDIAN, documents.size, indexed)
    }

    override fun syncIfDue() {
        if (periodicSyncRunning || !Knowledge.autoSync.get() || !isVaultConnected()) return
        if (platformCurrentTimeMillis() - Knowledge.lastSyncMs.get() < PERIODIC_SYNC_INTERVAL_MS) return
        periodicSyncRunning = true
        scope.launch {
            try {
                // Android KnowledgeSyncWorker: a failure is retried later, so only a finished sync is recorded.
                runCatching { syncVault() }
                    .onSuccess { result ->
                        if (result != null) {
                            Knowledge.lastSyncMs.set(platformCurrentTimeMillis())
                            Knowledge.lastSummary.set(result.summary().take(500))
                        }
                    }
                    .onFailure { PlatformLogger.w(TAG, "Periodic Obsidian sync failed: ${it.message}") }
            } finally {
                periodicSyncRunning = false
            }
        }
    }

    private fun storedToken(): String? = Knowledge.obsidianTreeUri.get()?.takeIf { IosFolderBookmarks.isToken(it) }

    /** Runs [block] in a folder the user granted; a stale bookmark of the connected vault is refreshed in place. */
    private fun <T> withFolder(token: String, block: (path: String) -> T): T? =
        IosFolderBookmarks.withAccess(
            token,
            onRefreshed = { fresh -> if (Knowledge.obsidianTreeUri.get() == token) Knowledge.obsidianTreeUri.set(fresh) },
            block = block,
        )

    /** Runs [block] in the connected vault's root folder; null when no vault is connected or it cannot be reached. */
    private fun <T> withVaultRoot(block: (root: String) -> T): T? {
        val token = storedToken() ?: return null
        val vaultFolder = Knowledge.obsidianRootDocumentId.get()?.takeIf { it.isNotBlank() && isSafeRelativePath(it) }
        return withFolder(token) { tree -> block(if (vaultFolder == null) tree else "$tree/$vaultFolder") }
    }

    private suspend fun localized(refused: VaultFileException): String = when (refused) {
        is VaultFileException.NotWritable -> getString(Res.string.i18n_knowledge_write_access_lost)
        is VaultFileException.FolderExists -> getString(Res.string.i18n_knowledge_folder_exists, refused.name)
        is VaultFileException.CreateFolderFailed -> getString(Res.string.i18n_knowledge_create_folder_failed)
        is VaultFileException.CreateManagedFolderFailed -> getString(Res.string.i18n_knowledge_create_managed_folder_failed)
        is VaultFileException.WriteFailed -> getString(Res.string.i18n_knowledge_write_failed)
        is VaultFileException.Unreadable -> getString(Res.string.i18n_knowledge_note_unreadable)
    }

    internal companion object {
        private const val TAG = "IosKnowledge"

        /** Android KnowledgeSyncWorker runs every 12 hours. */
        const val PERIODIC_SYNC_INTERVAL_MS = 12L * 60L * 60L * 1000L

        /** A path inside the vault: relative, no empty, `.` or `..` parts. */
        fun isSafeRelativePath(path: String): Boolean =
            path.isNotBlank() && !path.startsWith("/") && path.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }
}

private class FolderPickerDelegate(
    private val onPicked: (NSURL?) -> Unit,
) : NSObject(), UIDocumentPickerDelegateProtocol {
    override fun documentPicker(controller: UIDocumentPickerViewController, didPickDocumentsAtURLs: List<*>) {
        onPicked(didPickDocumentsAtURLs.firstOrNull() as? NSURL)
    }

    override fun documentPickerWasCancelled(controller: UIDocumentPickerViewController) = onPicked(null)
}
