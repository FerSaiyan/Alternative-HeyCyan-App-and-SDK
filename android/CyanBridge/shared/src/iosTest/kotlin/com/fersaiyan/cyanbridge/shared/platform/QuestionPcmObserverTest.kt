package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.assistant.SpokenLatencyFeatures
import com.fersaiyan.cyanbridge.shared.audio.QuestionEndpoint
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Early start and the voice check while speaking see the question as Android's AudioQuestionRecorder observer does. */
class QuestionPcmObserverTest {
    private fun tone(rate: Int, ms: Int) = ShortArray(rate * ms / 1000) { (8_000 * sin(2 * PI * 440.0 * it / rate)).toInt().toShort() }

    private fun silence(rate: Int, ms: Int) = ShortArray(rate * ms / 1000)

    private class Observer(override val tentativeSilenceMs: Long?) : QuestionPcmObserver {
        val events = mutableListOf<String>()
        var samples = 0

        override fun onPcm(samples: ShortArray) {
            this.samples += samples.size
        }

        override fun onTentativeEnd(pcm: ShortArray) {
            events += "tentative ${pcm.size * 1000 / QuestionAudio.SAMPLE_RATE} ms"
        }

        override fun onSpeechResumed() {
            events += "resumed"
        }
    }

    @Test
    fun aHalfSecondPauseIsATentativeEndAndSpeechAfterItResumes() {
        val observer = Observer(SpokenLatencyFeatures.TENTATIVE_SILENCE_MS)
        val recorder = QuestionPcmRecorder(inputRate = 16_000, onsetTimeoutMs = 5_000, observer = observer)
        recorder.append(tone(16_000, 800))
        recorder.append(silence(16_000, 600))
        recorder.append(tone(16_000, 500))
        recorder.append(silence(16_000, 1_200))

        assertEquals(QuestionEndpoint.Decision.COMPLETE, recorder.decision)
        // 0.8 s of speech + 0.5 s pause; then 0.1 s more pause, 0.5 s of speech and 0.5 s of pause.
        assertEquals(listOf("tentative 1300 ms", "resumed", "tentative 2400 ms"), observer.events)
        // Every kept 16 kHz sample went to the observer, in order (the scoring while speaking sees the kept recording).
        assertEquals(recorder.pcm().size, observer.samples)
    }

    @Test
    fun withoutEarlyStartNoTentativeEndIsReported() {
        val observer = Observer(tentativeSilenceMs = null)
        val recorder = QuestionPcmRecorder(inputRate = 16_000, onsetTimeoutMs = 5_000, observer = observer)
        recorder.append(tone(16_000, 800))
        recorder.append(silence(16_000, 1_200))
        assertTrue(observer.events.isEmpty())
        assertEquals(recorder.pcm().size, observer.samples)
    }

    @Test
    fun theIosQuestionOnsetIsAndroids() {
        assertEquals(5_000L, IOS_QUESTION_ONSET_MS)
        assertEquals(com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionSettings().questionOnsetMs, IOS_QUESTION_ONSET_MS)
    }
}
