package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What [AssistantVoice.listenChecked] heard. */
sealed interface HeardQuestion {
    data class Text(val text: String) : HeardQuestion

    /** Nothing was said within the listening window. */
    data object Silence : HeardQuestion

    /**
     * "Answer only my voice" heard someone else: nothing was transcribed by a server or sent to a model.
     * [cue] ("Not your voice.") is spoken instead of an answer.
     */
    data class NotWearer(val cue: String) : HeardQuestion
}

/** Listening and speaking on the phone (iOS: SFSpeechRecognizer and AVSpeechSynthesizer). */
interface AssistantVoice {
    /** Listens for a spoken question; null when nothing was said within [initialTimeoutMs]. */
    suspend fun listen(initialTimeoutMs: Long): String?

    /**
     * [listen] with the voice-profile check ([flow] "voice" or "image" goes to its numbers-only log); platforms
     * without one hear text or silence only.
     */
    suspend fun listenChecked(initialTimeoutMs: Long, flow: String = "voice"): HeardQuestion =
        listen(initialTimeoutMs)?.let(HeardQuestion::Text) ?: HeardQuestion.Silence

    fun stopSpeaking()

    /** Queues a short phrase, such as [waitCue]. */
    fun say(text: String)

    /** "One moment" in the user's language, said while an answer is being generated. */
    fun waitCue(): String

    /** "Ask." in the user's language, said before listening. */
    fun questionCue(): String

    /** Said when a question about the view got no photo from the glasses; it is then answered without one. */
    fun noPhotoCue(): String = TranscriptVisionIntent.noPhotoCue(platformLanguageTag())

    /** Said when an explicit photo command ("foto") got no photo and asked nothing else. */
    fun photoFailedCue(): String = TranscriptVisionIntent.photoFailedCue(platformLanguageTag())

    /** Said when no question was heard after the cue (Android: SpokenQuestionFlow / the Classic voice question). */
    fun notHeardCue(): String = SpokenQuestionTexts.notHeard(platformLanguageTag())

    /** Says [text] and returns once it was spoken (the voice shortcut dialogue speaks, then listens). */
    suspend fun speakAndWait(text: String) {
        say(text)
    }

    /** Like [listen], for something up to [maxDurationMs] long (a voice command's prompt). */
    suspend fun listenFor(initialTimeoutMs: Long, maxDurationMs: Long): String? = listen(initialTimeoutMs)

    /**
     * The follow-up window after an answer ([SpokenFollowUps]): the beep and "Anything else?"
     * ([SpokenQuestionTexts.followUpCue], Android's follow-up cue), then listen like [listen].
     */
    suspend fun listenForFollowUp(initialTimeoutMs: Long): String? = listen(initialTimeoutMs)

    /** Leaves the Bluetooth call route after listening so the answer plays as normal audio. */
    fun usePlaybackRoute()

    fun releaseAudio()

    /** Speaks text as it streams in, sentence by sentence. */
    fun streamingSpeech(beforeFirstChunk: suspend () -> Unit): AssistantSpeechStream
}

interface AssistantSpeechStream {
    fun append(text: String)

    /** Speaks what is left and returns when the synthesizer finished. */
    suspend fun finish()

    fun cancel()
}

/** Where answers come from: an on-device model, a custom provider or the relay. */
interface AssistantBrain {
    /** Loads an on-device model; started while the user is still talking. */
    suspend fun preload()

    /** Answers about [image]; replies starting with "Error:" count as failures. */
    suspend fun answerImage(image: ByteArray, question: String, onToken: (String) -> Unit): String

    suspend fun answerText(question: String, onToken: (String) -> Unit): String

    /**
     * [answerText] with a system [instruction] for this question (the transcript routing tags, the no-web note). A
     * brain without system turns ignores it.
     */
    suspend fun answerTextWithInstruction(question: String, instruction: String, onToken: (String) -> Unit): String =
        answerText(question, onToken)

    /**
     * True when a transcript question may be decided by the model in the same request that answers it: the reply is
     * the answer or a leading `[camera]` / `[live]` ([SpokenDecisionInstructions.transcriptRoutes]). False keeps the
     * keyword classifier as the only camera check.
     */
    fun routesTextQuestions(): Boolean = false

    /** The question used when the user says nothing about a photo (Settings ▸ default image question). */
    fun defaultImageQuestion(): String
}

/**
 * What the glasses need around an answer. HeyCyan glasses must get their AI-speak state changes
 * outside speech (thinking before generating, speaking before the first chunk, stop after the
 * last one) or they cut sentences off or stay in AI mode. Other glasses need nothing.
 */
interface AssistantGlassesHooks {
    suspend fun beforeAnswer() {}

    suspend fun beforeFirstChunk() {}

