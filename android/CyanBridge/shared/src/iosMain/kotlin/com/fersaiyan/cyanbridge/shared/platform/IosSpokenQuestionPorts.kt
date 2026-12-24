package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ai.RelayClient
import com.fersaiyan.cyanbridge.shared.ai.RelayErrorClassifier
import com.fersaiyan.cyanbridge.shared.ai.RelayMedia
import com.fersaiyan.cyanbridge.shared.ai.RelayStreamException
import com.fersaiyan.cyanbridge.shared.ai.RelayTurn
import com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks
import com.fersaiyan.cyanbridge.shared.assistant.AssistantSpeechStream
import com.fersaiyan.cyanbridge.shared.assistant.AssistantSystemPrompt
import com.fersaiyan.cyanbridge.shared.assistant.CapturedQuestion
import com.fersaiyan.cyanbridge.shared.assistant.EarlyStartListener
import com.fersaiyan.cyanbridge.shared.assistant.LivePhoto
import com.fersaiyan.cyanbridge.shared.assistant.LocalAnswer
import com.fersaiyan.cyanbridge.shared.assistant.SpokenAnswerStream
import com.fersaiyan.cyanbridge.shared.assistant.SpokenCue
import com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionInstructions
import com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionParser
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionActions
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionBrain
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionFlow
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionMicrophone
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionSpeech
import com.fersaiyan.cyanbridge.shared.assistant.SpokenSessionTurn
import com.fersaiyan.cyanbridge.shared.assistant.SpokenSessionUnavailableException
import com.fersaiyan.cyanbridge.shared.assistant.WebSearchOutcome
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanQuestionTiming
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = ASSISTANT_TAG

/** A route and its one-line payload; the on-device decision stops there (Android: ROUTE_ONLY_MAX_TOKENS). */
private const val ROUTE_ONLY_MAX_TOKENS = 32

/** A Pro spoken request that has not answered by then fails the question (the relay's own read timeout is 120 s). */
internal const val PRO_SPOKEN_TIMEOUT_MS = 45_000L

/** The system turns of an iOS spoken question (Android: AssistantProviderQueries.systemPromptFor). */
internal class IosSpokenPrompts(
    private val languageTag: () -> String,
    private val languageLabel: (String) -> String,
    private val currentContext: () -> String,
    /** The native plugins whose voice tag is offered now and those running (Android PluginVoiceCommands). */
    private val plugins: IosSpokenPlugins? = null,
    /**
     * The user's memory in the system turn (Android spokenMemory). The default is the on-device model's, which "Keep AI
     * ready" primes with the same text; a question that leaves the iPhone passes what the privacy switch allows.
     */
    private val memory: () -> String = { IosLocalAgentMemory.spokenCore(onDevice = true) },
) {
    /** The routes without `[phone]` (iOS cannot control the phone), plus the offered plugins' tags. */
    private fun decisionRoutes(): String =
        com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceRoutes.decisionRoutes(
            SpokenDecisionInstructions.ROUTES_NO_PHONE,
            plugins?.offered().orEmpty(),
        )

    private fun build(routes: String?, extra: String?, clockInSystem: Boolean): String {
        val tag = languageTag()
        val label = languageLabel(tag)
        return AssistantSystemPrompt.build(
            memoryContext = "",
            spokenQuestion = true,
            responseLanguageInstruction = { SpokenDecisionInstructions.responseLanguageInstruction(label, tag) },
            spokenQuestionInstruction = { SpokenDecisionInstructions.spokenQuestionInstruction(label) },
            decisionRoutes = routes,
            extraInstruction = extra,
            spokenMemory = memory,
            currentContext = { if (clockInSystem) currentContext() else "" },
        ).trimEnd()
    }

    /**
     * The Pro decision turn's `system_context`: the routes without `[phone]` (iOS cannot control the phone) and the
     * `[heard]` line, no clock, so the text stays stable; the time goes in `turn_note`.
     */
    fun relayDecision(): String = build(decisionRoutes(), SpokenDecisionInstructions.HEARD_INSTRUCTION, clockInSystem = false)

    /** A Pro answer turn (the recording again, with the photo or the web note): no routes, the clock at the end. */
    fun relayAnswer(extra: String?): String = build(null, extra, clockInSystem = true)

    /** The on-device decision system turn; the clock goes in the user turn (Android: timeInUserTurn). */
    fun localDecision(): String = build(decisionRoutes(), null, clockInSystem = false)

    fun localAnswer(extra: String?): String = build(null, extra, clockInSystem = false)

    /** For the log: the plugin voice tags the decision offers and those running ("none" without plugins). */
    fun pluginTags(): String = plugins?.let { hooks ->
        "offered=${hooks.offered().joinToString(",") { it.name }.ifEmpty { "-" }} running=${hooks.running().joinToString(",") { it.name }.ifEmpty { "-" }}"
    } ?: "none"

    /** The clock line of the user turn, then "Running now: …" while an offered plugin runs (Android: timeInUserTurn). */
    fun clock(): String = listOfNotNull(
        currentContext(),
        plugins?.let { com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceRoutes.runningInstruction(it.running()) },
    ).joinToString("\n")
}

