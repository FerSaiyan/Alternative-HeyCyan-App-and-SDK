package com.fersaiyan.cyanbridge.localmodels.engine

import java.io.File

/**
 * LiteRT-LM packages of hybrid models with a recurrent (gated-delta / linear-attention) state: Qwen3.5 and LFM2.
 * Conversations cloned from one primed conversation share that state and drift apart from the 2nd clone on, even on
 * LiteRT-LM 0.20.0 (issue #3165), so the engine gives these models no system-prompt clone cache and no spare.
 */
object LiteRtRecurrentState {
    private val families = Regex("""qwen3[._]?5|lfm2""", RegexOption.IGNORE_CASE)

    fun isRecurrent(modelPath: String?): Boolean =
        modelPath != null && families.containsMatchIn(File(modelPath).name)
}
