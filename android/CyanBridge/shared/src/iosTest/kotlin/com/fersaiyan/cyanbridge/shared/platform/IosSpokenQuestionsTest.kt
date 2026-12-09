package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ai.RelayClient
import com.fersaiyan.cyanbridge.shared.ai.RelaySettingsSnapshot
import com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks
import com.fersaiyan.cyanbridge.shared.assistant.AssistantLocalAnswers
import com.fersaiyan.cyanbridge.shared.assistant.InMemoryVoiceShortcutStorage
import com.fersaiyan.cyanbridge.shared.assistant.LocalAnswer
import com.fersaiyan.cyanbridge.shared.assistant.LocalIntent
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutBook
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutDialogueVoice
import com.fersaiyan.cyanbridge.shared.assistant.AssistantOutput
import com.fersaiyan.cyanbridge.shared.assistant.CapturedQuestion
import com.fersaiyan.cyanbridge.shared.assistant.EarlyStartListener
import com.fersaiyan.cyanbridge.shared.assistant.AssistantSpeechStream
import com.fersaiyan.cyanbridge.shared.assistant.SpokenConversation
import com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionInstructions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The iOS spoken flow over fakes: selection, the Pro relay request shape, routes, speech and the turn wrapper. */
@OptIn(ExperimentalCoroutinesApi::class)
class IosSpokenQuestionsTest {
    private class Environment : IosSpokenEnvironment {
        val log = mutableListOf<String>()
        val recordings = ArrayDeque<QuestionRecording>()
        val requests = mutableListOf<HttpRequest>()
        val replies = ArrayDeque<HttpResponse>()
        val files = mutableMapOf<String, ByteArray>()
        var transcript: String? = null
        private var photos = 0

        var inputs = SpokenPathInputs(
            enabled = true, inBackground = false, proRouting = true, proQuestionsModel = MODEL, proModelHearsAudio = true,
            remoteServer = false, localModelActive = false, localModelName = null, localModelLoaded = false,
            localModelHearsAudio = false,
        )

        val local = FakeLocalModel(log)

        override val relay = RelayClient(
            settings = RelaySettingsSnapshot(baseUrl = "https://relay.test"),
            transport = HttpTransport { request ->
                requests += request
                replies.removeFirstOrNull() ?: HttpResponse(500, emptyMap(), """{"error":"nothing queued"}""")
            },
        )

        override fun inputs() = inputs
        override fun refreshProModelsIfStale(scope: CoroutineScope) {}
        override suspend fun record(onsetTimeoutMs: Long, followUp: Boolean, earlyStart: EarlyStartListener?, flow: String): QuestionRecording {
            log += if (followUp) "record follow-up $onsetTimeoutMs" else if (flow != "voice") "record $flow $onsetTimeoutMs" else "record $onsetTimeoutMs"
            return recordings.removeFirst().also { recording -> recording.path?.let { files[it] = WAV } }
        }
        /** The on-device words of each recording, for the on-device model's conversation. */
        val heardOnDevice = mutableMapOf<String, String>()
        override suspend fun transcribeOnDevice(audioPath: String) = heardOnDevice[audioPath]
        override suspend fun afterRecording(recording: QuestionRecording) {
            log += "after recording ${recording.path}"
        }
        override val audioOut = object : IosSpokenAudioOut {
            override fun interruptAndSay(text: String) { log += "say: $text" }
            override fun queue(text: String) { log += "queue: $text" }
            override fun stream(beforeFirstChunk: suspend () -> Unit) = object : AssistantSpeechStream {
                val parts = StringBuilder()
                override fun append(text: String) { parts.append(text) }
                override suspend fun finish() {
                    beforeFirstChunk()
                    log += "speak: $parts"
                }
                override fun cancel() { log += "speech cancelled" }
            }
        }
        override fun languageTag() = "pt-BR"
        override fun languageLabel(languageTag: String) = "Portuguese"
        override fun currentContext() = CLOCK
        override fun readFile(path: String) = files[path]
        override fun fileExists(path: String) = path in files
        override fun deleteFile(path: String) {
            files.remove(path)
            log += "delete $path"
        }
        override fun savePhoto(bytes: ByteArray) = "photo-${++photos}.jpg".also { files[it] = bytes }
        override val localModel: IosSpokenLocalModel = local
        override suspend fun transcribe(audioPath: String) = transcript.also { log += "transcribe $audioPath" }
        override suspend fun awaitSpeechDone() {}
        override fun releaseAudio() { log += "release audio" }
        var webResult: IosWebSearch.Result? = null
        override suspend fun webSearch(query: String) = webResult.also { log += "web search $query" }

