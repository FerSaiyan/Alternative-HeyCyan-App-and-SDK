package com.fersaiyan.cyanbridge.shared.knowledge

import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeImportResult
import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeSource
import com.fersaiyan.cyanbridge.integrations.knowledge.ObsidianVaultNames
import com.fersaiyan.cyanbridge.shared.notes.NoteSource
import com.fersaiyan.cyanbridge.shared.notes.NoteSummary
import com.fersaiyan.cyanbridge.shared.platform.SharedKnowledgePlatform
import com.fersaiyan.cyanbridge.shared.ui.knowledge.KnowledgeVaultBackend
import com.fersaiyan.cyanbridge.shared.ui.knowledge.ObsidianNoteTexts
import com.fersaiyan.cyanbridge.shared.ui.knowledge.SharedObsidianNoteStore
import com.fersaiyan.cyanbridge.shared.ui.notes.NoteDraft
import com.fersaiyan.cyanbridge.shared.ui.notes.NoteStoreUnavailable
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The iOS vault note store behaves like Android's ObsidianNoteStore (ui/notes/NoteEditorDestination). */
class SharedObsidianNoteStoreTest {
    private val texts = ObsidianNoteTexts(saved = "Saved!", reconnectBeforeSaving = "Reconnect first")

    @Test
    fun loadParsesFrontMatterTitleAndTags() = runTest {
        val vault = FakeVault().apply { files["Daily/Groceries.md"] = MANAGED_NOTE }
        val store = SharedObsidianNoteStore("Daily/Groceries.md", "Groceries", texts, vault) { "2026-12-08 09:30" }

        val draft = store.load()

        assertEquals(NoteDraft("Groceries list", "food, home", "- milk\n- bread", NoteSource.OBSIDIAN), draft)
        assertFalse(store.isNew)
        assertEquals("Saved!", store.savedMessage)
    }

    @Test
    fun fileWithoutHeadingUsesTheFallbackName() = runTest {
        val vault = FakeVault().apply { files["Inbox.md"] = "just text" }
        val store = SharedObsidianNoteStore("Inbox.md", "Inbox.md", texts, vault) { "2026-12-08 09:30" }

        assertEquals("Inbox", store.load().title)
    }

    @Test
    fun saveKeepsCreatedRendersManagedMarkdownRenamesAndResyncs() = runTest {
        val vault = FakeVault().apply { files["Daily/Groceries.md"] = MANAGED_NOTE }
        val store = SharedObsidianNoteStore("Daily/Groceries.md", "Groceries", texts, vault) { "2026-12-08 09:30" }
        store.load()

        val saved = store.save(NoteDraft("  Weekend shopping ", "#food home food", "- eggs", NoteSource.OBSIDIAN))

        assertEquals("Weekend shopping", saved.title)
        assertEquals("food, home", saved.tags)
        val (existing, title, markdown) = vault.saves.single()
        assertEquals("Daily/Groceries.md", existing)
        assertEquals("Weekend shopping", title)
        assertTrue(markdown.startsWith("---\nsource: cyanbridge\ncreated: \"2026-01-02 10:00\"\nupdated: \"2026-12-08 09:30\"\n"), markdown)
        assertTrue("tags: [food, home]" in markdown, markdown)
        assertTrue(markdown.endsWith("# Weekend shopping\n\n- eggs\n"), markdown)
        assertEquals("Daily/Weekend shopping.md", store.externalId)
        assertEquals(1, vault.syncs)

        // The renamed file is the one saved next time.
        store.save(NoteDraft("Weekend shopping", "", "- eggs\n- milk", NoteSource.OBSIDIAN))
        assertEquals("Daily/Weekend shopping.md", vault.saves.last().first)
    }

    @Test
    fun firstSaveOfAFileWithoutCreatedDateStampsNow() = runTest {
        val vault = FakeVault().apply { files["Plain.md"] = "# Plain\n\nbody" }
        val store = SharedObsidianNoteStore("Plain.md", "Plain", texts, vault) { "2026-12-08 09:30" }
        store.load()

        store.save(NoteDraft("", "", "body", NoteSource.OBSIDIAN))

        val markdown = vault.saves.single().third
        assertTrue("created: \"2026-12-08 09:30\"" in markdown, markdown)
        assertTrue("# Untitled note" in markdown, markdown)
    }

    @Test
    fun saveWithoutConnectedVaultIsRefusedWithTheReconnectMessage() = runTest {
        val vault = FakeVault(connected = false).apply { files["A.md"] = "# A\n\nbody" }
        val store = SharedObsidianNoteStore("A.md", "A", texts, vault) { "2026-12-08 09:30" }

        val refused = assertFailsWith<NoteStoreUnavailable> { store.save(NoteDraft("A", "", "body", NoteSource.OBSIDIAN)) }

        assertEquals("Reconnect first", refused.message)
        assertTrue(vault.saves.isEmpty())
        assertEquals(0, vault.syncs)
    }

    @Test
    fun withoutPlatformLoadingIsRefused() = runTest {
        val store = SharedObsidianNoteStore("A.md", "A", texts, platform = null) { "2026-12-08 09:30" }

        assertFailsWith<NoteStoreUnavailable> { store.load() }
    }

    private class FakeVault(private val connected: Boolean = true) : SharedKnowledgePlatform {
        val files = linkedMapOf<String, String>()
        val saves = mutableListOf<Triple<String?, String, String>>()
        var syncs = 0

        override val backend = object : KnowledgeVaultBackend {
            override fun hasWritableAccess(treeUri: String) = connected
            override fun persistAccess(treeUri: String) = connected
            override fun displayNameOf(treeUri: String): String? = null
            override suspend fun createVault(parentTreeUri: String, name: String) = name
            override suspend fun sync(): String? = null
            override fun scheduleSync() = Unit
        }

        override val cloudEnrichmentAvailable = false

        override suspend fun pickFolder(): String? = null

        override fun isVaultConnected() = connected

        override suspend fun obsidianNotes(): List<NoteSummary> = emptyList()

        override suspend fun readNote(externalId: String): String = files[externalId] ?: error("Could not read this Obsidian note.")

        override suspend fun saveNote(existingExternalId: String?, title: String, markdown: String): String {
            saves += Triple(existingExternalId, title, markdown)
            val folder = existingExternalId?.substringBeforeLast('/', "") ?: ObsidianVaultNames.MANAGED_NOTES_DIR
            val id = listOf(folder, ObsidianVaultNames.fileName(title)).filter { it.isNotEmpty() }.joinToString("/")
            if (existingExternalId != null) files.remove(existingExternalId)
            files[id] = markdown
            return id
        }

        override suspend fun syncVault(): KnowledgeImportResult {
            syncs++
            return KnowledgeImportResult(KnowledgeSource.OBSIDIAN, files.size, files.size)
        }

        override fun syncIfDue() = Unit
    }

    private companion object {
        const val MANAGED_NOTE = "---\nsource: cyanbridge\ncreated: \"2026-01-02 10:00\"\nupdated: \"2026-01-03 11:00\"\n" +
            "tags: [food, home]\n---\n\n# Groceries list\n\n- milk\n- bread\n"
    }
}
