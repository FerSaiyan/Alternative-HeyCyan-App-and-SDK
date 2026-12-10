package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.integrations.knowledge.ObsidianVaultNames
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.convert
import platform.Foundation.NSDate
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSFileType
import platform.Foundation.NSFileTypeDirectory
import platform.Foundation.closeFile
import platform.Foundation.fileHandleForReadingAtPath
import platform.Foundation.readDataOfLength

/** Why a vault file operation was refused; the caller words it in the app language. */
internal sealed class VaultFileException(message: String) : Exception(message) {
    /** The folder is gone or not writable (Android: no persisted read/write permission). */
    class NotWritable : VaultFileException("Write access to this Obsidian location is no longer available. Reconnect the vault.")

    /** A folder of that name (any letter case) is already in the parent. */
    class FolderExists(val name: String) :
        VaultFileException("A folder named '$name' already exists there. Choose it as an existing vault or use another name.")

    class CreateFolderFailed : VaultFileException("Could not create the Obsidian vault folder.")
    class CreateManagedFolderFailed : VaultFileException("Could not create the CyanBridge folder in the Obsidian vault.")
    class WriteFailed : VaultFileException("Could not write the Obsidian note.")
    class Unreadable : VaultFileException("Could not read this Obsidian note.")
}

/**
 * Plain file operations on an Obsidian / Markdown vault folder (Android SafKnowledgeRepository over the Storage Access
 * Framework). Paths are absolute; the caller holds the folder's security-scoped access while these run.
 */
@OptIn(ExperimentalForeignApi::class)
internal object IosVaultFiles {
    const val MAX_TEXT_BYTES = 1_500_000
    const val MAX_FILES_PER_SCAN = 2500

    /** Seconds from 1970 to 2001 (NSDate's reference date). */
    private const val REFERENCE_DATE_OFFSET_S = 978_307_200.0

    data class Entry(
        val path: String,
        val name: String,
        /** Path inside the scanned root, `/`-separated. */
        val relativePath: String,
        val isDirectory: Boolean,
        /** Epoch milliseconds, 0 when unknown. */
        val lastModified: Long,
    )

    private val manager get() = NSFileManager.defaultManager

    fun isDirectory(path: String): Boolean =
        (manager.attributesOfItemAtPath(path, null)?.get(NSFileType) as? String) == NSFileTypeDirectory

    /** The folder exists and this app may write into it. */
    fun isWritableDirectory(path: String): Boolean = isDirectory(path) && manager.isWritableFileAtPath(path)

    private fun children(dir: String): List<String> =
        manager.contentsOfDirectoryAtPath(dir, null)?.mapNotNull { it as? String }.orEmpty().sorted()

    /**
     * Breadth-first listing of [root], at most [MAX_FILES_PER_SCAN] entries. Hidden folders (`.obsidian`, `.trash`...)
     * are listed but not entered: nothing inside them is ever indexed, so they must not use up the cap.
     */
    fun listTree(root: String): List<Entry> {
        val queue = ArrayDeque<Pair<String, String>>()
        queue.addLast(root to "")
        val out = mutableListOf<Entry>()
        while (queue.isNotEmpty() && out.size < MAX_FILES_PER_SCAN) {
            val (dir, parentPath) = queue.removeFirst()
            for (name in children(dir)) {
                if (out.size >= MAX_FILES_PER_SCAN) break
                val path = "$dir/$name"
                val relative = if (parentPath.isEmpty()) name else "$parentPath/$name"
                val attributes = manager.attributesOfItemAtPath(path, null)
                val directory = (attributes?.get(NSFileType) as? String) == NSFileTypeDirectory
                val modified = (attributes?.get(NSFileModificationDate) as? NSDate)
                    ?.let { ((it.timeIntervalSinceReferenceDate + REFERENCE_DATE_OFFSET_S) * 1000.0).toLong() }
                    ?: 0L
                out += Entry(path, name, relative, directory, modified)
                if (directory && !name.startsWith(".")) queue.addLast(path to relative)
            }
        }
        return out
    }

