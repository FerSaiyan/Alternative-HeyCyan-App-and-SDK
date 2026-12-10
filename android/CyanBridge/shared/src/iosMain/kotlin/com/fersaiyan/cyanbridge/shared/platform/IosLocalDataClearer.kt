package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.data.local.AppDatabase
import com.fersaiyan.cyanbridge.data.local.iosAppDatabase
import com.fersaiyan.cyanbridge.shared.memoryvault.MemoryVaultMaintenance
import com.fersaiyan.cyanbridge.shared.persistence.ChatRepository
import com.fersaiyan.cyanbridge.shared.persistence.NotesRepository
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.MediaPrefs
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs
import com.fersaiyan.cyanbridge.shared.voiceprofile.IosVoiceProfile
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager

/**
 * Settings ▸ Data ▸ Clear local data, and the first step of an import (Android: LocalDataClearer.clearAll): stops a
 * meeting recording, then deletes chats, notes, meeting recordings, local agent memory files, the memory vault
 * (tables, lock and keys), the voice profile and the privacy and meeting capture settings. Synced glasses photos and
 * videos stay, as Android leaves the gallery alone. Each step runs even when an earlier one failed.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosLocalDataClearer(
    private val chatRepository: ChatRepository,
    private val notesRepository: NotesRepository,
    private val meetingRecorder: IosMeetingRecorder,
    private val database: AppDatabase = iosAppDatabase,
) {
    data class Result(val deletedFiles: Int, val errors: List<String>)

    suspend fun clearAll(): Result {
        val errors = mutableListOf<String>()
        val prefs = IosPrefsDomainStore()

        // Stop any ongoing recording first; its file goes with the other recordings.
        val deletedFiles = runCatching { withContext(Dispatchers.Main) { deleteRecordings() } }.getOrElse {
            errors += "delete_recordings_failed: ${it.message}"
            0
        }

        runCatching {
            chatRepository.getAllChats().forEach { chatRepository.deleteChat(it.id) }
        }.onFailure { errors += "chatstore_clear_failed: ${it.message}" }

        // Android: database.clearAllTables() (iOS keeps notes outside the database).
        runCatching {
            database.messageDao().deleteAllMessages()
            database.chatDao().deleteAllChats()
            database.memoryChunkDao().deleteAll()
            database.pendingActionDao().clearAll()
            notesRepository.getAllNotes().forEach { notesRepository.deleteNote(it.id) }
            prefs.clear(AppPrefs.NoteTags.storeName)
        }.onFailure { errors += "db_clear_failed: ${it.message}" }

        runCatching {
            NSFileManager.defaultManager.removeItemAtPath(backupMemoryRoot(), error = null)
            check(!backupIsDirectory(backupMemoryRoot())) { "the memory folder is still there" }
        }.onFailure { errors += "delete_memory_files_failed: ${it.message}" }

        runCatching { withContext(Dispatchers.Main) { IosVoiceProfile.delete() } }
            .onFailure { errors += "delete_voice_profile_failed: ${it.message}" }

        runCatching {
            MemoryVaultMaintenance(database).resetAllVaultTables()
            IosVaultLock.clearAll()
            // The plain memory items an earlier iOS build kept (IosMemoryVaultRepository).
            prefs.clear(MEMORY_ITEMS_STORE)
        }.onFailure { errors += "vault_reset_failed: ${it.message}" }

        runCatching { prefs.clear(MemoryPrefs.Privacy.storeName) }
            .onFailure { errors += "privacy_prefs_clear_failed: ${it.message}" }

        runCatching { prefs.clear(MediaPrefs.MeetingCapture.storeName) }
            .onFailure { errors += "meeting_capture_prefs_clear_failed: ${it.message}" }

        return Result(deletedFiles = deletedFiles, errors = errors)
    }

    /** Stops capture, deletes every listed recording, then anything left in the folder. Returns the files removed. */
    private suspend fun deleteRecordings(): Int {
        val directory = meetingRecorder.recordingsDirectory
        val before = backupListFiles(directory).size
        meetingRecorder.deleteAll()
        NSFileManager.defaultManager.removeItemAtPath(directory, error = null)
        check(!backupIsDirectory(directory)) { "the recordings folder is still there" }
        return before
    }

    private companion object {
        const val MEMORY_ITEMS_STORE = "cyanbridge_memory"
    }
}
