package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.dailyfacts.IosLocalAgentMemoryFiles
import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemory
import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemoryLayout
import com.fersaiyan.cyanbridge.shared.dailyfacts.MemoryPrefsDailyFacts
import com.fersaiyan.cyanbridge.shared.memorycontext.QuestionMemory
import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs

/**
 * The app's local agent memory on iOS (Android: LocalAgentMemoryStore over filesDir/local_agent_memory): one folder,
 * Documents/local_agent_memory, with Android's layout, read and written through [memory], which honours the vault lock
 * (`memory_vault_lock_state/locked`) like Android.
 */
internal object IosLocalAgentMemory {
    val files = IosLocalAgentMemoryFiles()

    val memory = LocalAgentMemory(files, isVaultLocked = { MemoryPrefsDailyFacts.vaultLocked })

    private val questions = QuestionMemory(
        memory = memory,
        privacyMode = { MemoryPrefs.MemoryMode.mode.get() },
        summaryGeneratedAtMs = { date -> MemoryPrefs.DailySummary.lastGeneratedAtMs[date.trim()].get() },
    )

    /**
     * Android ProSubscriptionAiPrefs.memoryAllowedFor: the on-device model always gets the user's memory; anything that
     * leaves the iPhone (Pro, free cloud, a custom server) only with Settings ▸ Pro ▸ "Use my memory with cloud models".
     */
    private fun allowed(onDevice: Boolean): Boolean = onDevice || ProPrefs.Ai.memoryForCloud.get()

    /** The memory a recorded question's system turn carries; "" when not allowed or there is none. */
    fun spokenCore(onDevice: Boolean): String = if (allowed(onDevice)) questions.spokenCore() else ""

    /** The memory system turn of a transcribed question; "" when not allowed. */
    fun forTranscript(question: String, onDevice: Boolean): String = if (allowed(onDevice)) questions.forTranscript(question) else ""

    /** Android LocalAgentMemoryStore.ensureSeedFiles (also run after a vault reset). */
    fun ensureSeedFiles() = memory.ensureSeedFiles()

    /** Android LocalAgentMemoryStore.deleteAllPassiveCapture's folder part: empties screen_captures/ (iOS never fills it). */
    fun deletePassiveCaptureFiles() = files.delete(LocalAgentMemoryLayout.SCREEN_CAPTURES_DIR)

    /** Removes the whole folder (Android LocalDataClearer / backup import delete local_agent_memory). */
    fun deleteAll() = files.delete("")

    /** Absolute path of the folder, for the data backup (cyanbridge_backup_v1/files/local_agent_memory/). */
    val rootPath: String get() = IosLocalAgentMemoryFiles.defaultRoot()
}
