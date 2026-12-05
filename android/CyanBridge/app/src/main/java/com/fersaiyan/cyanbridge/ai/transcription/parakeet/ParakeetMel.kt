package com.fersaiyan.cyanbridge.ai.transcription.parakeet

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Parakeet-TDT v3 front end for one 5 s window, as transformers' ParakeetFeatureExtractor computes it for a 80,000-sample
 * input (reference: ~/nvme_tmp/parakeet-npu-20261201/scripts/ref_pipeline.py, max diff 6e-5 vs transformers):
 * preemphasis 0.97, centered STFT (n_fft 512, hop 160, symmetric Hann 400 zero-padded to 512, zero padding), power,
 * 128 Slaney mel filters (0-8 kHz, Slaney norm), log(x + 2^-24), then per-bin (x - mean) / (std + 1e-5) over the
 * window's 500 frames (unbiased std). Output: [128 * 500] row-major (bin, frame), the encoder's [1, 128, 500] input.
 */
object ParakeetMel {
    const val SAMPLE_RATE = 16_000
    const val WINDOW_SAMPLES = 80_000
    const val FRAMES = 500
    const val BINS = 128
    private const val N_FFT = 512
    private const val HOP = 160
    private const val WIN = 400
    private const val SPEC = N_FFT / 2 + 1

    /** [BINS][SPEC] Slaney mel filters (librosa.filters.mel(sr=16000, n_fft=512, n_mels=128, norm="slaney")). */
    val filters: Array<FloatArray> = melFilters()

    /** Each filter's non-zero FFT bins [first, last]: Slaney triangles cover a few bins, so the sum skips the zeros. */
    private val filterFirst = IntArray(BINS) { b -> filters[b].indexOfFirst { it != 0f }.coerceAtLeast(0) }
    private val filterLast = IntArray(BINS) { b -> filters[b].indexOfLast { it != 0f } }
    private val window: DoubleArray = DoubleArray(N_FFT).also { w ->
        val off = (N_FFT - WIN) / 2
        for (n in 0 until WIN) w[off + n] = 0.5 - 0.5 * cos(2 * PI * n / (WIN - 1))
    }
    private val twiddleCos = DoubleArray(N_FFT / 2) { cos(-2 * PI * it / N_FFT) }
    private val twiddleSin = DoubleArray(N_FFT / 2) { sin(-2 * PI * it / N_FFT) }
    private val bitReverse = IntArray(N_FFT) { i ->
        var r = 0; var v = i
        repeat(9) { r = (r shl 1) or (v and 1); v = v shr 1 }
        r
    }

    /** [audio] must hold exactly [WINDOW_SAMPLES] samples in [-1, 1] (zero-pad short windows). */
    fun window(audio: FloatArray): FloatArray {
        require(audio.size == WINDOW_SAMPLES) { "window needs $WINDOW_SAMPLES samples, got ${audio.size}" }
        val pad = N_FFT / 2
        val y = DoubleArray(WINDOW_SAMPLES + 2 * pad)
        y[pad] = audio[0].toDouble()
        for (i in 1 until WINDOW_SAMPLES) y[pad + i] = audio[i] - 0.97f * audio[i - 1].toDouble()
        val mel = Array(FRAMES) { FloatArray(BINS) }
        val re = DoubleArray(N_FFT)
        val im = DoubleArray(N_FFT)
        val power = FloatArray(SPEC)
        for (f in 0 until FRAMES) {
            val start = f * HOP
            for (i in 0 until N_FFT) {
                val j = bitReverse[i]
                re[j] = y[start + i] * window[i]
                im[j] = 0.0
            }
            fft(re, im)
            for (k in 0 until SPEC) power[k] = (re[k] * re[k] + im[k] * im[k]).toFloat()
            val row = mel[f]
            for (b in 0 until BINS) {
                val filt = filters[b]
                var s = 0f
                for (k in filterFirst[b]..filterLast[b]) s += power[k] * filt[k]
                row[b] = ln(s.toDouble() + LOG_GUARD).toFloat()
            }
        }
        val out = FloatArray(BINS * FRAMES)
        for (b in 0 until BINS) {
            var sum = 0.0
            for (f in 0 until FRAMES) sum += mel[f][b]
            val mean = sum / FRAMES
            var sq = 0.0
            for (f in 0 until FRAMES) { val d = mel[f][b] - mean; sq += d * d }
            val std = sqrt(sq / (FRAMES - 1))
            val base = b * FRAMES
            for (f in 0 until FRAMES) out[base + f] = ((mel[f][b] - mean) / (std + 1e-5)).toFloat()
        }
        return out
    }

    /** In-place iterative radix-2 FFT; inputs already in bit-reversed order. */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        var size = 2
        while (size <= N_FFT) {
            val half = size / 2
            val step = N_FFT / size
            var start = 0
            while (start < N_FFT) {
                for (k in 0 until half) {
                    val wr = twiddleCos[k * step]; val wi = twiddleSin[k * step]
                    val a = start + k; val b = a + half
                    val tr = re[b] * wr - im[b] * wi
                    val ti = re[b] * wi + im[b] * wr
                    re[b] = re[a] - tr; im[b] = im[a] - ti
                    re[a] += tr; im[a] += ti
                }
                start += size
            }
            size *= 2
        }
    }

    private const val LOG_GUARD = 5.9604644775390625e-8 // 2^-24

    private fun hzToMel(f: Double): Double {
        val fSp = 200.0 / 3; val minLogHz = 1000.0; val minLogMel = minLogHz / fSp; val logStep = ln(6.4) / 27.0
        return if (f >= minLogHz) minLogMel + ln(max(f, 1e-10) / minLogHz) / logStep else f / fSp
    }

    private fun melToHz(m: Double): Double {
        val fSp = 200.0 / 3; val minLogHz = 1000.0; val minLogMel = minLogHz / fSp; val logStep = ln(6.4) / 27.0
        return if (m >= minLogMel) minLogHz * exp(logStep * (m - minLogMel)) else fSp * m
    }

    private fun melFilters(): Array<FloatArray> {
        val fftFreqs = DoubleArray(SPEC) { it * (SAMPLE_RATE / 2.0) / (SPEC - 1) }
        val lo = hzToMel(0.0); val hi = hzToMel(SAMPLE_RATE / 2.0)
        val melF = DoubleArray(BINS + 2) { melToHz(lo + (hi - lo) * it / (BINS + 1)) }
        return Array(BINS) { m ->
            val enorm = 2.0 / (melF[m + 2] - melF[m])
            FloatArray(SPEC) { k ->
                val lower = (fftFreqs[k] - melF[m]) / (melF[m + 1] - melF[m])
                val upper = (melF[m + 2] - fftFreqs[k]) / (melF[m + 2] - melF[m + 1])
                (max(0.0, min(lower, upper)) * enorm).toFloat()
            }
        }
    }
}
