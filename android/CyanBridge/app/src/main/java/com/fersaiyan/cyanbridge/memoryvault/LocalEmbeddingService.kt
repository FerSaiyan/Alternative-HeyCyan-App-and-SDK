package com.fersaiyan.cyanbridge.memoryvault

import com.fersaiyan.cyanbridge.data.local.entity.LocalEmbeddingStoreEntity
import com.fersaiyan.cyanbridge.shared.memorycontext.LocalTextEmbedding
import com.fersaiyan.cyanbridge.ui.MyApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.util.Locale

object LocalEmbeddingService {
    private const val MODEL_VERSION = "local_hash_v1"

    suspend fun upsertEmbedding(
        memoryRef: String,
        text: String,
        tags: List<String> = extractTags(text),
        modelVersion: String = MODEL_VERSION,
    ) = withContext(Dispatchers.IO) {
        val vector = embed(text)
        val arr = JSONArray()
        vector.forEach { arr.put(it) }
        val tagArr = JSONArray()
        tags.forEach { tagArr.put(it) }

        MyApplication.database.memoryVaultDao().upsertEmbedding(
            LocalEmbeddingStoreEntity(
                memoryRef = memoryRef,
                embeddingJson = arr.toString(),
                tagsJson = tagArr.toString(),
                modelVersion = modelVersion,
                updatedAt = System.currentTimeMillis(),
            )
        )
    }

    fun embed(text: String): FloatArray = LocalTextEmbedding.embed(text)

    fun extractTags(text: String): List<String> {
        val counts = linkedMapOf<String, Int>()
        text
            .lowercase(Locale.US)
            .split(Regex("[^\\p{L}\\p{N}]+"))
            .asSequence()
            .map { it.trim() }
            .filter { it.length >= 4 }
            .forEach { token ->
                counts[token] = (counts[token] ?: 0) + 1
            }

        return counts.entries
            .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
            .map { it.key }
            .take(8)
    }
}
