package com.fersaiyan.cyanbridge.shared.transcription

import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.sqrt
import kotlin.time.TimeSource

/** The Parakeet encoder of one platform: [mel] [128 * 500] -> encoder states [1024 * 63] (dim-major). */
fun interface ParakeetEncoder {
    fun run(mel: FloatArray): FloatArray
}

/**
 * Parakeet-TDT v3 speech-to-text, the platform-independent part: 5 s windows every 2.56 s
 * ([ParakeetDecoding.windows]) through [ParakeetMel], [encoder] and the split TDT [decoder], merged word by word.
 * Android runs it over its NPU / CPU encoders (app: ParakeetEngine), iOS over LiteRT on the CPU. Not thread-safe.
 */
class ParakeetPipeline(
    private val encoder: ParakeetEncoder,
    private val decoder: ParakeetDecoding.TdtDecoder,
    private val vocab: List<String>,
) {
    /** Time spent in the encoder and in the decoder so far (ns). */
    var encoderNanos = 0L
        private set
    var decoderNanos = 0L
        private set

    /** Transcribes mono 16 kHz [samples] in [-1, 1]; [onWindow] gets (done, total) after each window. */
    fun transcribe(samples: FloatArray, cancelled: () -> Boolean = { false }, onWindow: (Int, Int) -> Unit = { _, _ -> }): String =
        ParakeetDecoding.detokenize(transcribeKept(samples, cancelled, onWindow), vocab)

    /** Like [transcribe], word by word, each with the time its first token was emitted (80 ms resolution). */
    fun transcribeWords(
        samples: FloatArray,
        cancelled: () -> Boolean = { false },
        onWindow: (Int, Int) -> Unit = { _, _ -> },
    ): List<SpeakerDiarization.TimedWord> =
        transcribeKept(samples, cancelled, onWindow).mapNotNull { word ->
            ParakeetDecoding.detokenize(listOf(word), vocab).takeIf { it.isNotBlank() }
                ?.let { SpeakerDiarization.TimedWord(word.frame * FRAME_SECONDS, it) }
        }

    private fun transcribeKept(samples: FloatArray, cancelled: () -> Boolean, onWindow: (Int, Int) -> Unit): List<ParakeetDecoding.Kept> {
        val windows = ParakeetDecoding.windows(samples.size)
        val kept = ArrayList<ParakeetDecoding.Kept>()
        val buffer = FloatArray(ParakeetMel.WINDOW_SAMPLES)
        windows.forEachIndexed { k, window ->
            if (cancelled()) throw CancellationException("Parakeet transcription cancelled")
            buffer.fill(0f)
            val n = minOf(ParakeetMel.WINDOW_SAMPLES, samples.size - window.start)
            if (n > 0) samples.copyInto(buffer, 0, window.start, window.start + n)
            val t0 = TimeSource.Monotonic.markNow()
            val states = encoder.run(ParakeetMel.window(buffer))
            val encoded = t0.elapsedNow()
            val tokens = ParakeetDecoding.greedy(states, decoder)
            encoderNanos += encoded.inWholeNanoseconds
            decoderNanos += (t0.elapsedNow() - encoded).inWholeNanoseconds
            ParakeetDecoding.mergeWords(tokens, vocab, k, window, kept)
            onWindow(k + 1, windows.size)
        }
        return kept
    }

    companion object {
        /** One encoder frame: 8x subsampling of 10 ms mel frames. */
        const val FRAME_SECONDS = 0.08

        /** One silent window must give finite, non-constant encoder states (a broken accelerator build does not). */
        fun probe(encoder: ParakeetEncoder) {
            val out = encoder.run(ParakeetMel.window(FloatArray(ParakeetMel.WINDOW_SAMPLES)))
            check(out.size == ParakeetDecoding.ENC_DIM * ParakeetDecoding.ENC_FRAMES) { "encoder gave ${out.size} values" }
            var sum = 0.0
            var sq = 0.0
            for (v in out) {
                check(v.isFinite()) { "encoder output is not finite" }
                sum += v; sq += v * v
            }
            val mean = sum / out.size
            check(sqrt(sq / out.size - mean * mean) > 1e-4) { "encoder output is flat" }
        }
    }
}
