package com.fersaiyan.cyanbridge.shared.backup

import com.fersaiyan.cyanbridge.shared.persistence.ChatEntity
import com.fersaiyan.cyanbridge.shared.persistence.ChatMessageEntity
import com.fersaiyan.cyanbridge.shared.persistence.NoteEntity
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** What a backup export or import moved; Android's toasts name the first five. */
data class BackupCounts(
    val threadCount: Int = 0,
    val messageCount: Int = 0,
    val memoryFileCount: Int = 0,
    val recordingFileCount: Int = 0,
    val vaultItemCount: Int = 0,
    val prefsFileCount: Int = 0,
    val noteCount: Int = 0,
)

/** A chat as Android's chats.json stores it. Optional numbers keep Android's opt* defaults for the restore. */
data class BackupThread(
    val id: String,
    val title: String,
    val createdAt: Long?,
    val updatedAt: Long?,
    val messages: List<BackupMessage>,
)

/** [role] is Android's ChatRole name ("USER" or "ASSISTANT") as written; the restore maps unknown roles to USER. */
data class BackupMessage(val role: String, val content: String, val createdAt: Long?)

/** A restored chat and its messages, ready for the chat repository. */
data class RestoredChat(val chat: ChatEntity, val messages: List<ChatMessageEntity>)

/**
 * Android 2.6.1's local data backup (app/.../privacy/LocalDataBackupManager): a ZIP whose entries live under
 * `cyanbridge_backup_v1/`. iOS writes the same entries, plus `notes.json` for its notes (Android ignores unknown
 * entries) and `"platform": "ios"` in the manifest (Android never reads the manifest).
 */
object LocalDataBackupFormat {
    const val ROOT = "cyanbridge_backup_v1/"
    const val MANIFEST_ENTRY = ROOT + "manifest.json"
    const val CHATS_ENTRY = ROOT + "chats.json"
    const val PREFS_ENTRY = ROOT + "prefs.json"
    const val NOTES_ENTRY = ROOT + "notes.json"
    const val MEMORY_PREFIX = ROOT + "files/local_agent_memory/"
    const val RECORDINGS_PREFIX = ROOT + "external/recordings/"
    const val VAULT_ENTRY = ROOT + "vault/vault_snapshot.json"

    const val FORMAT = "cyanbridge_backup"
    const val VERSION = 1
    const val PLATFORM_IOS = "ios"
    const val NEW_CHAT_TITLE = "New chat"

