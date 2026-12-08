package com.fersaiyan.cyanbridge.shared.localmodels

import com.fersaiyan.cyanbridge.shared.platform.PlatformFilePaths

/**
 * System-prompt cache rules for on-device LiteRT-LM models, shared by Android (LiteRtLocalInferenceEngine) and iOS
 * (CyanLocalModels' LiteRtTextModel). The platforms only run the mechanics; which requests reuse a prefilled system
 * turn, and how, is decided here so both apps behave the same and new model families are handled in one place.
 *
 * - [PromptCacheMode.CLONE_ROOT] (CPU): one conversation primed with the system turn (prefill on init), cloned for
 *   every request with the same [key], so only the user turn is prefilled (host CPU, Gemma 4 E2B, 653-token spoken
 *   decision: first token 4.4-4.8 s -> 0.7-0.9 s). Not on the GPU: there every clone after the first restored the
 *   whole KV cache from host memory (~2 s per question on the S24 Ultra), and the NPU executor cannot clone.
 * - [PromptCacheMode.SPARE] (GPU/NPU): after a spoken question, its system turn is prefilled into a new conversation
 *   in the background (while the answer is spoken), and the next spoken question with the same [key] uses it. No
 *   clone, so no KV copies (Device Run, 44 paired questions: first token 0.84 -> 0.49 s on the S24 Ultra).
 * - Models with a recurrent state (Qwen3.5, LFM2: gated-delta / linear attention) get neither: conversations cloned
 *   from one primed conversation share that state and drift apart from the second clone on (LiteRT-LM 0.20.0,
 *   issue #3165).
 */
object LocalPromptCache {
    /** Shorter system turns (a plain text chat) are cheap to prefill; caching them is not worth a primed context. */
    const val MIN_CACHED_SYSTEM_CHARS = 400

    private val RECURRENT_STATE_FAMILIES = Regex("""qwen3[._]?5|lfm2""", RegexOption.IGNORE_CASE)

    /** True for model files of families with a recurrent state (by file name: Qwen3.5, LFM2). */
    fun hasRecurrentState(modelPath: String?): Boolean =
        modelPath != null && RECURRENT_STATE_FAMILIES.containsMatchIn(modelPath.substringAfterLast('/').substringAfterLast('\\'))

    /** A primed conversation is reusable only for the same system text, sampler and response-format mode. */
    fun key(
        systemInstruction: String?,
        topK: Int,
        topP: Double,
        temperature: Double,
        seed: Int,
        decideOnce: Boolean = false,
    ): String = listOf(systemInstruction?.trim().orEmpty(), topK, topP, temperature, seed, decideOnce).joinToString("\u0000")

    /**
     * How a request gets its system turn.
     * [cloneAvailable]: the runtime can clone conversations and prefill a system turn on its own (false keeps every
     * request [PromptCacheMode.FRESH] on the CPU).
     */
    fun mode(
        backend: LocalCacheBackend,
        modelPath: String?,
        request: PromptCacheRequest,
        cloneAvailable: Boolean = true,
        enabled: Boolean = true,
    ): PromptCacheMode {
        if (!enabled || hasRecurrentState(modelPath)) return PromptCacheMode.FRESH
        if (request.systemInstruction?.trim().orEmpty().length < MIN_CACHED_SYSTEM_CHARS) return PromptCacheMode.FRESH
        // Photo turns stay fresh: their system turn is short (the image encoder dominates), a second key would evict
        // the spoken questions' root on every photo question, and clones drifted in wording after image turns. A
        // decided photo question (its note given) has the spoken questions' system turn, so it shares their cache.
        if (request.imageCount > 0 && !request.photoDecided) return PromptCacheMode.FRESH
        return when (backend) {
            LocalCacheBackend.CPU -> if (cloneAvailable) PromptCacheMode.CLONE_ROOT else PromptCacheMode.FRESH
            LocalCacheBackend.GPU, LocalCacheBackend.NPU ->
                // Only spoken questions are frequent enough to keep a spare; a decide-once request has its own format.
                if (request.hasAudio && !request.decideOnce) PromptCacheMode.SPARE else PromptCacheMode.FRESH
        }
    }
}

enum class LocalCacheBackend { CPU, GPU, NPU }

enum class PromptCacheMode {
    /** A new conversation; the system turn is prefilled with the request. */
    FRESH,
    /** A clone of the conversation primed with this system turn (primed first when the key changed). */
    CLONE_ROOT,
    /** The conversation primed in the background after the last spoken question with this key; one is primed again after this turn. */
    SPARE,
}

/** What [LocalPromptCache.mode] needs to know about a request. */
data class PromptCacheRequest(
    val systemInstruction: String?,
    val hasAudio: Boolean,
    val imageCount: Int = 0,
    /** The photo comes with the spoken question's note (a decided photo question), so it has their system turn. */
    val photoDecided: Boolean = false,
    /** Android's structured route-only decision (its own response format). */
    val decideOnce: Boolean = false,
)

/** Cache folders of the on-device runtimes. */
object LocalModelCaches {
    /**
     * LiteRT-LM's compiled programs and weight caches: in the app's cache folder, kept between launches (iOS empties
     * the temporary folder, which made the first load after a while compile again). The system may still clear it
     * when storage runs low; the runtime then rebuilds it.
     */
    fun liteRtLmDir(): String = PlatformFilePaths.cacheDirectory() + PlatformFilePaths.separator() + "litertlm"
}
