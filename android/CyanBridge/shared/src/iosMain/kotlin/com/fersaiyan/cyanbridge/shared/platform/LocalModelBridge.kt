package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelCaches
import com.fersaiyan.cyanbridge.shared.localmodels.LocalPromptCache
import com.fersaiyan.cyanbridge.shared.localmodels.PromptCacheMode
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

fun interface LocalModelResultCallback {
    fun onResult(success: Boolean, message: String)
}

fun interface LocalModelTokenCallback {
    fun onToken(text: String)
}

/**
 * On-device LLM runtimes implemented in Swift (CyanLocalModels: llama.cpp for .gguf,
 * LiteRT-LM for .litertlm). Kotlin owns storage, catalog and UI; Swift only runs models.
 */
interface LocalModelBridge {
    /** False on the simulator, where both runtimes run on the CPU. */
    fun gpuAvailable(): Boolean

    /**
     * Loads [path], replacing any loaded model. The message is an error on failure. [cacheDir]: where the runtime keeps
     * compiled programs and weight caches between launches ([LocalModelCaches.liteRtLmDir]).
     */
    fun load(path: String, useGpu: Boolean, contextTokens: Int, cacheDir: String, completion: LocalModelResultCallback)

    /**
     * [messagesJson] is a JSON array of {"role","content"}. [imagePath] (empty for none) attaches
     * an image to the last message. Tokens stream through [onToken]; the completion carries the
     * full reply or the error. [cacheMode] ([PromptCacheMode.ordinal]) and [cacheKey] come from the shared
     * [LocalPromptCache] rules; runtimes without a system-prompt cache ignore them.
     */
    fun generate(
        messagesJson: String,
        systemPrompt: String,
        maxTokens: Int,
        temperature: Double,
        topK: Int,
        topP: Double,
        repetitionPenalty: Double,
        seed: Int,
        imagePath: String,
        cacheMode: Int,
        cacheKey: String,
        onToken: LocalModelTokenCallback,
        completion: LocalModelResultCallback,
    )

    /** What the system-prompt cache did on the last request ("spare hit", "root clone"...), "" for nothing to log. */
    fun lastPromptCacheNote(): String

    fun cancel()

    fun unload()

    /**
     * The `-cacheBench` launch measurement ([IosPromptCacheBench]): unloads the model, loads [modelPath] on the GPU or
     * the CPU, and reports fresh versus cached first-token times; the completion message is the report.
     */
    fun runPromptCacheBench(
        modelPath: String,
        useGpu: Boolean,
        visionGpu: Boolean,
        /** Comma-separated photos: measures photo questions instead of text and recordings. */
        imagePaths: String,
        contextTokens: Int,
        cacheDir: String,
        systemPrompt: String,
        question: String,
        audioPath: String,
        repeats: Int,
        completion: LocalModelResultCallback,
    )

    /** True when the loaded model hears recordings (LiteRT-LM loaded with an audio encoder, e.g. Gemma 3n / Gemma 4). */
    fun loadedModelHearsAudio(): Boolean

    /** True when the loaded model runs on the GPU (a GPU load falls back to the CPU when the GPU cannot run it). */
    fun loadedModelOnGpu(): Boolean

    /** How the loaded model was loaded (backends, encoders, the GPU warm-up), for the log. */
    fun loadedModelNote(): String

    /**
     * [generate] for a spoken question: the last message's text, then the image ([imageNote] right after it, empty
     * for none), then the recording at [audioPath] (16 kHz mono WAV), with no text after the audio.
     */
    fun generateWithAudio(
        messagesJson: String,
        systemPrompt: String,
        maxTokens: Int,
        temperature: Double,
        topK: Int,
        topP: Double,
        repetitionPenalty: Double,
        seed: Int,
        imagePath: String,
        imageNote: String,
        audioPath: String,
        cacheMode: Int,
        cacheKey: String,
        onToken: LocalModelTokenCallback,
        completion: LocalModelResultCallback,
    )
}

object LocalModelRegistry {
    var bridge: LocalModelBridge? = null
}

internal suspend fun LocalModelBridge.awaitLoad(path: String, useGpu: Boolean, contextTokens: Int): Result<Unit> =
    suspendCancellableCoroutine { continuation ->
        load(path, useGpu, contextTokens, LocalModelCaches.liteRtLmDir()) { success, message ->
            if (continuation.isActive) {
                continuation.resume(if (success) Result.success(Unit) else Result.failure(IllegalStateException(message)))
            }
        }
    }

/** Sampling settings (Android: LocalGenerationSettings defaults). */
internal data class LocalGenerationSettings(
    val maxTokens: Int = 4096,
    val contextSize: Int = 4096,
    val temperature: Double = 0.7,
    val topK: Int = 40,
    val topP: Double = 0.92,
    val repetitionPenalty: Double = 1.1,
    val seed: Int = -1,
)

internal suspend fun LocalModelBridge.awaitGenerateWithAudio(
    messagesJson: String,
    systemPrompt: String,
    settings: LocalGenerationSettings,
    imagePath: String,
    imageNote: String,
    audioPath: String,
    cache: PromptCachePlan,
    onToken: (String) -> Unit,
): Result<String> = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    generateWithAudio(
        messagesJson, systemPrompt, settings.maxTokens, settings.temperature, settings.topK, settings.topP,
        settings.repetitionPenalty, settings.seed, imagePath, imageNote, audioPath, cache.mode.ordinal, cache.key, { onToken(it) },
    ) { success, message ->
        if (continuation.isActive) {
            continuation.resume(if (success) Result.success(message) else Result.failure(IllegalStateException(message)))
        }
    }
}

internal suspend fun LocalModelBridge.awaitGenerate(
    messagesJson: String,
    systemPrompt: String,
    settings: LocalGenerationSettings,
    imagePath: String = "",
    cache: PromptCachePlan = PromptCachePlan.FRESH,
    onToken: (String) -> Unit,
): Result<String> = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    generate(
        messagesJson, systemPrompt, settings.maxTokens, settings.temperature, settings.topK, settings.topP,
        settings.repetitionPenalty, settings.seed, imagePath, cache.mode.ordinal, cache.key, { onToken(it) },
    ) { success, message ->
        if (continuation.isActive) {
            continuation.resume(if (success) Result.success(message) else Result.failure(IllegalStateException(message)))
        }
    }
}

/** The shared [LocalPromptCache] decision for one request, sent to the Swift runtime. */
internal data class PromptCachePlan(val mode: PromptCacheMode, val key: String) {
    companion object {
        val FRESH = PromptCachePlan(PromptCacheMode.FRESH, "")
    }
}
