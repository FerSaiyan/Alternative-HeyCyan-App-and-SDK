package com.fersaiyan.cyanbridge.localmodels.engine

import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags

/**
 * LiteRT-LM 0.20.0 turns the handwritten NPU components (NEON greedy sampling, hardware masking, hardware KV-cache
 * update, hardware PLE) off unless the .litertlm metadata or these flags enable them. Our NPU packages were built
 * and device-tested with them on (0.19.1), so keep them on.
 */
@OptIn(ExperimentalApi::class)
internal fun applyNpuExecutorDefaults() {
    ExperimentalFlags.enableNeonForNpuGreedySampling = true
    ExperimentalFlags.useHwMaskingForNpu = true
    ExperimentalFlags.useHwCacheUpdateForNpu = true
    ExperimentalFlags.useHwPleForNpu = true
}
