package com.fersaiyan.cyanbridge.shared.assistant

import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.CoroutineContext

/** A question as the glasses microphone captured it. */
data class CapturedQuestion(
    /** On-device transcript, when one was made. */
    val text: String?,
    val heardSpeech: Boolean,
    /** The recording, kept for a model that hears audio (the caller deletes it). */
    val audioPath: String? = null,
    /** Why the question is not answered (the microphone failed, or another voice asked it); spoken as is. A follow-up with an error just ends. */
    val error: String? = null,
)

/** The microphone of a spoken question (Android: QuestionMicrophone over the glasses' Bluetooth route). */
interface SpokenQuestionMicrophone {
    /** Records a question for a model that hears audio (no transcript); speech must start within [onsetTimeoutMs]. */
    suspend fun recordQuestion(onsetTimeoutMs: Long, followUp: Boolean = false): CapturedQuestion

    /**
     * [recordQuestion] that also reports tentative ends of the question to [earlyStart] while it records (early start,
     * Android's LatencyExperiments test flag). Microphones without tentative ends record as usual.
     */
    suspend fun recordQuestion(onsetTimeoutMs: Long, followUp: Boolean = false, earlyStart: EarlyStartListener?): CapturedQuestion =
        recordQuestion(onsetTimeoutMs, followUp)

    fun deleteRecording(audioPath: String)

    /**
     * Returns once the last recording's microphone route is released (Android: the closing beep played and the headset
     * (SCO) route left, which runs in the background after [recordQuestion] returned). A glasses photo is never
     * transferred while that route is up.
     */
    suspend fun awaitRouteReleased() = Unit
}

/**
 * Early start: tentative ends of a question while it is still recorded. Called from the recording; implementations
 * return at once.
 */
interface EarlyStartListener {
    /** The question may have ended: [audioPath] is the recording so far (a file the listener owns and deletes). */
    fun onTentativeEnd(audioPath: String)

    /** Speech came back: the last tentative end was not the end. */
    fun onSpeechResumed()
}

/** Thrown by [SpokenQuestionBrain] when the open conversation cannot be continued; a new one starts. */
open class SpokenSessionUnavailableException(message: String?) : Exception(message)

/** Where a model turn goes in the open conversation ([SpokenConversation.SESSION_KEY]). */
data class SpokenSessionTurn(val key: String, val continueConversation: Boolean, val note: String?)

/** The model that hears the recording, decides the route and answers (Android: the selected provider). */
interface SpokenQuestionBrain {
    /** Name in logs and test events (Android: the provider type). */
    val name: String

    /** True when the model keeps the conversation open between turns (Android: local LiteRT sessions). */
    val keepsConversation: Boolean

    /**
     * The decision turn: the recording with the route-tag instructions; [onToken] gets the streamed reply. [images] is
     * the photo a photo question was asked with (the photo button), which the model already sees: it is told not to
     * ask for the camera. [routeOnly]: only the route and its one-line payload are used (an answer comes in a later
     * turn), so the reply may be cut short.
     */
    suspend fun decide(
        audioPath: String,
        images: List<String>,
        session: SpokenSessionTurn?,
        routeOnly: Boolean,
        onToken: (String) -> Unit,
    ): String

    /** Stops the decision generation once its route is known and no conversation needs the rest. */
    fun stopGeneration()

    /**
     * A self-contained answer: the recording again, with [images] or [extraInstruction] (web results). [onToken] gets
     * the reply as it streams (the platform's streamed text only, never an error message).
     */
    suspend fun answerRecording(
        audioPath: String,
        images: List<String>,
        extraInstruction: String?,
        onToken: (String) -> Unit = {},
    ): String

    /** An answer in the open conversation, which already holds the recording; [onToken] as in [answerRecording]. */
    suspend fun answerInSession(text: String, images: List<String>, note: String?, onToken: (String) -> Unit = {}): String

    /** Tokens in the open conversation after the last turn (test events), when known. */
    fun sessionTokens(): Int?

    /**
     * The model runs on the phone, so its decision turn may start before the voice check has a verdict (early start):
     * the recording does not leave the phone, and nothing is spoken before the verdict. False for anything that sends
     * the recording away (the Pro relay, a remote server).
     */
    val prefillBeforeVerdict: Boolean get() = false
}

/** What a web search found, as far as the answer and the test events need it. */
data class WebSearchOutcome(
    /** Engine name, for the test events. */
    val engine: String,
    /** Google writes its summary in the user's language (other engines mostly in English). */
    val fromGoogle: Boolean,
    val answer: String?,
    val infoBox: String?,
    val snippets: List<String>,
    /** Why nothing could be read (name, for the test events), or null when the page loaded. */
    val failure: String?,
    /** The results page did not load at all. */
    val offline: Boolean,
    val blocked: Boolean?,
    val elapsedMs: Long?,
)

/** What the routes do outside the model (Android: glasses photo, WebView search, Local Agent, Gemini Live). */
interface SpokenQuestionActions {
    /** Asks the glasses for a photo and returns its file once delivered, or null when none comes. */
    suspend fun takePhoto(): String?

