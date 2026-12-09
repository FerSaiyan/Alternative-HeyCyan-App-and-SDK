package com.fersaiyan.cyanbridge.integrations.knowledge

import com.fersaiyan.cyanbridge.data.local.dao.MemoryChunkDao
import com.fersaiyan.cyanbridge.data.local.entity.MemoryChunk

/** The memory_chunks rows of one imported source. */
interface KnowledgeChunkStore {
    suspend fun list(source: String, packageName: String): List<MemoryChunk>
    suspend fun delete(source: String, packageName: String, sourceId: String)
    suspend fun insert(chunk: MemoryChunk): Long
}

/** [KnowledgeChunkStore] over the app database's memory_chunks table. */
class RoomKnowledgeChunkStore(private val dao: MemoryChunkDao) : KnowledgeChunkStore {
    override suspend fun list(source: String, packageName: String) = dao.listBySourceAndPackageName(source, packageName)

    override suspend fun delete(source: String, packageName: String, sourceId: String) {
        dao.deleteBySourcePackageAndSourceId(source, packageName, sourceId)
    }

    override suspend fun insert(chunk: MemoryChunk): Long = dao.insert(chunk)
}

/**
 * Searchable index of inbound external knowledge for hosts that render the shared destinations (iOS): the same
 * memory_chunks rows as Android's ImportedKnowledgeIndex.replaceSource (source [SOURCE], package = the source's wire
 * name, one row per chunk of 2400 characters with a 240-character overlap). Android also classifies a memory policy
 * and an embedding per chunk; those services do not exist on iOS and are skipped.
 */
object SharedKnowledgeIndex {
    const val SOURCE = "imported_text"
    private const val MAX_CHUNK_CHARS = 2400
    private const val CHUNK_OVERLAP = 240

    /** Replaces the indexed chunks of [source] with [documents]; returns how many chunks are indexed. */
    suspend fun replaceSource(
        store: KnowledgeChunkStore,
        source: KnowledgeSource,
        documents: List<KnowledgeDocument>,
        nowMs: Long,
    ): Int {
        val existing = store.list(SOURCE, source.wire).associateBy { it.sourceId.orEmpty() }
        val desiredIds = documents.flatMap { document ->
            chunk(document.text).indices.map { chunkIndex -> "${document.sourceId}#$chunkIndex" }
        }.toSet()

        existing.values.filter { it.sourceId !in desiredIds }.forEach { stale ->
            store.delete(SOURCE, source.wire, stale.sourceId.orEmpty())
        }

        var indexed = 0
        documents.forEach { document ->
            chunk(document.text).forEachIndexed { chunkIndex, payload ->
                val sourceId = "${document.sourceId}#$chunkIndex"
                val previous = existing[sourceId]
                if (previous?.text == payload) {
                    indexed++
                    return@forEachIndexed
                }
                if (previous != null) store.delete(SOURCE, source.wire, sourceId)
                store.insert(
                    MemoryChunk(
                        source = SOURCE,
                        sourceId = sourceId,
                        packageName = source.wire,
                        tsMs = document.updatedAtMs,
                        text = payload,
                        createdAt = nowMs,
                        updatedAt = nowMs,
                    ),
                )
                indexed++
            }
        }
        return indexed
    }

    /** Paragraph- or sentence-aligned pieces of [text] (Android ImportedKnowledgeIndex.chunk). */
    fun chunk(text: String): List<String> {
        val clean = text.trim()
        if (clean.isBlank()) return emptyList()
        if (clean.length <= MAX_CHUNK_CHARS) return listOf(clean)
        val out = mutableListOf<String>()
        var start = 0
        while (start < clean.length) {
            var end = (start + MAX_CHUNK_CHARS).coerceAtMost(clean.length)
            if (end < clean.length) {
                val paragraph = clean.lastIndexOf("\n\n", end).takeIf { it > start + MAX_CHUNK_CHARS / 2 }
                val sentence = clean.lastIndexOf(". ", end).takeIf { it > start + MAX_CHUNK_CHARS / 2 }
                end = paragraph ?: sentence?.plus(1) ?: end
            }
            val piece = clean.substring(start, end).trim()
            if (piece.isNotBlank()) out += piece
            if (end >= clean.length) break
            start = (end - CHUNK_OVERLAP).coerceAtLeast(start + 1)
        }
        return out
    }
}

/** File and folder names CyanBridge gives inside an Obsidian vault (Android SafKnowledgeRepository). */
object ObsidianVaultNames {
    /** Folder holding the notes CyanBridge writes. */
    const val MANAGED_NOTES_DIR = "CyanBridge"
    const val DEFAULT_VAULT_NAME = "CyanBridge Vault"

    // Same character class as Android: / : * ? " < > |
    private val UNSAFE = Regex("[\\/:*?\"<>|]")

    fun directoryName(name: String): String = name.trim()
        .replace(UNSAFE, "-")
        .trim('.', ' ')
        .take(80)
        .ifBlank { DEFAULT_VAULT_NAME }

    fun fileTitle(title: String): String = title.trim().ifBlank { "CyanBridge note" }
        .replace(UNSAFE, "-")
        .trim('.', ' ')
        .take(100)
        .ifBlank { "CyanBridge note" }

    /** The note's file name for [title]: the sanitized title with `.md`. */
    fun fileName(title: String): String {
        val safe = fileTitle(title)
        return if (safe.endsWith(".md", ignoreCase = true)) safe else "$safe.md"
    }

    /** Markdown notes the scan reads: `.md`, and nothing inside `.obsidian` or another hidden folder or file. */
    fun isIndexedNote(relativePath: String): Boolean =
        relativePath.endsWith(".md", ignoreCase = true) &&
            relativePath.split('/').none { part -> part == ".obsidian" || part.startsWith(".") }
}