/**
 * A spoken conversation kept by the app (Android: RelayConversation): the relay keeps none, so a question within
 * [com.fersaiyan.cyanbridge.shared.assistant.SpokenConversation.CONTINUE_WITHIN_MS] resends the earlier turns as
 * `history` and the conversation's photo. The user turn is the reply's `[heard]` line. The on-device model keeps no
 * conversation either on iOS: its follow-ups get the same turns as text, the user turn being an on-device transcript
 * of the recording made while the question is answered ([recordHeardLater]).
 */
internal class IosRelayConversation(private val deleteFile: (String) -> Unit) {
    private val turns = mutableListOf<RelayTurn>()

    /** User turns (by index in [turns]) whose words are still being transcribed. */
    private val pendingHeard = mutableMapOf<Int, Deferred<String?>>()

    /** The photo of the conversation (one a `[camera]` reply took), resent with follow-ups. */
    var photo: String? = null
        private set

    private var photoOwned = false

    fun start(photo: String?) {
        endPhoto()
        turns.clear()
        pendingHeard.values.forEach { it.cancel() }
        pendingHeard.clear()
        this.photo = photo
    }

    /** The turns before the question being answered (its own pair, when recorded, is the last two). */
    fun history(excludingCurrent: Boolean = false): List<RelayTurn> =
        if (excludingCurrent && turns.size >= 2) turns.dropLast(2) else turns.toList()

    /**
     * [history] once the user turns still being transcribed are in, waiting at most [waitMs] for them in all (a
     * transcript not ready by then stays "(a spoken question)").
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun resolvedHistory(excludingCurrent: Boolean = false, waitMs: Long = HEARD_WAIT_MS): List<RelayTurn> {
        if (pendingHeard.isNotEmpty()) {
            withTimeoutOrNull(waitMs) { pendingHeard.values.toList().forEach { it.join() } }
            pendingHeard.entries.toList().forEach { (index, heard) ->
                if (!heard.isCompleted) return@forEach
                pendingHeard.remove(index)
                val text = if (heard.isCancelled) null else heard.getCompleted()
                if (!text.isNullOrBlank() && index < turns.size) turns[index] = RelayTurn(fromUser = true, text = text)
            }
        }
        return history(excludingCurrent)
    }

    fun record(heard: String?, reply: String) {
        turns += RelayTurn(fromUser = true, text = heard?.takeIf { it.isNotBlank() } ?: UNHEARD)
        turns += RelayTurn(fromUser = false, text = reply)
    }

    /** [record] with the user's words still being transcribed (the on-device model hears audio, writes no `[heard]`). */
    fun recordHeardLater(heard: Deferred<String?>, reply: String) {
        pendingHeard[turns.size] = heard
        turns += RelayTurn(fromUser = true, text = UNHEARD)
        turns += RelayTurn(fromUser = false, text = reply)
    }

    /** The current question was answered in another request ([camera], web note): that answer is what was said. */
    fun replaceLastAnswer(answer: String) {
        if (turns.lastOrNull()?.fromUser == false) turns[turns.lastIndex] = RelayTurn(fromUser = false, text = answer)
    }

    /** A photo a `[camera]` reply took: kept for follow-ups instead of being deleted with the turn. */
    fun adoptPhoto(path: String) {
        if (photo == path) return
        endPhoto()
        photo = path
        photoOwned = true
    }

    fun keeps(path: String): Boolean = photoOwned && photo == path

    /** A photo question's photo is this conversation's: it is kept for follow-ups; false when it is not its photo. */
    fun own(path: String): Boolean {
        if (photo != path) return false
        photoOwned = true
        return true
    }

    private fun endPhoto() {
        if (photoOwned) photo?.let(deleteFile)
        photo = null
        photoOwned = false
    }

    private companion object {
        const val UNHEARD = "(a spoken question)"

        /** A follow-up waits at most this long for the earlier questions' transcripts. */
        const val HEARD_WAIT_MS = 1_500L
    }
}

/**
 * Passes a streamed Pro decision reply on to [emit] without its [heard] line (Android 2.6.0
 * RelayConversation.SpokenStream): everything from a line starting with `[heard` is held back, and so is a last line
 * that could still become one.
 */
internal class RelaySpokenStream(private val emit: (String) -> Unit) {
    private val all = StringBuilder()
    private var sent = 0
    private var stopped = false

    fun append(delta: String) {
        if (stopped) return
        all.append(delta)
        val text = all.toString()
        val heard = HEARD_START.find(text)
        val limit = if (heard != null) {
            stopped = true
            // The line break before it goes on: it ends the decision's route line ("[search] query"), so the flow can
            // act on the route before the [heard] line has been written.
            heard.range.first + heard.groupValues[1].length
        } else {
            val lineStart = text.lastIndexOf('\n') + 1
            val tail = text.substring(lineStart).trimStart().lowercase().replace(WHITESPACE, "")
            // The newline before it is held too: a [heard] line leaves nothing behind.
            if (tail.isNotEmpty() && HEARD_TAG.startsWith(tail)) (lineStart - 1).coerceAtLeast(0) else text.length
        }
        if (limit > sent) {
            emit(text.substring(sent, limit))
            sent = limit
        }
    }

