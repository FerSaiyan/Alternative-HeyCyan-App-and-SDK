package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.dailyfacts.IosLocalAgentMemoryFiles
import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemory
import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemoryLayout
import com.fersaiyan.cyanbridge.shared.dailyfacts.MemoryPrefsDailyFacts

/**
 * The app's local agent memory on iOS (Android: LocalAgentMemoryStore over filesDir/local_agent_memory): one folder,
 * Documents/local_agent_memory, with Android's layout, read and written through [memory], which honours the vault lock
 * (`memory_vault_lock_state/locked`) like Android.
 */
internal object IosLocalAgentMemory {
    val files = IosLocalAgentMemoryFiles()

    val memory = LocalAgentMemory(files, isVaultLocked = { MemoryPrefsDailyFacts.vaultLocked })

    /** Android LocalAgentMemoryStore.ensureSeedFiles (also run after a vault reset). */
    fun ensureSeedFiles() = memory.ensureSeedFiles()

    /** Android LocalAgentMemoryStore.deleteAllPassiveCapture's folder part: empties screen_captures/ (iOS never fills it). */
    fun deletePassiveCaptureFiles() = files.delete(LocalAgentMemoryLayout.SCREEN_CAPTURES_DIR)

    /** Removes the whole folder (Android LocalDataClearer / backup import delete local_agent_memory). */
    fun deleteAll() = files.delete("")

    /** Absolute path of the folder, for the data backup (cyanbridge_backup_v1/files/local_agent_memory/). */
    val rootPath: String get() = IosLocalAgentMemoryFiles.defaultRoot()
}
