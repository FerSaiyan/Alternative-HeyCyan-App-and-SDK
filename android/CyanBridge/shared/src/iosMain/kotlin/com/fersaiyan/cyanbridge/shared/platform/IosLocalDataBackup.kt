@file:OptIn(ExperimentalForeignApi::class)

package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.data.local.AppDatabase
import com.fersaiyan.cyanbridge.data.local.iosAppDatabase
import com.fersaiyan.cyanbridge.shared.backup.BackupCounts
import com.fersaiyan.cyanbridge.shared.backup.BackupFormatException
import com.fersaiyan.cyanbridge.shared.backup.BackupPrefValue
import com.fersaiyan.cyanbridge.shared.backup.BackupPrefsJson
import com.fersaiyan.cyanbridge.shared.backup.BackupPrefsMapper
import com.fersaiyan.cyanbridge.shared.backup.BackupZipEntry
import com.fersaiyan.cyanbridge.shared.backup.BackupZipReader
import com.fersaiyan.cyanbridge.shared.backup.BackupZipSink
import com.fersaiyan.cyanbridge.shared.backup.BackupZipWriter
import com.fersaiyan.cyanbridge.shared.backup.LegacyIosBackup
import com.fersaiyan.cyanbridge.shared.backup.LocalDataBackupFormat
import com.fersaiyan.cyanbridge.shared.backup.PrefsDomainStore
import com.fersaiyan.cyanbridge.shared.backup.StoredPrefValue
import com.fersaiyan.cyanbridge.shared.backup.VaultSnapshotCodec
import com.fersaiyan.cyanbridge.shared.persistence.ChatEntity
import com.fersaiyan.cyanbridge.shared.persistence.ChatMessageEntity
import com.fersaiyan.cyanbridge.shared.persistence.ChatRepository
import com.fersaiyan.cyanbridge.shared.persistence.NoteEntity
import com.fersaiyan.cyanbridge.shared.persistence.NotesRepository
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import kotlinx.cinterop.BooleanVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSNumber
import platform.Foundation.NSUserDefaults
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fwrite

/** The app's local agent memory files (Android: filesDir/local_agent_memory), same layout as Android. */
internal fun backupMemoryRoot(): String = PlatformFilePaths.dataDirectory() + "/local_agent_memory"

/**
 * Settings ▸ Data ▸ Export / Import on iOS, in Android 2.6.1's backup format (LocalDataBackupManager), so a backup
 * moves between the two apps: chats, settings, the memory vault tables, local agent memory files and meeting
 * recordings, plus this app's notes. Import first clears all local data (Android: LocalDataClearer) and then
 * restores; the JSON backup of earlier iOS builds is still read, with the same overwrite.
 */
