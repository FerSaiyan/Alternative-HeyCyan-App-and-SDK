package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.audio.PcmEnergy
import com.fersaiyan.cyanbridge.shared.audio.QuestionEndpoint
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The question recording's 16 kHz conversion, endpointing and WAV file. */
class QuestionAudioTest {
    private fun tone(rate: Int, ms: Int, amplitude: Double = 8_000.0, hz: Double = 440.0) =
        ShortArray(rate * ms / 1000) { i -> (amplitude * sin(2 * PI * hz * i / rate)).roundToInt().toShort() }

    private fun silence(rate: Int, ms: Int) = ShortArray(rate * ms / 1000)

    /** Feeds [samples] in tap-sized buffers. */
    private fun PcmResampler.feed(samples: ShortArray, chunk: Int = 1024): ShortArray {
        val out = ArrayList<Short>()
        var i = 0
        while (i < samples.size) {
            out += process(samples.copyOfRange(i, minOf(samples.size, i + chunk))).toList()
            i += chunk
        }
        return out.toShortArray()
    }

    @Test
    fun everyInputRateBecomes16kHzWithTheSameDuration() {
        for (rate in listOf(8_000, 16_000, 24_000, 44_100, 48_000)) {
            val out = PcmResampler(rate).feed(tone(rate, 1_000))
            assertTrue(abs(out.size - 16_000) <= 2, "rate $rate gave ${out.size} samples")
        }
    }

    @Test
    fun speechLevelsSurviveTheConversion() {
        for (rate in listOf(8_000, 48_000)) {
            val input = tone(rate, 500)
            val out = PcmResampler(rate).feed(input)
            val ratio = PcmEnergy.rms(out) / PcmEnergy.rms(input)
            assertTrue(ratio in 0.85..1.05, "rate $rate kept ${ratio * 100} % of the level")
        }
    }

    @Test
    fun sixteenKilohertzPassesThroughUnchanged() {
        val input = tone(16_000, 100)
        assertTrue(input.contentEquals(PcmResampler(16_000).feed(input)))
    }

    @Test
    fun silenceIsNoQuestion() {
        val recorder = QuestionPcmRecorder(inputRate = 48_000, onsetTimeoutMs = 5_000)
        repeat(6) { recorder.append(silence(48_000, 1_000)) }
        assertEquals(QuestionEndpoint.Decision.NO_SPEECH, recorder.decision)
        assertFalse(recorder.heardSpeech)
    }

    @Test
    fun speechThenSilenceEndsTheQuestionAndKeepsItsAudio() {
        val recorder = QuestionPcmRecorder(inputRate = 16_000, onsetTimeoutMs = 5_000)
        recorder.append(silence(16_000, 500))
        recorder.append(tone(16_000, 1_200))
        assertEquals(QuestionEndpoint.Decision.CONTINUE, recorder.decision)
        recorder.append(silence(16_000, 3_000))
        assertEquals(QuestionEndpoint.Decision.COMPLETE, recorder.decision)
        assertTrue(recorder.heardSpeech)
        // 0.5 s before + 1.2 s speech + 1 s of silence that ended it (Android 2.6.0's endpoint, QuestionEndpoint).
        assertEquals(2_700, recorder.pcm().size * 1000 / 16_000)
        assertTrue("endpoint=COMPLETE" in recorder.summary())
    }

    @Test
    fun theStartOfTheRecordingIsDropped() {
        val recorder = QuestionPcmRecorder(inputRate = 16_000, onsetTimeoutMs = 5_000, headSkipMs = 200)
        // A loud cue tail in the first 200 ms does not count as the question starting.
        recorder.append(tone(16_000, 200))
        recorder.append(silence(16_000, 300))
        assertFalse(recorder.heardSpeech)
        assertEquals(300 * 16, recorder.pcm().size)
    }

    @Test
    fun aStalledInputEndsTheQuestionWithWhatWasSaid() {
        val spoke = QuestionPcmRecorder(inputRate = 16_000, onsetTimeoutMs = 5_000)
        spoke.append(tone(16_000, 600))
        spoke.stalled("no audio")
        assertEquals(QuestionEndpoint.Decision.COMPLETE, spoke.decision)

        val silent = QuestionPcmRecorder(inputRate = 16_000, onsetTimeoutMs = 5_000)
        silent.stalled("no audio")
        assertEquals(QuestionEndpoint.Decision.NO_SPEECH, silent.decision)
        assertTrue("(no audio)" in silent.summary())
    }

    @Test
    fun theListeningToneIsShortAndFadesInAndOut() {
        val tone = QuestionAudio.tone(120)
        assertEquals(1_920, tone.size)
        assertEquals(0, tone.first().toInt())
        assertTrue(abs(tone.last().toInt()) < 200)
        assertTrue(tone.maxOf { abs(it.toInt()) } in 10_000..12_000)
    }

    @Test
    fun theWavIsCanonical16kHzMonoPcm16() {
        val wav = QuestionAudio.wav(shortArrayOf(1, -2, 300))
        assertEquals(44 + 6, wav.size)
        assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
        assertEquals("WAVE", wav.copyOfRange(8, 12).decodeToString())
        fun le32(at: Int) = (0 until 4).sumOf { (wav[at + it].toInt() and 0xFF) shl (8 * it) }
        fun le16(at: Int) = (wav[at].toInt() and 0xFF) or ((wav[at + 1].toInt() and 0xFF) shl 8)
        assertEquals(1, le16(22)) // mono
        assertEquals(16_000, le32(24))
        assertEquals(16, le16(34))
        assertEquals(6, le32(40))
        assertEquals(1, le16(44))
        assertEquals(0xFFFE, le16(46))
        assertEquals(300, le16(48))
        assertEquals(32_767, QuestionAudio.floatToPcm16(2f).toInt())
        assertEquals(-32_767, QuestionAudio.floatToPcm16(-1f).toInt())
    }
}