        /** What the voice shortcut dialogue hears after its questions. */
        val dialogueAnswers = ArrayDeque<String?>()
        override val dialogueVoice = object : VoiceShortcutDialogueVoice {
            override suspend fun speakAndWait(text: String) { log += "dialogue: $text" }
            override suspend fun listen(onsetMs: Long, maxMs: Long): String? = dialogueAnswers.removeFirstOrNull()
        }

        fun reply(text: String) {
            replies += HttpResponse(200, emptyMap(), buildJsonObject { put("reply", text) }.toString())
        }

        fun body(index: Int): JsonObject = Json.parseToJsonElement(requests[index].body!!).jsonObject
    }

    private class FakeLocalModel(private val log: MutableList<String>) : IosSpokenLocalModel {
        var hears = true
        val calls = mutableListOf<String>()
        val outputs = ArrayDeque<String>()
        override val name = "gemma-4-E2B-it.litertlm"
        override fun hearsAudio() = hears
        override suspend fun generate(
            systemPrompt: String,
            text: String,
            audioPath: String?,
            imagePath: String?,
            imageNote: String?,
            maxTokens: Int?,
            onToken: (String) -> Unit,
        ): String {
            calls += "audio=$audioPath image=$imagePath routes=${"Start every reply with one tag" in systemPrompt} text=$text"
            val reply = outputs.removeFirst()
            reply.chunked(4).forEach(onToken)
            return reply
        }
        override fun cancel() { log += "local cancel" }
    }

    private val env = Environment()
    private val saved = mutableListOf<Triple<String, String, Boolean>>()
    private val status = mutableListOf<String>()
    private var photo: ByteArray? = byteArrayOf(1, 2, 3)

    private val hooks = object : AssistantGlassesHooks {
        override suspend fun beforeAnswer() { env.log += "glasses before answer" }
        override suspend fun afterAnswer() { env.log += "glasses AI mode released" }
        override suspend fun photoForQuestion(): ByteArray? = photo.also { env.log += "glasses photo ${it != null}" }
    }

    private val output = object : AssistantOutput {
        override fun status(text: String) { status += text }
        override suspend fun saveAnswer(question: String, answer: String, photo: ByteArray?) {
            saved += Triple(question, answer, photo != null)
        }
    }

    // Like the app's scope: a failed generation must not cancel the question's parent.
    // These tests run with the follow-up window off (its own tests turn it on).
    private fun TestScope.questions() =
        IosSpokenQuestions(CoroutineScope(coroutineContext + SupervisorJob()), { hooks }, output, env, followUps = { false })

    private suspend fun IosSpokenQuestions.ask() = runTurn(assertNotNull(flowForTurn()))

    @BeforeTest @AfterTest
    fun reset() = SpokenConversation.reset()

