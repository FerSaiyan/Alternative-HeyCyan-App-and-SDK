package com.fersaiyan.cyanbridge.localmodels.engine

import com.google.ai.edge.litertlm.BenchmarkInfo

/**
 * Bench branch only (bench/npu-numbers-260): read-only observations of [LiteRtLocalInferenceEngine]'s system-prompt
 * cache for SpokenLatencyTest. Nothing in the app reads these; they do not change what the engine does.
 */
internal object LiteRtBenchProbe {
    /** Where the last request's conversation came from: spare | clone | prepared | fresh. */
    @Volatile var conversationSource: String? = null
    /** Prefill/decode statistics of the last turn (only when ExperimentalFlags.enableBenchmark was on at load). */
    @Volatile var lastBenchmark: BenchmarkInfo? = null
    /** A GPU/NPU spare is primed and waiting (cleared when a request takes it). */
    @Volatile var spareReady: Boolean = false
    /** Milliseconds the last spare / CPU root priming took. */
    @Volatile var lastPrimeMs: Long = -1
    /** Number of system-turn primings (spare or CPU root) since load. */
    @Volatile var primeCount: Int = 0
    /** A CPU root is primed for the current system turn. */
    @Volatile var rootPrimed: Boolean = false
    /** The load-time audio-encoder warm-up finished (it closes any spare, so priming waits for it). */
    @Volatile var audioWarmDone: Boolean = false

    /** Per-turn wall-clock marks (System.nanoTime) for the latency breakdown (EarlyStartLatencyTest). */
    @Volatile var tGenerateCalledNs: Long = 0
    @Volatile var tLockedNs: Long = 0
    @Volatile var tConversationReadyNs: Long = 0
    @Volatile var tSendNs: Long = 0
    /** nanoTime of each streamed message with text in the last turn. */
    val messageNs: MutableList<Long> = java.util.Collections.synchronizedList(ArrayList())
    /** Engine.initialize() of the last load, and the audio warm-up after it (ms). */
    @Volatile var lastInitializeMs: Long = -1
    @Volatile var lastAudioWarmMs: Long = -1

    /** Bench only (GPU load profile): load the GPU engine without its vision encoder, to see that encoder's share. */
    @Volatile var noVision: Boolean = false

    /** The last CPU system-turn prime was restored from a saved state (PromptStateFiles) instead of prefilled. */
    @Volatile var lastPrimeRestored: Boolean = false

    /** GPU prompt-state decision measured at the last prime (PromptStateFiles), null when none ran. */
    @Volatile var lastGpuStateDecision: String? = null

    /** Hybrid / lazy vision: how long the last on-demand vision encoder load took (ms), -1 when none ran. */
    @Volatile var lastVisionLoadMs: Long = -1

    /** Visual tokens per photo of the loaded engine (null = the model's default, 280). */
    @Volatile var visualTokenBudget: Int? = null

    /** Photo question first part (prepareFirstPart): where it started (clone | spare | fresh), its time, its reply. */
    @Volatile var firstPartSource: String? = null
    @Volatile var lastFirstPartMs: Long = -1
    @Volatile var firstPartAck: String? = null

    fun turnStarted(generateCalledNs: Long) {
        tGenerateCalledNs = generateCalledNs
        tLockedNs = 0; tConversationReadyNs = 0; tSendNs = 0
        messageNs.clear()
    }

    fun reset() {
        conversationSource = null
        lastBenchmark = null
        spareReady = false
        lastPrimeMs = -1
        primeCount = 0
        rootPrimed = false
        audioWarmDone = false
        firstPartSource = null
        lastFirstPartMs = -1
        firstPartAck = null
    }
}
