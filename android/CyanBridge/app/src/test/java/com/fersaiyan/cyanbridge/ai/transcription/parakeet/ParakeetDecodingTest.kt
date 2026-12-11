package com.fersaiyan.cyanbridge.ai.transcription.parakeet

import com.fersaiyan.cyanbridge.shared.transcription.ParakeetDecoding
import com.fersaiyan.cyanbridge.shared.transcription.ParakeetDecoding.BLANK
import com.fersaiyan.cyanbridge.shared.transcription.ParakeetDecoding.LOGITS
import com.fersaiyan.cyanbridge.shared.transcription.ParakeetDecoding.VOCAB
import org.junit.Assert.assertEquals
import org.junit.Test

class ParakeetDecodingTest {
    @Test fun `windows cover the audio and own every frame once`() {
        assertEquals(listOf(ParakeetDecoding.Window(0, 0, 63)), ParakeetDecoding.windows(30_000))
        assertEquals(1, ParakeetDecoding.windows(80_000).size)
        val w = ParakeetDecoding.windows(16_000 * 30)
        assertEquals(11, w.size)
        assertEquals(0 to 47, w.first().ownLo to w.first().ownHi)
        assertEquals(15 to 63, w.last().ownLo to w.last().ownHi)
        assertEquals(10 * 40_960, w.last().start)
    }

    /** Scripted decoder: per prediction (number of tokens emitted so far), per frame, the token and duration. */
    private class Script(val plan: List<Map<Int, Pair<Int, Int>>>) : ParakeetDecoding.TdtDecoder {
        var predictions = 0
        override fun start(encoder: FloatArray) = Unit
        override fun predict(token: Int, h: FloatArray, c: FloatArray) =
            ParakeetDecoding.Prediction(floatArrayOf(predictions++.toFloat()), h, c)
        override fun joint(frame: Int, pred: FloatArray): FloatArray {
            val (tok, dur) = plan.getOrNull(pred[0].toInt())?.get(frame) ?: (BLANK to 4)
            return FloatArray(LOGITS).also { it[tok] = 10f; it[VOCAB + dur] = 10f }
        }
    }

    @Test fun `greedy TDT follows durations and re-runs the prediction network only after tokens`() {
        // State 0: blank (dur 4) until frame 8 emits token 100 (dur 0, stay); state 1: frame 8 emits 101 (dur 2);
        // state 2: everything blank.
        val script = Script(listOf(mapOf(8 to (100 to 0)), mapOf(8 to (101 to 2)), emptyMap()))
        val out = ParakeetDecoding.greedy(FloatArray(1), script)
        assertEquals(listOf(8 to 100, 8 to 101), out)
        assertEquals(3, script.predictions)
    }

    @Test fun `ten tokens on one frame force an advance`() {
        val loop = Script(List(30) { mapOf(0 to (200 to 0)) } + listOf(emptyMap()))
        val out = ParakeetDecoding.greedy(FloatArray(1), loop)
        assertEquals(10, out.count { it.first == 0 })
    }

    private val vocab = List(8192) { "x$it" }.toMutableList().apply {
        this[20] = "▁Hello"; this[21] = "▁wor"; this[22] = "ld"; this[23] = "▁again"; this[24] = "?"; this[5] = "<|pnc|>"
    }

    @Test fun `words straddling a seam are kept once, whole`() {
        val kept = mutableListOf<ParakeetDecoding.Kept>()
        val w = ParakeetDecoding.windows(16_000 * 8) // two windows
        // Window 0 owns frames [0, 47): "Hello" at 10, "world" starts at 46 (owned), its "ld" at 48.
        ParakeetDecoding.mergeWords(listOf(10 to 20, 46 to 21, 48 to 22, 50 to 5), vocab, 0, w[0], kept)
        // Window 1 (offset 32): fragment "ld" at 16 (dropped), "world" again at 14 (before ownLo 15, dropped),
        // "again?" at 30 (owned).
        ParakeetDecoding.mergeWords(listOf(14 to 21, 16 to 22, 30 to 23, 31 to 24), vocab, 1, w[1], kept)
        assertEquals("Hello world again?", ParakeetDecoding.detokenize(kept, vocab))
    }

    @Test fun `a repeated word across the seam is skipped`() {
        val kept = mutableListOf<ParakeetDecoding.Kept>()
        val w = ParakeetDecoding.windows(16_000 * 8)
        ParakeetDecoding.mergeWords(listOf(46 to 23), vocab, 0, w[0], kept)
        ParakeetDecoding.mergeWords(listOf(15 to 23), vocab, 1, w[1], kept) // absolute 47: same word, 1 frame later
        assertEquals("again", ParakeetDecoding.detokenize(kept, vocab))
    }
}
