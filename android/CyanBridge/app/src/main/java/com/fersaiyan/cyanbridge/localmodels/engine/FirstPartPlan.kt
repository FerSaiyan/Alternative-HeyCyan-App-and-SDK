package com.fersaiyan.cyanbridge.localmodels.engine

import com.fersaiyan.cyanbridge.localmodels.settings.LocalComputeBackend

/**
 * Where a photo question's first part (LiteRtLocalInferenceEngine.prepareFirstPart: the photo that arrived before the
 * recording) starts. A glasses question has the spoken questions' system turn, which the engine keeps prepared: the CPU
 * clone root (primed, or restored from its saved state) or the GPU/NPU spare. Starting there, only the photo is
 * prefilled; a fresh conversation prefills the whole system turn again first (A35 CPU: ~650 tokens, ~3.3 s).
 */
internal object FirstPartPlan {
    enum class Source {
        /** A clone of the CPU root (the root is primed or restored first when missing). */
        CLONE,
        /** The GPU/NPU spare when it holds this system turn; a fresh conversation when there is none. */
        SPARE,
        /** A new conversation that prefills the system turn and the part together. */
        FRESH,
    }

    fun choose(
        backend: LocalComputeBackend?,
        /** The request is a glasses question with the prepared system turn (GenerationConfig.cacheSystemTurn). */
        cacheSystemTurn: Boolean,
        /** The engine's prompt cache is on (and the primed first part is). */
        promptCache: Boolean,
        /** Qwen3.5/LFM2: clones and spares share the recurrent state; never reuse them. */
        recurrentState: Boolean,
        /** The runtime clones conversations and cloning did not fail on this load. */
        cloneAvailable: Boolean,
        /** The system turn is long enough to be kept prepared at all (MIN_CACHED_SYSTEM_CHARS). */
        longSystemTurn: Boolean,
    ): Source = when {
        !cacheSystemTurn || !promptCache || recurrentState || !longSystemTurn || backend == null -> Source.FRESH
        backend == LocalComputeBackend.CPU -> if (cloneAvailable) Source.CLONE else Source.FRESH
        else -> Source.SPARE
    }
}