    @Test
    fun aProQuestionSendsTheRecordingWithTheDecisionTurnAndSpeaksTheAnswer() = runTest {
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.reply("[answer] Canberra.\n[heard] Qual é a capital da Austrália?")
        questions().ask()

        assertEquals(1, env.requests.size)
        assertTrue(env.requests[0].url.endsWith("/audio-query"))
        val body = env.body(0)
        assertEquals(MODEL, body["model"]!!.jsonPrimitive.content)
        assertTrue(body["spoken_question"]!!.jsonPrimitive.boolean)
        assertEquals("q1.wav", body["filename"]!!.jsonPrimitive.content)
        assertTrue(body["audioBase64"]!!.jsonPrimitive.content.isNotEmpty())
        val context = body["system_context"]!!.jsonPrimitive.content
        assertTrue("Start every reply with one tag" in context && "[phone] then" !in context, context)
        assertTrue(context.endsWith(SpokenDecisionInstructions.HEARD_INSTRUCTION))
        assertFalse("Current local time" in context)
        assertEquals(CLOCK, body["turn_note"]!!.jsonPrimitive.content)
        assertNull(body["history"])

        assertTrue("speak: Canberra." in env.log, env.log.toString())
        assertEquals(listOf(Triple("Qual é a capital da Austrália?", "Canberra.", false)), saved)
        val order = env.log
        assertTrue(order.indexOf("record $IOS_QUESTION_ONSET_MS") < order.indexOf("glasses before answer"))
        assertTrue(order.indexOf("speak: Canberra.") < order.indexOf("glasses AI mode released"))
        assertTrue(order.indexOf("glasses AI mode released") < order.indexOf("release audio"))
        assertTrue("delete q1.wav" in order)
    }

    @Test
    fun cameraTakesOneGlassesPhotoAndANewQuestionSoonAfterSendsTheHistory() = runTest {
        val questions = questions()
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.reply("[camera]\n[heard] O que é isso?")
        env.reply("É uma garrafa de água.")
        questions.ask()

        assertTrue(env.requests[1].url.endsWith("/image-query"))
        val answer = env.body(1)
        assertTrue(answer["imageBase64"]!!.jsonPrimitive.content.isNotEmpty())
        assertTrue(answer["audioBase64"]!!.jsonPrimitive.content.isNotEmpty())
        val answerContext = answer["system_context"]!!.jsonPrimitive.content
        assertFalse("Start every reply with one tag" in answerContext)
        assertTrue(answerContext.endsWith(CLOCK))
        assertNull(answer["history"])
        assertTrue("queue: Vou dar uma olhada." in env.log)
        assertTrue(env.log.indexOf("glasses photo true") < env.log.indexOf("speak: É uma garrafa de água."))
        assertEquals(listOf(Triple("📷 O que é isso?", "É uma garrafa de água.", true)), saved)
        // The photo stays for follow-ups.
        assertTrue("photo-1.jpg" in env.files)

        env.recordings += QuestionRecording("q2.wav", heardSpeech = true)
        env.reply("[answer] Sem gás.\n[heard] É com gás?")
        questions.ask()

        val followUp = env.body(2)
        assertTrue(env.requests[2].url.endsWith("/image-query"))
        assertTrue(SpokenDecisionInstructions.PHOTO_RESENT_NOTE in followUp["turn_note"]!!.jsonPrimitive.content)
        val history = followUp["history"]!!.jsonArray.map { it.jsonObject }
        assertEquals("user", history[0]["role"]!!.jsonPrimitive.content)
        assertEquals("O que é isso?", history[0]["text"]!!.jsonPrimitive.content)
        assertEquals("É uma garrafa de água.", history[1]["text"]!!.jsonPrimitive.content)
        assertTrue("speak: Sem gás." in env.log)
    }

