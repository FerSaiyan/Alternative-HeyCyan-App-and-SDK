package com.fersaiyan.cyanbridge.shared.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * iOS parity with Android 2.6.1 on the shared assistant: the spoken "not heard" sentence, follow-ups after a photo
 * answer, and SMART photo questions on the decision flow ([SpokenPhotoQuestions]).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GlassesAssistantParityTest {
    private class Recorder {
        val events = mutableListOf<String>()
        val statuses = mutableListOf<String>()
        val saved = mutableListOf<Triple<String, String, Boolean>>()
        /** What the transcript path hears: the question, then each follow-up window (null: silence). */
        val heard = ArrayDeque<String?>()
        var followUpsOn = true
    }

    private class Photos(private val recorder: Recorder) : SpokenPhotoQuestions {
        var smart = true
        var captured = CapturedQuestion(null, heardSpeech = true, audioPath = "q.wav")
        var handled = true
        var photoSeen: ByteArray? = null

        /** A real flow object (never run by these fakes): the assistant only hands it back. */
        lateinit var flow: SpokenQuestionFlow

        override fun flowForPhotoQuestion(): SpokenQuestionFlow? = flow.takeIf { smart }.also { recorder.events += "photo flow ${it != null}" }

        override suspend fun recordPhotoQuestion(onsetMs: Long): CapturedQuestion = captured.also { recorder.events += "record photo question $onsetMs" }

        override suspend fun runPhotoQuestion(flow: SpokenQuestionFlow, captured: CapturedQuestion?, photo: Deferred<ByteArray?>): Boolean {
            if (captured == null) {
                recorder.events += "photo question abandoned"
                return true
            }
            if (!handled) return false
            photoSeen = photo.await()
            recorder.events += "run photo question ${captured.audioPath} photo=${photoSeen?.size}"
            return true
        }
    }

    private fun TestScope.assistant(recorder: Recorder, photos: SpokenPhotoQuestions? = null): GlassesAssistant {
        val voice = object : AssistantVoice {
            override suspend fun listen(initialTimeoutMs: Long): String? {
                recorder.events += "listen $initialTimeoutMs"
                return recorder.heard.removeFirstOrNull()
            }
            override suspend fun listenForFollowUp(initialTimeoutMs: Long): String? {
                recorder.events += "follow-up window $initialTimeoutMs"
                return recorder.heard.removeFirstOrNull()
            }
            override fun stopSpeaking() {}
            override fun say(text: String) { recorder.events += "say $text" }
            override suspend fun speakAndWait(text: String) { recorder.events += "speak and wait $text" }
            override fun notHeardCue() = SpokenQuestionTexts.notHeard("pt-BR")
            override fun waitCue() = "wait"
            override fun questionCue() = "ask"
            override fun usePlaybackRoute() {}
            override fun releaseAudio() { recorder.events += "release audio" }
            override fun streamingSpeech(beforeFirstChunk: suspend () -> Unit) = object : AssistantSpeechStream {
                override fun append(text: String) { recorder.events += "speak $text" }
                override suspend fun finish() {}
                override fun cancel() {}
            }
        }
        val brain = object : AssistantBrain {
            override suspend fun preload() {}
            override suspend fun answerImage(image: ByteArray, question: String, onToken: (String) -> Unit): String {
                recorder.events += "photo answer ${image.size} $question"
                return "about the photo: $question"
            }
            override suspend fun answerText(question: String, onToken: (String) -> Unit) = "answer to $question"
            override fun defaultImageQuestion() = "describe"
        }
        val output = object : AssistantOutput {
            override fun status(text: String) { recorder.statuses += text }
            override suspend fun saveAnswer(question: String, answer: String, photo: ByteArray?) {
                recorder.saved += Triple(question, answer, photo != null)
            }
        }
        val hooks = object : AssistantGlassesHooks {
            override suspend fun onNoQuestion() { recorder.events += "glasses released" }
        }
        return GlassesAssistant(
            this, voice, brain, output, { hooks },
            followUps = { recorder.followUpsOn },
            photoQuestions = photos,
        )
    }

    private fun TestScope.unusedFlow(): SpokenQuestionFlow {
        val unused = object : SpokenQuestionMicrophone {
            override suspend fun recordQuestion(onsetTimeoutMs: Long, followUp: Boolean) = error("not used")
            override fun deleteRecording(audioPath: String) = Unit
        }
        val brain = object : SpokenQuestionBrain {
            override val name = "fake"
            override val keepsConversation = false
            override suspend fun decide(audioPath: String, images: List<String>, session: SpokenSessionTurn?, routeOnly: Boolean, onToken: (String) -> Unit) = error("not used")
            override fun stopGeneration() = Unit
            override suspend fun answerRecording(audioPath: String, images: List<String>, extraInstruction: String?, onToken: (String) -> Unit) = error("not used")
            override suspend fun answerInSession(text: String, images: List<String>, note: String?, onToken: (String) -> Unit) = error("not used")
            override fun sessionTokens(): Int? = null
        }
        val actions = object : SpokenQuestionActions {
            override suspend fun takePhoto(): String? = null
            override fun deletePhoto(path: String) = Unit
            override val webSearchEngine = "none"
            override suspend fun searchWeb(query: String): WebSearchOutcome? = null
            override fun startPhoneTask(goal: String) = Unit
            override fun startLive(prompt: String, photo: LivePhoto?) = Unit
        }
        val speech = object : SpokenQuestionSpeech {
            override fun queueCue(cue: SpokenCue) = Unit
            override fun say(text: String) = Unit
            override fun sayQuestionFailed() = Unit
            override suspend fun speakAnswer(text: String) = Unit
            override fun englishSpeaker() = true
            override fun webResultsInstruction(answer: String?, snippets: List<String>, infoBox: String?) = ""
            override fun webSearchEmpty() = ""
            override fun webSearchFailed(offline: Boolean) = ""
        }
        return SpokenQuestionFlow(CoroutineScope(coroutineContext + SupervisorJob()), EmptyCoroutineContext, unused, brain, actions, speech)
    }

    @Test
    fun theSpokenAndFixedTextsAreLocalizedLikeAndroid() {
        assertEquals(SpokenQuestionFlow.NOT_HEARD, SpokenQuestionTexts.notHeard("en-US"))
        assertEquals("Não ouvi nenhuma pergunta. Tente de novo.", SpokenQuestionTexts.notHeard("pt-BR"))
        // German texts address the user formally.
        assertTrue("Sie" in SpokenQuestionTexts.notHeard("de"))
        assertEquals("Mais alguma coisa?", SpokenQuestionTexts.followUpCue("pt-BR"))
        assertEquals("还有别的吗？", SpokenQuestionTexts.followUpCue("zh-CN"))
        assertEquals("Anything else?", SpokenQuestionTexts.followUpCue("nl"))
        listOf("en", "pt", "es", "de", "fr", "it", "zh", "ko", "ru").map(SpokenQuestionTexts::notHeard).let {
            assertEquals(9, it.toSet().size)
        }
    }

    @Test
    fun silenceSaysTheNotHeardSentenceThenReleasesTheGlasses() = runTest {
        val recorder = Recorder().apply { heard += listOf(null) }
        assistant(recorder).askByVoice()
        advanceUntilIdle()

        val order = recorder.events
        assertTrue("speak and wait Não ouvi nenhuma pergunta. Tente de novo." in order, order.toString())
        assertTrue(order.indexOf("speak and wait Não ouvi nenhuma pergunta. Tente de novo.") < order.indexOf("release audio"))
        assertTrue(order.indexOf("release audio") < order.indexOf("glasses released"))
        // Android's onset: speech must start within 5 s of the cue.
        assertTrue("listen 5000" in order, order.toString())
    }

    @Test
    fun aPhotoAnswerIsFollowedByAFollowUpAboutTheSamePhoto() = runTest {
        val recorder = Recorder().apply { heard += listOf("o que é isso", "e de que cor é", null) }
        assistant(recorder).askAboutPhoto(byteArrayOf(1, 2, 3))
        advanceUntilIdle()

        val window = "follow-up window ${SpokenFollowUps.LISTEN_MS}"
        assertEquals(
            listOf("photo answer 3 o que é isso", window, "photo answer 3 e de que cor é", window),
            recorder.events.filter { it.startsWith("photo answer") || it.startsWith("follow-up") },
        )
        // The photo goes to the chat with the first answer only.
        assertEquals(listOf(true, false), recorder.saved.map { it.third })
        assertEquals("Follow-up window closed", recorder.statuses.last())
        assertTrue(recorder.statuses.none { it.startsWith("No question heard") })
    }

    @Test
    fun withContinueConversationOffAPhotoIsAnsweredOnce() = runTest {
        val recorder = Recorder().apply {
            followUpsOn = false
            heard += listOf("o que é isso", "never asked")
        }
        assistant(recorder).askAboutPhoto(byteArrayOf(1))
        advanceUntilIdle()

        assertTrue(recorder.events.none { it.startsWith("follow-up") }, recorder.events.toString())
        assertEquals(1, recorder.saved.size)
    }

    @Test
    fun aSmartPhotoQuestionRecordsWhileThePhotoTransfersAndRunsTheDecisionWithIt() = runTest {
        val recorder = Recorder()
        val photos = Photos(recorder).apply { flow = unusedFlow() }
        val assistant = assistant(recorder, photos)
        assistant.startPhotoQuestion { recorder.events += "photo requested"; true }
        advanceUntilIdle()
        // The photo arrives through the glasses: it goes to the question that waits for it, no new question starts.
        assistant.askAboutPhoto(byteArrayOf(7, 7))
        advanceUntilIdle()

        assertEquals(
            listOf("photo flow true", "photo requested", "record photo question 3300", "run photo question q.wav photo=2"),
            recorder.events,
        )
        assertFalse(recorder.events.any { it.startsWith("listen") || it.startsWith("photo answer") })
        assertFalse(assistant.isBusy)
    }

    @Test
    fun theCameraButtonsPhotoFirstIsRecordedForAndNothingHeardDescribesThePhoto() = runTest {
        val recorder = Recorder().apply { followUpsOn = false }
        val photos = Photos(recorder).apply {
            flow = unusedFlow()
            captured = CapturedQuestion(null, heardSpeech = false)
            handled = false
        }
        assistant(recorder, photos).askAboutPhoto(byteArrayOf(1, 2, 3, 4))
        advanceUntilIdle()

        assertEquals(listOf("photo flow true", "record photo question 3300", "photo answer 4 describe"), recorder.events.filter { !it.startsWith("speak") && it != "release audio" && it != "say wait" })
        assertEquals(listOf(Triple("📷 describe", "about the photo: describe", true)), recorder.saved)
    }

    @Test
    fun classicOrTranscriptPhotoQuestionsKeepTheTranscriptImageFlow() = runTest {
        val recorder = Recorder().apply {
            followUpsOn = false
            heard += listOf("o que é isso")
        }
        val photos = Photos(recorder).apply {
            flow = unusedFlow()
            smart = false
        }
        assistant(recorder, photos).askAboutPhoto(byteArrayOf(5))
        advanceUntilIdle()

        assertTrue("photo answer 1 o que é isso" in recorder.events, recorder.events.toString())
        assertFalse(recorder.events.any { it.startsWith("record photo question") })
    }

    @Test
    fun aRefusedPhotoRequestEndsTheSmartQuestionQuietly() = runTest {
        val recorder = Recorder()
        val photos = Photos(recorder).apply { flow = unusedFlow() }
        val done = CompletableDeferred<Unit>()
        assistant(recorder, photos).startPhotoQuestion { done.complete(Unit); false }
        advanceUntilIdle()

        assertTrue(done.isCompleted)
        assertTrue("photo question abandoned" in recorder.events, recorder.events.toString())
        assertTrue(recorder.statuses.any { it.startsWith("Image question was rejected") })
    }
}
