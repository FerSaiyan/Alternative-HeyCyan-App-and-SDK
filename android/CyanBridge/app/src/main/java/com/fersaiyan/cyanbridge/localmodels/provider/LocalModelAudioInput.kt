package com.fersaiyan.cyanbridge.localmodels.provider

import android.content.Context
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogEntry
import com.fersaiyan.cyanbridge.localmodels.catalog.LocalModelCatalogRepository
import com.fersaiyan.cyanbridge.localmodels.engine.LiteRtMediaSupportCache
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelRuntime
import com.fersaiyan.cyanbridge.localmodels.settings.LocalModelSettingsRepository
import com.fersaiyan.cyanbridge.localmodels.storage.InstalledLocalModel
import com.fersaiyan.cyanbridge.localmodels.storage.LocalModelProjectorStore
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether a local model hears a recorded question, decided from what is already known: the catalog's
 * [LocalModelCatalogEntry.audioInput] (per NPU build) and the runtime in use. Nothing is opened or probed here, so the
 * question path (main thread: AI button, wake word) reads it right away and only a model that really can't hear
 * audio takes speech-to-text. Imported files without a catalog entry use the media probe cached at import and
 * selection ([LiteRtMediaSupportCache], run on IO); until it is done they take speech-to-text.
 */
object LocalModelAudioInput {
    /** Model files the engine last loaded without an audio encoder (e.g. its GPU media backend failed). */
    private val loadedWithoutAudio = ConcurrentHashMap.newKeySet<String>()

    fun hearsAudio(context: Context, model: InstalledLocalModel): Boolean {
        val runtime = runCatching { LocalModelSettingsRepository.getForModel(context, model.id).modelRuntime }.getOrNull()
        return decide(
            entry = LocalModelCatalogRepository.findById(model.catalogId),
            fileName = model.fileName,
            runtime = runtime,
            loadedWithoutAudio = model.absolutePath in loadedWithoutAudio,
            hasProjector = { LocalModelProjectorStore.get(context, model) != null },
            probedAudio = { LiteRtMediaSupportCache.cachedHearsAudio(context, model.absolutePath) },
        )
    }

    /**
     * The decision without Android. [hasProjector]: a llama.cpp model's multimodal projector is installed.
     * [probedAudio]: the cached probe of an imported LiteRT file (null = not probed yet).
     */
    internal fun decide(
        entry: LocalModelCatalogEntry?,
        fileName: String,
        runtime: LocalModelRuntime?,
        loadedWithoutAudio: Boolean,
        hasProjector: () -> Boolean,
        probedAudio: () -> Boolean?,
    ): Boolean {
        if (loadedWithoutAudio) return false
        return when (runtime) {
            LocalModelRuntime.LITERT -> if (entry != null) {
                entry.engine == "litert" && entry.audioInputFor(fileName)
            } else {
                probedAudio() ?: false
            }
            // A Gemma 3n/4 GGUF hears audio through its projector; catalog GGUFs (Qwen) are text-only.
            LocalModelRuntime.LLAMA_CPP -> if (entry != null) {
                entry.audioInput && hasProjector()
            } else {
                GEMMA_AUDIO_FAMILY.containsMatchIn(fileName) && hasProjector()
            }
            LocalModelRuntime.REMOTE_OPENAI, null -> false
        }
    }

    /** The engine loaded [path] with ([withAudio]) or without an audio encoder; a load without one keeps STT. */
    fun recordEngineLoad(path: String, withAudio: Boolean) {
        if (withAudio) loadedWithoutAudio.remove(path) else loadedWithoutAudio.add(path)
    }

    internal fun clearForTest() = loadedWithoutAudio.clear()

    private val GEMMA_AUDIO_FAMILY = Regex("gemma[-_]?(4|3n)", RegexOption.IGNORE_CASE)
}
