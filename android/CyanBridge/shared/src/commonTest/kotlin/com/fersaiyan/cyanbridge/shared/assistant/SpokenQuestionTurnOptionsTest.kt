package com.fersaiyan.cyanbridge.shared.assistant

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The additive options the iOS port uses: no follow-up listening, and a platform wrapper around a flow turn. */
@OptIn(ExperimentalCoroutinesApi::class)
class SpokenQuestionTurnOptionsTest {
    private val log = mutableListOf<String>()
    private val heard = ArrayDeque<CapturedQuestion>()

    private val microphone = object : SpokenQuestionMicrophone {
        override suspend fun recordQuestion(onsetTimeoutMs: Long, followUp: Boolean): CapturedQuestion {
            log += "record $onsetTimeoutMs"
            return heard.removeFirstOrNull() ?: CapturedQuestion(null, heardSpeech = false)
        }

        override fun deleteRecording(audioPath: String) { log += "delete $audioPath" }
    }

    private val brain = object : SpokenQuestionBrain {
        override val name = "PRO_SUBSCRIPTION"
        override val keepsConversation = true
        override suspend fun decide(
            audioPath: String,
            images: List<String>,
            session: SpokenSessionTurn?,
            routeOnly: Boolean,
            onToken: (String) -> Unit,
        ) = "[answer] Paris.".also { log += "decide $audioPath continue=${session?.continueConversation}" }
        override fun stopGeneration() {}
        override suspend fun answerRecording(audioPath: String, images: List<String>, extraInstruction: String?, onToken: (String) -> Unit) = "unused"
        override suspend fun answerInSession(text: String, images: List<String>, note: String?, onToken: (String) -> Unit) = "unused"
        override fun sessionTokens(): Int? = null
    }

    private val actions = object : SpokenQuestionActions {
        override suspend fun takePhoto(): String? = null
        override fun deletePhoto(path: String) {}
        override val webSearchEngine = "none"
        override suspend fun searchWeb(query: String): WebSearchOutcome? = null
        override fun startPhoneTask(goal: String) {}
        override fun startLive(prompt: String, photo: LivePhoto?) {}
    }

    private val speech = object : SpokenQuestionSpeech {
        override fun queueCue(cue: SpokenCue) {}
        override fun say(text: String) { log += "say $text" }
        override fun sayQuestionFailed() { log += "failed" }
        override suspend fun speakAnswer(text: String) { log += "speak $text" }
        override fun englishSpeaker() = true
        override fun webResultsInstruction(answer: String?, snippets: List<String>, infoBox: String?) = ""
        override fun webSearchEmpty() = ""
        override fun webSearchFailed(offline: Boolean) = ""
    }

    private fun TestScope.flow(settings: SpokenQuestionSettings) = SpokenQuestionFlow(
        generationScope = CoroutineScope(coroutineContext + SupervisorJob()),
        generationContext = EmptyCoroutineContext,
        microphone = microphone,
        brain = brain,
        actions = actions,
        speech = speech,
        settings = settings,
        clock = { 1_000_000L + testScheduler.currentTime },
    )

    @BeforeTest @AfterTest
    fun reset() = SpokenConversation.reset()

    @Test
    fun withoutFollowUpListeningTheMicrophoneOpensOncePerQuestion() = runTest {
        heard += CapturedQuestion(null, heardSpeech = true, audioPath = "q1.wav")
        heard += CapturedQuestion(null, heardSpeech = true, audioPath = "never.wav")
        flow(SpokenQuestionSettings(listenForFollowUps = false)).run()

        assertEquals(listOf("record 5000", "decide q1.wav continue=false", "speak Paris.", "delete q1.wav"), log)
        // A new question soon after still continues the conversation.
        assertTrue(SpokenConversation.canContinue(now = 1_000_000L + testScheduler.currentTime))
    }

    @Test
    fun byDefaultAFollowUpIsHeardAfterAnAnswer() = runTest {
        heard += CapturedQuestion(null, heardSpeech = true, audioPath = "q1.wav")
        flow(SpokenQuestionSettings()).run()

        assertEquals(listOf("record 5000", "decide q1.wav continue=false", "speak Paris.", "delete q1.wav", "record 4000"), log)
    }

    @Test
    fun glassesAssistantRunsTheFlowThroughThePlatformWrapper() = runTest {
        heard += CapturedQuestion(null, heardSpeech = true, audioPath = "q1.wav")
        val voice = object : AssistantVoice {
            override suspend fun listen(initialTimeoutMs: Long): String? = "transcript".also { log += "transcript listen" }
            override fun stopSpeaking() {}
            override fun say(text: String) {}
            override fun waitCue() = "wait"
            override fun questionCue() = "ask"
            override fun usePlaybackRoute() {}
            override fun releaseAudio() {}
            override fun streamingSpeech(beforeFirstChunk: suspend () -> Unit) = object : AssistantSpeechStream {
                override fun append(text: String) {}
                override suspend fun finish() {}
                override fun cancel() {}
            }
        }
        val assistantBrain = object : AssistantBrain {
            override suspend fun preload() {}
            override suspend fun answerImage(image: ByteArray, question: String, onToken: (String) -> Unit) = ""
            override suspend fun answerText(question: String, onToken: (String) -> Unit) = ""
            override fun defaultImageQuestion() = ""
        }
        val output = object : AssistantOutput {
            override fun status(text: String) {}
            override suspend fun saveAnswer(question: String, answer: String, photo: ByteArray?) {}
        }
        val flow = flow(SpokenQuestionSettings(listenForFollowUps = false))
        val assistant = GlassesAssistant(
            scope = this,
            voice = voice,
            brain = assistantBrain,
            output = output,
            glassesHooks = { AssistantGlassesHooks.None },
            spokenQuestions = { flow },
            runSpokenQuestion = { turn ->
                log += "wrapper start"
                try {
                    turn.run()
                } finally {
                    log += "wrapper end"
                }
            },
        )
        assistant.askByVoice()
        advanceUntilIdle()

        assertEquals("wrapper start", log.first())
        assertEquals("wrapper end", log.last())
        assertTrue("speak Paris." in log)
        assertTrue("transcript listen" !in log)
    }
}
