package com.fersaiyan.cyanbridge.shared.ui.knowledge

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs.Knowledge
import kotlinx.coroutines.launch
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import org.jetbrains.compose.resources.getString

data class ObsidianVaultUi(val treeUri: String, val displayName: String?, val writable: Boolean)

/** Folder access and indexing for an Obsidian / Markdown vault (Android: the Storage Access Framework). */
interface KnowledgeVaultBackend {
    fun hasWritableAccess(treeUri: String): Boolean

    /** Keeps read/write access to [treeUri]; false when it was not granted. */
    fun persistAccess(treeUri: String): Boolean
    fun displayNameOf(treeUri: String): String?

    /** Creates a vault folder named [name] under [parentTreeUri] and connects it; returns its display name. */
    suspend fun createVault(parentTreeUri: String, name: String): String

    /** Indexes the connected vault; null when none is connected. */
    suspend fun sync(): String?
    fun scheduleSync()
}

class KnowledgeIntegrationsViewModel(private val backend: KnowledgeVaultBackend) : ViewModel() {
    var status by mutableStateOf("")
        private set
    var busy by mutableStateOf(false)
        private set
    var newVaultName by mutableStateOf("CyanBridge Vault")
    var vault by mutableStateOf<ObsidianVaultUi?>(null)
        private set
    var autoSync by mutableStateOf(false)
        private set
    var cloudEnrichment by mutableStateOf(false)
        private set
    var lastSummary by mutableStateOf("")
        private set

    init {
        backend.scheduleSync()
        reload()
        viewModelScope.launch {
            val ready = getString(Res.string.i18n_knowledge_ready)
            if (status.isEmpty()) status = ready
        }
    }

    private fun reload() {
        vault = Knowledge.obsidianTreeUri.get()?.takeIf { it.isNotBlank() }?.let { tree ->
            ObsidianVaultUi(tree, Knowledge.obsidianDisplayName.get()?.takeIf { it.isNotBlank() }, backend.hasWritableAccess(tree))
        }
        autoSync = Knowledge.autoSync.get()
        cloudEnrichment = Knowledge.allowCloudEnrichment.get()
        lastSummary = Knowledge.lastSummary.get()
    }

    fun updateAutoSync(enabled: Boolean) {
        Knowledge.autoSync.set(enabled)
        backend.scheduleSync()
        reload()
    }

    fun updateCloudEnrichment(enabled: Boolean) {
        Knowledge.allowCloudEnrichment.set(enabled)
        reload()
    }

    fun disconnect() {
        setVault(null, null, null)
        reload()
        viewModelScope.launch { status = getString(Res.string.i18n_knowledge_disconnected) }
    }

    fun connectExisting(treeUri: String) {
        if (!backend.persistAccess(treeUri)) {
            viewModelScope.launch { status = getString(Res.string.i18n_knowledge_needs_access) }
            return
        }
        setVault(treeUri, null, backend.displayNameOf(treeUri))
        reload()
        viewModelScope.launch {
            status = getString(Res.string.i18n_knowledge_connected)
            syncNow()
        }
    }

    fun createUnder(parentTreeUri: String) {
        if (!backend.persistAccess(parentTreeUri)) {
            viewModelScope.launch { status = getString(Res.string.i18n_knowledge_needs_parent_access) }
            return
        }
        viewModelScope.launch {
            busy = true
            status = getString(Res.string.i18n_knowledge_creating)
            val result = runCatching { backend.createVault(parentTreeUri, newVaultName) }
            result.onSuccess { name ->
                status = getString(Res.string.i18n_knowledge_created, name)
                reload()
                backend.scheduleSync()
            }.onFailure {
                status = getString(Res.string.i18n_knowledge_create_failed, it.message ?: getString(Res.string.i18n_knowledge_unknown_error))
            }
            busy = false
            if (result.isSuccess) syncNow()
        }
    }

    fun syncNow() {
        viewModelScope.launch {
            busy = true
            status = getString(Res.string.i18n_knowledge_syncing)
            status = runCatching { backend.sync() }.fold(
                onSuccess = { it ?: getString(Res.string.i18n_knowledge_no_vault) },
                onFailure = { getString(Res.string.i18n_knowledge_sync_failed, it.message ?: getString(Res.string.i18n_knowledge_unknown_error)) },
            )
            Knowledge.lastSyncMs.set(platformCurrentTimeMillis())
            Knowledge.lastSummary.set(status.take(500))
            busy = false
            reload()
        }
    }

    private fun setVault(treeUri: String?, rootDocumentId: String?, displayName: String?) {
        Knowledge.obsidianTreeUri.set(treeUri)
        Knowledge.obsidianRootDocumentId.set(rootDocumentId)
        Knowledge.obsidianDisplayName.set(displayName)
    }
}
