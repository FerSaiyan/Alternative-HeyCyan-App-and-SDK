package com.fersaiyan.cyanbridge.shared.knowledge

import com.fersaiyan.cyanbridge.data.local.entity.MemoryChunk
import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeChunkStore
import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeDocument
import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeImportResult
import com.fersaiyan.cyanbridge.integrations.knowledge.KnowledgeSource
import com.fersaiyan.cyanbridge.integrations.knowledge.ObsidianVaultNames
import com.fersaiyan.cyanbridge.integrations.knowledge.SharedKnowledgeIndex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The iOS Obsidian index writes the same memory_chunks rows as Android's ImportedKnowledgeIndex. */
class SharedKnowledgeIndexTest {
    @Test
    fun shortTextIsOneChunkAndBlankTextNone() {
        assertEquals(listOf("hello world"), SharedKnowledgeIndex.chunk("  hello world \n"))
        assertTrue(SharedKnowledgeIndex.chunk("   \n ").isEmpty())
    }

    @Test
    fun longTextSplitsAtParagraphsWithOverlap() {
        val paragraph = "word ".repeat(300).trim() // 1499 characters
        val text = listOf(paragraph, paragraph, paragraph).joinToString("\n\n")

        val chunks = SharedKnowledgeIndex.chunk(text)

        assertTrue(chunks.size >= 2, "chunks=${chunks.size}")
        assertTrue(chunks.all { it.length <= 2400 })
        assertEquals(paragraph, chunks.first())
        // Each chunk after the first starts 240 characters before the previous one ended.
        assertTrue(chunks[1].startsWith("word"))
    }

    @Test
    fun replaceSourceInsertsDeletesStaleAndKeepsUnchanged() = runTest {
        val store = FakeChunkStore()
        val first = listOf(doc("A.md", "alpha"), doc("B.md", "beta"))
        assertEquals(2, SharedKnowledgeIndex.replaceSource(store, KnowledgeSource.OBSIDIAN, first, nowMs = 10L))
        assertEquals(listOf("A.md#0", "B.md#0"), store.rows.map { it.sourceId })
        assertTrue(store.rows.all { it.source == "imported_text" && it.packageName == "obsidian" && it.createdAt == 10L })
        val insertsAfterFirst = store.inserts

        // B unchanged, A edited, C new; nothing else from the old index survives.
        val second = listOf(doc("A.md", "alpha v2"), doc("B.md", "beta"), doc("C.md", "gamma"))
        assertEquals(3, SharedKnowledgeIndex.replaceSource(store, KnowledgeSource.OBSIDIAN, second, nowMs = 20L))
        assertEquals(setOf("A.md#0", "B.md#0", "C.md#0"), store.rows.map { it.sourceId }.toSet())
        assertEquals("alpha v2", store.rows.single { it.sourceId == "A.md#0" }.text)
        assertEquals(10L, store.rows.single { it.sourceId == "B.md#0" }.createdAt)
        assertEquals(insertsAfterFirst + 2, store.inserts)

        // A deleted note leaves the index; other sources are untouched.
        store.rows += MemoryChunk(id = 99, source = "imported_text", sourceId = "x#0", packageName = "chatgpt", tsMs = 1, text = "t", createdAt = 1, updatedAt = 1)
        assertEquals(1, SharedKnowledgeIndex.replaceSource(store, KnowledgeSource.OBSIDIAN, listOf(doc("C.md", "gamma")), nowMs = 30L))
        assertEquals(setOf("C.md#0", "x#0"), store.rows.map { it.sourceId }.toSet())
    }

    @Test
    fun summaryTextMatchesAndroid() {
        assertEquals(
            "Obsidian: 1 document, 1 searchable chunk",
            KnowledgeImportResult(KnowledgeSource.OBSIDIAN, 1, 1).summary(),
        )
        assertEquals(
            "Obsidian: 3 documents, 5 searchable chunks",
            KnowledgeImportResult(KnowledgeSource.OBSIDIAN, 3, 5).summary(),
        )
    }

    @Test
    fun vaultNamesAreSanitizedLikeAndroid() {
        assertEquals("My-Vault- 2", ObsidianVaultNames.directoryName("  My/Vault: 2 "))
        assertEquals("CyanBridge Vault", ObsidianVaultNames.directoryName(" .. "))
        assertEquals("Plan- A-B.md", ObsidianVaultNames.fileName("Plan? A|B"))
        assertEquals("Notes.MD", ObsidianVaultNames.fileName("Notes.MD"))
        assertEquals("CyanBridge note.md", ObsidianVaultNames.fileName("   "))
        assertEquals(100, ObsidianVaultNames.fileTitle("x".repeat(300)).length)
    }

    @Test
    fun onlyVisibleMarkdownNotesAreIndexed() {
        assertTrue(ObsidianVaultNames.isIndexedNote("Daily/2026-12-08.md"))
        assertTrue(ObsidianVaultNames.isIndexedNote("Upper.MD"))
        assertFalse(ObsidianVaultNames.isIndexedNote(".obsidian/workspace.md"))
        assertFalse(ObsidianVaultNames.isIndexedNote("Archive/.trash/old.md"))
        assertFalse(ObsidianVaultNames.isIndexedNote(".hidden.md"))
        assertFalse(ObsidianVaultNames.isIndexedNote("image.png"))
    }

    private fun doc(path: String, text: String) = KnowledgeDocument(
        source = KnowledgeSource.OBSIDIAN,
        sourceId = path,
        title = path.removeSuffix(".md"),
        text = text,
        updatedAtMs = 5L,
        userAuthoredText = text,
    )

    private class FakeChunkStore : KnowledgeChunkStore {
        val rows = mutableListOf<MemoryChunk>()
        var inserts = 0
        private var nextId = 1L

        override suspend fun list(source: String, packageName: String) =
            rows.filter { it.source == source && it.packageName == packageName }

        override suspend fun delete(source: String, packageName: String, sourceId: String) {
            rows.removeAll { it.source == source && it.packageName == packageName && it.sourceId == sourceId }
        }

        override suspend fun insert(chunk: MemoryChunk): Long {
            inserts++
            val id = nextId++
            rows += chunk.copy(id = id)
            return id
        }
    }
}