internal class IosLocalDataBackup(
    private val chatRepository: ChatRepository,
    private val notesRepository: NotesRepository,
    private val meetingRecorder: IosMeetingRecorder,
    private val database: AppDatabase = iosAppDatabase,
) {
    private val memoryRoot get() = backupMemoryRoot()

    /** Writes the backup ZIP at [path] (overwritten); throws with Android's messages when it cannot. */
    suspend fun exportTo(path: String): BackupCounts = withContext(Dispatchers.IO) {
        val now = platformCurrentTimeMillis()
        val threads = LocalDataBackupFormat.toBackupThreads(
            chatRepository.getAllChats().map { chat -> chat to chatRepository.getMessages(chat.id) },
        )
        val prefs = BackupPrefsMapper().export(IosPrefsDomainStore())
        val vault = VaultSnapshotCodec.read(database.memoryVaultDao())
        val notes = notesRepository.getAllNotes()
        val recordingsRoot = meetingRecorder.recordingsDirectory

        var memoryFiles = 0
        var recordingFiles = 0
        val sink = PosixFileSink(path)
        try {
            val zip = BackupZipWriter(sink, now, platformUtcOffsetMinutes(now))
            zip.putText(LocalDataBackupFormat.MANIFEST_ENTRY, LocalDataBackupFormat.manifestJson(now, LocalDataBackupFormat.PLATFORM_IOS))
            zip.putText(LocalDataBackupFormat.CHATS_ENTRY, LocalDataBackupFormat.chatsJson(threads))
            zip.putText(LocalDataBackupFormat.PREFS_ENTRY, BackupPrefsJson.build(prefs))
            zip.putText(LocalDataBackupFormat.VAULT_ENTRY, VaultSnapshotCodec.encode(vault))
            zip.putText(LocalDataBackupFormat.NOTES_ENTRY, LocalDataBackupFormat.notesJson(notes))
            backupListFiles(memoryRoot).forEach { relative ->
                val bytes = IosMediaPlatform.readFile("$memoryRoot/$relative") ?: return@forEach
                zip.putEntry(LocalDataBackupFormat.MEMORY_PREFIX + relative, bytes)
                memoryFiles++
            }
            backupListFiles(recordingsRoot).forEach { relative ->
                val bytes = IosMediaPlatform.readFile("$recordingsRoot/$relative") ?: return@forEach
                zip.putEntry(LocalDataBackupFormat.RECORDINGS_PREFIX + relative, bytes)
                recordingFiles++
            }
            zip.finish()
        } finally {
            if (!sink.close()) throw IllegalStateException("Could not finish writing the backup")
        }
        BackupCounts(
            threadCount = threads.size,
            messageCount = threads.sumOf { it.messages.size },
            memoryFileCount = memoryFiles,
            recordingFileCount = recordingFiles,
            vaultItemCount = vault.vaultItems.size,
            prefsFileCount = prefs.size,
            noteCount = notes.size,
        )
    }

    /**
     * Replaces all local data with the backup in [bytes]: Android's ZIP (from either app) or an earlier iOS build's
     * JSON. The file is checked before anything is cleared; afterwards the import follows Android's importFromZip.
     */
    suspend fun importFrom(bytes: ByteArray): BackupCounts =
        if (BackupZipReader.isZip(bytes)) importZip(bytes) else importLegacyJson(bytes)

    private suspend fun importZip(archive: ByteArray): BackupCounts {
        val entries = withContext(Dispatchers.IO) { BackupZipReader.entries(archive) }
            .filter { it.name.startsWith(LocalDataBackupFormat.ROOT) }
        if (entries.isEmpty()) throw BackupFormatException(NOT_A_BACKUP)
        clearFirst()

        val now = platformCurrentTimeMillis()
        var manifestText: String? = null
        var chatsText: String? = null
        var prefsText: String? = null
        var vaultText: String? = null
        var notesText: String? = null
        var memoryFiles = 0
        val recordingFiles = mutableListOf<String>()
        val recordingsRoot = meetingRecorder.recordingsDirectory
        withContext(Dispatchers.IO) {
            fun read(entry: BackupZipEntry) = BackupZipReader.read(archive, entry, IosZlibInflater)
            for (entry in entries) {
                val name = entry.name
                when {
                    name == LocalDataBackupFormat.MANIFEST_ENTRY -> manifestText = read(entry).decodeToString()
                    name == LocalDataBackupFormat.CHATS_ENTRY -> chatsText = read(entry).decodeToString()
                    name == LocalDataBackupFormat.PREFS_ENTRY -> prefsText = read(entry).decodeToString()
                    name == LocalDataBackupFormat.VAULT_ENTRY -> vaultText = read(entry).decodeToString()
                    name == LocalDataBackupFormat.NOTES_ENTRY -> notesText = read(entry).decodeToString()
                    name.startsWith(LocalDataBackupFormat.MEMORY_PREFIX) -> {
                        val relative = name.removePrefix(LocalDataBackupFormat.MEMORY_PREFIX)
                        if (LocalDataBackupFormat.isSafeRelativePath(relative)) {
                            backupWriteFile("$memoryRoot/$relative", read(entry))
                            memoryFiles++
                        }
                    }
                    name.startsWith(LocalDataBackupFormat.RECORDINGS_PREFIX) -> {
                        val relative = name.removePrefix(LocalDataBackupFormat.RECORDINGS_PREFIX)
                        if (LocalDataBackupFormat.isSafeRelativePath(relative)) {
                            backupWriteFile("$recordingsRoot/$relative", read(entry))
                            recordingFiles += relative
                        }
                    }
                }
            }
        }

        // Android restoreChats: a new chat per backup chat.
        val restoredChats = chatsText
            ?.let { LocalDataBackupFormat.planChatRestore(LocalDataBackupFormat.parseChats(it), now) }
            .orEmpty()
        restoredChats.forEach { (chat, messages) ->
            chatRepository.insertChat(chat)
            messages.forEach { chatRepository.insertMessage(it) }
        }

        // Android restorePrefs; this app's own stores only come back from an iOS backup.
        val fromIos = LocalDataBackupFormat.manifestPlatform(manifestText) == LocalDataBackupFormat.PLATFORM_IOS
        val prefsFiles = prefsText?.let {
            BackupPrefsMapper().restore(IosPrefsDomainStore(), BackupPrefsJson.parse(it), fromSamePlatform = fromIos)
        } ?: 0

        // Android: vaultJson?.let(MemoryVaultService::importSnapshotJsonBlocking).
        val vault = vaultText?.let { VaultSnapshotCodec.decode(it, now) }
        vault?.let { VaultSnapshotCodec.write(database.memoryVaultDao(), it) }

        val notes = notesText?.let { LocalDataBackupFormat.parseNotes(it, now) }.orEmpty()
        notes.forEach { notesRepository.insertNote(it) }

        withContext(Dispatchers.Main) {
            // Recordings the restored meeting list does not name (every Android recording) still show in Media.
            meetingRecorder.registerImportedFiles(recordingFiles)
            // The restored app language takes effect at once, as choosing it in Settings does.
            val language = AssistantPrefs.Language.selected.get() ?: "SYSTEM"
            if (language != IosAppLanguage.selectedId) IosAppLanguage.select(language)
        }

        return BackupCounts(
            threadCount = restoredChats.size,
            messageCount = restoredChats.sumOf { it.messages.size },
            memoryFileCount = memoryFiles,
            recordingFileCount = recordingFiles.size,
            vaultItemCount = vault?.vaultItems?.size ?: 0,
            prefsFileCount = prefsFiles,
            noteCount = notes.size,
        )
    }

    /** The JSON backup of iOS builds before 2.6.1 ("cyanbridge-ios-backup-v1"): chats and notes, now overwriting. */
    private suspend fun importLegacyJson(bytes: ByteArray): BackupCounts {
        val backup = LegacyIosBackup.parse(bytes.decodeToString()) ?: throw BackupFormatException(NOT_A_BACKUP)
        clearFirst()
        backup.chats.forEach { item ->
            chatRepository.insertChat(ChatEntity(item.chat.id, item.chat.title, item.chat.createdAt, item.chat.updatedAt))
            item.messages.forEach { message ->
                chatRepository.insertMessage(ChatMessageEntity(message.id, item.chat.id, message.role, message.content, message.timestamp))
            }
        }
        backup.notes.forEach { note ->
            notesRepository.insertNote(NoteEntity(note.id, note.title, note.content, note.createdAt, note.updatedAt, note.source))
        }
        return BackupCounts(
            threadCount = backup.chats.size,
            messageCount = backup.chats.sumOf { it.messages.size },
            noteCount = backup.notes.size,
        )
    }

    /** Android importFromZip: everything is cleared first, and a failed clear stops the import. */
    private suspend fun clearFirst() {
        val result = IosLocalDataClearer(chatRepository, notesRepository, meetingRecorder, database).clearAll()
        if (result.errors.isNotEmpty()) {
            throw IllegalStateException("Cannot import because existing data could not be cleared: ${result.errors.joinToString()}")
        }
    }

    private companion object {
        const val NOT_A_BACKUP = "The selected file is not a CyanBridge backup"
    }
}

