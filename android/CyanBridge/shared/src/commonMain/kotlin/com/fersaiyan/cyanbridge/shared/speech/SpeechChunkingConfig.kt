package com.fersaiyan.cyanbridge.shared.speech

/**
 * Configuration parameters for the multilingual streaming speech chunker ([MultilingualSpeechChunker]), used by the
 * spoken answers of both apps.
 */
data class SpeechChunkingConfig(
    // The first audible clause should arrive quickly; later chunks can be larger for prosody.
    val firstChunkMinCodePoints: Int = 12,
    val normalChunkMinCodePoints: Int = 35,
    val firstChunkPreferredMaxCodePoints: Int = 52,
    val preferredChunkMaxCodePoints: Int = 120,
    val hardChunkMaxCodePoints: Int = 180,
    val candidateBoundaryDelayMs: Long = 100L,
    val firstChunkIdleFlushMs: Long = 250L,
    val normalChunkIdleFlushMs: Long = 800L,
    val maxPendingTtsChunks: Int = 2,
    /** When the first chunk of an answer is spoken; later chunks always follow the sentence rules. */
    val firstChunk: FirstChunkPolicy = FirstChunkPolicy.CLAUSE,
)

/** When an answer's first chunk is spoken. */
enum class FirstChunkPolicy {
    /** At the first sentence end, at a comma after a short clause, or after a short pause in tokens (default). */
    CLAUSE,

    /** Only at the end of the first sentence (or of the reply), however long the model takes to write it. */
    WHOLE_SENTENCE,

    /** As soon as a few whole words arrived ([SpeechChunkingConfig.firstChunkMinCodePoints]), cut at the last space. */
    WORDS,
}
