package com.fersaiyan.cyanbridge.localmodels.engine

/** Hexagon (Qualcomm HTP) clock vote for LiteRT CompiledModel NPU models. */
enum class NpuVote { DEFAULT, HIGH_PERFORMANCE, BURST }

/**
 * One vote for the whole app (Device Run 2026-12-07, NpuVoteOrderTest, S24 Ultra + S22): the Qualcomm dispatch library
 * takes its performance vote from the FIRST NPU model opened in the process, app LiteRT or LiteRT-LM alike, and keeps it
 * for the life of the process; later models' options are ignored and closing every model does not reset it. LiteRT-LM
 * hard-codes BURST, so the app asks for BURST too and the clocks no longer depend on which model happens to open first.
 * The options also turn QNN's Info logging off (LiteRT-LM runs with it off): at Info the HTP logs every graph
 * execution, which cost Gemma about 15 % of its decode speed when the app's options won.
 * Measured (S24 Ultra SM8650; default vote first -> BURST first): Gemma 4 E2B NPU decode 113 -> 29 ms per token, first
 * token 400 -> 122 ms; Parakeet encoder 165 -> 38 ms per 5 s; WeSpeaker 9.8 -> 1.4 ms per 2 s. S22 WeSpeaker 10.3 -> 3.6 ms.
 */
internal object NpuVotePolicy {
    /** What every app NPU model asks for. */
    val APP: NpuVote = NpuVote.BURST

    /** The vote to pass to the dispatch library on [vendor]; null on other vendors (they get no Qualcomm options). */
    fun requested(vendor: LiteRtNpuSupport.Vendor?, vote: NpuVote = APP): NpuVote? =
        vote.takeIf { vendor == LiteRtNpuSupport.Vendor.QUALCOMM }
}
