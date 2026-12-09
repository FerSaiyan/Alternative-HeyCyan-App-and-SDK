package com.fersaiyan.cyanbridge.shared.assistant

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The transcript path's SMART order: shortcut management > voice commands > photo keywords > local answers > web
 * requests > keyword camera check > the model's own decision > a plain answer.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class GlassesAssistantRoutingTest {
    private class Recorder {
        val events = mutableListOf<String>()
        val saved = mutableListOf<Triple<String, String, Boolean>>()
        val smart = mutableListOf<String>()
        val routes = mutableListOf<String>()
        var heard = ArrayDeque<String?>()
        var photo: ByteArray? = byteArrayOf(1, 2, 3)
        var photoRequests = 0
        var routedReply: (String) -> List<String> = { listOf("an answer") }
        val instructions = mutableListOf<String>()
        var liveStarts = 0
        var liveStartsOk = true
    }

    private class FixedLocal(private val answer: LocalAnswer) : AssistantLocalAnswers {
        val asked = mutableListOf<LocalIntent>()

        override suspend fun answer(intent: LocalIntent): LocalAnswer = answer.also { asked += intent }
    }

    private fun TestScope.assistant(
        recorder: Recorder,
        canTakePhotos: Boolean = true,
        routes: Boolean = true,
        local: AssistantLocalAnswers? = null,
        shortcuts: VoiceShortcutBook? = null,
        plugins: AssistantPlugins? = null,
    ): GlassesAssistant {
        val voice = object : AssistantVoice {
            override suspend fun listen(initialTimeoutMs: Long): String? = recorder.heard.removeFirstOrNull()
            override fun stopSpeaking() {}
            override fun say(text: String) { recorder.events += "say $text" }
            override fun waitCue() = "wait"
            override fun questionCue() = "ask"
            override fun noPhotoCue() = "no photo"
            override fun photoFailedCue() = "photo failed"
            override suspend fun speakAndWait(text: String) { recorder.events += "prompt $text" }
            override fun usePlaybackRoute() {}
            override fun releaseAudio() { recorder.events += "release audio" }
            override fun streamingSpeech(beforeFirstChunk: suspend () -> Unit) = object : AssistantSpeechStream {
                override fun append(text: String) { recorder.events += "speak $text" }
                override suspend fun finish() {}
                override fun cancel() { recorder.events += "speech cancelled" }
            }
        }
        val brain = object : AssistantBrain {
            override suspend fun preload() {}
            override suspend fun answerImage(image: ByteArray, question: String, onToken: (String) -> Unit): String {
                recorder.events += "image answer to $question"
                return "you see a bottle"
            }
            override suspend fun answerText(question: String, onToken: (String) -> Unit): String {
                recorder.events += "text answer to $question"
                return "a voice answer"
            }
            override suspend fun answerTextWithInstruction(question: String, instruction: String, onToken: (String) -> Unit): String {
                recorder.instructions += instruction
                recorder.events += "routed request $question"
                val pieces = recorder.routedReply(question)
                pieces.forEach(onToken)
                return pieces.joinToString("")
            }
            override fun routesTextQuestions() = routes
            override fun defaultImageQuestion() = "describe"
        }
        val output = object : AssistantOutput {
            override fun status(text: String) {}
            override suspend fun saveAnswer(question: String, answer: String, photo: ByteArray?) {
                recorder.saved += Triple(question, answer, photo != null)
            }
        }
        val hooks = object : AssistantGlassesHooks {
            override fun wantsPhotoFor(question: String) = canTakePhotos && TranscriptVisionIntent.needsCamera(question)
            override fun canTakeQuestionPhoto() = canTakePhotos
            override suspend fun photoForQuestion(): ByteArray? {
                recorder.photoRequests++
                return recorder.photo
            }
        }
        return GlassesAssistant(
            scope = this,
            voice = voice,
            brain = brain,
            output = output,
            glassesHooks = { hooks },
            localAnswers = local,
            shortcuts = shortcuts,
            startLive = { recorder.liveStarts++; recorder.liveStartsOk },
            events = AssistantEvents { event, detail -> if (event == "smart") recorder.smart += detail else recorder.routes += detail },
            plugins = plugins,
        )
    }

    private class FakePlugins(private val note: String?) : AssistantPlugins {
        val commands = mutableListOf<Pair<SpokenRoute, PluginCommand?>>()

        override fun transcriptNote() = note

        override suspend fun run(route: SpokenRoute, command: PluginCommand?): String {
            commands += route to command
            return "Captions: on."
        }
    }

    @Test
    fun anOfferedPluginTagRunsThePluginAndSaysItsReply() = runTest {
        val recorder = Recorder().apply { routedReply = { listOf("[captions] start") } }
        val plugins = FakePlugins(note = "\n[captions] start or stop: live captions.")
        ask(recorder, "liga as legendas") { assistant(recorder, plugins = plugins) }
        assertTrue(recorder.instructions.single().endsWith("[captions] start or stop: live captions."), recorder.instructions.toString())
        assertEquals(listOf<Pair<SpokenRoute, PluginCommand?>>(SpokenRoute.CAPTIONS to PluginCommand.Start), plugins.commands)
        assertTrue("speak Captions: on." in recorder.events, recorder.events.toString())
        assertEquals(listOf(Triple("liga as legendas", "Captions: on.", false)), recorder.saved)
    }

    @Test
    fun aPluginTagWithoutOfferedPluginsIsAnsweredPlainly() = runTest {
        val recorder = Recorder().apply { routedReply = { listOf("[captions] start") } }
        val plugins = FakePlugins(note = null)
        ask(recorder, "liga as legendas") { assistant(recorder, plugins = plugins) }
        assertTrue(plugins.commands.isEmpty())
        assertTrue("text answer to liga as legendas" in recorder.events, recorder.events.toString())
    }

    private fun TestScope.ask(recorder: Recorder, vararg heard: String?, setup: GlassesAssistant.() -> Unit = {}, build: () -> GlassesAssistant) {
        recorder.heard = ArrayDeque(heard.toList())
        build().apply(setup).askByVoice()
        advanceUntilIdle()
    }

    @Test
    fun aPhotoKeywordAlwaysTakesOnePhotoAndAsksTheRest() = runTest {
        val recorder = Recorder()
        ask(recorder, "Foto, qual a capital da França?") { assistant(recorder) }
        assertEquals(1, recorder.photoRequests)
        assertTrue("image answer to qual a capital da França?" in recorder.events)
        assertTrue(recorder.events.none { it.startsWith("routed") || it.startsWith("text answer") })
        assertEquals(listOf(Triple("📷 Foto, qual a capital da França?", "you see a bottle", true)), recorder.saved)
        assertTrue(recorder.smart.first().startsWith("explicit photo keyword 'foto'"), recorder.smart.toString())
        assertEquals(listOf("explicit-photo"), recorder.routes)
    }

    @Test
    fun aBareKeywordAsksTheDefaultQuestionAndANoPhotoSaysSo() = runTest {
        val recorder = Recorder()
        ask(recorder, "foto") { assistant(recorder) }
        assertTrue("image answer to describe" in recorder.events)

        val noPhoto = Recorder().apply { photo = null }
        ask(noPhoto, "foto") { assistant(noPhoto) }
        assertTrue("speak photo failed" in noPhoto.events, noPhoto.events.toString())
        assertTrue(noPhoto.events.none { it.startsWith("text answer") })
        assertTrue(noPhoto.saved.isEmpty())
    }

    @Test
    fun glassesWithoutPhotosAnswerAPhotoKeywordAsAQuestion() = runTest {
        val recorder = Recorder()
        ask(recorder, "foto, o que é isso") { assistant(recorder, canTakePhotos = false, routes = false) }
        assertEquals(0, recorder.photoRequests)
        assertTrue("text answer to foto, o que é isso" in recorder.events)
    }

    @Test
    fun localAnswersComeBeforeTheCameraAndTheModel() = runTest {
        val recorder = Recorder()
        val local = FixedLocal(LocalAnswer("Hoje vai chover.", "Hoje vai chover.\n\nWeather data: MET Norway (CC BY 4.0)"))
        ask(recorder, "vai chover hoje?") { assistant(recorder, local = local) }
        assertEquals(listOf<LocalIntent>(LocalIntent.Weather(WeatherDay.TODAY, WeatherFocus.RAIN, "pt")), local.asked)
        // "One moment" while the forecast loads, then the answer; no model, no photo.
        assertEquals(listOf("say wait", "speak Hoje vai chover."), recorder.events.filter { it.startsWith("say") || it.startsWith("speak") })
        assertTrue(recorder.events.none { it.contains("answer to") || it.startsWith("routed") })
        assertEquals(listOf(Triple("vai chover hoje?", "Hoje vai chover.\n\nWeather data: MET Norway (CC BY 4.0)", false)), recorder.saved)

        // The time needs no "one moment".
        val time = Recorder()
        ask(time, "que horas são") { assistant(time, local = FixedLocal(LocalAnswer("São 10 horas em ponto."))) }
        assertEquals(listOf("speak São 10 horas em ponto."), time.events.filter { it.startsWith("say") || it.startsWith("speak") })
    }

    @Test
    fun aWebRequestIsAnsweredWithoutTheWebAndWithoutAPhoto() = runTest {
        val recorder = Recorder()
        ask(recorder, "procure na internet o horário do jogo") { assistant(recorder) }
        assertEquals(0, recorder.photoRequests)
        assertEquals(listOf(SpokenDecisionInstructions.NO_WEB_ACCESS_INSTRUCTION), recorder.instructions)
        assertEquals(listOf("web-no-search"), recorder.routes)
    }

    @Test
    fun theKeywordCameraCheckGoesBeforeTheModelDecision() = runTest {
        val recorder = Recorder()
        ask(recorder, "o que estou vendo?") { assistant(recorder) }
        assertEquals(1, recorder.photoRequests)
        assertTrue(recorder.events.none { it.startsWith("routed") })
    }

    @Test
    fun theModelAnswersAndItsAnswerStreamsWithoutTheTag() = runTest {
        val recorder = Recorder().apply { routedReply = { listOf("[ans", "wer] Pa", "ris.") } }
        ask(recorder, "qual a capital da França?") { assistant(recorder) }
        assertTrue(recorder.instructions.single().contains("[camera]"))
        assertTrue(recorder.instructions.single().contains("[live]"))
        assertEquals("Paris.", recorder.events.filter { it.startsWith("speak") }.joinToString("") { it.removePrefix("speak ") })
        assertEquals(listOf(Triple("qual a capital da França?", "Paris.", false)), recorder.saved)
        assertEquals(listOf("model-answer"), recorder.routes)

        // Untagged replies are answers too.
        val plain = Recorder().apply { routedReply = { listOf("Paris.") } }
        ask(plain, "qual a capital da França?") { assistant(plain) }
        assertEquals(listOf("speak Paris."), plain.events.filter { it.startsWith("speak") })
    }

    @Test
    fun aCameraDecisionTakesOnePhotoAndIsNeverReadOut() = runTest {
        val recorder = Recorder().apply { routedReply = { listOf("[cam", "era]") } }
        ask(recorder, "essa planta precisa de sol?") {
            // "essa planta" is a keyword camera question; use a question the classifier leaves to the model.
            assistant(recorder)
        }
        // Keyword check took it: one photo, no routed request.
        assertEquals(1, recorder.photoRequests)

        val decided = Recorder().apply { routedReply = { listOf("[cam", "era]") } }
        ask(decided, "preciso regar a planta da sala?") { assistant(decided) }
        assertEquals(1, decided.photoRequests)
        assertTrue(decided.events.none { it.startsWith("speak [") })
        assertTrue("image answer to preciso regar a planta da sala?" in decided.events)
        assertEquals(listOf("model-camera"), decided.routes)
        assertTrue(decided.smart.single().startsWith("model decision route=CAMERA"), decided.smart.toString())
    }

    @Test
    fun aLiveDecisionStartsLiveAndOtherwiseAnswers() = runTest {
        val recorder = Recorder().apply { routedReply = { listOf("[live]") } }
        ask(recorder, "vamos conversar um pouco") { assistant(recorder) }
        assertEquals(1, recorder.liveStarts)
        assertTrue(recorder.saved.isEmpty())
        assertTrue("release audio" !in recorder.events, "Live keeps the audio session")

        val refused = Recorder().apply { routedReply = { listOf("[live]") }; liveStartsOk = false }
        ask(refused, "vamos conversar um pouco") { assistant(refused) }
        assertTrue("text answer to vamos conversar um pouco" in refused.events)
    }

    @Test
    fun withoutModelRoutingAPlainQuestionIsAnsweredAsBefore() = runTest {
        val recorder = Recorder()
        ask(recorder, "qual a capital da França?") { assistant(recorder, routes = false) }
        assertTrue("text answer to qual a capital da França?" in recorder.events)
        assertTrue(recorder.instructions.isEmpty())
    }

    @Test
    fun aPhotoCommandRunsItsPromptWithTheDetailAboutOnePhoto() = runTest {
        val shortcuts = VoiceShortcutBook(InMemoryVoiceShortcutStorage(), clock = { 0L }, languageTag = { "pt-BR" })
        shortcuts.addCommand("validade", "qual a validade do produto", photo = true)
        shortcuts.addCommand("bom dia", "me dê uma frase motivacional", photo = false)
        val recorder = Recorder()
        ask(recorder, "validade do leite") { assistant(recorder, shortcuts = shortcuts) }
        assertTrue("image answer to qual a validade do produto (detalhe do usuário: do leite)" in recorder.events, recorder.events.toString())
        assertEquals("📷 validade do leite", recorder.saved.single().first)

        val voiceOnly = Recorder()
        ask(voiceOnly, "bom dia") { assistant(voiceOnly, shortcuts = shortcuts) }
        assertEquals(0, voiceOnly.photoRequests)
        assertTrue("text answer to me dê uma frase motivacional" in voiceOnly.events)
    }

    @Test
    fun aCommandIsCreatedByVoiceAndUsedRightAway() = runTest {
        val shortcuts = VoiceShortcutBook(InMemoryVoiceShortcutStorage(), clock = { 0L }, languageTag = { "pt-BR" })
        val recorder = Recorder()
        ask(recorder, "Hey Cyan, configurar comando", "validade", "foto, qual a validade do produto na minha frente") {
            assistant(recorder, shortcuts = shortcuts)
        }
        val texts = VoiceShortcutTexts("pt-BR")
        assertEquals(listOf("prompt ${texts.askCommandTrigger}", "prompt ${texts.askCommandPrompt}"), recorder.events.filter { it.startsWith("prompt") })
        val confirmation = "Pronto. Quando disser 'validade', vou tirar uma foto e perguntar: qual a validade do produto na minha frente."
        assertTrue("speak $confirmation" in recorder.events)
        assertEquals(Triple("Hey Cyan, configurar comando", confirmation, false), recorder.saved.single())
        assertTrue(shortcuts.commands().single().photo)
        assertEquals(listOf("shortcuts"), recorder.routes)

        val use = Recorder()
        ask(use, "validade") { assistant(use, shortcuts = shortcuts) }
        assertTrue("image answer to qual a validade do produto na minha frente" in use.events)
    }

    @Test
    fun theHeardLineOnTheAudioPathFollowsTheSameOrder() {
        val shortcuts = VoiceShortcutBook(InMemoryVoiceShortcutStorage(), clock = { 0L }, languageTag = { "pt-BR" })
        val local = FixedLocal(LocalAnswer("x"))
        assertIs<SmartPreCheck.Photo>(SmartPreChecks.forHeard("foto, o que é isso", SpokenRoute.ANSWER, shortcuts, local, true))
        // The model already took a photo: nothing to change.
        assertNull(SmartPreChecks.forHeard("foto, o que é isso", SpokenRoute.CAMERA, shortcuts, local, true))
        assertIs<SmartPreCheck.Local>(SmartPreChecks.forHeard("que horas são", SpokenRoute.ANSWER, shortcuts, local, true))
        assertIs<SmartPreCheck.Local>(SmartPreChecks.forHeard("vai chover amanhã", SpokenRoute.SEARCH, shortcuts, local, true))
        // Someone else was spoken to: the model's [ignore] stays.
        assertNull(SmartPreChecks.forHeard("que horas são", SpokenRoute.IGNORE, shortcuts, local, true))
        assertIs<SmartPreCheck.Manage>(SmartPreChecks.forHeard("configurar comando", SpokenRoute.ANSWER, shortcuts, local, true))
        assertNull(SmartPreChecks.forHeard("procure na internet o jogo", SpokenRoute.SEARCH, shortcuts, local, true))
        assertNull(SmartPreChecks.forHeard(null, SpokenRoute.ANSWER, shortcuts, local, true))
    }
}