    private companion object {
        const val HEARD_TAG = "[heard"
        val HEARD_START = Regex("""(^|\n)[ \t]*\[\s*heard""", RegexOption.IGNORE_CASE)
        val WHITESPACE = Regex("\\s+")
    }
}

/** The glasses microphone for the flow: [record] (IosVoiceQuestion.record), then [afterRecording]. */
internal class IosSpokenMicrophone(
    private val record: suspend (onsetTimeoutMs: Long, followUp: Boolean, earlyStart: EarlyStartListener?) -> QuestionRecording,
    private val afterRecording: suspend (QuestionRecording) -> Unit,
    private val deleteFile: (String) -> Unit,
    /** Recording is starting (Android 2.6.0 QuestionMicrophone.onCaptureStarted: the Pro relay prepares meanwhile). */
    private val onCaptureStarted: () -> Unit = {},
    /**
     * Before a follow-up's microphone: the answer's last words still play on the glasses (A2DP) after the synthesizer
     * reported its end, and the follow-up's HFP route would cut them (Android's offerFollowUp waits 500 ms too).
     */
    private val followUpTailMs: Long = 0L,
) : SpokenQuestionMicrophone {
    override suspend fun recordQuestion(onsetTimeoutMs: Long, followUp: Boolean): CapturedQuestion =
        recordQuestion(onsetTimeoutMs, followUp, earlyStart = null)

    /** Android QuestionMicrophone: tentative ends of the question go to [earlyStart] while it records. */
    override suspend fun recordQuestion(onsetTimeoutMs: Long, followUp: Boolean, earlyStart: EarlyStartListener?): CapturedQuestion {
        if (followUp && followUpTailMs > 0) delay(followUpTailMs)
        onCaptureStarted()
        val recording = record(onsetTimeoutMs, followUp, earlyStart)
        try {
            afterRecording(recording)
        } catch (failure: Throwable) {
            // The flow never saw this recording, so it would not delete it.
            recording.path?.let(deleteFile)
            throw failure
        }
        return CapturedQuestion(text = null, heardSpeech = recording.heardSpeech, audioPath = recording.path, error = recording.error)
    }

    override fun deleteRecording(audioPath: String) = deleteFile(audioPath)
}

/**
 * Pro: the recording goes to the relay's questions model (Android: AndroidSpokenQuestionPorts.decideOnRelay). The
 * decision turn sends the route instructions in `system_context` (no clock), the time (and a photo note) in
 * `turn_note`, earlier turns in `history`, `spoken_question=true`; the reply's last line `[heard] …` is taken off and
 * kept as the user turn. The relay keeps no conversation, so answers in it fall back to the recording again.
 */
