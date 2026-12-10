package com.fersaiyan.cyanbridge.shared.dailyfacts

import com.fersaiyan.cyanbridge.shared.chat.ChatMessage
import com.fersaiyan.cyanbridge.shared.chat.ChatRepository
import com.fersaiyan.cyanbridge.shared.chat.ChatRole
import com.fersaiyan.cyanbridge.shared.chat.ChatThread

/** The memory folder as a map of relative path to text. */
internal class InMemoryAgentFiles : LocalAgentMemoryFiles {
    val files = LinkedHashMap<String, String>()

    override fun read(path: String): String = files[path].orEmpty()

    override fun write(path: String, text: String) {
        files[path] = text
    }

    override fun exists(path: String): Boolean = path in files

    override fun delete(path: String) {
        files.remove(path)
    }

    override fun list(directory: String): List<String> {
        val prefix = if (directory.isEmpty()) "" else "$directory/"
        return files.keys.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix).substringBefore('/') }.distinct()
    }
}

/** [DailyFactsPrefs] with Android's defaults, kept in memory (commonTest must not open platform preferences). */
internal class FakeDailyFactsPrefs : DailyFactsPrefs {
    var retentionDays = 7
    val statuses = mutableMapOf<String, String>()
    override fun screenOcrRetentionDays() = retentionDays
    override var reviewThreadMapJson: String = "{}"
    override fun enrichmentStatus(date: String) = statuses[date] ?: "COLLECTING"
    override fun setEnrichmentStatus(date: String, status: String) {
        statuses[date] = status
    }
    override var autoSaveDailyFacts: Boolean = true
    override var extractUserFactCandidates: Boolean = true
    override var lastExtractAtMs: Long = 0L
    override var vaultLocked: Boolean = false
}

internal class FakeReviewChats : ChatRepository {
    val threads = mutableListOf<ChatThread>()
    val messages = mutableListOf<ChatMessage>()

    override suspend fun listThreads() = threads.toList()
    override suspend fun listNonEmptyThreads() = threads.filter { t -> messages.any { it.chatId == t.id } }
    override suspend fun getThread(chatId: String) = threads.firstOrNull { it.id == chatId }
    override suspend fun createThread(title: String?, nowMs: Long) =
        ChatThread("chat-${threads.size + 1}", title ?: "New chat", nowMs, nowMs).also { threads += it }
    override suspend fun listMessages(chatId: String) = messages.filter { it.chatId == chatId }
    override suspend fun addMessage(chatId: String, role: ChatRole, content: String, nowMs: Long) =
        ChatMessage("m${messages.size + 1}", chatId, role, content, nowMs).also { messages += it }
    override suspend fun updateThreadTitle(chatId: String, title: String, nowMs: Long) = false
    override suspend fun deleteThread(chatId: String) {
        threads.removeAll { it.id == chatId }
        messages.removeAll { it.chatId == chatId }
    }
    override suspend fun clearAll() {
        threads.clear()
        messages.clear()
    }

    fun assistantTexts(chatId: String) = messages.filter { it.chatId == chatId && it.role == ChatRole.ASSISTANT }.map { it.content }
}

internal const val DAY = "2026-12-08"

internal fun memoryOf(files: InMemoryAgentFiles, prefs: FakeDailyFactsPrefs) =
    LocalAgentMemory(files, isVaultLocked = { prefs.vaultLocked })
