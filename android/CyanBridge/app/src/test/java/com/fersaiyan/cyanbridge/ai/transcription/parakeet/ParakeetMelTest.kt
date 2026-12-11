package com.fersaiyan.cyanbridge.ai.transcription.parakeet

import com.fersaiyan.cyanbridge.shared.transcription.ParakeetMel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** Golden values from the host reference (ref_pipeline.py, itself within 6e-5 of transformers' feature extractor). */
class ParakeetMelTest {
    private val golden: Map<String, List<String>> =
        javaClass.getResourceAsStream("/parakeet/mel_golden.txt")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line -> line.substringBefore(' ') to line.substringAfter(' ').split(' ') }

    /** Two sines plus LCG noise, the same signal the golden data was computed from. */
    private fun signal(): FloatArray {
        var state = 12345L
        return FloatArray(ParakeetMel.WINDOW_SAMPLES) { n ->
            state = (1664525L * state + 1013904223L) and 0xFFFFFFFFL
            val noise = state / 4294967296.0 - 0.5
            (0.3 * sin(2 * PI * 440 * n / 16000) + 0.1 * sin(2 * PI * 1250 * n / 16000) + 0.05 * noise).toFloat()
        }
    }

    @Test fun `test signal matches the reference`() {
        val x = signal()
        golden.getValue("x_head").map(String::toFloat).forEachIndexed { i, v -> assertEquals(v, x[i], 1e-7f) }
    }

    @Test fun `mel filters match librosa slaney`() {
        val row = ParakeetMel.filters[10]
        val want = golden.getValue("filters_row10").associate { it.substringBefore(':').toInt() to it.substringAfter(':').toFloat() }
        for (k in row.indices) assertEquals("bin 10, fft $k", want[k] ?: 0f, row[k], 1e-6f)
        val sum = ParakeetMel.filters.sumOf { r -> r.sumOf { it.toDouble() } }
        assertEquals(golden.getValue("filters_sum").single().toDouble(), sum, 1e-3)
    }

    @Test fun `normalized log mel matches the reference`() {
        val mel = ParakeetMel.window(signal())
        assertEquals(ParakeetMel.BINS * ParakeetMel.FRAMES, mel.size)
        var worst = 0f
        for (f in listOf(0, 1, 250, 499)) {
            golden.getValue("frame$f").map(String::toFloat).forEachIndexed { b, v ->
                worst = maxOf(worst, abs(v - mel[b * ParakeetMel.FRAMES + f]))
            }
        }
        assertTrue("max abs diff $worst", worst < 2e-3f)
        golden.getValue("bin_mean_first50").map(String::toFloat).forEachIndexed { b, v ->
            val mean = (0 until 50).sumOf { mel[b * ParakeetMel.FRAMES + it].toDouble() } / 50
            assertEquals("bin $b", v.toDouble(), mean, 2e-3)
        }
    }
}