    internal val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        prettyPrint = true
    }

    /** Android's isSafeRelativePath: relative, no empty or ".." segment. */
    fun isSafeRelativePath(path: String): Boolean {
        if (path.isBlank()) return false
        if (path.startsWith("/")) return false
        return !path.split('/').any { it == ".." || it.isBlank() }
    }

    // ── manifest.json ──

    fun manifestJson(createdAtMs: Long, platform: String?): String = json.encodeToString(
        JsonElement.serializer(),
        buildJsonObject {
            put("format", FORMAT)
            put("version", VERSION)
            put("created_at_ms", createdAtMs)
            if (platform != null) put("platform", platform)
        },
    )

    /** The platform that wrote the backup; null for Android (its manifest has no platform). */
    fun manifestPlatform(text: String?): String? =
        text?.let(::parseObject)?.optStringOrNull("platform")?.takeIf { it.isNotBlank() }

    // ── chats.json ──

    /** Android's buildChatsJson: threads by creation, messages by time, and the message count. */
    fun chatsJson(threads: List<BackupThread>): String {
        var messageCount = 0
        val sorted = threads.sortedBy { it.createdAt ?: 0L }
        val root = buildJsonObject {
            putJsonArray("threads") {
                sorted.forEach { thread ->
                    addJsonObject {
                        put("id", thread.id)
                        put("title", thread.title)
                        put("created_at", thread.createdAt ?: 0L)
                        put("updated_at", thread.updatedAt ?: thread.createdAt ?: 0L)
                    }
                }
            }
            putJsonObject("messages") {
                sorted.forEach { thread ->
                    putJsonArray(thread.id) {
                        thread.messages.sortedBy { it.createdAt ?: 0L }.forEach { message ->
                            addJsonObject {
                                put("role", message.role)
                                put("content", message.content)
                                put("created_at", message.createdAt ?: 0L)
                            }
                            messageCount++
                        }
                    }
                }
            }
            put("message_count", messageCount)
        }
        return json.encodeToString(JsonElement.serializer(), root)
    }

    /** Threads and messages of an Android or iOS chats.json; missing fields stay null like Android's opt* reads. */
    fun parseChats(text: String): List<BackupThread> {
        val root = parseObject(text) ?: return emptyList()
        val threads = root["threads"] as? JsonArray ?: return emptyList()
        val messagesByThread = root["messages"] as? JsonObject ?: JsonObject(emptyMap())
        return threads.mapNotNull { element ->
            val thread = element as? JsonObject ?: return@mapNotNull null
            val id = thread.optString("id")
            BackupThread(
                id = id,
                title = thread.optString("title"),
                createdAt = thread.optLongOrNull("created_at"),
                updatedAt = thread.optLongOrNull("updated_at"),
                messages = (messagesByThread[id] as? JsonArray).orEmpty().mapNotNull { messageElement ->
                    val message = messageElement as? JsonObject ?: return@mapNotNull null
                    BackupMessage(
                        role = message.optString("role"),
                        content = message.optString("content"),
                        createdAt = message.optLongOrNull("created_at"),
                    )
                },
            )
        }
    }

    /**
     * Android's restoreChats on the iOS chat store: one new chat per backup chat (ids are new, so nothing collides
     * with [takenChatIds]), blank messages skipped, unknown roles stored as the user's, the backup title kept.
     * updatedAt ends where Android's ChatStore leaves it: the last message's time (or the creation time), moved to
     * the backup's updatedAt only when the title had to be restored over an automatic one.
     */
    fun planChatRestore(threads: List<BackupThread>, nowMs: Long, takenChatIds: Set<String> = emptySet()): List<RestoredChat> {
        val used = takenChatIds.toMutableSet()
        return threads.map { thread ->
            val title = thread.title.ifBlank { NEW_CHAT_TITLE }
            val createdAt = thread.createdAt ?: nowMs
            val updatedAt = thread.updatedAt ?: createdAt
            var chatId = "ios-$createdAt"
            var suffix = 1
            while (!used.add(chatId)) chatId = "ios-$createdAt-${suffix++}"

            var autoTitled = false
            val messages = thread.messages.mapIndexedNotNull { index, message ->
                val content = message.content.trim()
                if (content.isBlank()) return@mapIndexedNotNull null
                val assistant = message.role.trim().uppercase() == "ASSISTANT"
                if (!assistant && title == NEW_CHAT_TITLE) autoTitled = true
                ChatMessageEntity(
                    id = "$chatId-m$index",
                    chatId = chatId,
                    role = if (assistant) "assistant" else "user",
                    content = content,
                    timestamp = message.createdAt ?: updatedAt,
                )
            }
            val afterMessages = messages.lastOrNull()?.timestamp ?: createdAt
            val finalUpdatedAt = if (autoTitled) maxOf(afterMessages, updatedAt) else afterMessages
            RestoredChat(ChatEntity(chatId, title, createdAt, finalUpdatedAt), messages)
        }
    }

    /** iOS chats as backup threads (roles written as Android's ChatRole names). */
    fun toBackupThreads(chats: List<Pair<ChatEntity, List<ChatMessageEntity>>>): List<BackupThread> = chats.map { (chat, messages) ->
        BackupThread(
            id = chat.id,
            title = chat.title,
            createdAt = chat.createdAt,
            updatedAt = chat.updatedAt,
            messages = messages.map { message ->
                BackupMessage(
                    role = if (message.role.equals("assistant", ignoreCase = true)) "ASSISTANT" else "USER",
                    content = message.content,
                    createdAt = message.timestamp,
                )
            },
        )
    }

    // ── notes.json (iOS only) ──

    fun notesJson(notes: List<NoteEntity>): String = json.encodeToString(
        JsonElement.serializer(),
        buildJsonObject {
            putJsonArray("notes") {
                notes.sortedBy { it.createdAt }.forEach { note ->
                    addJsonObject {
                        put("id", note.id)
                        put("title", note.title)
                        put("content", note.content)
                        put("created_at", note.createdAt)
                        put("updated_at", note.updatedAt)
                        note.source?.let { put("source", it) }
                    }
                }
            }
        },
    )

    fun parseNotes(text: String, nowMs: Long): List<NoteEntity> {
        val notes = parseObject(text)?.get("notes") as? JsonArray ?: return emptyList()
        return notes.mapNotNull { element ->
            val note = element as? JsonObject ?: return@mapNotNull null
            val id = note.optString("id").ifBlank { return@mapNotNull null }
            val createdAt = note.optLongOrNull("created_at") ?: nowMs
            NoteEntity(
                id = id,
                title = note.optString("title"),
                content = note.optString("content"),
                createdAt = createdAt,
                updatedAt = note.optLongOrNull("updated_at") ?: createdAt,
                source = note.optStringOrNull("source")?.takeIf { it.isNotBlank() },
            )
        }
    }

    internal fun parseObject(text: String): JsonObject? =
        runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()
}