    /** Runs after every answer, also when it failed or was replaced by a new question. */
    suspend fun afterAnswer() {}

    /** The user stayed silent after a voice-question cue. */
    suspend fun onNoQuestion() {}

    /**
     * SMART spoken questions: true when the glasses can take a photo for the transcribed [question]
     * and it is about what the user sees ([TranscriptVisionIntent]); [photoForQuestion] then takes
     * it. The default keeps every spoken question a voice question.
     */
    fun wantsPhotoFor(question: String): Boolean = false

    /** One photo for a question [wantsPhotoFor] accepted; null when none arrived in time. */
    suspend fun photoForQuestion(): ByteArray? = null

    /**
     * What the coming [photoForQuestion] is asked about (a voice command's prompt, the words after a photo keyword):
     * glasses with several photo sizes pick the sharper one for reading ([QuestionPhotoDetail]).
     */
    fun photoQuestionIs(ask: String) {}

    /** "Photo with every question": this question's photo was taken when the glasses woke ([WakePhoto]). */
    fun photoTakenAtWake(): Boolean = false

    /**
     * True when these glasses take a photo for a spoken question at all ([photoForQuestion]): explicit photo keywords
     * ("foto, …"), photo voice commands and a model's `[camera]` reply need it. False keeps them all voice-only.
     */
    fun canTakeQuestionPhoto(): Boolean = false

    /** Why the last [photoForQuestion] got nothing, as a sentence to say ("the glasses battery is low"); null: unknown. */
    fun photoProblemCue(): String? = null

    object None : AssistantGlassesHooks
}

/**
 * SMART photo questions (Android ImageQuestionFlow.runDecisionPhotoQuestion): a model that hears the recording decides
 * the route of a question asked about a glasses photo ([SpokenQuestionFlow.runWithPhoto]), so `[search]`, `[live]`,
 * `[remind]`… work from the photo button too. The platform builds the flow, records the question and runs the turn.
 */
interface SpokenPhotoQuestions {
    /**
     * The decision flow for a photo question asked now, or null for the transcript image flow (Settings ▸ Question
     * routing is Classic, the answering model does not hear audio, the app is in the background).
     */
    fun flowForPhotoQuestion(): SpokenQuestionFlow?

    /** Records the question about the photo for the flow just built (the beep and "Ask." first, like any question). */
    suspend fun recordPhotoQuestion(onsetMs: Long): CapturedQuestion

    /**
     * Runs the photo question inside the question job: [captured] heard (null: the photo request was refused, the turn
     * ends quietly; an error is spoken), with the glasses photo [photo] (it may still be transferring). False when
     * nothing was heard: the caller answers the default image question about the photo instead (Android parity).
     */
    suspend fun runPhotoQuestion(flow: SpokenQuestionFlow, captured: CapturedQuestion?, photo: Deferred<ByteArray?>): Boolean
}

/** Where the assistant reports progress and keeps the conversation. */
interface AssistantOutput {
    fun status(text: String)

    /** Keeps a spoken answer in the "Glasses" chat; [photo] is attached to the first answer about it. */
    suspend fun saveAnswer(question: String, answer: String, photo: ByteArray?)
}

/** Timings of a glasses question, matching Android's image and voice question flows. */
data class GlassesAssistantSettings(
    /** Speech must start this soon after the cue (Android: SpokenQuestionSettings.questionOnsetMs, 5 s). */
    val voiceQuestionListeningMs: Long = 5_000L,
    /** Android: IMAGE_QUESTION_INITIAL_LISTENING_TIMEOUT_MS. */
    val imageQuestionListeningMs: Long = 3_300L,
    /** Android: the 500 ms shutter settle delay before listening during a photo. */
    val shutterSettleMs: Long = 500L,
    /**
     * Pause after a spoken reply before the glasses' AI-speak STOP and the next cue or listening
     * window: the synthesizer reports the end before the glasses played the last words. Android
     * waits 500 ms too (offerFollowUp).
     */
    val speechTailMs: Long = 500L,
    /** The follow-up window after an answer, also after a photo answer (Android: 4 s, FOLLOW_UP_LISTENING_TIMEOUT_MS). */
    val followUpListeningMs: Long = SpokenFollowUps.LISTEN_MS,
)

/**
 * The glasses assistant: questions about photos and spoken questions, answered aloud while the
 * reply streams. One question runs at a time; a new one (button, wake word or photo) cancels the
 * running one and waits for its cleanup, so answers, cues and microphone switches never overlap.
 */