/**
 * NSUserDefaults suites for backups. Reads a suite's own domain only ([NSUserDefaults.persistentDomainForName]), not
 * the global and registration domains a suite also answers from, and keeps property-list number types apart.
 */
internal class IosPrefsDomainStore : PrefsDomainStore {
    private val stores = mutableMapOf<String, PlatformPreferences>()

    private fun store(domain: String) = stores.getOrPut(domain) { createPlatformPreferences(domain) }

    override fun read(domain: String): Map<String, StoredPrefValue> {
        val raw = NSUserDefaults.standardUserDefaults.persistentDomainForName(domain) ?: return emptyMap()
        val out = LinkedHashMap<String, StoredPrefValue>()
        raw.forEach { (key, value) ->
            val name = key as? String ?: return@forEach
            storedPrefValue(value)?.let { out[name] = it }
        }
        return out
    }

    override fun write(domain: String, key: String, value: BackupPrefValue) {
        val prefs = store(domain)
        when (value) {
            is BackupPrefValue.StringValue -> prefs.putString(key, value.value)
            is BackupPrefValue.IntValue -> prefs.putInt(key, value.value)
            is BackupPrefValue.LongValue -> prefs.putLong(key, value.value)
            is BackupPrefValue.FloatValue -> prefs.putFloat(key, value.value.toFloat())
            is BackupPrefValue.BooleanValue -> prefs.putBoolean(key, value.value)
            is BackupPrefValue.StringSetValue -> prefs.putStringSet(key, value.value.toSet())
        }
    }

