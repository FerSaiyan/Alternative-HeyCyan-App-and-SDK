package com.fersaiyan.cyanbridge.shared.memoryvault

import com.fersaiyan.cyanbridge.data.local.AppDatabase
import com.fersaiyan.cyanbridge.data.local.entity.VaultLockStateEntity

/**
 * The memory vault's table upkeep on hosts that use the shared database directly (iOS), with the statements of
 * Android's MemoryVaultService (resetAllVaultTables, deleteMemoryRef, deleteAllScreenOcrArtifacts).
 */
class MemoryVaultMaintenance(private val database: AppDatabase) {
    /** Removes encrypted payloads, keys, policies, embeddings, index and sync state, modes, lock state. */
    suspend fun resetAllVaultTables() {
        val dao = database.memoryVaultDao()
        dao.deleteAllSyncQueue()
        dao.deleteAllSyncPayloads()
        dao.deleteAllEmbeddings()
        dao.deleteAllIndexState()
        dao.deleteAllPolicies()
        dao.deleteAllVaultItems()
        dao.deleteAllVaultKeys()
        dao.deleteAllMigrationState()
        dao.deleteAllModePreferences()
        dao.deleteAllLockState()
    }

    /** One memory and its key, policy, embedding and queued sync. */
    suspend fun deleteMemoryRef(memoryRef: String, nowMs: Long) {
        val dao = database.memoryVaultDao()
        val item = dao.getVaultItem(memoryRef)
        dao.deleteVaultItem(memoryRef)
        item?.let { dao.deleteVaultKey(it.keyRef) }
        dao.deletePolicy(memoryRef)
        dao.deleteEmbedding(memoryRef)
        dao.cancelQueueForMemoryRef(memoryRef, newStatus = "cancelled_policy", reason = "Memory deleted locally", updatedAt = nowMs)
    }

    /** The passive OCR snapshots' vault entries and search chunks. */
    suspend fun deleteAllScreenOcrArtifacts(nowMs: Long) {
        database.memoryVaultDao().listMemoryRefsByPrefix("file:screen_captures/%").forEach { deleteMemoryRef(it, nowMs) }
        database.memoryChunkDao().deleteBySource("screen_capture")
    }

    suspend fun saveLockState(isLocked: Boolean, requiresPassphrase: Boolean, lockedAt: Long, lastUnlockedAt: Long) {
        database.memoryVaultDao().upsertLockState(
            VaultLockStateEntity(
                isLocked = isLocked,
                requiresPassphrase = requiresPassphrase,
                lockedAt = lockedAt,
                lastUnlockedAt = lastUnlockedAt,
            ),
        )
    }

    suspend fun deleteLockState() = database.memoryVaultDao().deleteAllLockState()
}
