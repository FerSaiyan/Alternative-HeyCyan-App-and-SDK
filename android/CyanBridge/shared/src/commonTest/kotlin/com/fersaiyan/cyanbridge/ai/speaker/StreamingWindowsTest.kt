package com.fersaiyan.cyanbridge.ai.speaker

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StreamingWindowsTest {
    private val windowSamples = 32_000

    /** Silence, then voiced segments (ms) separated by pauses (ms), then trailing silence. */
    private fun recording(leadMs: Int, parts: List<Pair<Int, Int>>, tailMs: Int, seed: Int): ShortArray {
        val random = Random(seed)
        val out = ArrayList<Short>()
        fun silence(ms: Int) = repeat(ms * 16) { out += (random.nextInt(41) - 20).toShort() }
        silence(leadMs)
        for ((voicedMs, pauseMs) in parts) {
            repeat(voicedMs * 16) { out += (3_000 * sin(2 * PI * 220 * out.size / 16_000.0) + random.nextInt(201) - 100).toInt().toShort() }
            silence(pauseMs)
        }
        silence(tailMs)
        return out.toShortArray()
    }

    /** Feeds [pcm] in recorder-sized chunks (not frame aligned) and returns every start reported while recording. */
    private fun streamed(pcm: ShortArray, chunk: Int): List<Int> {
        val windows = StreamingWindows(windowSamples)
        val buffer = ShortArray(pcm.size)
        val starts = mutableListOf<Int>()
        var size = 0
        while (size < pcm.size) {
            val n = minOf(chunk, pcm.size - size)
            pcm.copyInto(buffer, size, size, size + n)
            size += n
            starts += windows.feed(buffer, size)
        }
        return starts
    }

    @Test
    fun theWindowsTheCheckUsesAreTheSameSamplesAsSpeakerGatePolicyAndAllButTheTailAreScoredWhileRecording() {
        val cases = listOf(
            recording(leadMs = 350, parts = listOf(2_100 to 0), tailMs = 1_000, seed = 1),
            recording(leadMs = 400, parts = listOf(1_400 to 300, 1_600 to 0), tailMs = 1_000, seed = 2),
            recording(leadMs = 10, parts = listOf(5_000 to 0), tailMs = 1_000, seed = 3),
            recording(leadMs = 700, parts = listOf(2_000 to 400, 3_000 to 420, 2_700 to 0), tailMs = 1_000, seed = 4),
        )
        for ((i, pcm) in cases.withIndex()) {
            val picked = StreamingWindows.picked(pcm, windowSamples)
            val expected = SpeakerGatePolicy.spread(
                SpeakerMath.windows(SpeakerMath.trimToSpeech(pcm), windowSamples, minSamples = SpeakerGatePolicy.MIN_SCORED_SAMPLES),
            )
            assertEquals(expected.size, picked.size, "case $i")
            picked.zip(expected).forEach { (start, window) -> assertContentEquals(window, SpeakerMath.window(pcm, start, windowSamples), "case $i") }
            for (chunk in listOf(320, 256, 1_000)) {
                val early = streamed(pcm, chunk)
                val bounds = SpeakerMath.speechBounds(pcm)!!
                val tail = bounds.last + 1 - windowSamples
                val missing = picked.filter { it !in early }
                assertTrue(missing.all { it == tail }, "case $i chunk $chunk: only the end-aligned tail may be left, missing $missing")
                // The windows scored early are whole seconds from the speech start (SpeakerMath.windowStarts' grid).
                assertTrue(early.all { (it - bounds.first) % 16_000 == 0 }, "case $i")
            }
        }
    }

    @Test
    fun shortSpeechIsTiledSoNothingIsScoredEarly() {
        val pcm = recording(leadMs = 300, parts = listOf(1_200 to 0), tailMs = 1_000, seed = 5)
        assertEquals(emptyList(), StreamingWindows.picked(pcm, windowSamples))
        assertEquals(1, SpeakerGatePolicy.scoringWindows(pcm, SpeakerModelSpecs.WESPEAKER_INT8).size)
    }
}
