package com.fersaiyan.cyanbridge.shared.assistant

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Early start (LatencyExperiments test flag): the decision turn begun at a tentative end of the question. */
class EarlyStartFlowTest {
    private sealed interface Step
    private data class Tentative(val atMs: Long, val path: String) : Step
    private data class Resumed(val atMs: Long) : Step

    private class Fakes(val local: Boolean = true) {
        val log = mutableListOf<String>()
        var steps: List<Step> = emptyList()
        var endsAtMs = 0L
        var result = CapturedQuestion(null, heardSpeech = true, audioPath = "q.wav")
        val reply = "[answer] Canberra is the capital."
        var firstSpokenAtMs = -1L
        val spoken = StringBuilder()
        lateinit var scope: TestScope

        val microphone = object : SpokenQuestionMicrophone {
            override suspend fun recordQuestion(onsetTimeoutMs: Long, followUp: Boolean): CapturedQuestion {
                log += "record"
                if (followUp) return CapturedQuestion(null, heardSpeech = false)
                delay(endsAtMs)
                return result
            }

            override suspend fun recordQuestion(onsetTimeoutMs: Long, followUp: Boolean, earlyStart: EarlyStartListener?): CapturedQuestion {
                if (followUp || earlyStart == null) return recordQuestion(onsetTimeoutMs, followUp)
                log += "record early"
                var now = 0L
                for (step in steps) {
                    val at = when (step) { is Tentative -> step.atMs; is Resumed -> step.atMs }
                    delay(at - now)
                    now = at
                    when (step) {
                        is Tentative -> earlyStart.onTentativeEnd(step.path)
                        is Resumed -> earlyStart.onSpeechResumed()
                    }
                }
                delay(endsAtMs - now)
                return result
            }

            override fun deleteRecording(audioPath: String) { log += "delete $audioPath" }
        }

        val brain = object : SpokenQuestionBrain {
            override val name = "LOCAL_AGENT"
            override val keepsConversation = true
            override val prefillBeforeVerdict = local
            override suspend fun decide(
                audioPath: String,
                images: List<String>,
                session: SpokenSessionTurn?,
                routeOnly: Boolean,
                onToken: (String) -> Unit,
            ): String {
                log += "decide $audioPath continue=${session?.continueConversation} at=${scope.testScheduler.currentTime}"
                try {
                    delay(300) // audio encoder + prefill
                    reply.chunked(4).forEach {
                        delay(30)
                        onToken(it)
                    }
                } catch (cancelled: CancellationException) {
                    log += "cancelled $audioPath"
                    throw cancelled
                }
                return reply
            }
            override fun stopGeneration() { log += "stop generation" }
            override suspend fun answerRecording(audioPath: String, images: List<String>, extraInstruction: String?, onToken: (String) -> Unit) = ""
            override suspend fun answerInSession(text: String, images: List<String>, note: String?, onToken: (String) -> Unit) = ""
            override fun sessionTokens(): Int? = null
        }

        val actions = object : SpokenQuestionActions {
            override suspend fun takePhoto(): String? = null
            override fun deletePhoto(path: String) = Unit
            override val webSearchEngine = "GOOGLE"
            override suspend fun searchWeb(query: String): WebSearchOutcome? = null
            override fun startPhoneTask(goal: String) = Unit
            override fun startLive(prompt: String, photo: LivePhoto?) = Unit
        }

        val speech = object : SpokenQuestionSpeech {
            override fun queueCue(cue: SpokenCue) = Unit
            override fun say(text: String) { log += "say $text" }
            override fun sayQuestionFailed() { log += "say failed" }
            override suspend fun speakAnswer(text: String) { log += "speak $text" }
            override fun answerStream(afterCue: Boolean): SpokenAnswerStream = object : SpokenAnswerStream {
                override fun append(text: String) {
                    if (firstSpokenAtMs < 0) firstSpokenAtMs = scope.testScheduler.currentTime
                    spoken.append(text)
                }
                override suspend fun finish(answer: String) { log += "spoken $spoken" }
                override fun cancel() { log += "stream cancelled" }
            }
            override fun englishSpeaker() = true
            override fun webResultsInstruction(answer: String?, snippets: List<String>, infoBox: String?) = ""
            override fun webSearchEmpty() = ""
            override fun webSearchFailed(offline: Boolean) = ""
        }

