package com.fersaiyan.cyanbridge.localmodels.engine

import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.GpuWeightConfig

/**
 * The CyanBridge-patched LiteRT-LM 0.20.0 (~/nvme_tmp/litertlm-patched/out/<stamp>/CHANGES.md): A = Reset() KV double
 * clear (no API), B = lazy vision encoder, C = GPU weight conversion setting. Built with -PlocalLiteRtLmAarPath.
 */
internal object LiteRtLmPatches {
    const val LAZY_VISION = true
    const val GPU_WEIGHT_CONFIG = true

    /** [enabled] false: creating the conversation does not load the vision encoder (an image sent anyway loads it). */
    fun withVision(config: ConversationConfig, enabled: Boolean): ConversationConfig = config.copy(visionEnabled = enabled)

    /** Releases the vision encoder (waits for a running image encode); true when it was loaded. */
    fun releaseVision(engine: Engine): Boolean = engine.releaseVisionExecutor()

    fun visionLoaded(engine: Engine): Boolean? = engine.isVisionExecutorLoaded()

    /** [convertWeightsOnGpu] null keeps the runtime default (true: Adreno then writes no weight cache). */
    fun withGpuWeights(config: EngineConfig, convertWeightsOnGpu: Boolean?): EngineConfig =
        if (convertWeightsOnGpu == null) config else config.copy(gpuWeightConfig = GpuWeightConfig(convertWeightsOnGpu = convertWeightsOnGpu))

    /**
     * Patch D (A-D AAR): conversation state = history + KV cache + step, with fingerprints (model, backend,
     * maxNumTokens, runtime, preface hash). Verified on the CPU; GPU unverified, NPU unimplemented.
     */
    const val STATE_PERSISTENCE = true

    /** Waits for pending work, writes atomically; returns the bytes written. */
    fun saveState(conversation: Conversation, path: String): Long = conversation.saveState(path)

    /** Throws on any fingerprint mismatch (nothing is created); does not prefill the preface again. */
    fun conversationFromState(engine: Engine, config: ConversationConfig, path: String): Conversation =
        engine.createConversationFromState(config, path)
}