internal class IosProSpokenBrain(
    private val relay: RelayClient,
    private val model: String,
    private val prompts: IosSpokenPrompts,
    private val conversation: IosRelayConversation,
    private val texts: IosSpokenTexts,
    private val turn: IosSpokenTurn,
    private val readFile: (String) -> ByteArray?,
    private val fileExists: (String) -> Boolean,
    private val timeoutMs: Long = PRO_SPOKEN_TIMEOUT_MS,
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
    /**
     * The SMART pre-checks on the model's `[heard]` line (photo keywords, voice commands, local answers): a replacement
     * for the decision reply, or null to keep it (IosSpokenQuestions.heardOverride).
     */
    private val heardOverride: suspend (heard: String?, reply: String) -> String? = { _, _ -> null },
) : SpokenQuestionBrain {
    override val name: String = AgentProviderType.PRO_SUBSCRIPTION.name

    // The app keeps the conversation (history + photo), as on Android.
    override val keepsConversation: Boolean = true

    private sealed interface Outcome {
        class Reply(val text: String) : Outcome

        /** A relay failure the user should hear about (quota, subscription), not a model reply. */
        class Fixed(val sentence: String) : Outcome
    }

    override suspend fun decide(
        audioPath: String,
        images: List<String>,
        session: SpokenSessionTurn?,
        routeOnly: Boolean,
        onToken: (String) -> Unit,
    ): String {
        val heardLocal = CompletableDeferred<LocalAnswer?>().also { turn.heardLocal = it }
        try {
            return decideReply(audioPath, images, session, onToken)
        } finally {
            heardLocal.complete(null) // No local answer for this turn (kept when [heardOverride] found one).
        }
    }

    private suspend fun decideReply(
        audioPath: String,
        images: List<String>,
        session: SpokenSessionTurn?,
        onToken: (String) -> Unit,
    ): String {
        val followUp = session?.continueConversation == true
        if (!followUp) conversation.start(images.firstOrNull())
        val resent = conversation.photo?.takeIf { followUp && images.isEmpty() && fileExists(it) }
        val history = conversation.history().let { turns ->
            // A note the flow carries into the next turn ("You told them: …") is what was said last.
            session?.note?.takeIf { followUp && it.isNotBlank() }?.let { turns + RelayTurn(fromUser = false, text = it) } ?: turns
        }
        val photoNote = when {
            images.isNotEmpty() -> SpokenDecisionInstructions.PHOTO_QUESTION_NOTE
            resent != null -> SpokenDecisionInstructions.PHOTO_RESENT_NOTE
            else -> null
        }
        val turnNote = listOfNotNull(prompts.clock(), photoNote).joinToString("\n")
        // Android 2.6.0: the reply streams to [onToken] without its [heard] line, so the answer starts speaking with
        // its first sentence (a relay that does not stream sends it in one piece at the end).
        val forwarded = StringBuilder()
        val spoken = RelaySpokenStream { delta ->
            forwarded.append(delta)
            onToken(delta)
        }
        PlatformLogger.i(TAG, "Pro decision plugin tags: ${prompts.pluginTags()}")
        val outcome = ask("decision", audioPath, images.firstOrNull() ?: resent, prompts.relayDecision(), turnNote, history, spoken::append)
        return when (outcome) {
            is Outcome.Fixed -> "[answer] ${outcome.sentence}"
            is Outcome.Reply -> {
                val (modelReply, heard) = SpokenDecisionInstructions.splitHeard(outcome.text)
                turn.heard = heard
                PlatformLogger.i(TAG, "Pro heard: ${heard ?: "(no [heard] line)"}")
                val override = heardOverride(heard, modelReply)
                // The flow acts on the route as soon as the streamed tag is complete, and an answer is already speaking:
                // a SMART replacement found on the last ([heard]) line can then only keep its side effects.
                val routeOut = SpokenDecisionParser.routeOf(forwarded.toString()) != null
                val answer = when {
                    override == null -> modelReply
                    !routeOut -> override
                    else -> modelReply.also {
                        PlatformLogger.i(TAG, "SMART replacement after the streamed route: keeping the model's reply")
                    }
                }
                conversation.record(heard, answer)
                answer
            }
        }
    }

    override fun stopGeneration() = Unit

    override suspend fun answerRecording(
        audioPath: String,
        images: List<String>,
        extraInstruction: String?,
        onToken: (String) -> Unit,
    ): String {
        val photo = images.firstOrNull()
        val history = conversation.history(excludingCurrent = true)
        // A voice command or photo keyword said what to ask about the photo.
        val extra = listOfNotNull(extraInstruction, turn.shortcutInstruction).joinToString("\n").ifBlank { null }
        // The reply streams like the decision's (a relay reply without any [heard] line).
        val spoken = RelaySpokenStream(onToken)
        return when (val outcome = ask("answer", audioPath, photo, prompts.relayAnswer(extra), turnNote = null, history = history, onDelta = spoken::append)) {
            is Outcome.Fixed -> outcome.sentence
            is Outcome.Reply -> outcome.text.also { answer ->
                conversation.replaceLastAnswer(answer)
                // A [camera] reply's photo is what follow-ups are about.
                photo?.let { if (it != conversation.photo) conversation.adoptPhoto(it) }
            }
        }
    }

    override suspend fun answerInSession(text: String, images: List<String>, note: String?, onToken: (String) -> Unit): String =
        throw SpokenSessionUnavailableException("The relay keeps no conversation")

    override fun sessionTokens(): Int? = null

    private suspend fun ask(
        kind: String,
        audioPath: String,
        photo: String?,
        systemContext: String,
        turnNote: String?,
        history: List<RelayTurn>,
        onDelta: ((String) -> Unit)? = null,
    ): Outcome {
        val started = clock()
        var firstDelta = true
        val deltas: (String) -> Unit = { delta ->
            if (firstDelta) {
                firstDelta = false
                IosQuestionLatency.mark(QuestionLatencyStage.FIRST_TOKEN)
                PlatformLogger.i(TAG, "Pro $kind first streamed text after ${clock() - started} ms")
            }
            onDelta?.invoke(delta)
        }
        val audio = RelayMedia(fileName(audioPath)) {
            val bytes = readFile(audioPath) ?: error("Audio file not found: $audioPath")
            require(bytes.size > 44) { "Audio file is empty or corrupted (${bytes.size} bytes)" }
            bytes
        }
        PlatformLogger.i(
            TAG,
            "Pro $kind request: model=$model photo=${photo != null} history=${history.size} turns " +
                "turnNote=${turnNote?.length ?: 0} chars systemContext=${systemContext.length} chars timeout=${timeoutMs / 1000} s",
        )
        val result = withTimeoutOrNull(timeoutMs) {
            if (photo != null) {
                relay.imageQuery(
                    image = RelayMedia(fileName(photo)) { readFile(photo) ?: error("Photo file not found: $photo") },
                    modelOverride = model,
                    audio = audio,
                    spokenQuestion = true,
                    systemContext = systemContext,
                    turnNote = turnNote,
                    history = history,
                    onDelta = deltas,
                )
            } else {
                relay.audioQuery(
                    audio = audio,
                    modelOverride = model,
                    spokenQuestion = true,
                    systemContext = systemContext,
                    turnNote = turnNote,
                    history = history,
                    onDelta = deltas,
                )
            }
        } ?: Result.failure(IllegalStateException("no reply within ${timeoutMs / 1000} s"))
        // The relay client turns cancellation into a failed Result: a replaced question must not report it.
        currentCoroutineContext().ensureActive()
        // A relay that does not stream: the whole reply is the first token.
        if (firstDelta) IosQuestionLatency.mark(QuestionLatencyStage.FIRST_TOKEN)
        val elapsed = clock() - started
        result.onSuccess { reply ->
            PlatformLogger.i(TAG, "Pro $kind reply in $elapsed ms (${reply.length} chars): ${reply.take(160).replace('\n', ' ')}")
            return Outcome.Reply(reply.trim())
        }
        val error = result.exceptionOrNull()
        // Android AssistantProviderQueries.relayText: a stream that failed after text arrived keeps that text (it may
        // already have been spoken); the error is only logged then.
        val partial = (error as? RelayStreamException)?.partialText.orEmpty()
        if (partial.isNotBlank()) {
            PlatformLogger.w(TAG, "Pro $kind stream failed after ${partial.length} chars ($elapsed ms): ${error?.message}")
            return Outcome.Reply(partial.trim())
        }
        PlatformLogger.w(TAG, "Pro $kind failed after $elapsed ms: ${error?.message}")
        val classified = RelayErrorClassifier.classify(error?.message)
        return when (classified.kind) {
            RelayErrorClassifier.Kind.QUOTA_EXHAUSTED -> Outcome.Fixed(texts.quotaExhausted)
            // 2.6.1 free cloud: today's free questions are used up; the relay's sentence (else the app's, in the app
            // language) says so, and the download/trial offer appears (IosFreeCloud.onDailyLimit).
            RelayErrorClassifier.Kind.FREE_CLOUD_DAILY_LIMIT -> Outcome.Fixed(IosFreeCloud.onDailyLimit(classified.argument, texts))
            RelayErrorClassifier.Kind.SUBSCRIPTION_REQUIRED, RelayErrorClassifier.Kind.AUTHENTICATION_REQUIRED ->
                Outcome.Fixed(texts.subscriptionInactive)
            RelayErrorClassifier.Kind.GENERIC -> throw IllegalStateException("Pro relay $kind failed: ${error?.message}", error)
        }
    }

    private fun fileName(path: String): String = path.substringAfterLast('/')
}