class GlassesAssistant(
    private val scope: CoroutineScope,
    private val voice: AssistantVoice,
    private val brain: AssistantBrain,
    private val output: AssistantOutput,
    /** Hooks of the glasses connected right now. */
    private val glassesHooks: () -> AssistantGlassesHooks,
    private val settings: GlassesAssistantSettings = GlassesAssistantSettings(),
    /**
     * The decision-model flow for spoken questions ([SpokenQuestionFlow]: route tags, camera, web
     * search, follow-ups), when this platform has its ports and the current model hears the
     * recording; null keeps [askByVoice] on the transcript flow below.
     */
    private val spokenQuestions: () -> SpokenQuestionFlow? = { null },
    /**
     * Runs one [spokenQuestions] turn inside this question's job (one question at a time). A platform wraps it
     * with what its glasses and audio session need around a turn (iOS: the glasses' AI-mode release, the
     * audio-session release, the speech tail); the default runs the flow as is.
     */
    private val runSpokenQuestion: suspend (SpokenQuestionFlow) -> Unit = { it.run() },
    /** A transcript that starts Gemini Live instead of being answered; true when Live took over (iOS). */
    private val liveCommand: ((String) -> Boolean)? = null,
    /** Questions the phone answers itself (time, date, notifications, weather); null sends every question on. */
    private val localAnswers: AssistantLocalAnswers? = null,
    /** Voice shortcuts (photo keywords, commands and managing them by voice); null turns them off. */
    private val shortcuts: VoiceShortcutBook? = null,
    /** Starts Live for a model's `[live]` reply on the transcript path; true when Live took over. */
    private val startLive: (() -> Boolean)? = null,
    /** The transcript path's decisions: "smart" (a log line) and "route" (a short label for the turn). */
    private val events: AssistantEvents = AssistantEvents.NONE,
    /** Whether to listen for a follow-up after an answer ([SpokenFollowUps.enabled] in the app). */
    private val followUps: () -> Boolean = { false },
    /** Stores "ligar/desligar continuação" ([SpokenFollowUps.setEnabled] in the app). */
    private val setFollowUps: (Boolean) -> Unit = {},
    /** SMART photo questions on the decision flow; null keeps every photo question on the transcript image flow. */
    private val photoQuestions: SpokenPhotoQuestions? = null,
    /** The native plugins' voice tags on the transcript path; null: no plugins (Android offers them on SMART only). */
    private val plugins: AssistantPlugins? = null,
) {
    private var questionJob: Job? = null

    /** A SMART photo question's photo still on the way ([startPhotoQuestion]); [askAboutPhoto] hands it over. */
    private var smartPhoto: CompletableDeferred<ByteArray?>? = null

    /** Question captured while the photo is still being taken ([startPhotoQuestion]). */
    private var pendingImageQuestion: Deferred<HeardQuestion>? = null

    val isBusy: Boolean get() = questionJob?.isActive == true

    /**
     * Asks the glasses for a photo and listens for the question while it transfers
     * (Android: startParallelAudioQuestionIfEligible). The photo itself arrives through
     * [askAboutPhoto]. [requestPhoto] returns false when the glasses rejected the request.
     */
    fun startPhotoQuestion(requestPhoto: suspend () -> Boolean) = startQuestion {
        UsageAnalytics.recorder?.started(UsageFeature.IMAGE_QUESTION)
        dropPendingImageQuestion()
        output.status("Waiting for the glasses photo… ask about it now")
        val platform = photoQuestions
        val smart = platform?.flowForPhotoQuestion()
        if (platform != null && smart != null) return@startQuestion askSmartPhotoQuestion(platform, smart, requestPhoto)
        val question = scope.async {
            delay(settings.shutterSettleMs)
            voice.listenChecked(settings.imageQuestionListeningMs, flow = "image")
        }
        pendingImageQuestion = question
        if (!requestPhoto()) {
            question.cancel()
            if (pendingImageQuestion === question) pendingImageQuestion = null
            UsageAnalytics.recorder?.questionFailed("glasses_busy")
            output.status("Image question was rejected by the glasses (they may be busy)")
        }
    }

    /** A photo from the glasses: answer it, replacing the current turn (or the SMART photo question waiting for it). */
    fun askAboutPhoto(image: ByteArray) {
        if (smartPhoto?.complete(image) == true) return
        voice.stopSpeaking()
        startQuestion {
            UsageAnalytics.recorder?.questionContinues(UsageFeature.IMAGE_QUESTION)
            answerImageQuestion(image)
        }
    }

    fun askByVoice() = startQuestion {
        UsageAnalytics.recorder?.started(UsageFeature.VOICE_QUESTION)
        val flow = spokenQuestions()
        if (flow != null) {
            dropPendingImageQuestion()
            runSpokenQuestion(flow)
        } else {
            answerVoiceQuestion()
        }
    }

    /**
     * Ends the running question: its listening, its model request and its speech, then the microphone route and the
     * glasses' AI state, as after silence. The next question waits for that cleanup. Harmless when nothing runs.
     */
    fun stop() {
        dropPendingImageQuestion()
        voice.stopSpeaking()
        val running = questionJob?.takeIf { it.isActive } ?: return
        UsageAnalytics.recorder?.questionStopped("stopped")
        output.status("Stopped")
        // Undispatched and not cancellable: a question asked right now still waits for all of it.
        questionJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                running.cancelAndJoin()
                voice.stopSpeaking()
                voice.releaseAudio()
                glassesHooks().onNoQuestion()
            }
        }
    }

    private fun startQuestion(block: suspend () -> Unit) {
        val previous = questionJob
        questionJob = scope.launch {
            previous?.cancelAndJoin()
            block()
        }
    }

    private fun dropPendingImageQuestion() {
        pendingImageQuestion?.cancel()
        pendingImageQuestion = null
    }

    /**
     * Android's image-question flow: ask "Pergunte." while the photo arrives (the model loads in
     * parallel), answer the spoken question or the default description, then, with "Continue conversation" on
     * ([followUps]), follow-ups about the same photo (beep and "Anything else?") until the user stays silent.
     */
    private suspend fun answerImageQuestion(image: ByteArray) {
        scope.launch { brain.preload() }
        output.status("Ask about the photo now, or wait for the description…")
        // A question already asked while the photo transferred is final, even if it was silence.
        val pending = pendingImageQuestion?.also { pendingImageQuestion = null }
        if (pending == null) {
            // The photo came first (the glasses' camera button), SMART: the question is recorded for the decision.
            val platform = photoQuestions
            val smart = platform?.flowForPhotoQuestion()
            if (platform != null && smart != null) {
                val captured = platform.recordPhotoQuestion(settings.imageQuestionListeningMs)
                return answerSmartPhoto(platform, smart, captured, CompletableDeferred(image))
            }
        }
        val spoken = if (pending != null) {
            try {
                pending.await()
            } finally {
                pending.cancel() // no-op once answered; stops listening when this question is replaced
            }
        } else {
            voice.listenChecked(settings.imageQuestionListeningMs, flow = "image")
        }
        // Another voice asked about the photo: not answered, not described (Android's image flow speaks the notice).
        if (spoken is HeardQuestion.NotWearer) return notWearer(spoken)
        answerAboutPhoto(image, (spoken as? HeardQuestion.Text)?.text ?: brain.defaultImageQuestion())
    }

    /**
     * SMART photo question from a photo request (Test image): the question is recorded while the photo is taken and
     * transfers (Android startParallelAudioQuestionIfEligible), then the platform's flow decides with the photo.
     */
    private suspend fun askSmartPhotoQuestion(
        platform: SpokenPhotoQuestions,
        flow: SpokenQuestionFlow,
        requestPhoto: suspend () -> Boolean,
    ) = coroutineScope {
        val photo = CompletableDeferred<ByteArray?>()
        smartPhoto = photo
        try {
            val recording = async {
                delay(settings.shutterSettleMs)
                platform.recordPhotoQuestion(settings.imageQuestionListeningMs)
            }
            if (!requestPhoto()) {
                recording.cancel()
                UsageAnalytics.recorder?.questionFailed("glasses_busy")
                output.status("Image question was rejected by the glasses (they may be busy)")
                platform.runPhotoQuestion(flow, captured = null, photo = photo)
                return@coroutineScope
            }
            answerSmartPhoto(platform, flow, recording.await(), photo)
        } finally {
            if (smartPhoto === photo) smartPhoto = null
            photo.cancel()
        }
    }

    /** The platform runs the decision; nothing heard describes the photo, as Android's image flow does. */
    private suspend fun answerSmartPhoto(
        platform: SpokenPhotoQuestions,
        flow: SpokenQuestionFlow,
        captured: CapturedQuestion,
        photo: Deferred<ByteArray?>,
    ) {
        if (platform.runPhotoQuestion(flow, captured, photo)) return
        val image = withTimeoutOrNull(SpokenQuestionSettings().photoTimeoutMs) { photo.await() }
            ?: return sayPhotoFailed(glassesHooks())
        answerAboutPhoto(image, brain.defaultImageQuestion())
    }

    /** Answers [firstQuestion] about [image], then follow-ups about the same photo while "Continue conversation" is on. */
    private suspend fun answerAboutPhoto(image: ByteArray, firstQuestion: String) {
        var question = firstQuestion
        var round = 0
        while (true) {
            output.status("Analyzing the photo: $question")
            // Leave the HFP call route right after listening; answers use normal playback.
            voice.usePlaybackRoute()
            // Photos take several seconds to describe; say so instead of going silent.
            voice.say(voice.waitCue())
            val currentQuestion = question
            val reply = speakAnswer { onToken -> brain.answerImage(image, currentQuestion, onToken) }
            deliverAnswer("📷 $question", reply, photo = image.takeIf { round == 0 })
            if (reply.isFailure || !followUps() || round >= SpokenFollowUps.MAX_IN_A_ROW) return
            // Android's offerFollowUp: a follow-up about the same photo, after the beep and "Anything else?".
            events.emit("follow-up", "listening ${settings.followUpListeningMs} ms (photo)")
            output.status("Listening for a follow-up…")
            val next = voice.listenForFollowUp(settings.followUpListeningMs)
            if (next.isNullOrBlank()) {
                // Silence ends the conversation quietly, as after a spoken answer.
                voice.releaseAudio()
                glassesHooks().onNoQuestion()
                output.status("Follow-up window closed")
                return
            }
            question = next
            round++
        }
    }

    /**
     * A transcript question, in this order: a Live command; voice shortcut management (configurar/apagar/listar), a
     * voice command, an explicit photo keyword ("foto, …"), a question the phone answers itself (time, notifications,
     * weather) ([SmartPreChecks]); a web request; the keyword camera check ([AssistantGlassesHooks.wantsPhotoFor]); the
     * model's own decision ([AssistantBrain.routesTextQuestions]); a plain answer.
     */
    private suspend fun answerVoiceQuestion() {
        dropPendingImageQuestion()
        scope.launch { brain.preload() }
        output.status("Listening… ask your question")
        val heard = voice.listenChecked(settings.voiceQuestionListeningMs)
        if (heard is HeardQuestion.NotWearer) return notWearer(heard)
        val question = (heard as? HeardQuestion.Text)?.text
        // Live reconfigures the still-active record session: return before releaseAudio and any answer.
        if (question != null && liveCommand?.invoke(question) == true) {
            UsageAnalytics.recorder?.questionAnswered("live")
            return
        }
        if (question.isNullOrBlank()) {
            // Photo with every question: the photo was taken at the wake; silence asks for its description, as the
            // photo question does on Android (the default image question).
            val hooks = glassesHooks()
            if (hooks.photoTakenAtWake()) {
                val ask = brain.defaultImageQuestion()
                if (answerWithQuestionPhoto(ask, ask, hooks)) return
            }
            sayNotHeard(hooks)
            output.status("No question heard. Tap Test voice and speak after \"${voice.questionCue()}\"")
            return
        }
        var current: String = question
        var followUpsHeard = 0
        while (true) {
            if (!answerTranscript(current) || !followUps() || followUpsHeard++ >= SpokenFollowUps.MAX_IN_A_ROW) return
            // The follow-up window: one beep (the listening tone, or the glasses opening their microphone), no "Hey Cyan".
            events.emit("follow-up", "listening ${settings.followUpListeningMs} ms")
            output.status("Listening for a follow-up…")
            val next = voice.listenForFollowUp(settings.followUpListeningMs)
            if (next != null && liveCommand?.invoke(next) == true) return
            if (next.isNullOrBlank()) {
                // Silence ends the conversation quietly: no "not heard" tone after a follow-up window.
                voice.releaseAudio()
                glassesHooks().onNoQuestion()
                output.status("Follow-up window closed")
                return
            }
            current = next
        }
    }

    /** One transcript question; true when a follow-up may come after it (an answer, not a dialogue, a setting or Live). */
    private suspend fun answerTranscript(question: String): Boolean {
        output.status("You asked: $question")
        val hooks = glassesHooks()
        val check = SmartPreChecks.classify(question, shortcuts, localAnswers, hooks.canTakeQuestionPhoto())
        check?.let { smart(it.description) }
        if (check is SmartPreCheck.FollowUps) {
            route("follow-ups")
            setFollowUps(check.on)
            voice.usePlaybackRoute()
            val reply = speakAnswer { SpokenFollowUps.confirmation(check.on, platformLanguageTag()) }
            deliverAnswer(question, reply)
            return false
        }
        // The dialogue's questions play on the listening route; it switches to playback for its last sentence.
        if (check is SmartPreCheck.Manage && shortcuts != null) {
            runShortcutManagement(question, check.action, shortcuts)
            return false
        }
        voice.usePlaybackRoute()
        when (check) {
            is SmartPreCheck.Command -> {
                runVoiceCommand(question, check.match, hooks)
                return true
            }
            is SmartPreCheck.Photo -> {
                route("explicit-photo")
                voice.say(voice.waitCue())
                answerExplicitPhoto(question, check.match, hooks)
                return true
            }
            is SmartPreCheck.Local -> {
                route("local-${check.intent.label}")
                answerLocally(question, check.intent)
                return true
            }
            else -> Unit
        }
        voice.say(voice.waitCue())
        if (check is SmartPreCheck.Web) {
            route("web-no-search")
            val reply = speakAnswer { onToken ->
                brain.answerTextWithInstruction(question, SpokenDecisionInstructions.NO_WEB_ACCESS_INSTRUCTION, onToken)
            }
            deliverAnswer(question, reply)
            return true
        }
        if (answeredAboutPhoto(question)) return true
        if (brain.routesTextQuestions()) return answerRouted(question, hooks)
        answerPlainly(question)
        return true
    }

    private fun smart(detail: String) = events.emit("smart", detail)

    private fun route(label: String) = events.emit("route", label)

    private suspend fun answerPlainly(question: String) {
        val reply = speakAnswer { onToken -> brain.answerText(question, onToken) }
        deliverAnswer(question, reply)
    }

    /**
     * SMART spoken questions: when the glasses want a photo for [question] ("o que estou vendo?"),
     * they take one and the same question is answered about it, without asking again. False for a
     * plain question, or when no photo arrived (after a short apology; the caller answers by voice).
     */
    private suspend fun answeredAboutPhoto(question: String): Boolean {
        val hooks = glassesHooks()
        if (!hooks.wantsPhotoFor(question)) return false
        if (answerWithQuestionPhoto(question, question, hooks)) return true
        sayPhotoFailed(hooks)
        return true
    }

    /**
     * A question about what the user sees got no photo: say so and stop. Answering it without the photo made the model
     * invent a view ("based on the current image of your glasses, you are researching [subject]", 2026-11-29).
     */
    private suspend fun sayPhotoFailed(hooks: AssistantGlassesHooks) {
        UsageAnalytics.recorder?.questionFailed("no_photo")
        output.status("No photo from the glasses")
        speakAnswer { hooks.photoProblemCue() ?: voice.photoFailedCue() }
    }

    /** Takes one glasses photo and answers [ask] about it; the chat shows "📷 [chatQuestion]". False without a photo. */
    private suspend fun answerWithQuestionPhoto(chatQuestion: String, ask: String, hooks: AssistantGlassesHooks): Boolean {
        UsageAnalytics.recorder?.questionTakesPhoto()
        output.status("Taking a photo for your question: $ask")
        hooks.photoQuestionIs(ask)
        val photo = hooks.photoForQuestion() ?: return false
        output.status("Analyzing the photo: $ask")
        val reply = speakAnswer { onToken -> brain.answerImage(photo, ask, onToken) }
        deliverAnswer("📷 $chatQuestion", reply, photo = photo)
        return true
    }

    /** "Foto, o que é isso?": one photo, the rest of the sentence (or the default image question) asked about it. */
    private suspend fun answerExplicitPhoto(question: String, match: ExplicitPhotoCommand.Photo, hooks: AssistantGlassesHooks) {
        val ask = match.question ?: brain.defaultImageQuestion()
        if (answerWithQuestionPhoto(question, ask, hooks)) return
        // The photo was asked for explicitly: nothing to answer without it.
        sayPhotoFailed(hooks)
    }

    /** Time, notifications, weather: answered on the phone; the weather says "one moment" while it loads. */
    private suspend fun answerLocally(question: String, intent: LocalIntent) {
        val local = localAnswers ?: return answerPlainly(question)
        if (intent.needsNetwork) voice.say(voice.waitCue())
        var chatText: String? = null
        val reply = speakAnswer { local.answer(intent).also { chatText = it.chatText }.spoken }
        deliverAnswer(question, reply.map { chatText ?: it })
    }

    /** A voice command: its prompt (and what was said after the trigger), about one photo when it is a photo command. */
    private suspend fun runVoiceCommand(question: String, match: VoiceCommandMatch, hooks: AssistantGlassesHooks) {
        val shortcut = match.shortcut
        val texts = VoiceShortcutTexts(shortcuts?.languageTag?.invoke() ?: platformLanguageTag())
        val ask = texts.withDetail(shortcut.prompt ?: brain.defaultImageQuestion(), match.context)
        route(if (shortcut.photo) "command-photo" else "command-voice")
        voice.say(voice.waitCue())
        if (shortcut.photo && hooks.canTakeQuestionPhoto()) {
            if (answerWithQuestionPhoto(question, ask, hooks)) return
            sayPhotoFailed(hooks)
            return
        }
        val reply = speakAnswer { onToken -> brain.answerText(ask, onToken) }
        deliverAnswer(question, reply)
    }

    /** "Configurar comando", "apagar palavra de foto X", "listar comandos": the dialogue, then its last sentence. */
    private suspend fun runShortcutManagement(question: String, action: VoiceShortcutManagement, book: VoiceShortcutBook) {
        route("shortcuts")
        val dialogueVoice = object : VoiceShortcutDialogueVoice {
            override suspend fun speakAndWait(text: String) = voice.speakAndWait(text)

            override suspend fun listen(onsetMs: Long, maxMs: Long): String? = voice.listenFor(onsetMs, maxMs)
        }
        val final = VoiceShortcutDialogue(book, dialogueVoice, brain::defaultImageQuestion, log = ::smart).run(action)
        voice.usePlaybackRoute()
        val reply = speakAnswer { final }
        deliverAnswer(question, reply)
    }

    /**
     * The model decides in the request that answers ([SpokenDecisionInstructions.transcriptRoutes]): an answer is
     * spoken as it comes; `[camera]` takes one photo and answers about it; `[live]` starts Live. Any other reply is
     * answered again without the routing note.
     */
    private suspend fun answerRouted(question: String, hooks: AssistantGlassesHooks): Boolean {
        val camera = hooks.canTakeQuestionPhoto()
        val live = startLive != null
        val started = platformElapsedRealtimeMillis()
        val pluginNote = plugins?.transcriptNote()
        val routed = speakRoutedAnswer(question, SpokenDecisionInstructions.transcriptRoutes(camera, live) + pluginNote.orEmpty())
        val decision = routed.decision
        smart(
            "model decision route=${decision?.route ?: "failed"} tagged=${decision?.tagged} spoken=${routed.spoken} " +
                "ms=${platformElapsedRealtimeMillis() - started} (camera=$camera live=$live)",
        )
        when {
            decision == null -> deliverAnswer(question, routed.reply)
            decision.route == SpokenRoute.ANSWER && routed.spoken -> {
                route("model-answer")
                deliverAnswer(question, routed.reply)
            }
            decision.route == SpokenRoute.CAMERA && camera -> {
                route("model-camera")
                if (!answerWithQuestionPhoto(question, question, hooks)) sayPhotoFailed(hooks)
            }
            decision.route.isPlugin && pluginNote != null -> {
                route("model-${decision.route.tag}")
                val reply = plugins?.run(decision.route, PluginCommand.of(decision.route, decision.payload))
                if (reply == null) answerPlainly(question) else deliverAnswer(question, speakAnswer { reply })
            }
            decision.route == SpokenRoute.LIVE && live -> {
                route("model-live")
                withContext(NonCancellable) { hooks.afterAnswer() }
                // Live takes the audio session over: no releaseAudio here.
                if (startLive?.invoke() == true) {
                    UsageAnalytics.recorder?.questionAnswered("live")
                    return false
                }
                smart("Live did not start; answering instead")
                answerPlainly(question)
            }
            else -> {
                route("model-${decision.route.tag}-plain")
                answerPlainly(question)
            }
        }
        return true
    }

    /** A routed reply: [decision] null when the request failed; [spoken] when it was an answer and was spoken. */
    private class RoutedReply(val decision: SpokenDecision?, val reply: Result<String>, val spoken: Boolean)

    /**
     * Like [speakAnswer] for a routed request: text is spoken only once it is an answer (no tag, or `[answer]`), so a
     * `[camera]` or `[live]` reply is never read out. After a reply that was not spoken, the glasses and the audio
     * session stay as they are for the next step (the photo answer, Live, or a plain answer).
     */
    private suspend fun speakRoutedAnswer(question: String, instruction: String): RoutedReply {
        val hooks = glassesHooks()
        hooks.beforeAnswer()
        var speech: AssistantSpeechStream? = null
        val written = StringBuilder()
        var spokenChars = 0
        var handedOver = false
        fun speakSettled(complete: Boolean) {
            val text = written.toString()
            val untagged = text.isNotBlank() && !text.trimStart().startsWith("[")
            if (!untagged && SpokenDecisionParser.routeOf(text) != SpokenRoute.ANSWER) return
            val speakable = SpokenDecisionParser.speakablePrefix(text, complete)
            if (speakable.length > spokenChars) {
                val stream = speech ?: voice.streamingSpeech(beforeFirstChunk = { hooks.beforeFirstChunk() }).also { speech = it }
                stream.append(speakable.substring(spokenChars))
                spokenChars = speakable.length
            }
        }
        try {
            val result = runCatching {
                brain.answerTextWithInstruction(question, instruction) { token ->
                    written.append(token)
                    speakSettled(complete = false)
                }
            }.mapCatching { text ->
                if (text.startsWith("Error:")) error(text.removePrefix("Error:").trim())
                text
            }
            // runCatching also catches cancellation: a replaced question stops here, unreported.
            currentCoroutineContext().ensureActive()
            val text = result.getOrElse { error ->
                speech?.cancel()
                PlatformLogger.i(TAG, "Routed answer failed: ${error.message}")
                return RoutedReply(null, Result.failure(error), spoken = false)
            }
            val decision = SpokenDecisionParser.parse(text)
            val answer = decision.payload.ifBlank { SpokenDecisionParser.clean(text) }
            if (decision.route != SpokenRoute.ANSWER || answer.isBlank()) {
                speech?.cancel()
                handedOver = true
                return RoutedReply(decision, Result.success(text), spoken = false)
            }
            // A remote reply arrives whole: speak it now.
            if (written.isEmpty()) written.append(text)
            speakSettled(complete = true)
            speech?.finish()
            delay(settings.speechTailMs)
            PlatformLogger.i(TAG, "Answer: $answer")
            return RoutedReply(decision, Result.success(answer), spoken = true)
        } catch (cancelled: CancellationException) {
            speech?.cancel()
            throw cancelled
        } finally {
            if (!handedOver) {
                withContext(NonCancellable) {
                    hooks.afterAnswer()
                    voice.releaseAudio()
                }
            }
        }
    }

    /**
     * No question after the cue: "I couldn't hear a voice question" on the answers' route (Android speaks it on
     * every path; no tone), then the glasses' AI state and the audio route are left as after any turn.
     */
    private suspend fun sayNotHeard(hooks: AssistantGlassesHooks) {
        UsageAnalytics.recorder?.questionFailed("not_heard")
        try {
            voice.usePlaybackRoute()
            voice.speakAndWait(voice.notHeardCue())
            // The glasses play the last words after the synthesizer reported the end.
            delay(settings.speechTailMs)
        } finally {
            withContext(NonCancellable) {
                voice.releaseAudio()
                hooks.onNoQuestion()
            }
        }
    }

    /**
     * "Answer only my voice" blocked the question: speak the notice, then leave the glasses' AI state and the audio
     * route as after silence. No transcript, model or provider call was made.
     */
    private suspend fun notWearer(heard: HeardQuestion.NotWearer) {
        UsageAnalytics.recorder?.questionFailed("other_voice")
        output.status("Not answered: \"Answer only my voice\" heard another voice")
        voice.usePlaybackRoute()
        val notice = voice.streamingSpeech(beforeFirstChunk = {})
        try {
            notice.append(heard.cue)
            notice.finish()
        } catch (cancelled: CancellationException) {
            notice.cancel()
            throw cancelled
        } finally {
            withContext(NonCancellable) {
                voice.releaseAudio()
                glassesHooks().onNoQuestion()
            }
        }
    }

    /**
     * Runs [generate] and speaks the reply while it streams (on-device models stream tokens;
     * remote replies are spoken chunk by chunk when they arrive).
     */
    private suspend fun speakAnswer(generate: suspend (onToken: (String) -> Unit) -> String): Result<String> {
        val hooks = glassesHooks()
        hooks.beforeAnswer()
        val speech = voice.streamingSpeech(beforeFirstChunk = { hooks.beforeFirstChunk() })
        var streamed = false
        val reply = try {
            runCatching {
                generate { token ->
                    streamed = true
                    speech.append(token)
                }
            }.mapCatching { text ->
                if (text.startsWith("Error:")) error(text.removePrefix("Error:").trim())
                text
            }.also { result ->
                // runCatching also catches cancellation: a replaced question stops here, unreported.
                currentCoroutineContext().ensureActive()
                result.onSuccess { text -> if (!streamed) speech.append(text) }.onFailure { speech.cancel() }
                if (result.isSuccess) {
                    speech.finish()
                    delay(settings.speechTailMs)
                }
            }
        } catch (cancelled: CancellationException) {
            speech.cancel()
            throw cancelled
        } finally {
            // Also on cancellation (a new photo replaced this turn).
            withContext(NonCancellable) {
                hooks.afterAnswer()
                voice.releaseAudio()
            }
        }
        PlatformLogger.i(TAG, reply.fold({ "Answer: $it" }, { "Answer failed: ${it.message}" }))
        return reply
    }

    /** Shows the reply and keeps it in the "Glasses" chat (it was already spoken). */
    private suspend fun deliverAnswer(question: String, reply: Result<String>, photo: ByteArray? = null) {
        val answer = reply.getOrElse { error ->
            UsageAnalytics.recorder?.questionFailed("assistant_error")
            output.status("AI request failed: ${error.message ?: "unknown error"}")
            return
        }
        UsageAnalytics.recorder?.questionAnswered()
        output.status(answer)
        output.saveAnswer(question, answer, photo)
    }

    private companion object {
        const val TAG = "GlassesAssistant"
    }
}

/** The native plugins' voice tags on the transcript path (Android: PluginVoiceCommands in the SMART decision). */
interface AssistantPlugins {
    /** The plugin part of the routing note (PluginVoiceRoutes.transcriptNote); null when no plugin is offered. */
    fun transcriptNote(): String?

    /** Runs a plugin tag's command and returns the sentence to say (null: answer the question instead). */
    suspend fun run(route: SpokenRoute, command: PluginCommand?): String?
}
