package com.fersaiyan.cyanbridge.shared.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GlassesAssistantTest {
    private class Recorder {
        val events = mutableListOf<String>()
        val saved = mutableListOf<Triple<String, String, Boolean>>()
        var heard: suspend () -> String? = { "what is this" }
        /** Set to simulate the voice-profile check; null keeps the default (text or silence). */
        var checked: (suspend () -> HeardQuestion)? = null
        var reply: suspend (String) -> String = { "an answer" }
    }

    private fun TestScope.assistant(recorder: Recorder): GlassesAssistant {
        val voice = object : AssistantVoice {
            override suspend fun listen(initialTimeoutMs: Long): String? = recorder.heard()
            override suspend fun listenChecked(initialTimeoutMs: Long, flow: String): HeardQuestion =
                recorder.checked?.invoke() ?: super.listenChecked(initialTimeoutMs, flow)
            override fun stopSpeaking() { recorder.events += "stop speaking" }
            override fun say(text: String) { recorder.events += "say $text" }
            override fun waitCue() = "wait"
            override fun questionCue() = "ask"
            override fun usePlaybackRoute() {}
            override fun releaseAudio() { recorder.events += "release audio" }
            override fun streamingSpeech(beforeFirstChunk: suspend () -> Unit) = object : AssistantSpeechStream {
                var opened = false
                override fun append(text: String) {
                    if (!opened) {
                        opened = true
                        backgroundScope.launchNow { beforeFirstChunk() }
                    }
                    recorder.events += "speak $text"
                }
                override suspend fun finish() { recorder.events += "speech done" }
                override fun cancel() { recorder.events += "speech cancelled" }
            }
        }
        val brain = object : AssistantBrain {
            override suspend fun preload() {}
            override suspend fun answerImage(image: ByteArray, question: String, onToken: (String) -> Unit) = recorder.reply(question)
            override suspend fun answerText(question: String, onToken: (String) -> Unit) = recorder.reply(question)
            override fun defaultImageQuestion() = "describe"
        }
        val output = object : AssistantOutput {
            override fun status(text: String) {}
            override suspend fun saveAnswer(question: String, answer: String, photo: ByteArray?) {
                recorder.saved += Triple(question, answer, photo != null)
            }
        }
        val hooks = object : AssistantGlassesHooks {
            override suspend fun beforeAnswer() { recorder.events += "glasses thinking" }
            override suspend fun beforeFirstChunk() { recorder.events += "glasses speaking" }
            override suspend fun afterAnswer() { recorder.events += "glasses stop" }
            override suspend fun onNoQuestion() { recorder.events += "glasses released" }
        }
        return GlassesAssistant(this, voice, brain, output, { hooks })
    }

    @Test
    fun voiceQuestionIsAnsweredSavedAndTheGlassesStopAfterwards() = runTest {
        val recorder = Recorder()
        assistant(recorder).askByVoice()
        advanceUntilIdle()

        assertEquals(listOf(Triple("what is this", "an answer", false)), recorder.saved)
        val order = recorder.events
        assertTrue(order.indexOf("glasses thinking") < order.indexOf("speak an answer"))
        assertTrue(order.indexOf("speech done") < order.indexOf("glasses stop"))
        assertTrue(order.indexOf("glasses stop") < order.indexOf("release audio"))
    }

    @Test
    fun silenceReleasesTheGlassesWithoutAnswering() = runTest {
        val recorder = Recorder().apply { heard = { null } }
        assistant(recorder).askByVoice()
        advanceUntilIdle()

        assertTrue(recorder.saved.isEmpty())
        assertTrue("glasses released" in recorder.events)
        assertTrue("glasses thinking" !in recorder.events)
    }

    @Test
    fun silentPhotoQuestionUsesTheDefaultQuestionAndAttachesThePhoto() = runTest {
        val recorder = Recorder().apply { heard = { null } }
        assistant(recorder).askAboutPhoto(byteArrayOf(1, 2, 3))
        advanceUntilIdle()

        assertEquals(listOf(Triple("📷 describe", "an answer", true)), recorder.saved)
    }

    @Test
    fun anotherVoiceHearsTheNoticeAndNothingIsAnsweredOrSaved() = runTest {
        val recorder = Recorder().apply {
            checked = { HeardQuestion.NotWearer("Not your voice.") }
            reply = { error("no model call for another voice") }
        }
        val assistant = assistant(recorder)
        assistant.askByVoice()
        advanceUntilIdle()
        assistant.askAboutPhoto(byteArrayOf(4))
        advanceUntilIdle()

        assertTrue(recorder.saved.isEmpty())
        assertEquals(2, recorder.events.count { it == "speak Not your voice." })
        assertEquals(2, recorder.events.count { it == "glasses released" })
        assertTrue("glasses thinking" !in recorder.events)
        val order = recorder.events
        assertTrue(order.indexOf("speech done") < order.indexOf("release audio"))
    }

    @Test
    fun errorRepliesAreNotSavedButTheGlassesStillStop() = runTest {
        val recorder = Recorder().apply { reply = { "Error: relay down" } }
        assistant(recorder).askByVoice()
        advanceUntilIdle()

        assertTrue(recorder.saved.isEmpty())
        assertTrue("speech cancelled" in recorder.events)
        assertTrue("glasses stop" in recorder.events)
    }

    @Test
    fun aNewPhotoReplacesTheRunningQuestion() = runTest {
        val recorder = Recorder()
        val firstAnswer = CompletableDeferred<String>()
        recorder.reply = { question -> if (question == "what is this") firstAnswer.await() else "photo answer" }
        val assistant = assistant(recorder)
        assistant.askByVoice()
        advanceUntilIdle()

        recorder.heard = { "and this?" }
        assistant.askAboutPhoto(byteArrayOf(9))
        advanceUntilIdle()

        assertEquals(listOf(Triple("📷 and this?", "photo answer", true)), recorder.saved)
        // The replaced turn still left the glasses' AI state before the new one began.
        assertEquals(2, recorder.events.count { it == "glasses stop" })
        assertTrue(!assistant.isBusy)
    }

    @Test
    fun stopEndsAQuestionAtAnyMomentAndTheNextOneWorks() = runTest {
        val recorder = Recorder()
        val assistant = assistant(recorder)
        // Nothing runs: only the speech is silenced.
        assistant.stop()
        advanceUntilIdle()
        assertEquals(listOf("stop speaking"), recorder.events)

        // While listening: the microphone's cleanup ends before the audio route and the glasses are released.
        recorder.heard = { try { CompletableDeferred<String>().await() } finally { recorder.events += "microphone closed" } }
        assistant.askByVoice()
        advanceUntilIdle()
        assistant.stop()
        advanceUntilIdle()
        val order = recorder.events
        assertTrue(order.indexOf("microphone closed") in 0 until order.indexOf("release audio"))
        assertTrue("glasses released" in order)
        assertTrue(!assistant.isBusy)

        // While the model answers, with a new question at once: nothing of the stopped one is spoken or saved.
        recorder.heard = { "what is this" }
        recorder.reply = { CompletableDeferred<String>().await() }
        assistant.askByVoice()
        advanceUntilIdle()
        assistant.stop()
        recorder.reply = { "second answer" }
        assistant.askByVoice()
        advanceUntilIdle()
        assertEquals(listOf(Triple("what is this", "second answer", false)), recorder.saved)
        assertTrue(!assistant.isBusy)
    }
}

private fun CoroutineScope.launchNow(block: suspend () -> Unit) {
    launch(start = CoroutineStart.UNDISPATCHED) { block() }
}