/** The on-device model as the spoken flow uses it ([IosLocalModels.generateSpoken] in the app). */
internal interface IosSpokenLocalModel {
    val name: String

    fun hearsAudio(): Boolean

    suspend fun generate(
        systemPrompt: String,
        text: String,
        audioPath: String?,
        imagePath: String?,
        imageNote: String?,
        maxTokens: Int?,
        onToken: (String) -> Unit,
    ): String

    fun cancel()
}

/**
 * The on-device model hears the recording (Android: the local LiteRT-LM provider). iOS opens a fresh LiteRT-LM
 * conversation per request, so the app keeps the conversation as Android's engine session would ([conversation], as
 * for Pro): a follow-up, or a new question within SpokenConversation.CONTINUE_WITHIN_MS, gets the earlier questions
 * (on-device transcripts made while each was answered, [transcribeHeard]) and answers as text, and the conversation's
 * photo again. A `[camera]` answer hears the recording again with the photo. When the loaded model turns out to have
 * no audio input, the recording is transcribed on the iPhone and the same turn runs on the transcript.
 */
internal class IosLocalSpokenBrain(
    private val model: IosSpokenLocalModel,
    private val prompts: IosSpokenPrompts,
    private val transcribe: suspend (String) -> String?,
    private val conversation: IosRelayConversation = IosRelayConversation {},
    /** The question's words for the conversation, on the iPhone only (null: not available). */
    private val transcribeHeard: suspend (String) -> String? = { null },
    private val fileExists: (String) -> Boolean = { false },
    /** Runs [transcribeHeard] while the question is answered; null keeps no words (the turns say "a spoken question"). */
    private val scope: CoroutineScope? = null,
) : SpokenQuestionBrain {
    override val name: String = AgentProviderType.LOCAL_AGENT.name

    // Android: the engine session keeps the conversation between turns; here the app keeps it ([conversation]).
    override val keepsConversation: Boolean = true

    // Android AndroidSpokenQuestionPorts: the recording stays on the phone, so early start may begin the decision
    // before the voice check's verdict (nothing is spoken before it).
    override val prefillBeforeVerdict: Boolean = true

    private val transcripts = mutableMapOf<String, String>()

    override suspend fun decide(
        audioPath: String,
        images: List<String>,
        session: SpokenSessionTurn?,
        routeOnly: Boolean,
        onToken: (String) -> Unit,
    ): String {
        val followUp = session?.continueConversation == true
        if (!followUp) conversation.start(images.firstOrNull())
        val resent = conversation.photo?.takeIf { followUp && images.isEmpty() && fileExists(it) }
        val earlier = if (followUp) {
            conversation.resolvedHistory().let { turns ->
                // A note the flow carries into the next turn ("You told them: …") is what was said last.
                session?.note?.takeIf { it.isNotBlank() }?.let { turns + RelayTurn(fromUser = false, text = it) } ?: turns
            }
        } else {
            emptyList()
        }
        // The question's words for later turns: read now, before the flow deletes the recording.
        val heard = heardLater(audioPath)
        val reply = try {
            hear(
                kind = "decision",
                system = prompts.localDecision(),
                audioPath = audioPath,
                image = images.firstOrNull() ?: resent,
                imageNote = when {
                    images.isNotEmpty() -> SpokenDecisionInstructions.PHOTO_QUESTION_NOTE
                    resent != null -> SpokenDecisionInstructions.PHOTO_RESENT_NOTE
                    else -> null
                },
                maxTokens = ROUTE_ONLY_MAX_TOKENS.takeIf { routeOnly },
                history = earlier,
                onToken = onToken,
            )
        } catch (failure: Throwable) {
            heard.cancel()
            throw failure
        }
        conversation.recordHeardLater(heard, reply)
        return reply
    }

    override fun stopGeneration() = model.cancel()

    override suspend fun answerRecording(
        audioPath: String,
        images: List<String>,
        extraInstruction: String?,
        onToken: (String) -> Unit,
    ): String {
        val photo = images.firstOrNull()
        val answer = hear(
            kind = "answer",
            system = prompts.localAnswer(extraInstruction),
            audioPath = audioPath,
            image = photo,
            imageNote = null,
            maxTokens = null,
            history = conversation.resolvedHistory(excludingCurrent = true),
            onToken = onToken,
        )
        conversation.replaceLastAnswer(answer)
        // A [camera] reply's photo is what follow-ups are about.
        photo?.let { if (it != conversation.photo) conversation.adoptPhoto(it) }
        return answer
    }

    override suspend fun answerInSession(text: String, images: List<String>, note: String?, onToken: (String) -> Unit): String =
        throw SpokenSessionUnavailableException("On-device iOS models keep no engine session: the app resends the conversation")

    override fun sessionTokens(): Int? = null

    private fun heardLater(audioPath: String): Deferred<String?> {
        val runner = scope ?: return CompletableDeferred<String?>(null)
        return runner.async {
            try {
                transcribeHeard(audioPath)?.trim()?.takeIf { it.isNotEmpty() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                PlatformLogger.w(TAG, "On-device transcript for the conversation failed: ${failure.message}")
                null
            }
        }
    }

    private suspend fun hear(
        kind: String,
        system: String,
        audioPath: String,
        image: String?,
        imageNote: String?,
        maxTokens: Int?,
        history: List<RelayTurn> = emptyList(),
        onToken: (String) -> Unit,
    ): String {
        var first = true
        val tokens: (String) -> Unit = { piece ->
            if (first) {
                first = false
                IosQuestionLatency.mark(QuestionLatencyStage.FIRST_TOKEN)
            }
            onToken(piece)
        }
        val clock = listOfNotNull(conversationText(history), prompts.clock()).joinToString("\n")
        if (model.hearsAudio()) {
            try {
                return model.generate(system, clock, audioPath, image, imageNote, maxTokens, tokens).also {
                    PlatformLogger.i(TAG, "On-device ${model.name} $kind heard the recording (${it.length} chars, ${history.size} earlier turns)")
                }
            } catch (unavailable: IosLocalModels.AudioInputUnavailable) {
                PlatformLogger.w(TAG, "On-device $kind: ${unavailable.message}; answering from a transcript")
            }
        } else {
            PlatformLogger.w(TAG, "On-device ${model.name} has no audio input now; answering the $kind from a transcript")
        }
        val question = transcripts[audioPath] ?: transcribe(audioPath)?.also { transcripts[audioPath] = it }
            ?: throw IllegalStateException("${model.name} cannot hear audio and the recording could not be transcribed")
        PlatformLogger.i(TAG, "On-device $kind from the transcript: $question")
        return model.generate(system, "$clock\nTheir question, transcribed from their voice: $question", null, image, imageNote, maxTokens, tokens)
    }

    internal companion object {
        /** The earlier turns of the conversation for the user turn, oldest first; null when there are none. */
        fun conversationText(history: List<RelayTurn>): String? {
            if (history.isEmpty()) return null
            return "Earlier in this conversation (oldest first):\n" + history.joinToString("\n") { turn ->
                (if (turn.fromUser) "They asked: " else "You answered: ") + turn.text
            } + "\nNow answer their new question (the recording)."
        }
    }
}

/**
 * What the routes do on iOS: `[camera]` takes ONE AI photo from the glasses (the SMART photo hook,
 * IosHeyCyanGlasses.captureQuestionPhoto); `[search]` reads the web like Android ([IosWebSearch]; the phone's own
 * weather first; in the background the model answers from what it knows, [NO_WEB_INFO_BOX]); `[phone]` is not
 * available on iOS (a short apology); `[live]` goes to [startLive], set by the Live integration.
 */
internal class IosSpokenActions(
    private val questionPhoto: suspend () -> ByteArray?,
    private val savePhoto: (ByteArray) -> String?,
    private val deleteFile: (String) -> Unit,
    private val keepsPhoto: (String) -> Boolean,
    private val startLive: ((String, LivePhoto?) -> Boolean)?,
    private val say: (String) -> Unit,
    private val texts: IosSpokenTexts,
    private val turn: IosSpokenTurn,
    /** The phone's own weather answer for a `[search]` query about the weather here (null: not a weather query). */
    private val weather: (suspend (String) -> LocalAnswer?)? = null,
    /** Android 2.6.0 WebSearchAssist on this iPhone; null (or a null result): no web search here. */
    private val webSearch: (suspend (String) -> IosWebSearch.Result?)? = null,
    /** The native plugins' voice tags (`[captions] start`, `[remind] …`); null: no plugins. */
    private val plugins: IosSpokenPlugins? = null,
) : SpokenQuestionActions {
    override suspend fun runPluginCommand(
        route: com.fersaiyan.cyanbridge.shared.assistant.SpokenRoute,
        command: com.fersaiyan.cyanbridge.shared.assistant.PluginCommand?,
    ): String? = plugins?.run(route, command)

    override suspend fun takePhoto(): String? {
        val bytes = questionPhoto() ?: return null.also { PlatformLogger.w(TAG, "[camera]: no photo from the glasses") }
        turn.photo = bytes
        return savePhoto(bytes) ?: null.also { PlatformLogger.w(TAG, "[camera]: the photo (${bytes.size} bytes) could not be saved") }
    }

    override fun deletePhoto(path: String) {
        if (!keepsPhoto(path)) deleteFile(path)
    }

    override val webSearchEngine: String get() = IosWebSearchEngine.selected().toString()

    /** The phone's own answer as a search result, read out as is (already in the app language: fromGoogle). */
    private fun localOutcome(local: LocalAnswer, started: Long): WebSearchOutcome {
        turn.chatAnswer = local.chatText
        return WebSearchOutcome(
            engine = WEATHER_ENGINE,
            fromGoogle = true,
            answer = local.spoken,
            infoBox = null,
            snippets = emptyList(),
            failure = null,
            offline = false,
            blocked = null,
            elapsedMs = platformElapsedRealtimeMillis() - started,
        )
    }

    override suspend fun searchWeb(query: String): WebSearchOutcome {
        val started = platformElapsedRealtimeMillis()
        weather?.invoke(query)?.let { local ->
            PlatformLogger.i(TAG, "[search] \"$query\": answered with the phone's weather (MET Norway)")
            return localOutcome(local, started)
        }
        // The flow acts on a [search] route from its streamed tag, before the [heard] line: the phone's own answer for
        // what the user said (the weather here) comes with that line. 2026-12-11: "Qual a previsão do tempo?" became
        // "[search] weather forecast São Paulo" and was answered "I cannot check the weather" while the phone had it.
        withTimeoutOrNull(HEARD_LOCAL_WAIT_MS) { turn.heardLocal.await() }?.let { local ->
            PlatformLogger.i(TAG, "[search] \"$query\": answered with the phone's own answer for what was heard")
            return localOutcome(local, started)
        }
        // Android 2.6.0 WebSearchAssist: the engine's results page in an invisible browser on this iPhone. iOS pauses
        // web views in the background, so there (or without a window) the model answers from what it knows.
        if (webSearch != null) {
            val web = try {
                webSearch.invoke(query)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                PlatformLogger.w(TAG, "[search] web search failed: ${failure.message}")
                null
            }
            if (web != null && web.failure != IosWebSearch.Failure.WEBVIEW_UNAVAILABLE) {
                return WebSearchOutcome(
                    engine = web.engine.toString(),
                    fromGoogle = web.engine == IosWebSearchEngine.GOOGLE,
                    answer = web.answer,
                    infoBox = web.infoBox,
                    snippets = web.snippets,
                    failure = web.failure?.toString(),
                    offline = web.failure == IosWebSearch.Failure.NETWORK,
                    blocked = web.blocked,
                    elapsedMs = web.elapsedMs,
                )
            }
        }
        PlatformLogger.i(TAG, "[search] \"$query\": no web search here (background or no window); the model answers from what it knows")
        return WebSearchOutcome(
            engine = NO_WEB_ENGINE,
            fromGoogle = false,
            answer = null,
            infoBox = NO_WEB_INFO_BOX,
            snippets = emptyList(),
            failure = null,
            offline = false,
            blocked = null,
            elapsedMs = 0L,
        )
    }

    override fun startPhoneTask(goal: String) {
        PlatformLogger.i(TAG, "[phone] \"$goal\": phone tasks are not available on iOS")
        say(texts.phoneUnavailable)
    }

    override fun phoneTaskAvailable(): Boolean = false

    override fun startLive(prompt: String, photo: LivePhoto?) {
        val starter = startLive
        val started = starter != null && try {
            starter(prompt, photo)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            PlatformLogger.w(TAG, "[live]: Live did not start: ${failure.message}")
            false
        }
        if (started) {
            turn.liveStarted = true
            PlatformLogger.i(TAG, "[live]: Live started")
        } else {
            PlatformLogger.i(TAG, "[live]: Live is not available (${if (starter == null) "no Live hook" else "the hook declined"})")
            say(texts.liveUnavailable)
        }
    }

    companion object {
        const val NO_WEB_ENGINE = "none (iOS)"
        const val WEATHER_ENGINE = "MET Norway (weather)"

        /** Marks a `[search]` that ran no search; the speech port turns it into the no-web instruction. */
        const val NO_WEB_INFO_BOX = "\u0000no-web-search"

        /** Longest wait for the decision's `[heard]` line before a `[search]` goes to the web (it follows the tag). */
        const val HEARD_LOCAL_WAIT_MS = 3_000L
    }
}

/** The synthesizer as the spoken ports use it ([IosSystemSpokenAudioOut] in the app). */
internal interface IosSpokenAudioOut {
    /** Stops what is playing and says [text]. */
    fun interruptAndSay(text: String)

    /** Says [text] after what is playing. */
    fun queue(text: String)

    /** An answer spoken chunk by chunk as it is written ([IosStreamingSpeech]). */
    fun stream(beforeFirstChunk: suspend () -> Unit): AssistantSpeechStream
}

internal object IosSystemSpokenAudioOut : IosSpokenAudioOut {
    override fun interruptAndSay(text: String) {
        IosChatPlatform.stopSpeaking()
        IosChatPlatform.enqueueSpeech(text)
    }

    override fun queue(text: String) = IosChatPlatform.enqueueSpeech(text)

    override fun stream(beforeFirstChunk: suspend () -> Unit): AssistantSpeechStream = IosStreamingSpeech(beforeFirstChunk)
}

/**
 * Speech of the iOS spoken flow: the app-language sentences ([IosSpokenTexts]) and answers through
 * [IosStreamingSpeech] (the glasses' beforeFirstChunk hook, A2DP), streamed while an on-device model writes them.
 */
internal class IosSpokenSpeech(
    private val out: IosSpokenAudioOut,
    private val texts: IosSpokenTexts,
    private val hooks: () -> AssistantGlassesHooks,
    private val turn: IosSpokenTurn,
    private val failedSentence: () -> String = { texts.questionFailed },
    private val scope: CoroutineScope = MainScope(),
    /** HeyCyan glasses are about to take the photo ([HeyCyanQuestionTiming.LOOK_CUE_DELAY_MS]). */
    private val lookingCueWaits: () -> Boolean = { IosGlassesVoiceStream.vendorAttached },
) : SpokenQuestionSpeech {
    /** The looking cue that still waits for the glasses' camera; whatever is said first replaces it. */
    private var lookingCue: Job? = null

    override fun queueCue(cue: SpokenCue) {
        when (cue) {
            SpokenCue.LOOKING -> if (!lookingCueWaits()) out.queue(texts.looking) else {
                lookingCue = scope.launch {
                    delay(HeyCyanQuestionTiming.LOOK_CUE_DELAY_MS)
                    out.queue(texts.looking)
                }
            }
            // No web search runs on iOS (IosSpokenActions.searchWeb): "checking the web" would be untrue.
            SpokenCue.CHECKING_WEB -> PlatformLogger.i(TAG, "[search] cue skipped: no web search on iOS")
        }
    }

    override fun say(text: String) {
        lookingCue?.cancel()
        out.interruptAndSay(text)
    }

    /** Android parity: the sentence, in the app language (no tone). */
    override fun sayNotHeard() {
        lookingCue?.cancel()
        turn.notHeard = true
        out.interruptAndSay(texts.notHeard)
    }

    override fun sayQuestionFailed() {
        lookingCue?.cancel()
        turn.failed = true
        out.interruptAndSay(failedSentence())
    }

    override suspend fun speakAnswer(text: String) {
        lookingCue?.cancel()
        val stream = out.stream { hooks().beforeFirstChunk() }
        try {
            stream.append(text)
            stream.finish()
        } catch (failure: Throwable) {
            stream.cancel()
            throw failure
        }
        turn.answer = text
    }

    override fun answerStream(afterCue: Boolean): SpokenAnswerStream {
        lookingCue?.cancel()
        // [afterCue]: the first words queue behind the cue that was just played (the speech queue is serial on iOS).
        val stream = out.stream { hooks().beforeFirstChunk() }
        return object : SpokenAnswerStream {
            override fun append(text: String) = stream.append(text)

            override suspend fun finish(answer: String) {
                stream.finish()
                turn.answer = answer
            }

            override fun cancel() = stream.cancel()
        }
    }

    override fun englishSpeaker(): Boolean = texts.english

    override fun webResultsInstruction(answer: String?, snippets: List<String>, infoBox: String?): String =
        if (infoBox == IosSpokenActions.NO_WEB_INFO_BOX) {
            SpokenDecisionInstructions.NO_WEB_ACCESS_INSTRUCTION
        } else {
            SpokenDecisionInstructions.webResultsInstruction(answer, snippets, infoBox)
        }

    override fun webSearchEmpty(): String = texts.webSearchEmpty

    override fun webSearchFailed(offline: Boolean): String = texts.webSearchFailed(offline)
}