// ── The iOS backup of builds before 2.6.1 (IosSettingsPlatform, "cyanbridge-ios-backup-v1") ──

@Serializable
data class LegacyIosBackupChat(val chat: LegacyIosBackupChatInfo, val messages: List<LegacyIosBackupMessage>)

@Serializable
data class LegacyIosBackupChatInfo(val id: String, val title: String, val createdAt: Long, val updatedAt: Long)

@Serializable
data class LegacyIosBackupMessage(val id: String, val role: String, val content: String, val timestamp: Long)

@Serializable
data class LegacyIosBackupNote(
    val id: String,
    val title: String,
    val content: String,
    val createdAt: Long,
    val updatedAt: Long,
    val source: String? = null,
)

@Serializable
data class LegacyIosBackup(
    val format: String = FORMAT,
    val exportedAt: Long,
    val chats: List<LegacyIosBackupChat>,
    val notes: List<LegacyIosBackupNote>,
) {
    companion object {
        const val FORMAT = "cyanbridge-ios-backup-v1"

        /** The backup, or null when [text] is not one. */
        fun parse(text: String): LegacyIosBackup? =
            runCatching { LocalDataBackupFormat.json.decodeFromString(serializer(), text) }.getOrNull()
                ?.takeIf { it.format == FORMAT }
    }
}

// ── org.json-style tolerant reads (Android writes with JSONObject and reads with opt*) ──

/** optString: the text of a string, the literal of a number or boolean, "" when missing or null. */
internal fun JsonObject.optString(key: String): String = optStringOrNull(key).orEmpty()

internal fun JsonObject.optStringOrNull(key: String): String? = when (val value = this[key]) {
    null, JsonNull -> null
    is JsonPrimitive -> value.content
    else -> value.toString()
}

internal fun JsonObject.optLongOrNull(key: String): Long? = (this[key] as? JsonPrimitive)?.asLong()

internal fun JsonObject.optLong(key: String, default: Long): Long = optLongOrNull(key) ?: default

internal fun JsonObject.optInt(key: String, default: Int): Int = optLongOrNull(key)?.toInt() ?: default

internal fun JsonObject.optBoolean(key: String, default: Boolean): Boolean =
    (this[key] as? JsonPrimitive)?.asBoolean() ?: default

internal fun JsonPrimitive.asLong(): Long? {
    if (this is JsonNull) return null
    return longOrNull ?: doubleOrNull?.toLong() ?: content.trim().toLongOrNull() ?: content.trim().toDoubleOrNull()?.toLong()
}

internal fun JsonPrimitive.asDouble(): Double? {
    if (this is JsonNull) return null
    return doubleOrNull ?: content.trim().toDoubleOrNull()
}

internal fun JsonPrimitive.asBoolean(): Boolean? {
    if (this is JsonNull) return null
    return booleanOrNull ?: when (content.trim().lowercase()) {
        "true" -> true
        "false" -> false
        else -> null
    }
}
