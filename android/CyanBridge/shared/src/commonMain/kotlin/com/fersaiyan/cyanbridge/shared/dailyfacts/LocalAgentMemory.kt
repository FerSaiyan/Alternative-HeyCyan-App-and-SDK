package com.fersaiyan.cyanbridge.shared.dailyfacts

import com.fersaiyan.cyanbridge.shared.format.formatLocalDate
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis

/**
 * The local agent memory folder (Android: filesDir/local_agent_memory, iOS: Documents/local_agent_memory).
 * Paths are relative to that folder and use '/' on every platform.
 */
interface LocalAgentMemoryFiles {
    /** Text of [path]; "" when the file is missing or unreadable. */
    fun read(path: String): String

    /** Writes [text] to [path] (UTF-8), creating the parent folders. */
    fun write(path: String, text: String)

    fun exists(path: String): Boolean

    fun delete(path: String)

    /** Names of the entries directly inside [directory] ("" is the root); empty when it does not exist. */
    fun list(directory: String): List<String>
}

/**
 * Android LocalAgentMemoryStore's file layout. The names must stay identical on both platforms: the folder moves
 * between them in backups (cyanbridge_backup_v1/files/local_agent_memory/).
 */
object LocalAgentMemoryLayout {
    const val ROOT_DIRECTORY = "local_agent_memory"
    const val USER_FACTS = "USER_FACTS.md"
    const val AGENT_PERSONA = "AGENT_PERSONA.md"
    const val DAILY_FACTS_INDEX = "DAILY_FACTS.md"
    const val DAILY_FACTS_DIR = "daily_facts"
    const val CONFIRMED_DAILY_FACTS_DIR = "daily_facts_confirmed"
    const val DAILY_SUMMARIES_DIR = "daily_summaries"
    const val DAILY_BULLETS_DIR = "daily_bullets"
    const val USER_FACTS_CANDIDATES_DIR = "user_facts_candidates"
    const val SCREEN_CAPTURES_DIR = "screen_captures"

    fun dailyFacts(date: String) = "$DAILY_FACTS_DIR/${date.trim()}.md"
    fun confirmedDailyFacts(date: String) = "$CONFIRMED_DAILY_FACTS_DIR/${date.trim()}.md"
    fun dailySummary(date: String) = "$DAILY_SUMMARIES_DIR/${date.trim()}.md"
    fun dailyBullets(date: String) = "$DAILY_BULLETS_DIR/${date.trim()}.jsonl"
    fun userFactsCandidates(date: String) = "$USER_FACTS_CANDIDATES_DIR/${date.trim()}.md"
    fun screenCaptures(date: String) = "$SCREEN_CAPTURES_DIR/${date.trim()}.jsonl"
}

/**
 * Port of the parts of Android LocalAgentMemoryStore the daily facts review uses: seed files, and reads and writes
 * that respect the vault lock (a locked vault reads as empty and skips writes, as on Android).
 *
 * Android also mirrors each write into the encrypted memory vault; iOS has no vault payload store, so the Markdown
 * files are the only copy (Android keeps the same plaintext files for these sources too).
 */
class LocalAgentMemory(
    val files: LocalAgentMemoryFiles,
    private val isVaultLocked: () -> Boolean = { false },
    private val now: () -> Long = ::platformCurrentTimeMillis,
) {
    /** `yyyy-MM-dd` in the device's time zone. */
    fun today(): String = formatLocalDate(now())

    fun readText(path: String): String {
        if (isVaultLocked()) return ""
        return runCatching { files.read(path) }.getOrDefault("")
    }

    fun writeText(path: String, text: String) {
        if (isVaultLocked()) {
            PlatformLogger.w(TAG, "Vault locked; write skipped for ${path.substringAfterLast('/')}")
            return
        }
        files.write(path, text)
    }

    /** The same seed files and texts as Android LocalAgentMemoryStore.ensureSeedFiles. */
    fun ensureSeedFiles() {
        runCatching {
            seedIfMissing(LocalAgentMemoryLayout.USER_FACTS, "# User Facts\n\n- Name: \n- Preferences: \n\n")
            seedIfMissing(LocalAgentMemoryLayout.AGENT_PERSONA, "# Agent Persona\n\nPrecision with a pulse.\n\n")
            seedIfMissing(
                LocalAgentMemoryLayout.DAILY_FACTS_INDEX,
                "# Daily Facts\n\nThis folder stores day-by-day facts you want to confirm.\n\nSee: daily_facts/YYYY-MM-DD.md\n",
            )
            val todayDate = today()
            seedIfMissing(LocalAgentMemoryLayout.dailyFacts(todayDate), "# Daily facts ($todayDate)\n\n- \n")
            seedIfMissing(LocalAgentMemoryLayout.confirmedDailyFacts(todayDate), "# Confirmed daily facts ($todayDate)\n\n- \n")
            seedIfMissing(
                LocalAgentMemoryLayout.dailySummary(todayDate),
                "# Daily Summary ($todayDate)\n\n(Generate from Settings -> View today's daily summary -> Regenerate)\n",
            )
            seedIfMissing(LocalAgentMemoryLayout.userFactsCandidates(todayDate), "# Candidate user facts ($todayDate)\n\n- \n")
        }.onFailure {
            PlatformLogger.w(TAG, "Failed to seed memory files: ${it.message}")
        }
    }

    private fun seedIfMissing(path: String, defaultText: String) {
        if (readText(path).isBlank()) writeText(path, defaultText)
    }

    private companion object {
        const val TAG = "LocalAgentMemory"
    }
}
