package com.fersaiyan.cyanbridge.ai.speaker

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The voice check while speaking (Android StreamingSpeakerCheck) on the common engine: same verdict, fewer embeddings after the endpoint. */
@OptIn(ExperimentalCoroutinesApi::class)
class StreamingSpeakerScorerTest {
    /** Counts the windows the model embeds. */
    private class CountingHost : SpeakerModelHost {
        private val base = FakeModelHost()
        var embeds = 0

        override fun activeSpec() = base.activeSpec()
        override fun isInstalled(spec: SpeakerModelSpec) = base.isInstalled(spec)
        override fun open(spec: SpeakerModelSpec): SpeakerWindowModel? {
            val model = base.open(spec) ?: return null
            return object : SpeakerWindowModel {
                override val spec = model.spec
                override fun embed(window: FloatArray): FloatArray {
                    embeds++
                    return model.embed(window)
                }
                override fun close() = model.close()
            }
        }
        override fun onAcceleratedModelFailed(spec: SpeakerModelSpec, error: Throwable) = base.onAcceleratedModelFailed(spec, error)
    }

    private fun enroll(store: VoiceprintStore) {
        repeat(3) { store.savePendingPhrase(it, FakeVoices.silence(300) + FakeVoices.speech(FakeVoices.A, 2_600) + FakeVoices.silence(300)) }
        store.complete(EnrollmentInfo("en-US", "phone_mic", 3, 1L, 2L))
    }

    @Test
    fun scoringWhileRecordingGivesTheSameVerdictAndLeavesLittleForTheEnd() = runTest {
        for (pitch in listOf(FakeVoices.A, FakeVoices.B)) {
            val host = CountingHost()
            val engine = VoiceProfileEngine(VoiceprintStore(MemoryVoiceprintFiles()), host, now = { 1L }, worker = UnconfinedTestDispatcher(testScheduler))
            enroll(engine.store)
            val question = FakeVoices.silence(400) + FakeVoices.speech(pitch, 5_000) + FakeVoices.silence(1_000)
            val whole = engine.check(question, "voice")

            val streamingHost = CountingHost()
            val streamingEngine = VoiceProfileEngine(VoiceprintStore(MemoryVoiceprintFiles()), streamingHost, now = { 1L }, worker = UnconfinedTestDispatcher(testScheduler))
            enroll(streamingEngine.store)
            streamingEngine.ensureTemplate()
            val templateEmbeds = streamingHost.embeds
            val scorer = StreamingSpeakerScorer(streamingEngine, this)
            question.toList().chunked(320).forEach { scorer.onPcm(it.toShortArray()) }
            testScheduler.advanceUntilIdle()
            val embedsWhileRecording = streamingHost.embeds - templateEmbeds
            val streamed = scorer.finish(question, "voice")

            assertEquals(whole.answer, streamed.answer, "pitch $pitch")
            assertEquals(whole.reason, streamed.reason)
            assertEquals(assertNotNull(whole.score).score, assertNotNull(streamed.score).score, 1e-6f)
            // Windows were scored while the question was spoken; after the endpoint at most the tail window is left.
            assertTrue(embedsWhileRecording > 0, "scored while recording: $embedsWhileRecording")
            val afterEndpoint = streamingHost.embeds - templateEmbeds - embedsWhileRecording
            assertTrue(afterEndpoint <= 1, "after the endpoint: $afterEndpoint")
        }
    }

    @Test
    fun aCancelledScorerScoresNothingMore() = runTest {
        val host = CountingHost()
        val engine = VoiceProfileEngine(VoiceprintStore(MemoryVoiceprintFiles()), host, now = { 1L }, worker = UnconfinedTestDispatcher(testScheduler))
        enroll(engine.store)
        engine.ensureTemplate()
        val before = host.embeds
        val scorer = StreamingSpeakerScorer(engine, this)
        scorer.cancel()
        FakeVoices.speech(FakeVoices.A, 4_000).toList().chunked(320).forEach { scorer.onPcm(it.toShortArray()) }
        testScheduler.advanceUntilIdle()
        assertEquals(before, host.embeds)
        assertFalse(engine.store.loadTemplate(SpeakerModelSpecs.DEFAULT.id) == null)
    }
}