    @Test
    fun phoneLiveIgnoreAndNotHeardAreSpokenOrSilentAndAlwaysReleaseTheGlasses() = runTest {
        val questions = questions()
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.reply("[phone] Abrir o Spotify.\n[heard] Abre o Spotify")
        questions.ask()
        assertTrue("say: Desculpe, não consigo controlar o seu iPhone." in env.log)

        env.recordings += QuestionRecording("q2.wav", heardSpeech = true)
        env.reply("[live]\n[heard] Vamos conversar")
        questions.ask()
        assertTrue("say: O modo Live ainda não está disponível no iPhone." in env.log)

        env.log.clear()
        env.recordings += QuestionRecording("q3.wav", heardSpeech = true)
        env.reply("[ignore]\n[heard] Pedro, me passa o sal")
        questions.ask()
        assertFalse(env.log.any { it.startsWith("say:") || it.startsWith("speak:") }, env.log.toString())
        assertTrue("glasses AI mode released" in env.log)

        env.log.clear()
        val requests = env.requests.size
        env.recordings += QuestionRecording(null, heardSpeech = false)
        questions.ask()
        assertEquals(requests, env.requests.size)
        assertTrue("say: Não ouvi nenhuma pergunta. Tente de novo." in env.log)
        assertTrue("glasses AI mode released" in env.log && "release audio" in env.log)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun liveKeepsTheAudioSessionWhenTheHookStartsIt() = runTest {
        val questions = questions()
        val started = mutableListOf<String>()
        questions.startLive = { prompt, _ -> started += prompt; true }
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.reply("[live]")
        questions.ask()

        assertEquals(1, started.size)
        assertTrue("glasses AI mode released" in env.log)
        assertFalse("release audio" in env.log)
    }

    @Test
    fun searchAnswersFromTheModelWithoutAFakeWebCue() = runTest {
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.reply("[search] weather Sao Paulo tomorrow\n[heard] Vai chover amanhã?")
        env.reply("Não consigo ver a previsão agora.")
        questions().ask()

        assertFalse(env.log.any { it.startsWith("queue:") })
        val context = env.body(1)["system_context"]!!.jsonPrimitive.content
        assertTrue(SpokenDecisionInstructions.NO_WEB_ACCESS_INSTRUCTION in context)
        assertTrue("speak: Não consigo ver a previsão agora." in env.log)
    }

    @Test
    fun aGoogleAiOverviewIsReadOutWithoutAnotherModelCall() = runTest {
        env.webResult = IosWebSearch.Result(
            engine = IosWebSearchEngine.GOOGLE,
            answer = "Amanhã deve chover em São Paulo.",
            infoBox = null,
            snippets = emptyList(),
            blocked = false,
            elapsedMs = 900L,
        )
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.reply("[search] chuva Sao Paulo amanhã\n[heard] Vai chover amanhã?")
        questions().ask()

        assertTrue("web search chuva Sao Paulo amanhã" in env.log, env.log.toString())
        assertEquals(1, env.requests.size)
        assertTrue("speak: Amanhã deve chover em São Paulo." in env.log, env.log.toString())
    }

    @Test
    fun aQuotaErrorIsSpokenAndAFailureSaysTheQuestionFailed() = runTest {
        val questions = questions()
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.replies += HttpResponse(402, emptyMap(), """{"error":"quota_exhausted","message":"Monthly quota for plan cheap is exhausted"}""")
        questions.ask()
        assertTrue("speak: A cota mensal do seu plano Pro acabou." in env.log, env.log.toString())

        env.recordings += QuestionRecording("q2.wav", heardSpeech = true)
        env.replies += HttpResponse(500, emptyMap(), """{"error":"upstream_failed"}""")
        questions.ask()
        assertTrue("say: Não consegui processar essa pergunta. Tente de novo." in env.log)
        assertTrue("delete q2.wav" in env.log)
    }

    @Test
    fun theOnDeviceModelHearsTheRecordingAndStreamsItsAnswer() = runTest {
        env.inputs = env.inputs.copy(proRouting = false, localModelActive = true, localModelName = env.local.name, localModelLoaded = true, localModelHearsAudio = true)
        env.local.outputs += "[answer] Paris é a capital da França."
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        questions().ask()

        assertTrue(env.requests.isEmpty())
        assertEquals("audio=q1.wav image=null routes=true text=$CLOCK", env.local.calls.single())
        assertTrue("speak: Paris é a capital da França." in env.log, env.log.toString())
        assertEquals("🎤", saved.single().first)
    }

    @Test
    fun anOnDeviceModelThatLostItsAudioInputAnswersFromATranscript() = runTest {
        env.inputs = env.inputs.copy(proRouting = false, localModelActive = true, localModelName = env.local.name, localModelLoaded = true, localModelHearsAudio = true)
        env.local.hears = false
        env.transcript = "qual é a capital da França"
        env.local.outputs += "[answer] Paris."
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        questions().ask()

        assertTrue("transcribe q1.wav" in env.log)
        assertTrue("audio=null" in env.local.calls.single() && "qual é a capital da França" in env.local.calls.single())
        assertTrue("speak: Paris." in env.log)
    }

    @Test
    fun theTranscriptPathGetsNoFlow() = runTest {
        env.inputs = env.inputs.copy(proModelHearsAudio = false)
        assertNull(questions().flowForTurn())
        assertTrue(env.log.isEmpty())
    }

    // ── SMART pre-checks on the Pro model's [heard] line ──

    private val local = object : AssistantLocalAnswers {
        val asked = mutableListOf<LocalIntent>()

        override suspend fun answer(intent: LocalIntent): LocalAnswer {
            asked += intent
            return when (intent) {
                is LocalIntent.Weather -> LocalAnswer("Sim, há previsão de chuva amanhã.", "Sim, há previsão de chuva amanhã.\n\nWeather data: MET Norway (CC BY 4.0)")
                else -> LocalAnswer("São 20 horas e 41 minutos.")
            }
        }
    }

    private val shortcuts = VoiceShortcutBook(InMemoryVoiceShortcutStorage(), clock = { 0L }, languageTag = { "pt-BR" })

    private val photoHooks = object : AssistantGlassesHooks {
        override suspend fun afterAnswer() { env.log += "glasses AI mode released" }
        override suspend fun photoForQuestion(): ByteArray? = photo.also { env.log += "glasses photo ${it != null}" }
        override fun canTakeQuestionPhoto() = true
    }

    private fun TestScope.smartQuestions() = IosSpokenQuestions(
        CoroutineScope(coroutineContext + SupervisorJob()), { photoHooks }, output, env,
        followUps = { false },
        localAnswers = local,
        shortcuts = shortcuts,
        answerText = { question -> "Resposta para: $question" },
        defaultImageQuestion = { "Descreva o que está na minha frente" },
    )

    @Test
    fun theHeardTimeIsAnsweredFromThePhoneClock() = runTest {
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.reply("[answer] São umas oito.\n[heard] Que horas são?")
        smartQuestions().ask()
        assertEquals(listOf<LocalIntent>(LocalIntent.Time("pt")), local.asked)
        assertTrue("speak: São 20 horas e 41 minutos." in env.log, env.log.toString())
        assertEquals(listOf(Triple("Que horas são?", "São 20 horas e 41 minutos.", false)), saved)
    }

    @Test
    fun theHeardWeatherReplacesTheSearchAndTheChatCreditsMetNorway() = runTest {
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.reply("[search] rain forecast tomorrow\n[heard] Vai chover amanhã?")
        smartQuestions().ask()
        assertEquals(1, env.requests.size)
        assertTrue("speak: Sim, há previsão de chuva amanhã." in env.log, env.log.toString())
        assertEquals("Sim, há previsão de chuva amanhã.\n\nWeather data: MET Norway (CC BY 4.0)", saved.single().second)
    }

    @Test
    fun aHeardPhotoKeywordTakesOnePhotoAndAsksTheRest() = runTest {
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.reply("[answer] Não consigo ver.\n[heard] Foto, o que é isso?")
        env.reply("É uma garrafa.")
        smartQuestions().ask()
        assertTrue(env.requests[1].url.endsWith("/image-query"))
        val context = env.body(1)["system_context"]!!.jsonPrimitive.content
        assertTrue("o que é isso?" in context, context)
        assertEquals(listOf(Triple("📷 Foto, o que é isso?", "É uma garrafa.", true)), saved)
    }

    @Test
    fun aHeardVoiceCommandIsAnsweredFromItsPrompt() = runTest {
        shortcuts.addCommand("bom dia", "me dê uma frase motivacional", photo = false)
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.reply("[answer] Bom dia!\n[heard] Bom dia")
        smartQuestions().ask()
        assertTrue("speak: Resposta para: me dê uma frase motivacional" in env.log, env.log.toString())
    }

    @Test
    fun aHeardManagementPhraseRunsTheDialogueAfterTheTurn() = runTest {
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.reply("[answer] Claro.\n[heard] Configurar foto")
        env.dialogueAnswers += "Pastel de queijo"
        smartQuestions().ask()
        assertEquals(listOf("pastel de queijo"), shortcuts.photoKeywords())
        assertTrue("dialogue: Certo. Diga a palavra-chave para tirar foto depois do bipe." in env.log)
        val confirmation = "Pronto. Para tirar foto, diga: Hey Cyan, pastel de queijo, e a sua pergunta."
        assertTrue("speak: $confirmation" in env.log, env.log.toString())
        assertFalse("speak: Claro." in env.log)
        assertEquals(listOf(Triple("Configurar foto", confirmation, false)), saved)
    }

    @Test
    fun theOnDeviceModelsWeatherSearchUsesThePhonesForecast() = runTest {
        env.inputs = env.inputs.copy(proRouting = false, localModelActive = true, localModelName = "gemma", localModelLoaded = true, localModelHearsAudio = true)
        env.local.outputs += "[search] rain forecast tomorrow"
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        smartQuestions().ask()
        assertEquals(LocalIntent.Weather(com.fersaiyan.cyanbridge.shared.assistant.WeatherDay.TOMORROW, com.fersaiyan.cyanbridge.shared.assistant.WeatherFocus.RAIN, "en"), local.asked.single())
        assertTrue("speak: Sim, há previsão de chuva amanhã." in env.log, env.log.toString())
        assertEquals("Sim, há previsão de chuva amanhã.\n\nWeather data: MET Norway (CC BY 4.0)", saved.single().second)
    }

    // ── Android 2.6.1 parity ──

    @Test
    fun theOnDeviceModelsFollowUpHearsTheBeepAndCueAndKeepsTheConversation() = runTest {
        env.inputs = env.inputs.copy(proRouting = false, localModelActive = true, localModelName = env.local.name, localModelLoaded = true, localModelHearsAudio = true)
        env.local.outputs += "[answer] Pedro Álvares Cabral."
        env.local.outputs += "[answer] Em 1500."
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.recordings += QuestionRecording("q2.wav", heardSpeech = true)
        env.recordings += QuestionRecording(null, heardSpeech = false)
        env.heardOnDevice["q1.wav"] = "Quem descobriu o Brasil?"
        val questions = IosSpokenQuestions(
            CoroutineScope(coroutineContext + SupervisorJob()), { hooks }, output, env,
            followUps = { true },
            latencyFeatures = { false },
        )
        questions.ask()

        // The follow-up window: Android's 4 s, the follow-up cue (beep + "Mais alguma coisa?") in the recorder.
        assertEquals(listOf("record $IOS_QUESTION_ONSET_MS", "record follow-up 4000", "record follow-up 4000"), env.log.filter { it.startsWith("record") })
        assertEquals(2, env.local.calls.size)
        val followUp = env.local.calls[1]
        assertTrue("audio=q2.wav" in followUp, followUp)
        assertTrue("They asked: Quem descobriu o Brasil?" in followUp, followUp)
        assertTrue("You answered: [answer] Pedro Álvares Cabral." in followUp, followUp)
        assertTrue("speak: Em 1500." in env.log, env.log.toString())
        // Silence after the window ends the conversation quietly (no "not heard" sentence).
        assertFalse(env.log.any { it.startsWith("say:") }, env.log.toString())
    }

    @Test
    fun earlyStartIsOnlyOfferedToTheOnDeviceModel() {
        val prompts = IosSpokenPrompts({ "pt-BR" }, { "Portuguese" }, { CLOCK })
        val local = IosLocalSpokenBrain(env.local, prompts, transcribe = { null })
        assertTrue(local.prefillBeforeVerdict)
        assertTrue(local.keepsConversation)
        val pro = IosProSpokenBrain(
            env.relay, MODEL, prompts, IosRelayConversation {}, IosSpokenTexts("pt-BR"), IosSpokenTurn(SpokenQuestionPath.AUDIO_PRO),
            env::readFile, env::fileExists,
        )
        assertFalse(pro.prefillBeforeVerdict)
    }

    @Test
    fun classicRoutingKeepsSpokenAndPhotoQuestionsOnTheTranscriptPath() = runTest {
        env.inputs = env.inputs.copy(classicRouting = true)
        val questions = questions()
        assertNull(questions.flowForTurn())
        assertNull(questions.flowForPhotoQuestion())
    }

    @Test
    fun aSmartPhotoQuestionSendsThePhotoAndTheRecordingInOneProRequest() = runTest {
        val questions = questions()
        env.recordings += QuestionRecording("q1.wav", heardSpeech = true)
        env.reply("[answer] Uma caneca azul.\n[heard] O que é isso?")
        val flow = assertNotNull(questions.flowForPhotoQuestion())
        val captured = questions.recordPhotoQuestion(3_300L)
        assertEquals(CapturedQuestion(null, heardSpeech = true, audioPath = "q1.wav"), captured)
        assertTrue(questions.runPhotoQuestion(flow, captured, kotlinx.coroutines.CompletableDeferred(byteArrayOf(9, 9))))

        assertEquals("record image 3300", env.log.first { it.startsWith("record") })
        assertEquals(1, env.requests.size)
        assertTrue(env.requests[0].url.endsWith("/image-query"))
        val body = env.body(0)
        assertTrue(body["imageBase64"]!!.jsonPrimitive.content.isNotEmpty())
        assertTrue(body["audioBase64"]!!.jsonPrimitive.content.isNotEmpty())
        assertTrue(SpokenDecisionInstructions.PHOTO_QUESTION_NOTE in body["turn_note"]!!.jsonPrimitive.content)
        assertTrue("speak: Uma caneca azul." in env.log, env.log.toString())
        assertEquals(listOf(Triple("📷 O que é isso?", "Uma caneca azul.", true)), saved)
        // The photo stays with the conversation for a follow-up or a new question soon after.
        assertTrue("photo-1.jpg" in env.files)
        assertTrue("glasses AI mode released" in env.log && "release audio" in env.log)
    }

    @Test
    fun aPhotoQuestionWithNothingHeardLeavesTheDescriptionToTheAssistant() = runTest {
        val questions = questions()
        env.recordings += QuestionRecording(null, heardSpeech = false)
        val flow = assertNotNull(questions.flowForPhotoQuestion())
        val captured = questions.recordPhotoQuestion(3_300L)
        assertFalse(questions.runPhotoQuestion(flow, captured, kotlinx.coroutines.CompletableDeferred(byteArrayOf(1))))
        assertTrue(env.requests.isEmpty())
        assertFalse(env.log.any { it.startsWith("say:") })
    }

    @Test
    fun anotherVoiceOnAPhotoQuestionIsSpokenAndNothingIsSent() = runTest {
        val questions = questions()
        env.recordings += QuestionRecording(null, heardSpeech = true, error = "Não é a sua voz.")
        val flow = assertNotNull(questions.flowForPhotoQuestion())
        val captured = questions.recordPhotoQuestion(3_300L)
        assertTrue(questions.runPhotoQuestion(flow, captured, kotlinx.coroutines.CompletableDeferred(byteArrayOf(1))))
        assertTrue(env.requests.isEmpty())
        assertTrue("say: Não é a sua voz." in env.log, env.log.toString())
        assertTrue("glasses AI mode released" in env.log)
    }

    private companion object {
        const val MODEL = "google/gemini-3.7-flash"
        const val CLOCK = "Current local time: Wednesday 2026-11-25 20:41 (America/Sao_Paulo), device region BR."
        val WAV = QuestionAudio.wav(ShortArray(1_600))
    }
}