        fun TestScope.flow(earlyStart: Boolean = true): SpokenQuestionFlow {
            scope = this
            return SpokenQuestionFlow(
                generationScope = CoroutineScope(coroutineContext + SupervisorJob()),
                generationContext = EmptyCoroutineContext,
                microphone = microphone,
                brain = brain,
                actions = actions,
                speech = speech,
                settings = SpokenQuestionSettings(earlyStart = earlyStart),
                clock = { CLOCK_BASE + testScheduler.currentTime },
            )
        }

        fun decides() = log.filter { it.startsWith("decide") }.map { it.substringBefore(" at=") }
    }

    @BeforeTest @AfterTest
    fun resetConversation() = SpokenConversation.reset()

    @Test
    fun theTurnStartedAtTheTentativeEndIsTakenOverAndNothingIsSpokenBeforeTheVerdict() = runTest {
        val fakes = Fakes().apply {
            steps = listOf(Tentative(1_500, "early.wav"))
            endsAtMs = 2_200 // full endpoint (1 s) plus the voice check
        }
        with(fakes) { flow().run() }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("decide early.wav continue=false"), fakes.decides())
        assertTrue(fakes.log.contains("spoken Canberra is the capital."), fakes.log.toString())
        // The model ran from 1.5 s (prefill done at 1.8 s) but the first words wait for the recording's end and verdict.
        assertEquals(2_200L, fakes.firstSpokenAtMs)
        assertTrue(fakes.log.containsAll(listOf("delete early.wav", "delete q.wav")), fakes.log.toString())
        assertFalse(fakes.log.any { it.startsWith("cancelled") })
    }

    @Test
    fun speechThatResumesCancelsTheEarlyTurnAndTheNextTentativeEndStartsAgain() = runTest {
        val fakes = Fakes().apply {
            steps = listOf(Tentative(1_000, "early1.wav"), Resumed(1_100), Tentative(2_600, "early2.wav"))
            endsAtMs = 3_300
        }
        with(fakes) { flow().run() }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("decide early1.wav continue=false", "decide early2.wav continue=false"), fakes.decides())
        assertTrue(fakes.log.contains("cancelled early1.wav"))
        assertTrue(fakes.log.contains("delete early1.wav"))
        assertTrue(fakes.log.contains("spoken Canberra is the capital."))
        assertEquals(3_300L, fakes.firstSpokenAtMs)
    }

    @Test
    fun anotherVoiceCancelsTheEarlyTurnAndOnlyTheNotYourVoiceCueIsSpoken() = runTest {
        val fakes = Fakes().apply {
            steps = listOf(Tentative(1_500, "early.wav"))
            endsAtMs = 1_700 // the verdict comes while the early turn still prefills
            result = CapturedQuestion(null, heardSpeech = true, error = "Not your voice.")
        }
        with(fakes) { flow().run() }
        testScheduler.advanceUntilIdle()
        assertTrue(fakes.log.contains("cancelled early.wav"), fakes.log.toString())
        assertTrue(fakes.log.contains("say Not your voice."))
        assertTrue(fakes.log.contains("delete early.wav"))
        assertEquals(-1L, fakes.firstSpokenAtMs)
        assertEquals("", fakes.spoken.toString())
    }

    @Test
    fun aModelOffThePhoneNeverStartsBeforeTheVerdict() = runTest {
        val fakes = Fakes(local = false).apply {
            steps = listOf(Tentative(1_500, "early.wav"))
            endsAtMs = 2_200
        }
        with(fakes) { flow().run() }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("record", "decide q.wav continue=false"), fakes.log.filter { it == "record" || it.startsWith("decide") }.map { it.substringBefore(" at=") }.take(2))
        assertTrue(fakes.log.first { it.startsWith("decide") }.endsWith("at=2200"))
    }

    @Test
    fun withTheFlagOffTheQuestionIsDecidedAfterItEnds() = runTest {
        val fakes = Fakes().apply { endsAtMs = 2_200 }
        with(fakes) { flow(earlyStart = false).run() }
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("decide q.wav continue=false"), fakes.decides())
        assertFalse(fakes.log.contains("record early"))
    }

    @Test
    fun aQuestionThatContinuesTheOpenConversationIsNotStartedEarly() = runTest {
        SpokenConversation.turnEnded(CLOCK_BASE)
        val fakes = Fakes().apply {
            steps = listOf(Tentative(1_500, "early.wav"))
            endsAtMs = 2_200
        }
        with(fakes) { flow().run() }
        testScheduler.advanceUntilIdle()
        // An early turn would have opened a new conversation and closed the open one.
        assertEquals(listOf("decide q.wav continue=true"), fakes.decides())
        assertTrue(fakes.log.contains("delete early.wav"))
    }

    private companion object {
        const val CLOCK_BASE = 1_000_000L
    }
}