    /**
     * A photo is likely to reach the model soon: [reason] "question_start" (every question), "camera_route" (the
     * decision just wrote `[camera]`, before the photo is asked for), "photo_question" (a question with its photo).
     * Android loads the GPU vision encoder of a hybrid CPU engine here (LocalVision); others ignore it.
     */
    fun photoLikely(reason: String) = Unit

    fun deletePhoto(path: String)

    /** Name of the engine [searchWeb] uses (test events). */
    val webSearchEngine: String

    /** Null when the search could not run at all. iOS has no implementation yet. */
    suspend fun searchWeb(query: String): WebSearchOutcome?

    fun startPhoneTask(goal: String)

    /**
     * False when the phone agent is not set up. A photo question then answers instead of starting it (a spoken
     * question starts it anyway, and the agent says what is missing).
     */
    fun phoneTaskAvailable(): Boolean = true

    /**
     * Starts a live conversation now. [photo]: a photo question's photo, which opens it once it is in (it may still be
     * transferring); the conversation does not wait for it.
     */
    fun startLive(prompt: String, photo: LivePhoto? = null)

    /**
     * Runs a native plugin's voice command ([SpokenRoute.isPlugin]; [command] is null for an `[remind]` without a task)
     * and returns the short sentence to say, or null to stay silent. The tag is only offered while the plugin is on;
     * when the model writes it anyway, the sentence says how to turn the plugin on. iOS has no plugins yet.
     */
    suspend fun runPluginCommand(route: SpokenRoute, command: PluginCommand?): String? = null
}

/**
 * The photo a live conversation opens with: [prompt] goes with it; without it by [waitMs] the conversation goes on with
 * the plain prompt.
 */
data class LivePhoto(val photo: Deferred<String?>, val prompt: String, val waitMs: Long)

/** An answer spoken while the model writes it (Android: the local model's streaming speech). */
interface SpokenAnswerStream {
    /** The next part of the answer, without tags. */
    fun append(text: String)

    /** The answer is complete; returns once it was spoken (or stopped). [answer] is all of it. */
    suspend fun finish(answer: String)

    /** The question failed: stop and drop what is queued. */
    fun cancel()
}

/** Short cues queued after what is already playing. */
enum class SpokenCue { LOOKING, CHECKING_WEB }

/** Speech and the fixed sentences of the spoken flow, in the app language. */
interface SpokenQuestionSpeech {
    fun queueCue(cue: SpokenCue)

    /** Interrupts what is playing with a fixed sentence or the microphone's error. */
    fun say(text: String)

    /** Interrupts what is playing with the short "couldn't process that question" sentence. */
    fun sayQuestionFailed()

    /**
     * Interrupts what is playing with "I couldn't hear a voice question" in the app language
     * ([SpokenQuestionTexts.notHeard]); the default reads the platform language.
     */
    fun sayNotHeard() = say(SpokenQuestionTexts.notHeard(platformLanguageTag()))

    /** Speaks an answer and returns once it was spoken. */
    suspend fun speakAnswer(text: String)

    /**
     * A stream for an answer that starts speaking while it is written; null to speak answers once complete.
     * [afterCue]: a cue was just queued ([queueCue]); the answer's first words wait for it instead of cutting it off.
     */
    fun answerStream(afterCue: Boolean = false): SpokenAnswerStream? = null

    /** The user's language is English (the engines' summaries are mostly English). */
    fun englishSpeaker(): Boolean

    fun webResultsInstruction(answer: String?, snippets: List<String>, infoBox: String?): String

    fun webSearchEmpty(): String

    fun webSearchFailed(offline: Boolean): String
}

/** Flow events for instrumentation ("spoken_decision", "web_search", "spoken_turn", "reply"). */
fun interface AssistantEvents {
    fun emit(event: String, detail: String)

    companion object {
        val NONE = AssistantEvents { _, _ -> }
    }
}

data class SpokenQuestionSettings(
    /** Speech must start this soon after the cue. */
    val questionOnsetMs: Long = 5_000L,
    /** How long the glasses listen for a follow-up after a spoken answer (speech must start within it). */
    val followUpWindowMs: Long = 4_000L,
    /** Without a photo by then the question is answered without it. */
    val photoTimeoutMs: Long = 45_000L,
    /** A live conversation opened from a photo question waits this long for its photo (it starts meanwhile). */
    val livePhotoWaitMs: Long = 7_000L,
    /** Upper bound for speaking one answer. */
    val answerSpeechTimeoutMs: Long = 180_000L,
    /**
     * Early start ([SpokenLatencyFeatures], on by default on both apps): a model on the phone starts the decision turn
     * at a tentative end of the question and the flow takes that turn over once the question really ended and the voice
     * check passed ([EarlyStartListener]).
     */
    val earlyStart: Boolean = false,
    /**
     * Photo at the end of speech (test flag, off; owner decision pending): once a spoken question is recorded and its
     * microphone route released, the glasses photo is asked for at once, next to the route decision. A `[camera]`
     * reply then uses it instead of asking only after the tag; any other route deletes it when it arrives. Costs one
     * glasses photo (capture and transfer) per question that is not answered with the camera.
     */
    val photoAtSpeechEnd: Boolean = false,
    /**
     * Listen for a follow-up right after an answer ([SpokenFollowUpPolicy]): the shared "Continue conversation"
     * setting ([SpokenFollowUps.enabled]) on both apps. The follow-up's microphone plays the beep and "Anything
     * else?" ([SpokenQuestionTexts.followUpCue]). A new question soon after still continues the conversation
     * ([SpokenConversation.CONTINUE_WITHIN_MS]).
     */
    val listenForFollowUps: Boolean = true,
)