    override fun remove(domain: String, key: String) = store(domain).remove(key)

    /** Removes every key the suite itself stores. */
    fun clear(domain: String) = read(domain).keys.forEach { remove(domain, it) }
}

/** A property-list value as a typed preference; booleans are NSNumbers of type "c" (or "B"). */
internal fun storedPrefValue(value: Any?): StoredPrefValue? = when (value) {
    null -> null
    is String -> StoredPrefValue.Text(value)
    is Boolean -> StoredPrefValue.Flag(value)
    is Byte -> StoredPrefValue.Integer(value.toLong())
    is Short -> StoredPrefValue.Integer(value.toLong())
    is Int -> StoredPrefValue.Integer(value.toLong())
    is Long -> StoredPrefValue.Integer(value)
    is Float -> StoredPrefValue.Real(value.toDouble())
    is Double -> StoredPrefValue.Real(value)
    is NSNumber -> when (value.objCType?.toKString()) {
        "c", "B" -> StoredPrefValue.Flag(value.boolValue)
        "f", "d" -> StoredPrefValue.Real(value.doubleValue)
        else -> StoredPrefValue.Integer(value.longLongValue)
    }
    is List<*> -> if (value.all { it is String }) StoredPrefValue.TextList(value.map { it as String }) else null
    else -> null
}

/** The archive file, written in order (one entry's bytes in memory at a time). */
private class PosixFileSink(path: String) : BackupZipSink {
    private val file = fopen(path, "wb") ?: throw IllegalStateException("Unable to open output stream for backup destination")
    private var closed = false

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length == 0) return
        val written = bytes.usePinned { pinned -> fwrite(pinned.addressOf(offset), 1.convert(), length.convert(), file) }
        if (written.toLong() != length.toLong()) throw IllegalStateException("Could not write the backup (is the storage full?)")
    }

    /** True when the file was flushed and closed. */
    fun close(): Boolean {
        if (closed) return true
        closed = true
        return fclose(file) == 0
    }
}

internal fun backupIsDirectory(path: String): Boolean = memScoped {
    val directory = alloc<BooleanVar>()
    NSFileManager.defaultManager.fileExistsAtPath(path, isDirectory = directory.ptr) && directory.value
}

/** Relative paths of the regular files under [root], walked in name order; empty when [root] is missing. */
internal fun backupListFiles(root: String): List<String> {
    if (!backupIsDirectory(root)) return emptyList()
    val out = mutableListOf<String>()
    fun walk(directory: String, prefix: String) {
        NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, error = null)
            ?.filterIsInstance<String>()
            ?.sorted()
            ?.forEach { name ->
                val path = "$directory/$name"
                val relative = if (prefix.isEmpty()) name else "$prefix/$name"
                if (backupIsDirectory(path)) walk(path, relative) else out += relative
            }
    }
    walk(root, "")
    return out
}

internal fun backupWriteFile(path: String, bytes: ByteArray) {
    NSFileManager.defaultManager.createDirectoryAtPath(
        path.substringBeforeLast('/'),
        withIntermediateDirectories = true,
        attributes = null,
        error = null,
    )
    if (!IosMediaPlatform.writeFile(path, bytes)) throw IllegalStateException("Could not restore ${path.substringAfterLast('/')}")
}
