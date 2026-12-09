package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSURL
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Notes ▸ Obsidian sync on iOS: the vault file operations (Android SafKnowledgeRepository) and folder bookmarks. */
@OptIn(ExperimentalForeignApi::class)
class IosVaultFilesTest {
    private val manager = NSFileManager.defaultManager
    private lateinit var root: String

    @BeforeTest
    fun createRoot() {
        root = NSTemporaryDirectory().trimEnd('/') + "/vault-test-${Random.nextLong().toULong()}"
        assertTrue(manager.createDirectoryAtPath(root, true, null, null))
    }

    @AfterTest
    fun removeRoot() {
        manager.removeItemAtPath(root, null)
    }

    private fun write(relative: String, text: String, modifiedSecondsSince2001: Double? = null) {
        val path = "$root/$relative"
        manager.createDirectoryAtPath(path.substringBeforeLast('/'), true, null, null)
        assertTrue(IosMediaPlatform.writeFile(path, text.encodeToByteArray()), "write $relative")
        modifiedSecondsSince2001?.let { seconds ->
            manager.setAttributes(mapOf<Any?, Any?>(NSFileModificationDate to NSDate(timeIntervalSinceReferenceDate = seconds)), path, null)
        }
    }

    private fun read(relative: String): String? = IosMediaPlatform.readFile("$root/$relative")?.decodeToString()

    @Test
    fun scanListsVisibleMarkdownNewestFirst() {
        write("Old.md", "# Old", modifiedSecondsSince2001 = 100.0)
        write("Daily/New.MD", "# New", modifiedSecondsSince2001 = 900.0)
        write("Daily/Mid.md", "# Mid", modifiedSecondsSince2001 = 500.0)
        write(".obsidian/workspace.md", "config")
        write("Archive/.trash/deleted.md", "gone")
        write(".hidden.md", "hidden")
        write("picture.png", "not a note")

        val notes = IosVaultFiles.listMarkdown(root)

        assertEquals(listOf("Daily/New.MD", "Daily/Mid.md", "Old.md"), notes.map { it.relativePath })
        assertEquals("$root/Daily/New.MD", notes.first().path)
        // NSDate's reference date is 2001-01-01: 900 s later in epoch milliseconds.
        assertEquals((978_307_200L + 900L) * 1000L, notes.first().lastModified)
        assertEquals("# Mid", IosVaultFiles.readText(notes[1].path))
    }

    @Test
    fun hiddenFoldersAreListedButNotEntered() {
        write(".obsidian/plugins/a.md", "x")
        write("Visible/b.md", "y")

        val tree = IosVaultFiles.listTree(root).map { it.relativePath }

        assertTrue(".obsidian" in tree)
        assertFalse(tree.any { it.startsWith(".obsidian/") })
        assertTrue("Visible/b.md" in tree)
    }

    @Test
    fun readTextStopsAtTheSizeCap() {
        write("Big.md", "a".repeat(IosVaultFiles.MAX_TEXT_BYTES + 10_000))

        assertEquals(IosVaultFiles.MAX_TEXT_BYTES, IosVaultFiles.readText("$root/Big.md")?.length)
        assertNull(IosVaultFiles.readText("$root/missing.md"))
    }

    @Test
    fun createVaultMakesTheManagedFolderAndRefusesAnExistingName() {
        val name = IosVaultFiles.createVault(root, "  Work: Notes ")

        assertEquals("Work- Notes", name)
        assertTrue(IosVaultFiles.isDirectory("$root/Work- Notes/CyanBridge"))
        val refused = assertFailsWith<VaultFileException.FolderExists> { IosVaultFiles.createVault(root, "work- notes") }
        assertEquals("work- notes", refused.name)
        assertFailsWith<VaultFileException.NotWritable> { IosVaultFiles.createVault("$root/absent", "X") }
    }

    @Test
    fun saveCreatesInTheManagedFolderReusesItAndRenamesOnTitleChange() {
        val created = IosVaultFiles.saveNote(root, null, "Shopping / list", "# Shopping / list\n\nmilk\n")
        assertEquals("CyanBridge/Shopping - list.md", created)
        assertEquals("# Shopping / list\n\nmilk\n", read(created))

        // A new note with the same file name (any case) writes into that file.
        assertEquals("CyanBridge/Shopping - list.md", IosVaultFiles.saveNote(root, null, "shopping - LIST", "v2"))
        assertEquals("v2", read(created))

        // A note elsewhere in the vault is renamed where it is.
        write("Daily/Old title.md", "old")
        val renamed = IosVaultFiles.saveNote(root, "Daily/Old title.md", "New title", "new")
        assertEquals("Daily/New title.md", renamed)
        assertNull(read("Daily/Old title.md"))
        assertEquals("new", read(renamed))

        // A change of letter case only still renames.
        val recased = IosVaultFiles.saveNote(root, renamed, "new TITLE", "recased")
        assertEquals("Daily/new TITLE.md", recased)
        assertTrue("new TITLE.md" in (manager.contentsOfDirectoryAtPath("$root/Daily", null)?.map { it as String }.orEmpty()))
        assertEquals("recased", read(recased))
    }

    @Test
    fun renameOntoAnotherNoteKeepsTheOldName() {
        write("A.md", "a")
        write("B.md", "b")

        assertEquals("A.md", IosVaultFiles.saveNote(root, "A.md", "B", "a2"))
        assertEquals("a2", read("A.md"))
        assertEquals("b", read("B.md"))
    }

    @Test
    fun saveIntoAMissingFolderIsRefused() {
        assertFailsWith<VaultFileException.NotWritable> { IosVaultFiles.saveNote("$root/absent", null, "T", "x") }
    }

    @Test
    fun folderBookmarkTokensResolveAndGrantAccess() {
        write("Note.md", "# Note")
        val token = assertNotNull(IosFolderBookmarks.tokenFor(NSURL.fileURLWithPath(root)))

        assertTrue(token.startsWith(IosFolderBookmarks.TOKEN_PREFIX))
        assertTrue(IosFolderBookmarks.isToken(token))
        assertEquals(root.substringAfterLast('/'), IosFolderBookmarks.resolve(token)?.url?.lastPathComponent)
        assertEquals(listOf("Note.md"), IosFolderBookmarks.withAccess(token) { IosVaultFiles.listMarkdown(it).map { e -> e.relativePath } })
        // An Android content URI restored from a backup is not an iOS folder.
        assertNull(IosFolderBookmarks.resolve("content://com.android.externalstorage.documents/tree/primary%3AVault"))
        assertFalse(IosFolderBookmarks.isToken("content://x"))
        assertNull(IosFolderBookmarks.resolve(IosFolderBookmarks.TOKEN_PREFIX + "not base64!"))
    }

    @Test
    fun vaultPathsMustStayInsideTheVault() {
        assertTrue(IosKnowledgeIntegration.isSafeRelativePath("CyanBridge/Note.md"))
        assertFalse(IosKnowledgeIntegration.isSafeRelativePath("../escape.md"))
        assertFalse(IosKnowledgeIntegration.isSafeRelativePath("/etc/hosts"))
        assertFalse(IosKnowledgeIntegration.isSafeRelativePath("a//b.md"))
        assertFalse(IosKnowledgeIntegration.isSafeRelativePath(""))
    }
}