    /** The vault's Markdown notes, newest first (Android listObsidianNotes / scanObsidian filters). */
    fun listMarkdown(root: String): List<Entry> = listTree(root)
        .filter { !it.isDirectory && ObsidianVaultNames.isIndexedNote(it.relativePath) }
        .sortedByDescending { it.lastModified }

    /** The first [MAX_TEXT_BYTES] of the file as UTF-8, or null when it cannot be opened. */
    fun readText(path: String): String? {
        if (isDirectory(path)) return null
        val handle = NSFileHandle.fileHandleForReadingAtPath(path) ?: return null
        return try {
            handle.readDataOfLength(MAX_TEXT_BYTES.convert()).toKotlinBytes().decodeToString()
        } finally {
            handle.closeFile()
        }
    }

    /**
     * Creates the vault folder [requestedName] (sanitized like Android) under [parent] and its CyanBridge notes folder.
     * Returns the folder name. Refuses an existing folder of that name, whatever its letter case.
     */
    fun createVault(parent: String, requestedName: String): String {
        if (!isWritableDirectory(parent)) throw VaultFileException.NotWritable()
        val safeName = ObsidianVaultNames.directoryName(requestedName.ifBlank { ObsidianVaultNames.DEFAULT_VAULT_NAME })
        if (children(parent).any { it.equals(safeName, ignoreCase = true) && isDirectory("$parent/$it") }) {
            throw VaultFileException.FolderExists(safeName)
        }
        val vault = "$parent/$safeName"
        if (!manager.createDirectoryAtPath(vault, false, null, null)) throw VaultFileException.CreateFolderFailed()
        ensureManagedNotesDirectory(vault)
        return safeName
    }

    /** The vault's `CyanBridge` folder, created when missing. */
    fun ensureManagedNotesDirectory(root: String): String {
        val dir = "$root/${ObsidianVaultNames.MANAGED_NOTES_DIR}"
        if (isDirectory(dir)) return dir
        if (!manager.createDirectoryAtPath(dir, false, null, null)) throw VaultFileException.CreateManagedFolderFailed()
        return dir
    }

    /**
     * Android saveObsidianNote: a new note goes into the CyanBridge folder (reusing a file of the same name), an
     * existing one is renamed in place when [title] gives another file name, then [markdown] replaces the content.
     * Returns the note's path inside [root].
     */
    fun saveNote(root: String, existingRelativePath: String?, title: String, markdown: String): String {
        if (!isWritableDirectory(root)) throw VaultFileException.NotWritable()
        val managedDir = ensureManagedNotesDirectory(root)
        val fileName = ObsidianVaultNames.fileName(title)
        val target = if (existingRelativePath == null) {
            val existing = children(managedDir).firstOrNull { it.equals(fileName, ignoreCase = true) && !isDirectory("$managedDir/$it") }
            "${ObsidianVaultNames.MANAGED_NOTES_DIR}/${existing ?: fileName}"
        } else {
            val currentName = existingRelativePath.substringAfterLast('/')
            if (currentName == fileName) {
                existingRelativePath
            } else {
                val folder = existingRelativePath.substringBeforeLast('/', "")
                val renamed = if (folder.isEmpty()) fileName else "$folder/$fileName"
                if (rename("$root/$existingRelativePath", "$root/$renamed")) renamed else existingRelativePath
            }
        }
        if (!IosMediaPlatform.writeFile("$root/$target", markdown.encodeToByteArray())) throw VaultFileException.WriteFailed()
        return target
    }

    /** Renames [from] to [to]; a change of letter case only goes through a temporary name. False keeps the old name. */
    private fun rename(from: String, to: String): Boolean {
        if (!manager.fileExistsAtPath(from)) return false
        val sameNameIgnoringCase = from.substringAfterLast('/').equals(to.substringAfterLast('/'), ignoreCase = true)
        if (manager.fileExistsAtPath(to) && !sameNameIgnoringCase) return false
        if (!sameNameIgnoringCase) return manager.moveItemAtPath(from, to, null)
        val temporary = "$from.cyanbridge-rename"
        if (!manager.moveItemAtPath(from, temporary, null)) return false
        if (manager.moveItemAtPath(temporary, to, null)) return true
        manager.moveItemAtPath(temporary, from, null)
        return false
    }
}
