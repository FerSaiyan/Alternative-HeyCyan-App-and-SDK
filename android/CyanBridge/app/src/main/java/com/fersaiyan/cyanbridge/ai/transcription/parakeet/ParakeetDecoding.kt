package com.fersaiyan.cyanbridge.ai.transcription.parakeet

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * Parakeet-TDT v3 decoding, as the host reference (scripts/ref_pipeline.py) that matched transformers on 48 clips and
 * on 30 s files in 6 languages.
 */
object ParakeetDecoding {
    const val BLANK = 8192
    const val VOCAB = 8193
    const val LOGITS = 8198 // 8193 tokens (incl. blank) + 5 TDT durations (0..4 frames)
    const val ENC_FRAMES = 63
    const val ENC_DIM = 1024
    const val STATE = 2 * 640
    const val PRED = 640
    const val STEP_SAMPLES = 40_960 // 2.56 s = 32 encoder frames of 80 ms
    const val STEP_FRAMES = 32
    const val OWN_LO = 15
    private const val MAX_SYMBOLS = 10
    private const val CONTROL_TOKENS = 10 // <unk>, <|nospeech|>, <pad>, <|endoftext|>, ... are never spoken

    /** Prediction-network output [PRED] after a token, and the next LSTM state ([STATE] each). */
    class Prediction(val out: FloatArray, val h: FloatArray, val c: FloatArray)

    /**
     * The TDT decoder in three parts (one file, three signatures): the joint's encoder projection once per window, the
     * prediction network once per emitted token, the joint once per decoded frame.
     */
    interface TdtDecoder {
        /** Starts a window: [encoder] [ENC_DIM * ENC_FRAMES] (dim-major, as the encoder outputs it). */
        fun start(encoder: FloatArray)

        /** Prediction network after [token] from the LSTM state [h] / [c]. */
        fun predict(token: Int, h: FloatArray, c: FloatArray): Prediction

        /** Logits [LOGITS] (tokens, then durations) for encoder frame [frame] of the started window. */
        fun joint(frame: Int, pred: FloatArray): FloatArray
    }

    /** A 5 s window of the audio: [start] sample, and the encoder frames [ownLo, ownHi) whose words it keeps. */
    data class Window(val start: Int, val ownLo: Int, val ownHi: Int)

    /** Windows of [ParakeetMel.WINDOW_SAMPLES] every [STEP_SAMPLES] covering [samples]; each 80 ms frame owned once. */
    fun windows(samples: Int): List<Window> {
        val n = max(1, ceil(max(samples - ParakeetMel.WINDOW_SAMPLES, 0).toDouble() / STEP_SAMPLES).toInt() + 1)
        return List(n) { k ->
            Window(
                start = k * STEP_SAMPLES,
                ownLo = if (k == 0) 0 else OWN_LO,
                ownHi = if (k == n - 1) ENC_FRAMES else OWN_LO + STEP_FRAMES,
            )
        }
    }

    /**
     * Greedy TDT over one window: token = argmax of the first [VOCAB] logits, duration = argmax of the last 5. Blank
     * keeps the prediction and advances max(duration, 1) frames; an emitted token re-runs the prediction network and
     * advances its duration (at most [MAX_SYMBOLS] tokens per frame). Returns (frame, token) for every emitted token.
     */
    fun greedy(encoder: FloatArray, decoder: TdtDecoder): List<Pair<Int, Int>> {
        decoder.start(encoder)
        var p = decoder.predict(BLANK, FloatArray(STATE), FloatArray(STATE))
        val out = ArrayList<Pair<Int, Int>>()
        var t = 0
        var symbols = 0
        while (t < ENC_FRAMES) {
            val logits = decoder.joint(t, p.out)
            var tok = 0
            for (i in 1 until VOCAB) if (logits[i] > logits[tok]) tok = i
            var dur = 0
            for (i in 1 until LOGITS - VOCAB) if (logits[VOCAB + i] > logits[VOCAB + dur]) dur = i
            if (tok == BLANK) {
                t += max(dur, 1); symbols = 0
                continue
            }
            out += t to tok
            p = decoder.predict(tok, p.h, p.c)
            symbols++
            if (symbols >= MAX_SYMBOLS) {
                t += max(dur, 1); symbols = 0
            } else if (dur > 0) {
                t += dur; symbols = 0
            }
        }
        return out
    }

    /** Words kept so far: absolute encoder frame of the word's first token, and its token ids. */
    class Kept(val frame: Int, val tokens: List<Int>)

    /**
     * Word-level ownership: a word is a token starting with U+2581 plus the continuation pieces / punctuation after it.
     * The window owning the word's first frame keeps the whole word; a leading fragment (pieces before the first word
     * start, the tail of a word from the previous window) is dropped; an identical word repeated across the seam
     * within 3 frames is skipped.
     */
    fun mergeWords(tokens: List<Pair<Int, Int>>, vocab: List<String>, windowIndex: Int, window: Window, kept: MutableList<Kept>) {
        val words = ArrayList<Triple<Int, MutableList<Int>, Boolean>>()
        for ((frame, tok) in tokens) {
            if (tok < CONTROL_TOKENS) continue
            val starts = vocab[tok].startsWith(SPACE)
            if (starts || words.isEmpty()) words += Triple(frame, mutableListOf(tok), starts) else words.last().second += tok
        }
        val offset = windowIndex * STEP_FRAMES
        for ((frame, toks, starts) in words) {
            if (!starts && offset > 0) continue
            if (frame < window.ownLo || frame >= window.ownHi) continue
            val absFrame = offset + frame
            val last = kept.lastOrNull()
            if (last != null && last.tokens == toks && abs(last.frame - absFrame) <= 3) continue
            kept += Kept(absFrame, toks)
        }
    }

    fun detokenize(kept: List<Kept>, vocab: List<String>): String =
        kept.joinToString("") { word -> word.tokens.joinToString("") { vocab[it] } }.replace(SPACE, " ").trim()

    private const val SPACE = "▁"
}
