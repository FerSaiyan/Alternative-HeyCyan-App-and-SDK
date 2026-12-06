package com.fersaiyan.cyanbridge.shared.assistant

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** SMART spoken questions: a question about the view is answered about one glasses photo. */
@OptIn(ExperimentalCoroutinesApi::class)
class GlassesAssistantSmartQuestionTest {
    private class Recorder {
        val events = mutableListOf<String>()
        val saved = mutableListOf<Triple<String, String, Boolean>>()
        var heard = "o que estou vendo?"
        var photo: ByteArray? = byteArrayOf(1, 2, 3)
        var listens = 0
        var photoRequests = 0
        var photoProblem: String? = null
    }

    private fun TestScope.assistant(recorder: Recorder, hooksTakePhotos: Boolean = true): GlassesAssistant {
        val voice = object : AssistantVoice {
            override suspend fun listen(initialTimeoutMs: Long): String? {
                recorder.listens++
                return recorder.heard
            }
            override fun stopSpeaking() {}
            override fun say(text: String) { recorder.events += "say $text" }
            override fun waitCue() = "wait"
            override fun questionCue() = "ask"
            override fun noPhotoCue() = "no photo"
            override fun photoFailedCue() = "photo failed"
            override fun usePlaybackRoute() {}
            override fun releaseAudio() {}
            override fun streamingSpeech(beforeFirstChunk: suspend () -> Unit) = object : AssistantSpeechStream {
                override fun append(text: String) { recorder.events += "speak $text" }
                override suspend fun finish() {}
                override fun cancel() {}
            }
        }
        val brain = object : AssistantBrain {
            override suspend fun preload() {}
            override suspend fun answerImage(image: ByteArray, question: String, onToken: (String) -> Unit): String {
                recorder.events += "image answer to $question (${image.size} bytes)"
                return "you see a bottle"
            }
            override suspend fun answerText(question: String, onToken: (String) -> Unit): String {
                recorder.events += "text answer to $question"
                return "a voice answer"
            }
            override fun defaultImageQuestion() = "describe"
        }
        val output = object : AssistantOutput {
            override fun status(text: String) {}
            override suspend fun saveAnswer(question: String, answer: String, photo: ByteArray?) {
                recorder.saved += Triple(question, answer, photo != null)
            }
        }
        val hooks = object : AssistantGlassesHooks {
            override fun wantsPhotoFor(question: String) = hooksTakePhotos && TranscriptVisionIntent.needsCamera(question)

            override suspend fun photoForQuestion(): ByteArray? {
                recorder.photoRequests++
                return recorder.photo
            }

            override fun photoProblemCue(): String? = recorder.photoProblem
        }
        return GlassesAssistant(this, voice, brain, output, { hooks })
    }

    @Test
    fun aQuestionAboutTheViewIsAnsweredAboutOnePhotoWithoutAskingAgain() = runTest {
        val recorder = Recorder()
        assistant(recorder).askByVoice()
        advanceUntilIdle()

        assertEquals(1, recorder.listens)
        assertEquals(1, recorder.photoRequests)
        assertTrue("image answer to o que estou vendo? (3 bytes)" in recorder.events)
        assertTrue(recorder.events.none { it.startsWith("text answer") })
        assertEquals(listOf(Triple("📷 o que estou vendo?", "you see a bottle", true)), recorder.saved)
        // "One moment" comes before the photo is taken, not "Ask." again.
        assertEquals(listOf("say wait"), recorder.events.filter { it.startsWith("say") })
    }

    @Test
    fun withoutAPhotoAQuestionAboutTheViewIsNotAnsweredBlind() = runTest {
        // Answering it without the photo made the model invent a view (2026-11-29): say so and stop.
        val recorder = Recorder().apply { photo = null }
        assistant(recorder).askByVoice()
        advanceUntilIdle()

        assertEquals(1, recorder.listens)
        assertTrue("speak photo failed" in recorder.events, recorder.events.toString())
        assertTrue(recorder.events.none { it.startsWith("text answer") }, recorder.events.toString())
        assertTrue(recorder.saved.isEmpty())
    }

    @Test
    fun aLowBatteryIsSaidInsteadOfTryAgain() = runTest {
        val recorder = Recorder().apply {
            photo = null
            photoProblem = "battery low"
        }
        assistant(recorder).askByVoice()
        advanceUntilIdle()

        assertTrue("speak battery low" in recorder.events, recorder.events.toString())
        assertTrue("speak photo failed" !in recorder.events)
    }

    @Test
    fun aPlainQuestionTakesNoPhoto() = runTest {
        val recorder = Recorder().apply { heard = "Qual a capital da Cracóvia" }
        assistant(recorder).askByVoice()
        advanceUntilIdle()

        assertEquals(0, recorder.photoRequests)
        assertEquals(listOf(Triple("Qual a capital da Cracóvia", "a voice answer", false)), recorder.saved)
    }

    @Test
    fun glassesWithoutTheHookKeepEveryQuestionVoiceOnly() = runTest {
        val recorder = Recorder()
        assistant(recorder, hooksTakePhotos = false).askByVoice()
        advanceUntilIdle()

        assertEquals(0, recorder.photoRequests)
        assertEquals(listOf(Triple("o que estou vendo?", "a voice answer", false)), recorder.saved)
    }
}
