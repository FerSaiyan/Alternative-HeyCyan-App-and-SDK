package com.fersaiyan.cyanbridge.shared.assistant

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpokenQuestionFlowTest {
    private class Fakes(keepsConversation: Boolean) {
        val log = mutableListOf<String>()
        val heard = ArrayDeque<CapturedQuestion>()
        val decisions = ArrayDeque<String>()
        var sessionGoneOnce = false
        var web: WebSearchOutcome? = null
        var photo: String? = "photo.jpg"
        var phoneAgent = true
        var streams = false
        /** When set, the later answer calls write this reply as tokens (3 chars every 50 ms) before returning. */
        var recordingReply: String? = null
        var sessionReply: String? = null
        var recordingTokens: String? = null

        suspend fun write(tokens: String, onToken: (String) -> Unit) {
            tokens.chunked(3).forEach {
                delay(50)
                onToken(it)
            }
            delay(50)
            log += "call returns"
        }

        val microphone = object : SpokenQuestionMicrophone {
            override suspend fun recordQuestion(onsetTimeoutMs: Long, followUp: Boolean) =
                heard.removeFirstOrNull() ?: CapturedQuestion(null, heardSpeech = false)
            override fun deleteRecording(audioPath: String) { log += "delete $audioPath" }
        }
        val brain = object : SpokenQuestionBrain {
            override val name = "LOCAL_AGENT"
            override val keepsConversation = keepsConversation
            override suspend fun decide(
                audioPath: String,
                images: List<String>,
                session: SpokenSessionTurn?,
                routeOnly: Boolean,
                onToken: (String) -> Unit,
            ): String {
                log += "decide $audioPath${if (images.isEmpty()) "" else " $images"}${if (routeOnly) " routeOnly" else ""} " +
                    "continue=${session?.continueConversation} note=${session?.note}"
                if (sessionGoneOnce && session?.continueConversation == true) {
                    sessionGoneOnce = false
                    throw SpokenSessionUnavailableException("engine busy")
                }
                val reply = decisions.removeFirst()
                reply.chunked(3).forEach(onToken)
                return reply
            }
            override fun stopGeneration() { log += "stop generation" }
            override suspend fun answerRecording(
                audioPath: String,
                images: List<String>,
                extraInstruction: String?,
                onToken: (String) -> Unit,
            ): String {
                log += "answer recording $images $extraInstruction"
                val reply = recordingReply ?: return "From the recording $images"
                write(recordingTokens ?: reply, onToken)
                return reply
            }
            override suspend fun answerInSession(text: String, images: List<String>, note: String?, onToken: (String) -> Unit): String {
                log += "answer in session '$text' $images $note"
                val reply = sessionReply ?: return "[answer] In session."
                write(reply, onToken)
                return reply
            }
            override fun sessionTokens(): Int? = 42
        }
        var photosTaken = 0
        /** Time a photo takes to arrive after it is asked for. */
        var photoDelayMs = 0L
        val actions = object : SpokenQuestionActions {
            override suspend fun takePhoto(): String? {
                photosTaken++
                if (photoDelayMs > 0) delay(photoDelayMs)
                return photo
            }
            override fun deletePhoto(path: String) { log += "delete photo $path" }
            override val webSearchEngine = "GOOGLE"
            override suspend fun searchWeb(query: String): WebSearchOutcome? = web.also { log += "search $query" }
            override fun startPhoneTask(goal: String) { log += "phone $goal" }
            override fun phoneTaskAvailable() = phoneAgent
            override fun startLive(prompt: String, photo: LivePhoto?) {
                log += "live${photo?.let { " photo wait=${it.waitMs}" }.orEmpty()}"
            }
            override suspend fun runPluginCommand(route: SpokenRoute, command: PluginCommand?): String {
                log += "plugin ${route.tag} $command"
                return "${route.tag}: on."
            }
        }
        val speech = object : SpokenQuestionSpeech {
            override fun queueCue(cue: SpokenCue) { log += "cue $cue" }
            override fun say(text: String) { log += "say $text" }
            override fun sayQuestionFailed() { log += "say failed" }
            override suspend fun speakAnswer(text: String) { log += "speak $text" }
            override fun answerStream(afterCue: Boolean): SpokenAnswerStream? = if (!streams) null else object : SpokenAnswerStream {
                val parts = mutableListOf<String>()
                init { if (recordingReply != null || sessionReply != null) log += "stream afterCue=$afterCue" }
                override fun append(text: String) {
                    if (parts.isEmpty() && (recordingReply != null || sessionReply != null)) log += "stream speaks"
                    parts += text
                }
                override suspend fun finish(answer: String) { log += "streamed ${parts.size > 1} ${parts.joinToString("")} = $answer" }
                override fun cancel() { log += "stream cancelled" }
            }
            override fun englishSpeaker() = false
            override fun webResultsInstruction(answer: String?, snippets: List<String>, infoBox: String?) = "web:$answer/$snippets/$infoBox"
            override fun webSearchEmpty() = "nothing found"
            override fun webSearchFailed(offline: Boolean) = "search failed offline=$offline"
        }
        val events = mutableListOf<Pair<String, String>>()

        fun TestScope.flow(settings: SpokenQuestionSettings = SpokenQuestionSettings()) = SpokenQuestionFlow(
            // Like Android's lifecycle scope: a failed generation does not cancel the question's parent.
            generationScope = CoroutineScope(coroutineContext + SupervisorJob()),
            generationContext = EmptyCoroutineContext,
            microphone = microphone,
            brain = brain,
            actions = actions,
            speech = speech,
            events = { event, detail -> events += event to detail },
            settings = settings,
            clock = { CLOCK_BASE + testScheduler.currentTime },
        )

        fun question(name: String) = CapturedQuestion(null, heardSpeech = true, audioPath = name)
    }

    @BeforeTest @AfterTest
    fun resetConversation() = SpokenConversation.reset()

    @Test
    fun anAnswerIsSpokenAndAFollowUpContinuesTheConversation() = runTest {
        val fakes = Fakes(keepsConversation = true).apply {
            heard += question("q1.wav")
            heard += question("q2.wav")
            decisions += "[answer] Paris."
            decisions += "[answer] About two million."
        }
        with(fakes) { flow().run() }

        val log = fakes.log
        assertEquals(
            listOf("decide q1.wav continue=false note=null", "speak Paris.", "delete q1.wav",
                "decide q2.wav continue=true note=null", "speak About two million.", "delete q2.wav"),
            log,
        )
        assertTrue(fakes.events.any { it == "spoken_turn" to "n=2 continued=true sessionTokens=42 route=ANSWER" })
        assertTrue(SpokenConversation.canContinue(now = CLOCK_BASE + testScheduler.currentTime))
    }

    /** A sound the microphone takes for speech in every window (the glasses' own) must not go on for ever. */
    @Test
    fun followUpsEndByThemselvesWhenEveryWindowHearsSomething() = runTest {
        val fakes = Fakes(keepsConversation = true).apply {
            repeat(50) {
                heard += question("q$it.wav")
                decisions += "[answer] Again."
            }
        }
        with(fakes) { flow().run() }

        assertEquals(1 + SpokenFollowUps.MAX_IN_A_ROW, fakes.log.count { it == "speak Again." })
        assertEquals(50 - 1 - SpokenFollowUps.MAX_IN_A_ROW, fakes.heard.size, "no window is opened after the last answer")
    }

    @Test
    fun photoAtSpeechEndIsUsedByACameraReply() = runTest {
        val fakes = Fakes(keepsConversation = true).apply {
            heard += question("q1.wav")
            decisions += "[camera]"
            photoDelayMs = 1_500
        }
        with(fakes) { flow(SpokenQuestionSettings(photoAtSpeechEnd = true)).run() }

        // One photo, asked for at the end of speech, answered in the conversation and deleted after the answer.
        assertEquals(1, fakes.photosTaken)
        assertTrue("answer in session '' [photo.jpg] ${SpokenQuestionFlow.PHOTO_NOTE}" in fakes.log)
        assertEquals(1, fakes.log.count { it == "delete photo photo.jpg" })
        assertEquals(listOf("requested", "used"), fakes.events.filter { it.first == "photo_prefetch" }.map { it.second })
    }

    @Test
    fun photoAtSpeechEndIsDeletedWhenTheRouteNeedsNoPhoto() = runTest {
        val fakes = Fakes(keepsConversation = true).apply {
            heard += question("q1.wav")
            decisions += "[answer] Paris."
            photoDelayMs = 1_500
        }
        with(fakes) { flow(SpokenQuestionSettings(photoAtSpeechEnd = true)).run() }
        // The answer does not wait for the photo; it is deleted once it is in.
        assertTrue("speak Paris." in fakes.log)
        testScheduler.advanceUntilIdle()
        assertEquals(1, fakes.photosTaken)
        assertEquals(1, fakes.log.count { it == "delete photo photo.jpg" })
        assertTrue(fakes.events.any { it == "photo_prefetch" to "unused" })

        // Off (the default): no photo unless the reply asks for the camera.
        SpokenConversation.reset()
        val off = Fakes(keepsConversation = true).apply {
            heard += question("q2.wav")
            decisions += "[answer] Paris."
        }
        with(off) { flow().run() }
        testScheduler.advanceUntilIdle()
        assertEquals(0, off.photosTaken)
    }

    @Test
    fun withoutAConversationTheCameraAnswerUsesTheRecordingAndNoFollowUpIsHeard() = runTest {
        val fakes = Fakes(keepsConversation = false).apply {
            heard += question("q1.wav")
            heard += question("never.wav")
            decisions += "[camera]"
        }
        with(fakes) { flow().run() }

        assertEquals(
            listOf("decide q1.wav continue=null note=null", "stop generation", "cue LOOKING",
                "answer recording [photo.jpg] null", "speak From the recording [photo.jpg]", "delete photo photo.jpg", "delete q1.wav"),
            fakes.log,
        )
        assertEquals("You told them: From the recording [photo.jpg]", SpokenConversation.pendingNote)
        assertTrue(fakes.events.any { it == "reply" to "provider=LOCAL_AGENT images=1 audio=true text=From the recording [photo.jpg]" })
    }

    @Test
    fun aSearchAnswersInTheConversationOrSaysTheFixedSentence() = runTest {
        val infoBox = WebSearchOutcome("GOOGLE", true, answer = "Sunny", infoBox = "22 degrees", snippets = listOf("a", "b", "c"),
            failure = null, offline = false, blocked = false, elapsedMs = 900)
        val fakes = Fakes(keepsConversation = true).apply {
            heard += question("q1.wav")
            decisions += "[search] weather today\n"
            web = infoBox
        }
        with(fakes) { flow().run() }
        assertTrue("answer in session 'web:null/[a, b]/22 degrees' [] null" in fakes.log)
        assertTrue("speak In session." in fakes.log)

        SpokenConversation.reset()
        val offline = Fakes(keepsConversation = true).apply {
            heard += question("q2.wav")
            decisions += "[search] weather today\n"
            web = WebSearchOutcome("GOOGLE", true, null, null, emptyList(), failure = "NETWORK", offline = true, blocked = false, elapsedMs = 10)
        }
        with(offline) { flow().run() }
        assertTrue("speak search failed offline=true" in offline.log)
        assertEquals("You told them: search failed offline=true", SpokenConversation.pendingNote)
    }

    @Test
    fun failuresAndSilenceAreSpokenNotRead() = runTest {
        val failed = Fakes(keepsConversation = true).apply {
            heard += question("q1.wav")
            decisions += "Local Models error: out of memory"
        }
        with(failed) { flow().run() }
        assertTrue("say failed" in failed.log)
        assertTrue(failed.log.none { it.startsWith("speak") })
        assertTrue("delete q1.wav" in failed.log)
        assertNull(SpokenConversation.pendingNote)

        val silent = Fakes(keepsConversation = true)
        with(silent) { flow().run() }
        // The sentence in the platform's language (Android ports and iOS speech pass the app language).
        assertEquals(listOf("say ${SpokenQuestionTexts.notHeard(com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag())}"), silent.log)

        val micError = Fakes(keepsConversation = true).apply { heard += CapturedQuestion(null, false, error = "The microphone is busy") }
        with(micError) { flow().run() }
        assertEquals(listOf("say The microphone is busy"), micError.log)
    }

    @Test
    fun aConversationThatCannotContinueStartsANewOne() = runTest {
        SpokenConversation.turnEnded(now = CLOCK_BASE)
        SpokenConversation.pendingNote = "You told them: earlier"
        val fakes = Fakes(keepsConversation = true).apply {
            heard += question("q1.wav")
            decisions += "[ignore]"
            sessionGoneOnce = true
        }
        with(fakes) { flow().run() }

        assertEquals(
            listOf("decide q1.wav continue=true note=You told them: earlier", "decide q1.wav continue=false note=null", "delete q1.wav"),
            fakes.log,
        )
        // An ignored question ends the conversation.
        assertTrue(!SpokenConversation.canContinue(now = CLOCK_BASE))
    }

    @Test
    fun aPhotoQuestionDecidesWithItsPhotoAndFollowUpsTakeANewOne() = runTest {
        val fakes = Fakes(keepsConversation = true).apply {
            streams = true
            heard += question("q2.wav")
            // With the photo attached, [camera] is an answer about it (streamed as it is written).
            decisions += "[camera]\n[answer] The socks are yellow."
            // A follow-up about something else: [camera] takes a new photo.
            decisions += "[camera]"
            photo = "new.jpg"
        }
        with(fakes) { flow().runWithPhoto("q1.wav", CompletableDeferred("socks.jpg")) }

        assertEquals(
            listOf("decide q1.wav [socks.jpg] continue=false note=null", "streamed true The socks are yellow. = The socks are yellow.",
                "delete q1.wav", "decide q2.wav continue=true note=null",
                "cue LOOKING", "answer in session '' [new.jpg] ${SpokenQuestionFlow.PHOTO_NOTE}", "speak In session.",
                "delete photo new.jpg", "delete q2.wav"),
            fakes.log,
        )
        assertTrue(fakes.events.any { it.first == "spoken_decision" && "route=ANSWER" in it.second && "askedCamera=true" in it.second })
    }

    @Test
    fun whenTheRecordingComesFirstItIsDecidedAloneAndAnswersWaitForTheButtonsPhoto() = runTest {
        // [camera] and [answer] alike: the answer comes from the button's photo (a visual question filed under
        // [answer] still sees it), never a second photo; the cut-short decision reply is not spoken.
        for (decision in listOf("[camera]", "[answer] They look whi")) {
            SpokenConversation.reset()
            val fakes = Fakes(keepsConversation = true).apply { decisions += decision; streams = true }
            val coming = CompletableDeferred<String?>()
            val question = launch { with(fakes) { flow().runWithPhoto("q1.wav", coming) } }
            // Not advanceUntilIdle: virtual time would run out the photo timeout.
            testScheduler.runCurrent()
            assertEquals(listOf("decide q1.wav routeOnly continue=false note=null"), fakes.log, decision)
            coming.complete("button.jpg")
            question.join()
            assertEquals(
                listOf("decide q1.wav routeOnly continue=false note=null",
                    "answer in session '' [button.jpg] ${SpokenQuestionFlow.PHOTO_NOTE}", "speak In session.", "delete q1.wav"),
                fakes.log,
                decision,
            )
            assertTrue(fakes.events.any { it == "reply" to "provider=LOCAL_AGENT images=1 audio=true text=In session." })
        }
        // Other routes act before the photo is in.
        val search = Fakes(keepsConversation = true).apply { decisions += "[search] bus 24 route\n" }
        with(search) { flow().runWithPhoto("q1.wav", CompletableDeferred()) }
        assertTrue("search bus 24 route" in search.log)
    }

    @Test
    fun aPhotoQuestionsOtherRoutesKeepThePhoto() = runTest {
        // Bare [camera]: answered from the photo in the conversation (its photo is never deleted by the flow).
        val bare = Fakes(keepsConversation = true).apply { decisions += "[camera]" }
        with(bare) { flow().runWithPhoto("q1.wav", CompletableDeferred("p.jpg")) }
        assertTrue("answer in session '${SpokenQuestionFlow.PHOTO_ANSWER_NOTE}' [] null" in bare.log)
        assertTrue("speak In session." in bare.log)
        assertTrue(bare.log.none { it.startsWith("delete photo") || it == "cue LOOKING" })

        // [phone] without the phone agent set up answers instead; with it, the task starts.
        val noAgent = Fakes(keepsConversation = true).apply { decisions += "[phone] Call mom.\n"; phoneAgent = false }
        with(noAgent) { flow().runWithPhoto("q1.wav", CompletableDeferred("p.jpg")) }
        assertTrue("answer in session '${SpokenQuestionFlow.NO_PHONE_NOTE}' [] null" in noAgent.log)
        assertTrue(noAgent.log.none { it.startsWith("phone") })
        val agent = Fakes(keepsConversation = true).apply { decisions += "[phone] Call mom.\n" }
        with(agent) { flow().runWithPhoto("q1.wav", CompletableDeferred("p.jpg")) }
        assertTrue("phone Call mom." in agent.log)

        // [live] starts at once, handing over the photo (still on the way here) with a short wait; without a
        // conversation a [search] answer gets the photo again.
        val live = Fakes(keepsConversation = true).apply { decisions += "[live]" }
        with(live) { flow().runWithPhoto("q1.wav", CompletableDeferred()) }
        assertTrue("live photo wait=7000" in live.log)
        val search = Fakes(keepsConversation = false).apply {
            decisions += "[search] bus 24 route\n"
            web = WebSearchOutcome("DUCKDUCKGO", false, null, null, listOf("Route 24"), failure = null, offline = false, blocked = false, elapsedMs = 5)
        }
        with(search) { flow().runWithPhoto("q1.wav", CompletableDeferred("p.jpg")) }
        assertTrue("answer recording [p.jpg] web:null/[Route 24]/null" in search.log)
    }

    @Test
    fun laterAnswersSpeakWhileTheyAreWrittenAfterTheCue() = runTest {
        // [camera] without a conversation: the cue, the photo, then the recording's answer speaks before the call ends.
        val camera = Fakes(keepsConversation = false).apply {
            streams = true
            heard += question("q1.wav")
            decisions += "[camera]"
            recordingReply = "Those are yellow socks."
        }
        with(camera) { flow().run() }
        assertEquals(
            listOf("decide q1.wav continue=null note=null", "stop generation", "cue LOOKING", "answer recording [photo.jpg] null",
                "stream afterCue=true", "stream speaks", "call returns",
                "streamed true Those are yellow socks. = Those are yellow socks.", "delete photo photo.jpg", "delete q1.wav"),
            camera.log,
        )
        assertEquals("You told them: Those are yellow socks.", SpokenConversation.pendingNote)

        // [search] in a conversation: the web cue, then the answer in the conversation, its tag never spoken.
        SpokenConversation.reset()
        val search = Fakes(keepsConversation = true).apply {
            streams = true
            heard += question("q1.wav")
            decisions += "[search] next holiday in Brazil\n"
            web = WebSearchOutcome("GOOGLE", true, null, null, listOf("Christmas"), failure = null, offline = false, blocked = false, elapsedMs = 5)
            sessionReply = "[answer] Christmas, on December 25."
        }
        with(search) { flow().run() }
        val log = search.log
        assertTrue(log.indexOf("cue CHECKING_WEB") < log.indexOf("stream afterCue=true"), log.toString())
        assertTrue(log.indexOf("stream speaks") in 0 until log.indexOf("call returns"), log.toString())
        assertTrue("streamed true Christmas, on December 25. = Christmas, on December 25." in log, log.toString())
        assertTrue(log.none { it.startsWith("speak") || "[answer]" in it.substringAfter("streamed") }, log.toString())

        // The photo button's coming photo: answered in the conversation as it is written (no cue).
        SpokenConversation.reset()
        val coming = Fakes(keepsConversation = true).apply {
            streams = true
            decisions += "[answer] They look whi"
            sessionReply = "[answer] They are white sneakers."
        }
        val photo = CompletableDeferred<String?>()
        val question = launch { with(coming) { flow().runWithPhoto("q1.wav", photo) } }
        testScheduler.runCurrent()
        photo.complete("button.jpg")
        question.join()
        val photoLog = coming.log
        assertTrue("stream afterCue=false" in photoLog, photoLog.toString())
        assertTrue(photoLog.indexOf("stream speaks") in 0 until photoLog.indexOf("call returns"), photoLog.toString())
        assertTrue("streamed true They are white sneakers. = They are white sneakers." in photoLog, photoLog.toString())
        assertTrue(photoLog.none { it.startsWith("speak") }, photoLog.toString())
    }

    @Test
    fun aBareTagOrAFailedLaterAnswerSpeaksNothingOfIt() = runTest {
        // The conversation asks for the camera again: nothing streamed, the recording answers instead.
        val bare = Fakes(keepsConversation = true).apply {
            streams = true
            heard += question("q1.wav")
            decisions += "[camera]"
            sessionReply = "[camera]"
        }
        with(bare) { flow().run() }
        assertTrue(bare.log.none { it.startsWith("stream") }, bare.log.toString())
        assertTrue("speak From the recording [photo.jpg]" in bare.log, bare.log.toString())

        // A failure after some words: the stream is stopped and the failure sentence is said, nothing read out.
        SpokenConversation.reset()
        val failed = Fakes(keepsConversation = false).apply {
            streams = true
            heard += question("q1.wav")
            decisions += "[camera]"
            recordingTokens = "Those are"
            recordingReply = "${SpokenQuestionFlow.MODEL_ERROR_PREFIX}: out of memory"
        }
        with(failed) { flow().run() }
        assertTrue("stream cancelled" in failed.log && "say failed" in failed.log, failed.log.toString())
        assertTrue(failed.log.none { it.startsWith("speak") || it.startsWith("streamed") }, failed.log.toString())

        // An error written as tokens is never spoken, not even its first words.
        SpokenConversation.reset()
        val errorTokens = Fakes(keepsConversation = false).apply {
            streams = true
            heard += question("q1.wav")
            decisions += "[camera]"
            recordingReply = "${SpokenQuestionFlow.MODEL_ERROR_PREFIX}: out of memory"
        }
        with(errorTokens) { flow().run() }
        assertTrue(errorTokens.log.none { it.startsWith("stream") || it.startsWith("speak") }, errorTokens.log.toString())
        assertTrue("say failed" in errorTokens.log)
    }

    private companion object {
        /** Elapsed time is never 0 after boot; the flow's clock starts here. */
        const val CLOCK_BASE = 1_000_000L
    }

    @Test
    fun aPluginTagRunsThePluginSpeaksItsReplyAndListensForNoFollowUp() = runTest {
        val fakes = Fakes(keepsConversation = true).apply {
            heard += question("q1.wav")
            heard += question("q2.wav")
            decisions += "[captions] start"
        }
        with(fakes) { flow().run() }
        assertTrue("plugin captions Start" in fakes.log, fakes.log.toString())
        assertTrue("speak captions: on." in fakes.log, fakes.log.toString())
        assertTrue(fakes.log.none { it.startsWith("decide q2.wav") }, fakes.log.toString())
        assertTrue(fakes.events.any { it.first == "plugin_command" && "route=captions" in it.second })
    }

    @Test
    fun anErrandTagCarriesItsTask() = runTest {
        val fakes = Fakes(keepsConversation = false).apply {
            heard += question("q1.wav")
            decisions += "[remind] Call Ana in 1 hour.\nOkay!"
        }
        with(fakes) { flow().run() }
        assertTrue("plugin remind Task(task=Call Ana in 1 hour)" in fakes.log, fakes.log.toString())
    }
}