/** After an answer, a follow-up is heard only where the conversation is kept, and only after these routes. */
object SpokenFollowUpPolicy {
    val ROUTES = setOf(SpokenRoute.ANSWER, SpokenRoute.CAMERA, SpokenRoute.SEARCH)

    fun listensForFollowUp(keepsConversation: Boolean, route: SpokenRoute): Boolean =
        keepsConversation && route in ROUTES
}

/**
 * A spoken question with the decision model. The recording is heard once; the reply starts with a
 * route tag ([SpokenDecisionParser]) and the flow acts as soon as it is written: answer → spoken;
 * camera → photo, then answered; search → web lookup; phone → the phone agent; live → a live
 * conversation; ignore → silence; a plugin's tag → that plugin ([SpokenQuestionActions.runPluginCommand]). Where the model keeps the conversation open ([SpokenConversation]),
 * the photo and the web results are added as turns, so the recording is not encoded again, and a
 * follow-up heard right after the answer (or a new question within a few minutes) continues it.
 */
class SpokenQuestionFlow(
    /** Runs the decision generation; it outlives a cancelled question like Android's lifecycle scope. */
    private val generationScope: CoroutineScope,
    private val generationContext: CoroutineContext,
    private val microphone: SpokenQuestionMicrophone,
    private val brain: SpokenQuestionBrain,
    private val actions: SpokenQuestionActions,
    private val speech: SpokenQuestionSpeech,
    private val events: AssistantEvents = AssistantEvents.NONE,
    private val settings: SpokenQuestionSettings = SpokenQuestionSettings(),
    /** Decision timing and the conversation window ([SpokenConversation.CONTINUE_WITHIN_MS]). */
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
) {
    /** Records the question and runs its turns; failures are spoken, never thrown (except cancellation). */
    suspend fun run() {
        actions.photoLikely("question_start")
        var audioPath: String? = null
        val early = if (settings.earlyStart && brain.prefillBeforeVerdict) EarlyStart() else null
        try {
            val captured = if (early != null) {
                microphone.recordQuestion(settings.questionOnsetMs, earlyStart = early)
            } else {
                microphone.recordQuestion(settings.questionOnsetMs)
            }
            // The question is over: no further tentative ends; a turn started at the last one may still run.
            early?.recordingEnded()
            audioPath = captured.audioPath
            when {
                captured.error != null -> {
                    // Another voice (or a failed recording): the early turn is dropped unheard.
                    early?.discard("error")
                    UsageAnalytics.recorder?.questionFailed("recording")
                    speech.say(captured.error)
                    return
                }
                !captured.heardSpeech || audioPath == null -> {
                    early?.discard("not_heard")
                    UsageAnalytics.recorder?.questionFailed("not_heard")
                    speech.sayNotHeard()
                    return
                }
            }
            val sessions = brain.keepsConversation
            val continueSession = sessions && SpokenConversation.canContinue(clock())
            if (!continueSession) SpokenConversation.reset()
            // An early turn started a new conversation; one that continues the open conversation is started now.
            if (continueSession) early?.discard("continues_session")
            earlyTurn = early?.take()
            converse(audioPath!!, photoQuestion = null, continueSession) { audioPath = it }
        } catch (cancelled: CancellationException) {
            early?.discard("cancelled")
            UsageAnalytics.recorder?.questionStopped("cancelled")
            throw cancelled
        } catch (error: Exception) {
            PlatformLogger.e(TAG, "Spoken decision question failed", error)
            SpokenConversation.reset()
            events.emit("reply", "provider=${brain.name} images=0 audio=true text=$MODEL_ERROR_PREFIX: ${error.message}")
            UsageAnalytics.recorder?.questionFailed("assistant_error")
            speech.sayQuestionFailed()
        } finally {
            early?.discard("finished")
            earlyTurn?.let { it.cancel(); earlyTurn = null }
            audioPath?.let(microphone::deleteRecording)
        }
    }

    private sealed interface EarlyEvent {
        class Tentative(val path: String) : EarlyEvent
        data object Resumed : EarlyEvent
    }

    /** The decision turn an early start began for the question being answered; runTurn takes it over (turn 1 only). */
    private var earlyTurn: EarlyTurn? = null
    private var adoptedEarlyTurn: EarlyTurn? = null

    /** A decision turn started on the recording up to a tentative end; its tokens wait in [tokens] until it is adopted. */
    private inner class EarlyTurn(val audioPath: String, val session: SpokenSessionTurn?) {
        val startedAt = clock()
        val tokens = Channel<String>(Channel.UNLIMITED)
        val job: Deferred<String> = generationScope.async(generationContext) {
            try {
                brain.decide(audioPath, emptyList(), session, routeOnly = false) { tokens.trySend(it) }
            } finally {
                tokens.close()
            }
        }

        /** Stops the turn (a cancelled turn's conversation is closed by the engine) and deletes its recording. */
        fun cancel() {
            job.cancel()
            tokens.cancel()
            job.invokeOnCompletion { microphone.deleteRecording(audioPath) }
        }
    }

    /**
     * Early start for one recording: each tentative end starts a decision turn on the recording so far, each resumption
     * cancels it. Events are handled one at a time, in order, off the recording thread.
     */
    private inner class EarlyStart : EarlyStartListener {
        private val events = Channel<EarlyEvent>(Channel.UNLIMITED)
        private var current: EarlyTurn? = null
        private var started = 0
        private var cancelled = 0
        private val worker = generationScope.launch(generationContext) {
            for (event in events) when (event) {
                is EarlyEvent.Tentative -> {
                    current?.cancel()
                    current = null
                    // This question will continue the open conversation: an early turn would start a new one and
                    // close it, so it waits for the end like any follow-up.
                    if (brain.keepsConversation && SpokenConversation.canContinue(clock())) {
                        microphone.deleteRecording(event.path)
                        continue
                    }
                    val session = if (brain.keepsConversation) SpokenSessionTurn(SpokenConversation.SESSION_KEY, false, note = null) else null
                    current = EarlyTurn(event.path, session)
                    started++
                    PlatformLogger.i(TAG, "EARLY_START turn started n=$started")
                    this@SpokenQuestionFlow.events.emit("early_start", "started n=$started")
                }
                EarlyEvent.Resumed -> current?.let {
                    it.cancel()
                    current = null
                    cancelled++
                    PlatformLogger.i(TAG, "EARLY_START turn cancelled (speech resumed) after ${clock() - it.startedAt} ms")
                    this@SpokenQuestionFlow.events.emit("early_start", "cancelled ms=${clock() - it.startedAt}")
                }
            }
        }

        override fun onTentativeEnd(audioPath: String) {
            if (events.trySend(EarlyEvent.Tentative(audioPath)).isFailure) microphone.deleteRecording(audioPath)
        }

        override fun onSpeechResumed() {
            events.trySend(EarlyEvent.Resumed)
        }

        /** No more events: waits until those sent are handled. */
        suspend fun recordingEnded() {
            events.close()
            worker.join()
        }

        /** The running early turn, if any, for runTurn to take over. */
        fun take(): EarlyTurn? = current.also { current = null }

        fun discard(reason: String) {
            events.close()
            worker.cancel()
            current?.let {
                it.cancel()
                PlatformLogger.i(TAG, "EARLY_START turn discarded reason=$reason")
                this@SpokenQuestionFlow.events.emit("early_start", "discarded reason=$reason")
            }
            current = null
        }
    }

    /**
     * A photo question (the photo button, a photo wake): the glasses photo [photo] and the recording are taken in
     * parallel. It starts a new conversation; follow-ups continue it like a spoken question's (there `[camera]`
     * takes a new photo). The caller keeps the photo; the flow deletes only the recordings.
     * - The photo is already here (it came first, or together): the first turn decides with it attached. A
     *   `[camera]` reply is an answer about it, `[search]` keeps it in the conversation, `[live]` opens with it.
     * - The recording came first: the first turn decides on it alone, exactly like a spoken question (same system
     *   turn, served from the prefill cache), while the photo transfers. `[search]`, `[phone]` and `[ignore]` act at
     *   once; `[answer]` and `[camera]` wait for this photo and are answered with it in the conversation (no second
     *   photo; a visual question the model files under [answer] still sees the photo), and `[live]` opens with it.
     *   Deciding on the recording with the photo's turn after it made Gemma answer the photo instead of the question
     *   (host probe, 2026-11-23).
     */
    suspend fun runWithPhoto(audioPath: String, photo: Deferred<String?>) {
        actions.photoLikely("photo_question")
        var recording: String? = audioPath
        try {
            SpokenConversation.reset()
            converse(audioPath, PhotoQuestion(photo), continueSession = false) { recording = it }
        } catch (cancelled: CancellationException) {
            UsageAnalytics.recorder?.questionStopped("cancelled")
            throw cancelled
        } catch (error: Exception) {
            PlatformLogger.e(TAG, "Photo question with the decision model failed", error)
            SpokenConversation.reset()
            events.emit("reply", "provider=${brain.name} images=1 audio=true text=$MODEL_ERROR_PREFIX: ${error.message}")
            UsageAnalytics.recorder?.questionFailed("assistant_error")
            speech.sayQuestionFailed()
        } finally {
            recording?.let(microphone::deleteRecording)
        }
    }

    /**
     * The question's turns: the first with [audioPath] (and [photoPath] for a photo question), then follow-ups heard
     * right after an answer where the conversation is kept. [recording] tracks the recording not yet deleted.
     */
    private suspend fun converse(audioPath: String, photoQuestion: PhotoQuestion?, continueSession: Boolean, recording: (String?) -> Unit) {
        val sessions = brain.keepsConversation
        var audio = audioPath
        var question = photoQuestion
        var continued = continueSession
        var turn = 1
        while (true) {
            // A photo question has its photo; a spoken turn may ask for one at the end of speech (test flag).
            val prefetched = if (question == null && settings.photoAtSpeechEnd) prefetchPhoto() else null
            val route = runTurn(audio, continued.takeIf { sessions }, turn, question, prefetched)
            // The early turn's own recording (taken over by this turn, or never used).
            (adoptedEarlyTurn ?: earlyTurn)?.let { microphone.deleteRecording(it.audioPath) }
            adoptedEarlyTurn = null
            earlyTurn?.cancel()
            earlyTurn = null
            microphone.deleteRecording(audio)
            recording(null)
            // Follow-ups decide without it: the photo is in the conversation, and [camera] takes a new one.
            question = null
            if (route == SpokenRoute.IGNORE) SpokenConversation.reset() else SpokenConversation.turnEnded(clock())
            if (!settings.listenForFollowUps || !SpokenFollowUpPolicy.listensForFollowUp(sessions, route)) break
            if (turn > SpokenFollowUps.MAX_IN_A_ROW) {
                events.emit("follow-up", "stopped after ${SpokenFollowUps.MAX_IN_A_ROW} in a row")
                break
            }
            val followUp = microphone.recordQuestion(settings.followUpWindowMs, followUp = true)
            recording(followUp.audioPath)
            audio = followUp.audioPath ?: break
            if (followUp.error != null || !followUp.heardSpeech) break
            continued = true
            turn++
        }
    }

    /**
     * The glasses photo asked for at the end of speech ([SpokenQuestionSettings.photoAtSpeechEnd]): once the recording's
     * microphone route is released (never during SCO), next to the route decision.
     */
    private fun prefetchPhoto(): Deferred<String?> = generationScope.async(generationContext) {
        microphone.awaitRouteReleased()
        events.emit("photo_prefetch", "requested")
        actions.takePhoto()
    }

    /** The photo of a photo question; [attached] when it was in before the decision. */
    private class PhotoQuestion(val photo: Deferred<String?>) {
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        val attached: String? = if (photo.isCompleted && !photo.isCancelled) photo.getCompleted() else null
    }

    /**
     * One turn: decision, the route's action and the spoken reply. [continueSession] is null when the
     * model keeps no conversation, else whether to continue the open one. [photoQuestion] is the photo of a photo
     * question (first turn only).
     */
    private suspend fun runTurn(
        audioPath: String,
        continueSession: Boolean?,
        turn: Int,
        photoQuestion: PhotoQuestion? = null,
        /** The photo asked for at the end of speech (test flag); used by a `[camera]` reply, else deleted on arrival. */
        prefetched: Deferred<String?>? = null,
    ): SpokenRoute {
        var photoPath: String? = null
        var prefetchUsed = false
        val questionPhoto = photoQuestion?.attached
        val withPhoto = questionPhoto != null
        // Recording first: the button's photo is still on the way.
        val comingPhoto = photoQuestion?.photo?.takeIf { questionPhoto == null }
        // The turn's answer saw a photo (attached, or the one a [camera] reply waited for or took).
        var answeredWithPhoto = withPhoto
        var stream: SpokenAnswerStream? = null
        var streamedChars = 0
        // Answers of a later call in this turn (after the camera, the coming photo, a web search) that started speaking.
        val laterStreams = mutableListOf<SpokenAnswerStream>()
        try {
            val started = clock()
            var continued = continueSession == true
            // The flow acts as soon as the route tag (and payload line) is written. Without a conversation
            // the rest of the reply is stopped; in one it is left to finish (a cancelled conversation cannot
            // be continued) while the photo or web search runs, and is awaited before the next turn.
            fun startDecision(cont: Boolean?): Pair<Deferred<String>, CompletableDeferred<SpokenDecision>> {
                val streamed = StringBuilder()
                var cameraSignalled = false
                val early = CompletableDeferred<SpokenDecision>()
                // Early start: the turn begun at the question's tentative end is this decision (same recording up to the
                // end of speech, same new conversation); its tokens so far are replayed, then it streams on.
                val adopted = earlyTurn?.takeIf {
                    turn == 1 && photoQuestion == null && cont != true && (it.session != null) == (cont != null)
                }
                if (adopted != null) {
                    earlyTurn = null
                    adoptedEarlyTurn = adopted
                }
                val job = generationScope.async(generationContext) {
                    val onToken = { delta: String ->
                        streamed.append(delta)
                        val text = streamed.toString()
                        if (!early.isCompleted && SpokenDecisionParser.isComplete(text, withPhoto)) {
                            early.complete(SpokenDecisionParser.parse(text, withPhoto))
                            if (cont == null) brain.stopGeneration()
                    }
                    // An answer starts speaking as it is written (where the platform streams speech); one
                    // that waits for the coming photo is answered in the next turn instead.
                    val route = SpokenDecisionParser.routeOf(text)
                    if (route == SpokenRoute.CAMERA && !cameraSignalled) {
                        cameraSignalled = true
                        events.emit("camera_route", "")
                        actions.photoLikely("camera_route")
                    }
                    if (comingPhoto == null && (route == SpokenRoute.ANSWER || (withPhoto && route == SpokenRoute.CAMERA))) {
                        val speakable = SpokenDecisionParser.speakablePrefix(text)
                        if (speakable.length > streamedChars) {
                            if (stream == null) stream = speech.answerStream()
                            stream?.append(speakable.substring(streamedChars))
                            streamedChars = speakable.length
                        }
                    }
                    }
                    if (adopted != null) {
                        PlatformLogger.i(TAG, "EARLY_START turn adopted ${clock() - adopted.startedAt} ms after it started")
                        events.emit("early_start", "adopted ms=${clock() - adopted.startedAt}")
                        for (delta in adopted.tokens) onToken(delta)
                        adopted.job.await()
                    } else {
                        brain.decide(
                            audioPath = audioPath,
                            images = listOfNotNull(questionPhoto),
                            routeOnly = comingPhoto != null,
                            session = cont?.let {
                                SpokenSessionTurn(SpokenConversation.SESSION_KEY, it, note = if (it) SpokenConversation.takeNote() else null)
                            },
                            onToken = onToken,
                        )
                    }
                }
                return job to early
            }
            suspend fun awaitDecision(job: Deferred<String>, early: CompletableDeferred<SpokenDecision>): SpokenDecision =
                select {
                    early.onAwait { it }
                    job.onAwait { reply ->
                        if (early.isCompleted) {
                            early.await()
                        } else {
                            // A failed model call must not be read out as an answer.
                            if (reply.startsWith(MODEL_ERROR_PREFIX)) throw IllegalStateException(reply)
                            SpokenDecisionParser.parse(reply, withPhoto)
                        }
                    }
                }
            var (replyJob, early) = startDecision(continueSession)
            val decision = try {
                awaitDecision(replyJob, early)
            } catch (gone: SpokenSessionUnavailableException) {
                // Another request used the engine, or the conversation is full: start a new one.
                PlatformLogger.i(TAG, "Spoken conversation not continued: ${gone.message}")
                continued = false
                SpokenConversation.pendingNote = null
                startDecision(false).also { replyJob = it.first; early = it.second }.let { awaitDecision(it.first, it.second) }
            }
            // The full reply (answers stream to the end; other routes finish in the background).
            suspend fun fullReply(): String = runCatching { replyJob.await() }.getOrDefault("")
            val decisionMs = clock() - started
            PlatformLogger.i(
                TAG,
                "Spoken decision route=${decision.route} tagged=${decision.tagged} provider=${brain.name} " +
                    "turn=$turn continued=$continued photo=$withPhoto askedCamera=${decision.askedCamera} ms=$decisionMs",
            )
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.QUESTION, "smart route decided",
                mapOf(
                    "route" to decision.route.toString(), "tagged" to decision.tagged.toString(), "provider" to brain.name,
                    "turn" to turn.toString(), "continued" to continued.toString(), "ms" to decisionMs.toString(),
                    "photo" to withPhoto.toString(), "askedCamera" to decision.askedCamera.toString(),
                ),
            )
            events.emit(
                "spoken_decision",
                "route=${decision.route} tagged=${decision.tagged} ms=$decisionMs photo=$withPhoto " +
                    "askedCamera=${decision.askedCamera} payload=${decision.payload.take(120)}",
            )

            fun checkedAnswer(answer: String): String {
                // Same as the decision turn: a model failure is reported, never read out.
                if (answer.startsWith(MODEL_ERROR_PREFIX)) throw IllegalStateException(answer)
                return answer
            }
            // The answer that has been speaking since its first words (finished after the turn's events).
            var streamedAnswer: SpokenAnswerStream? = null
            // A later call's answer speaks as it is written, like the decision's answer: the stream opens on its first
            // speakable text (never a tag, and nothing while it could still be only a tag) and becomes the turn's
            // spoken answer when the call's reply is used. A reply that is not used (a bare tag, a failure) stops it.
            suspend fun streaming(afterCue: Boolean, call: suspend (onToken: (String) -> Unit) -> String?): String? {
                val text = StringBuilder()
                var opened: SpokenAnswerStream? = null
                var chars = 0
                fun speak(complete: Boolean) {
                    val all = text.toString()
                    // An error message is never spoken, not even its first words.
                    val start = all.trimStart()
                    if (start.startsWith(MODEL_ERROR_PREFIX) || (!complete && MODEL_ERROR_PREFIX.startsWith(start))) return
                    val speakable = SpokenDecisionParser.speakablePrefix(all, complete)
                    if (speakable.length <= chars) return
                    if (opened == null) opened = speech.answerStream(afterCue)?.also(laterStreams::add)
                    val open = opened ?: return
                    open.append(speakable.substring(chars))
                    chars = speakable.length
                }
                val answer = try {
                    call { delta ->
                        text.append(delta)
                        speak(complete = false)
                    }
                } catch (failure: Throwable) {
                    opened?.let { laterStreams.remove(it); it.cancel() }
                    throw failure
                }
                if (answer == null) {
                    opened?.let { laterStreams.remove(it); it.cancel() }
                    return null
                }
                if (opened != null) {
                    speak(complete = true)
                    streamedAnswer = opened
                }
                return answer
            }
            // Self-contained answer: the recording again, with the photo or web text.
            suspend fun answerRecording(images: List<String>, extra: String? = null, afterCue: Boolean = false): String =
                streaming(afterCue) { onToken -> checkedAnswer(brain.answerRecording(audioPath, images, extra, onToken)) }!!
            // Answer in the open conversation, which already holds the recording; null when it is gone or
            // the model asks for the camera again.
            suspend fun answerInSession(
                text: String,
                images: List<String> = emptyList(),
                note: String? = null,
                afterCue: Boolean = false,
            ): String? {
                if (continueSession == null) return null
                fullReply()
                return streaming(afterCue) { onToken ->
                    val answer = try {
                        checkedAnswer(brain.answerInSession(text, images, note, onToken))
                    } catch (gone: SpokenSessionUnavailableException) {
                        PlatformLogger.i(TAG, "Spoken answer outside the conversation: ${gone.message}")
                        return@streaming null
                    }
                    // Every reply starts with a route tag, so the answer may come as "[camera] Those are yellow
                    // socks."; only a bare tag (asking for the camera again) is unusable.
                    SpokenDecisionParser.clean(answer).takeIf { it.isNotBlank() }
                        ?: null.also { PlatformLogger.i(TAG, "Answer in the conversation not usable: chars=${answer.length}") }
                }
            }

            // A photo question answered from its photo without a decision (bare [camera], or [phone] with no phone
            // agent): in the conversation, which holds the photo, or the recording again with it.
            suspend fun answerAboutPhoto(instruction: String): String =
                answerInSession(instruction) ?: answerRecording(listOfNotNull(questionPhoto))

            // Recording first, [answer] or [camera]: answered with the button's photo once it is in (not deleted here).
            suspend fun answerWithComingPhoto(coming: Deferred<String?>): String {
                val photo = withTimeoutOrNull(settings.photoTimeoutMs) { coming.await() }
                if (photo == null) PlatformLogger.w(TAG, "Photo question: the photo never came; answering without it")
                answeredWithPhoto = photo != null
                return photo?.let { answerInSession("", listOf(it), note = PHOTO_NOTE) }
                    ?: answerRecording(listOfNotNull(photo)).also { SpokenConversation.pendingNote = "You told them: $it" }
            }

            var webFailed = false
            val spokenReply: String? = when (decision.route) {
                SpokenRoute.ANSWER -> if (comingPhoto != null) answerWithComingPhoto(comingPhoto) else {
                    val answer = decision.payload.ifBlank { SpokenDecisionParser.clean(fullReply()) }
                    val open = stream
                    if (open != null) {
                        val all = SpokenDecisionParser.speakablePrefix(fullReply(), complete = true)
                        if (all.length > streamedChars) open.append(all.substring(streamedChars))
                        streamedAnswer = open
                        answer
                    } else if (answer.isBlank() && decision.askedCamera) {
                        answerAboutPhoto(PHOTO_ANSWER_NOTE)
                    } else {
                        answer
                    }
                }
                SpokenRoute.CAMERA -> if (comingPhoto != null) answerWithComingPhoto(comingPhoto) else {
                    UsageAnalytics.recorder?.questionTakesPhoto()
                    speech.queueCue(SpokenCue.LOOKING)
                    photoPath = withTimeoutOrNull(settings.photoTimeoutMs) {
                        // The photo asked for at the end of speech; a new one only when that one failed.
                        prefetched?.await().also { prefetchUsed = prefetched != null }?.also { events.emit("photo_prefetch", "used") }
                            ?: actions.takePhoto()
                    }
                    if (photoPath == null) PlatformLogger.w(TAG, "Spoken decision: no photo from the glasses; answering without it")
                    answeredWithPhoto = photoPath != null
                    photoPath?.let { answerInSession("", listOf(it), note = PHOTO_NOTE, afterCue = true) }
                        ?: answerRecording(listOfNotNull(photoPath), afterCue = true).also { SpokenConversation.pendingNote = "You told them: $it" }
                }
                SpokenRoute.SEARCH -> {
                    speech.queueCue(SpokenCue.CHECKING_WEB)
                    val engine = actions.webSearchEngine
                    val web = decision.payload.takeIf { it.isNotBlank() }?.let { query -> actions.searchWeb(query) }
                    events.emit(
                        "web_search",
                        "engine=$engine assist=${web?.answer != null} infoBox=${web?.infoBox != null} " +
                            "snippets=${web?.snippets?.size ?: 0} failure=${web?.failure} blocked=${web?.blocked} ms=${web?.elapsedMs}",
                    )
                    val englishSpeaker = speech.englishSpeaker()
                    suspend fun answerFrom(webText: String): String =
                        answerInSession(webText, afterCue = true) ?: answerRecording(listOfNotNull(questionPhoto), webText, afterCue = true).also {
                            SpokenConversation.pendingNote = "You told them: $it"
                        }
                    when (val plan = WebAnswerPolicy.plan(web, englishSpeaker)) {
                        is WebAnswerPlan.FromModel -> answerFrom(speech.webResultsInstruction(plan.answer, plan.snippets, plan.infoBox))
                        is WebAnswerPlan.ReadOut -> plan.answer.also { SpokenConversation.pendingNote = "You answered from a web search: $it" }
                        is WebAnswerPlan.Fixed -> {
                            webFailed = true
                            (if (plan.nothingFound) speech.webSearchEmpty() else speech.webSearchFailed(plan.offline))
                                .also { SpokenConversation.pendingNote = "You told them: $it" }
                        }
                    }
                }
                SpokenRoute.PHONE -> if (photoQuestion != null && !actions.phoneTaskAvailable()) {
                    PlatformLogger.i(TAG, "Photo question asked for a phone task, but the phone agent is not set up: answering")
                    answerAboutPhoto(NO_PHONE_NOTE)
                } else {
                    actions.startPhoneTask(decision.payload)
                    null
                }
                SpokenRoute.LIVE -> {
                    // Live starts at once; the photo (possibly still transferring) opens it if it comes in time.
                    actions.startLive(LIVE_PROMPT, photoQuestion?.let { LivePhoto(it.photo, PHOTO_LIVE_PROMPT, settings.livePhotoWaitMs) })
                    null
                }
                SpokenRoute.IGNORE -> null
                SpokenRoute.WALK, SpokenRoute.CAPTIONS, SpokenRoute.TRANSLATE, SpokenRoute.NOTES, SpokenRoute.REMIND -> {
                    val command = PluginCommand.of(decision.route, decision.payload)
                    events.emit("plugin_command", "route=${decision.route.tag} command=$command")
                    actions.runPluginCommand(decision.route, command)?.also { SpokenConversation.pendingNote = "You told them: $it" }
                }
            }
            countQuestion(decision.route, noPhoto = !answeredWithPhoto && (photoQuestion != null || decision.route == SpokenRoute.CAMERA), webFailed)
            // The next turn uses the conversation only after this reply has finished.
            fullReply()
            val sessionTokens = if (continueSession != null) brain.sessionTokens() else null
            events.emit("spoken_turn", "n=$turn continued=$continued sessionTokens=$sessionTokens route=${decision.route}")
            events.emit(
                "reply",
                "provider=${brain.name} images=${if (answeredWithPhoto) 1 else 0} audio=true " +
                    "text=${spokenReply?.let(SpokenDecisionParser::clean) ?: "[${decision.route.tag}]"}",
            )
            val streamed = streamedAnswer
            if (streamed != null) {
                // Queue the rest of the streamed answer and wait until it was spoken.
                withTimeoutOrNull(settings.answerSpeechTimeoutMs) { streamed.finish(SpokenDecisionParser.clean(spokenReply.orEmpty())) }
            } else if (!spokenReply.isNullOrBlank()) {
                // The app's own sentences are not model text: "Captions: on." is no stray tag.
                val sentence = if (decision.route.isPlugin) spokenReply else SpokenDecisionParser.clean(spokenReply)
                withTimeoutOrNull(settings.answerSpeechTimeoutMs) { speech.speakAnswer(sentence) }
            }
            return decision.route
        } catch (failure: Throwable) {
            stream?.cancel()
            laterStreams.forEach { it.cancel() }
            throw failure
        } finally {
            photoPath?.let(actions::deletePhoto)
            // An unused photo from the end of speech is deleted once it is in (its transfer is not interrupted).
            if (prefetched != null && !prefetchUsed) {
                prefetched.invokeOnCompletion { failure ->
                    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                    if (failure == null) prefetched.getCompleted()?.let(actions::deletePhoto)
                }
                events.emit("photo_prefetch", "unused")
            }
        }
    }

    /** The anonymous result of the question (UsageRecorder): only its route, never what was asked or answered. */
    private fun countQuestion(route: SpokenRoute, noPhoto: Boolean, webFailed: Boolean) {
        val usage = UsageAnalytics.recorder ?: return
        when {
            route == SpokenRoute.IGNORE -> usage.questionStopped("ignored")
            noPhoto && route in PHOTO_ANSWERS -> usage.questionFailed("no_photo")
            webFailed -> usage.questionFailed("web_search")
            else -> usage.questionAnswered(route.tag)
        }
    }

    companion object {
        private const val TAG = "AIHijack"
        private val PHOTO_ANSWERS = setOf(SpokenRoute.ANSWER, SpokenRoute.CAMERA)

        /** Replies starting with this are model failures (Android's local provider). */
        const val MODEL_ERROR_PREFIX = "Local Models error"
        /** [SpokenQuestionTexts.notHeard] in English ([SpokenQuestionSpeech.sayNotHeard] speaks it in the app language). */
        const val NOT_HEARD = "I couldn't hear a voice question. Please try again."

        /** Text before the photo turn in the open conversation (the question is the earlier recording). */
        const val PHOTO_NOTE = "Here is the photo from the glasses camera. Answer their question now, starting with [answer]."
        const val LIVE_PROMPT = "The user asked to start a live SpokenConversation. Greet them briefly and listen."

        /** Live opened from a photo question: the photo is its first frame. */
        const val PHOTO_LIVE_PROMPT =
            "The user asked to start a live conversation about what they are looking at (the photo). Greet them briefly, " +
                "say in one short sentence what you see, and listen."

        /** A photo question whose reply asked for the camera: the conversation already holds the photo. */
        const val PHOTO_ANSWER_NOTE = "You already have the photo from the glasses camera above. Answer their question about it now, starting with [answer]."

        /** A photo question that asked for a phone task while the phone agent is not set up. */
        const val NO_PHONE_NOTE =
            "You cannot do things on their phone right now (phone control is not set up). Tell them so in one short " +
                "sentence, then help with what you can, starting with [answer]."
    }
}
