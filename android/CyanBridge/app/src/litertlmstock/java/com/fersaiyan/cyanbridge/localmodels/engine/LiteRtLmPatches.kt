package com.fersaiyan.cyanbridge.localmodels.engine

import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig

/**
 * The CyanBridge-patched LiteRT-LM API (-PlocalLiteRtLmAarPath, src/litertlmpatched): on the stock Maven runtime
 * (this file) every call keeps the stock behaviour.
 */
internal object LiteRtLmPatches {
    /** Patch B: conversations can skip the vision encoder; it loads with the first image and can be released. */
    const val LAZY_VISION = false

    /** Patch C: EngineConfig.gpuWeightConfig (convertWeightsOnGpu). */
    const val GPU_WEIGHT_CONFIG = false

    fun withVision(config: ConversationConfig, @Suppress("UNUSED_PARAMETER") enabled: Boolean): ConversationConfig = config

    fun releaseVision(@Suppress("UNUSED_PARAMETER") engine: Engine): Boolean = false

    fun visionLoaded(@Suppress("UNUSED_PARAMETER") engine: Engine): Boolean? = null

    fun withGpuWeights(config: EngineConfig, @Suppress("UNUSED_PARAMETER") convertWeightsOnGpu: Boolean?): EngineConfig = config

    /** Patch D: conversation state (KV cache) saved to and restored from a file. */
    const val STATE_PERSISTENCE = false

    fun saveState(@Suppress("UNUSED_PARAMETER") conversation: com.google.ai.edge.litertlm.Conversation, @Suppress("UNUSED_PARAMETER") path: String): Long =
        throw UnsupportedOperationException("stock LiteRT-LM has no state persistence")

    fun conversationFromState(
        @Suppress("UNUSED_PARAMETER") engine: Engine,
        @Suppress("UNUSED_PARAMETER") config: ConversationConfig,
        @Suppress("UNUSED_PARAMETER") path: String,
    ): com.google.ai.edge.litertlm.Conversation = throw UnsupportedOperationException("stock LiteRT-LM has no state persistence")
}
