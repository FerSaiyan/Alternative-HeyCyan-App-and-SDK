package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ai.RelayClient
import com.fersaiyan.cyanbridge.shared.assistant.AssistantEvents
import com.fersaiyan.cyanbridge.shared.assistant.CapturedQuestion
import com.fersaiyan.cyanbridge.shared.assistant.SpokenPhotoQuestions
import com.fersaiyan.cyanbridge.shared.assistant.TranscriptVisionIntent
import com.fersaiyan.cyanbridge.shared.assistant.EarlyStartListener
import com.fersaiyan.cyanbridge.shared.assistant.SpokenLatencyFeatures
import com.fersaiyan.cyanbridge.shared.assistant.AssistantLocalAnswers
import com.fersaiyan.cyanbridge.shared.assistant.LocalAnswer
import com.fersaiyan.cyanbridge.shared.assistant.LocalIntent
import com.fersaiyan.cyanbridge.shared.assistant.QuestionRoutingSetting
import com.fersaiyan.cyanbridge.shared.assistant.SmartPreCheck
import com.fersaiyan.cyanbridge.shared.assistant.SmartPreChecks
import com.fersaiyan.cyanbridge.shared.assistant.SpokenFollowUps
import com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionParser
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutBook
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutDialogue
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutDialogueVoice
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutManagement
import com.fersaiyan.cyanbridge.shared.assistant.VoiceShortcutTexts
import com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks
import com.fersaiyan.cyanbridge.shared.assistant.AssistantOutput
import com.fersaiyan.cyanbridge.shared.assistant.LivePhoto
import com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionInstructions
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionFlow
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionSettings
import com.fersaiyan.cyanbridge.shared.billing.ProLiveModelChoice
import com.fersaiyan.cyanbridge.shared.billing.ProModelCatalog
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs
import com.fersaiyan.cyanbridge.shared.ui.sharedDefaultImageQuestion
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSDate
import platform.Foundation.NSDateFormatter
import platform.Foundation.NSFileManager
import platform.Foundation.NSLocale
import platform.Foundation.NSLocaleCountryCode
import platform.Foundation.NSLocaleLanguageCode
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.NSTimeZone
import platform.Foundation.currentLocale
import platform.Foundation.localTimeZone
import kotlin.coroutines.EmptyCoroutineContext

/**
 * THE switch for spoken glasses questions straight to a model that hears audio (Android's SMART spoken decision):
 * the recording goes to the Pro questions model or the on-device model, which picks the route ([answer], [camera],
 * [search], [live], [phone], [ignore]) and answers, with no on-device transcription first. False keeps every
 * question on the transcript path (SFSpeech + text SMART), exactly as before.
 */
internal const val AUDIO_STRAIGHT_TO_MODEL = true

/**
 * Speech must start this soon after the cue ("Pergunte."), on both paths: Android's value
 * (SpokenQuestionSettings.questionOnsetMs, also its Classic voice question).
 */
internal const val IOS_QUESTION_ONSET_MS = 5_000L

/** Where a spoken question goes. */
internal enum class SpokenQuestionPath {
    /** The recording to the Pro relay's questions model (`/audio-query`, spoken_question). */
    AUDIO_PRO,

    /** The recording to the on-device LiteRT-LM model (loaded with an audio encoder). */
    AUDIO_LOCAL,

    /** SFSpeech transcript, then the text SMART classifier and answer (GlassesAssistant.answerVoiceQuestion). */
    TRANSCRIPT,
}

/** What the selection rule reads; every field is logged with the choice. */
internal data class SpokenPathInputs(
    val enabled: Boolean,
    val inBackground: Boolean,
    /** Settings ▸ AI provider is Pro and this iPhone holds an active Pro account (IosProRouting). */
    val proRouting: Boolean,
    val proQuestionsModel: String?,
    /** The Pro questions model is marked supports_audio in /models (and is not Live/auto). */
    val proModelHearsAudio: Boolean,
    /** A custom OpenAI-compatible server answers instead of the on-device model. */
    val remoteServer: Boolean,
    val localModelActive: Boolean,
    val localModelName: String?,
    val localModelLoaded: Boolean,
    /** The loaded on-device model reports audio input. */
    val localModelHearsAudio: Boolean,
    /** "Photo with every question": the question is transcribed and asked with the wake's photo. */
    val photoEveryQuestion: Boolean = false,
    /** Settings ▸ Question routing is Classic (Android: on-device transcript and the transcript router, no decision). */
    val classicRouting: Boolean = false,
    /** The glasses stream their microphone over Bluetooth, which iOS allows with the screen off (IosGlassesVoiceStream). */
    val glassesMicInBackground: Boolean = false,
) {
    fun describe(): String =
        "enabled=$enabled classic=$classicRouting background=$inBackground glassesMic=$glassesMicInBackground pro=$proRouting proModel=${proQuestionsModel ?: "-"} " +
            "proAudio=$proModelHearsAudio remote=$remoteServer local=${if (localModelActive) localModelName ?: "?" else "off"} " +
            "localLoaded=$localModelLoaded localAudio=$localModelHearsAudio"
}

internal data class SpokenPathChoice(val path: SpokenQuestionPath, val reason: String)

/**
 * The selection rule, in the answering order of IosAssistantBrain (Pro, then a custom server, then the on-device
 * model, then the relay): the audio flow when the brain that would answer hears audio, otherwise the transcript path.
 */
internal object SpokenQuestionSelection {
    fun choose(inputs: SpokenPathInputs): SpokenPathChoice {
        fun transcript(reason: String) = SpokenPathChoice(SpokenQuestionPath.TRANSCRIPT, reason)
        return when {
            !inputs.enabled -> transcript("AUDIO_STRAIGHT_TO_MODEL is off")
            // Android GlassesQuestions.askVoiceQuestion: Classic never runs the spoken decision.
            inputs.classicRouting -> transcript("Question routing is Classic (Settings)")
            inputs.photoEveryQuestion -> transcript("photo with every question: the transcript goes with the wake's photo")
            // Screen off: a Pro model that hears audio gets the glasses' Bluetooth recording (the on-device model needs the
            // GPU, which iOS refuses in the background); anything else takes the transcript.
            inputs.inBackground && !(inputs.glassesMicInBackground && inputs.proRouting && inputs.proModelHearsAudio) -> transcript(
                if (inputs.glassesMicInBackground) "app in the background: only a Pro model that hears audio takes the glasses' Bluetooth recording"
                else "app in the background, where iOS does not let it start the microphone",
            )
            inputs.proRouting -> if (inputs.proModelHearsAudio) {
                SpokenPathChoice(SpokenQuestionPath.AUDIO_PRO, "Pro questions model ${inputs.proQuestionsModel} hears audio")
            } else {
                transcript(
                    "Pro questions model ${inputs.proQuestionsModel ?: "-"} does not hear audio " +
                        "(auto/Live, or not supports_audio in the cached /models list)",
                )
            }
            inputs.remoteServer -> transcript("the custom remote server answers (no audio input)")
            inputs.localModelActive -> when {
                inputs.localModelHearsAudio ->
                    SpokenPathChoice(SpokenQuestionPath.AUDIO_LOCAL, "on-device model ${inputs.localModelName} hears audio")
                !inputs.localModelLoaded ->
                    transcript("on-device model ${inputs.localModelName} is not loaded yet (it loads now; checked again next question)")
                else -> transcript("on-device model ${inputs.localModelName} has no audio input")
            }
            else -> transcript("the relay without Pro answers (no audio input)")
        }
    }
}

// ── Latency per turn ──

internal enum class QuestionLatencyStage(val label: String) {
    LISTENING("listening"),
    RECORDING_END("recording end"),
    FIRST_TOKEN("first token"),
    FIRST_SPEECH("first spoken chunk"),
}

/**
 * Times one spoken question from the press / "Hey Cyan" to the first spoken answer chunk, on both paths, and logs one
 * `Latency` line when it ends. Marks are kept once (the first wins); a turn that was not begun is ignored.
 */
internal class QuestionLatencyTracker(
    private val clock: () -> Long,
    private val log: (String) -> Unit,
) {
    private class Turn(val number: Int, val trigger: String, val startedAt: Long) {
        var path = "?"
        var brain = "?"
        var route: String? = null
        val marks = LinkedHashMap<QuestionLatencyStage, Long>()
        var expectedChunk: String? = null
        /** Every stage in order (repeats kept: a photo retry shows twice), for the timeline line. */
        val steps = mutableListOf<Pair<String, Long>>()
        var lastStepAt = startedAt
    }

    private var turn: Turn? = null
    private var count = 0

    val active: Boolean get() = turn != null

    fun begin(trigger: String, at: Long = clock()) {
        turn?.let { log("Latency #${it.number}: replaced by a new question before it ended") }
        turn = Turn(++count, trigger, at)
    }

    fun ensureBegun(trigger: String) {
        if (turn == null) begin(trigger)
    }

    fun describe(path: String, brain: String) {
        turn?.let {
            it.path = path
            it.brain = brain
        }
    }

    fun route(route: String) {
        turn?.route = route
    }

    fun mark(stage: QuestionLatencyStage, at: Long = clock()) {
        val current = turn ?: return
        if (stage !in current.marks) {
            current.marks[stage] = at
            step(stage.label, at)
        }
    }

    /**
     * One stage of the turn, logged at once as "Step #N +X ms (+Y ms): name" (X since the press or wake word, Y since
     * the previous step), and kept for the turn's timeline line. Ignored when no turn is running.
     */
    fun step(name: String, at: Long = clock()) {
        val current = turn ?: return
        current.steps += name to at
        log("Step #${current.number} +${at - current.startedAt} ms (+${at - current.lastStepAt} ms): $name")
        current.lastStepAt = at
    }

    /** The first answer chunk handed to the synthesizer; [utteranceStarted] marks it spoken. */
    fun answerChunkQueued(text: String) {
        val current = turn ?: return
        if (QuestionLatencyStage.FIRST_SPEECH !in current.marks && current.expectedChunk == null) current.expectedChunk = text
    }

    fun utteranceStarted(text: String) {
        val current = turn ?: return
        if (current.expectedChunk != null && text == current.expectedChunk) mark(QuestionLatencyStage.FIRST_SPEECH)
    }

    /** Logs and returns the turn's line (null when no turn was begun); the next turn starts clean. */
    fun finish(outcome: String): String? {
        val current = turn ?: return null
        turn = null
        val line = summary(current, outcome, clock())
        log(line)
        return line
    }

    private fun summary(turn: Turn, outcome: String, endedAt: Long): String {
        fun at(stage: QuestionLatencyStage): Long? = turn.marks[stage]?.let { it - turn.startedAt }
        fun span(from: QuestionLatencyStage, to: QuestionLatencyStage): String =
            at(from)?.let { a -> at(to)?.let { b -> "${b - a} ms" } } ?: "-"
        val stages = QuestionLatencyStage.entries.joinToString(" | ") { stage -> "${stage.label} ${at(stage)?.let { "+$it ms" } ?: "-"}" }
        return "Latency #${turn.number} path=${turn.path} brain=${turn.brain} trigger=${turn.trigger} " +
            "route=${turn.route ?: "-"} outcome=$outcome | $stages | " +
            "recording end→first token ${span(QuestionLatencyStage.RECORDING_END, QuestionLatencyStage.FIRST_TOKEN)} | " +
            "first token→first spoken chunk ${span(QuestionLatencyStage.FIRST_TOKEN, QuestionLatencyStage.FIRST_SPEECH)} | " +
            "press→first spoken chunk ${at(QuestionLatencyStage.FIRST_SPEECH)?.let { "$it ms" } ?: "-"} | " +
            "total ${endedAt - turn.startedAt} ms | timeline " +
            turn.steps.joinToString(" → ") { (name, stepAt) -> "$name +${stepAt - turn.startedAt}" }
    }
}

/** The app's tracker; every line goes to [ASSISTANT_TAG] (main thread only, like the assistant). */
internal object IosQuestionLatency {
    val tracker = QuestionLatencyTracker(::platformElapsedRealtimeMillis) { PlatformLogger.i(ASSISTANT_TAG, it) }

    fun begin(trigger: String, at: Long = platformElapsedRealtimeMillis()) = tracker.begin(trigger, at)

    fun ensureBegun(trigger: String) = tracker.ensureBegun(trigger)

    fun describe(path: String, brain: String) = tracker.describe(path, brain)

    fun route(route: String) = tracker.route(route)

    fun mark(stage: QuestionLatencyStage) = tracker.mark(stage)

    fun step(name: String) = tracker.step(name)

    fun answerChunkQueued(text: String) = tracker.answerChunkQueued(text)

    fun utteranceStarted(text: String) = tracker.utteranceStarted(text)

    fun finish(outcome: String) = tracker.finish(outcome)
}

// ── Pro models that hear audio ──

/**
 * Which Pro relay models hear a recording (`supports_audio` in /models), cached like Android's
 * ProSubscriptionAiPrefs.saveAudioCapableModels and refreshed daily without delaying a question.
 */
internal object IosProSpokenModels {
    private const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    private var refreshing = false

    /** The cheap models router: its id since 2.5.2, and the id older servers list it under (Android: CHEAP_ROUTER_MODELS). */
    private val CHEAP_ROUTER_MODELS = setOf("cyanbridge/cheap", "openrouter/free")

    /**
     * The Non-live model hears audio (Android 2.6.0 ProSubscriptionAiPrefs.questionsModelHearsAudio): marked
     * supports_audio; "auto" (the default) and both router ids are the cheap models router, which hears audio when the
     * server lists it under either id. A Live id never answers a recording here. Unknown means no.
     */
    fun hearsAudio(model: String?, audioCapable: Set<String>?): Boolean {
        val ids = audioCapable ?: return false
        val id = model.orEmpty().trim().substringBefore(" · ").lowercase().ifBlank { "auto" }
        if (ProLiveModelChoice.isLiveModel(id)) return false
        if (id == "auto" || id in CHEAP_ROUTER_MODELS) return CHEAP_ROUTER_MODELS.any { it in ids }
        return id in ids
    }

    fun questionsModelHearsAudio(): Boolean =
        hearsAudio(IosProSettingsStore.questionsModel, ProPrefs.Ai.audioCapableModels.get())

    fun audioCapableIds(catalog: ProModelCatalog): Set<String> =
        catalog.models.filter { it.supportsAudio }.map { it.id.trim().substringBefore(" · ").lowercase() }.filter { it.isNotBlank() }.toSet()

    fun save(catalog: ProModelCatalog) {
        val ids = audioCapableIds(catalog)
        ProPrefs.Ai.audioCapableModels.set(ids)
        ProPrefs.Ai.audioCapableModelsAtMs.set(platformCurrentTimeMillis())
        // The plugins' speech-to-text choice (Android: ProSubscriptionRelayClient.fetchModelCatalog).
        com.fersaiyan.cyanbridge.shared.billing.ProTranscriptionModels.save(ProPrefs.Ai.store(), catalog.transcriptionModels)
        PlatformLogger.i(ASSISTANT_TAG, "Pro models that hear audio: ${ids.sorted().joinToString().ifBlank { "none" }}")
    }

    fun stale(now: Long = platformCurrentTimeMillis()): Boolean = now - ProPrefs.Ai.audioCapableModelsAtMs.get() > MAX_AGE_MS

    fun refreshInBackground(scope: CoroutineScope) {
        if (refreshing) return
        refreshing = true
        scope.launch {
            try {
                IosProAccountPlatform.client.fetchModelCatalog()
                    .onSuccess(::save)
                    .onFailure { PlatformLogger.w(ASSISTANT_TAG, "Pro model list not refreshed: ${it.message}") }
            } finally {
                refreshing = false
            }
        }
    }
}

// ── The platform behind the ports (fakes in iosTest) ──

/** What the iOS spoken flow needs from the iPhone; [IosSystemSpokenEnvironment] in the app. */
internal interface IosSpokenEnvironment {
    fun inputs(): SpokenPathInputs

    /** Starts a background refresh of the Pro audio-model list when it is old (never blocks the question). */
    fun refreshProModelsIfStale(scope: CoroutineScope)

    /**
     * Records a question ([IosVoiceQuestion.record]): [earlyStart] hears its tentative ends (early start), [flow] names
     * its voice check ("voice", "image" for a photo question).
     */
    suspend fun record(
        onsetTimeoutMs: Long,
        followUp: Boolean = false,
        earlyStart: EarlyStartListener? = null,
        flow: String = "voice",
    ): QuestionRecording

    /** Leaves the HFP route right after listening; after a recorded question, plays the closing tone (IosQuestionCues). */
    suspend fun afterRecording(recording: QuestionRecording)

    val audioOut: IosSpokenAudioOut

    fun languageTag(): String

    /** "Portuguese" for "pt-BR". */
    fun languageLabel(languageTag: String): String

    /** "Current local time: …" for the turn note / user turn. */
    fun currentContext(): String

    /** The user's memory for a recorded question's system turn, as the privacy settings allow it ([IosLocalAgentMemory]). */
    fun memory(onDevice: Boolean): String = ""

    val relay: RelayClient

    fun readFile(path: String): ByteArray?

    fun fileExists(path: String): Boolean

    fun deleteFile(path: String)

    /** Writes a glasses photo to a temporary JPEG; null when that failed. */
    fun savePhoto(bytes: ByteArray): String?

    val localModel: IosSpokenLocalModel

    /** On-device speech-to-text of a recording (the on-device model's fallback); null when nothing came out. */
    suspend fun transcribe(audioPath: String): String?

    /**
     * The words of a question for the on-device model's conversation (its follow-ups), recognized on the iPhone only
     * (never a server); null when that is not possible.
     */
    suspend fun transcribeOnDevice(audioPath: String): String? = null

    /** Waits until queued speech (cues, spoken errors) finished, bounded. */
    suspend fun awaitSpeechDone()

    fun releaseAudio()

    /** The voice shortcut dialogue after an audio turn (speech, then a transcribed answer); null where there is none. */
    val dialogueVoice: VoiceShortcutDialogueVoice? get() = null

    /** Back to the answers' playback route after the dialogue listened on the glasses microphone. */
    fun usePlaybackRoute() {}

    /**
     * A `[search]` query through Android 2.6.0's WebSearchAssist (the engine's results page in an invisible browser);
     * null where it cannot run, and the model then answers from what it knows.
     */
    suspend fun webSearch(query: String): IosWebSearch.Result? = null

    /** A spoken question starts or ends: "Keep AI ready" leaves the model alone around it ([IosModelResidency]). */
    fun questionActivity() {}

    /** The question was recorded: "Initializing local model" if it has to wait for a cold load ([IosLocalModelLoadCue]). */
    fun armLocalModelLoadCue() {}

    /** The question ended: a later load (chat, Keep AI ready) stays silent. */
    fun disarmLocalModelLoadCue() {}
}

@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
internal object IosSystemSpokenEnvironment : IosSpokenEnvironment {
    private const val SPEECH_WAIT_MS = 30_000L

    /** iOS pauses web views in the background, so the search runs only with the app on screen. */
    override suspend fun webSearch(query: String): IosWebSearch.Result? =
        if (IosBackgroundExecution.isInBackground) null else IosWebSearch.search(query, languageTag = platformLanguageTag())

    override fun questionActivity() = IosModelResidency.questionActivity()

    override fun armLocalModelLoadCue() = IosLocalModelLoadCue.arm()

    override fun disarmLocalModelLoadCue() = IosLocalModelLoadCue.disarm()

    private val transport: HttpTransport get() = IosHttpTransport

    override val relay: RelayClient by lazy { RelayClient(IosRelaySettings, transport) }

    override fun inputs() = SpokenPathInputs(
        enabled = AUDIO_STRAIGHT_TO_MODEL,
        classicRouting = QuestionRoutingSetting.isClassic(),
        inBackground = IosBackgroundExecution.isInBackground,
        // Free cloud (2.6.1) rides the Pro route with the relay's cheap router, which takes the transcript.
        proRouting = IosFreeCloud.relayAnswers,
        proQuestionsModel = if (IosProRouting.isActive) IosProSettingsStore.questionsModel else IosFreeCloud.MODEL,
        proModelHearsAudio = IosProRouting.isActive && IosProSpokenModels.questionsModelHearsAudio(),
        remoteServer = IosRemoteModelSettings.isActive,
        localModelActive = IosLocalModels.isActive,
        localModelName = IosLocalModels.selectedModelName,
        localModelLoaded = IosLocalModels.isSelectedModelLoaded,
        localModelHearsAudio = IosLocalModels.hearsAudio,
        photoEveryQuestion = IosQuestionPhotoPrefetch.everyQuestion,
        glassesMicInBackground = IosGlassesVoiceStream.isAvailable,
    )

    override fun refreshProModelsIfStale(scope: CoroutineScope) {
        if (IosProRouting.isActive && IosProSpokenModels.stale()) IosProSpokenModels.refreshInBackground(scope)
    }

    override suspend fun record(onsetTimeoutMs: Long, followUp: Boolean, earlyStart: EarlyStartListener?, flow: String): QuestionRecording =
        IosVoiceQuestion.record(onsetTimeoutMs, followUp, earlyStart, flow)

    override suspend fun afterRecording(recording: QuestionRecording) {
        // Answers play over A2DP: leaving the HFP call route right after listening keeps the camera button and
        // "Hey Cyan" working (IosChatPlatform.useSpeechPlaybackRoute).
        IosRecordingGuard.usePlaybackRoute()
        // A short closing tone on that route, not "Um momento." ahead of the answer (SPOKEN_WAIT_CUE restores it).
        if (recording.path != null && recording.error == null) IosQuestionCues.afterQuestion()
    }

    override val audioOut: IosSpokenAudioOut = IosSystemSpokenAudioOut

    override fun languageTag(): String = platformLanguageTag()

    override fun languageLabel(languageTag: String): String {
        val code = languageTag.substringBefore('-').substringBefore('_')
        return NSLocale(localeIdentifier = "en_US").displayNameForKey(NSLocaleLanguageCode, code)?.takeIf { it.isNotBlank() } ?: languageTag
    }

    override fun currentContext(): String {
        val formatter = NSDateFormatter()
        formatter.locale = NSLocale(localeIdentifier = "en_US_POSIX")
        formatter.dateFormat = "EEEE yyyy-MM-dd HH:mm"
        formatter.timeZone = NSTimeZone.localTimeZone
        val region = NSLocale.currentLocale.objectForKey(NSLocaleCountryCode) as? String
        return SpokenDecisionInstructions.currentContextInstruction(formatter.stringFromDate(NSDate()), NSTimeZone.localTimeZone.name, region)
    }

    override fun memory(onDevice: Boolean): String = IosLocalAgentMemory.spokenCore(onDevice)

    override fun readFile(path: String): ByteArray? = IosMediaPlatform.readFile(path)

    override fun fileExists(path: String): Boolean = NSFileManager.defaultManager.fileExistsAtPath(path)

    override fun deleteFile(path: String) {
        NSFileManager.defaultManager.removeItemAtPath(path, null)
    }

    override fun savePhoto(bytes: ByteArray): String? {
        val path = "${NSTemporaryDirectory()}cyanbridge-spoken-photo-${platformCurrentTimeMillis()}.jpg"
        return path.takeIf { IosMediaPlatform.writeFile(it, bytes) }
    }

    override val localModel: IosSpokenLocalModel = object : IosSpokenLocalModel {
        override val name: String get() = IosLocalModels.selectedModelName ?: "?"

        override fun hearsAudio(): Boolean = IosLocalModels.hearsAudio

        override suspend fun generate(
            systemPrompt: String,
            text: String,
            audioPath: String?,
            imagePath: String?,
            imageNote: String?,
            maxTokens: Int?,
            onToken: (String) -> Unit,
        ): String = IosLocalModels.generateSpoken(systemPrompt, text, audioPath, imagePath, imageNote, maxTokens, onToken)

        override fun cancel() = IosLocalModels.cancelGeneration()
    }

    override suspend fun transcribe(audioPath: String): String? =
        IosMediaPlatform.readFile(audioPath)?.let { IosOnDeviceTranscriber.transcribe(it, "audio/wav") }?.takeIf { it.isNotBlank() }

    override suspend fun transcribeOnDevice(audioPath: String): String? =
        IosMediaPlatform.readFile(audioPath)?.let { IosOnDeviceTranscriber.transcribe(it, "audio/wav", onDeviceOnly = true) }?.takeIf { it.isNotBlank() }

    override suspend fun awaitSpeechDone() {
        withTimeoutOrNull(SPEECH_WAIT_MS) { IosChatPlatform.awaitSpeechDone() }
    }

    override fun releaseAudio() = IosRecordingGuard.releaseAudio()

    override fun usePlaybackRoute() = IosRecordingGuard.usePlaybackRoute()

    override val dialogueVoice: VoiceShortcutDialogueVoice = object : VoiceShortcutDialogueVoice {
        override suspend fun speakAndWait(text: String) = IosChatPlatform.speak(text)

        override suspend fun listen(onsetMs: Long, maxMs: Long): String? = IosVoiceQuestion.ask(onsetMs, maxMs, dialogue = true)
    }
}

/** What one audio turn produced, for the Glasses chat, the status line and the latency log. */
internal class IosSpokenTurn(val path: SpokenQuestionPath, val photoQuestion: Boolean = false) {
    /** The question as the Pro model heard it (its `[heard]` line). */
    var heard: String? = null

    /**
     * The phone's own answer (weather, time) for this decision's `[heard]` line, null when there is none; set when the
     * decision reply is in. The flow acts on a streamed `[search]` tag before that line, so the search waits for it.
     */
    var heardLocal: CompletableDeferred<LocalAnswer?> = CompletableDeferred(null)
    var answer: String? = null
    var photo: ByteArray? = null

    /** The photo this turn asked for did not come: the answer says so ([IosSpokenQuestions]). */
    var photoFailed = false
    var route: String? = null
    var liveStarted = false
    var failed = false
    var notHeard = false

    /** The Glasses chat text when it differs from what was spoken (the weather answer with its attribution). */
    var chatAnswer: String? = null

    /** What a photo keyword or voice command asks about the photo a `[camera]` reply takes (the answer turn's note). */
    var shortcutInstruction: String? = null

    /** A voice shortcut management phrase heard on the audio path: its dialogue runs after the turn. */
    var pendingManagement: VoiceShortcutManagement? = null

    fun outcome(): String = when {
        failed -> "failed"
        notHeard -> "no question"
        liveStarted -> "live"
        answer != null -> "answered"
        else -> "done"
    }

    fun chatQuestion(): String {
        val question = heard?.takeIf { it.isNotBlank() } ?: "🎤"
        return if (photo != null) "📷 $question" else question
    }
}

/**
 * Spoken glasses questions on iOS: per turn, [flowForTurn] applies the selection rule (logged) and builds the shared
 * [SpokenQuestionFlow] over the iOS ports, or returns null for the transcript path; [runTurn] runs it inside the
 * assistant's question job with what the glasses and the audio session need around a turn. Photo questions take the
 * same rule ([flowForPhotoQuestion], Android's SMART photo question) and run [SpokenQuestionFlow.runWithPhoto].
 */
internal class IosSpokenQuestions(
    private val scope: CoroutineScope,
    private val glassesHooks: () -> AssistantGlassesHooks,
    private val output: AssistantOutput,
    private val environment: IosSpokenEnvironment = IosSystemSpokenEnvironment,
    private val settings: SpokenQuestionSettings = SpokenQuestionSettings(
        questionOnsetMs = IOS_QUESTION_ONSET_MS,
    ),
    private val speechTailMs: Long = SPEECH_TAIL_MS,
    /** The follow-up window setting, read per question ([SpokenFollowUps.enabled]; tests pass their own). */
    private val followUps: () -> Boolean = SpokenFollowUps::enabled,
    /** Android's latency features (early start, the voice check while speaking), read per question. */
    private val latencyFeatures: () -> Boolean = SpokenLatencyFeatures::enabled,
    /** Questions the phone answers itself (time, notifications, weather), applied to the Pro model's `[heard]` line. */
    private val localAnswers: AssistantLocalAnswers? = null,
    /** Voice shortcuts, applied to the Pro model's `[heard]` line. */
    private val shortcuts: VoiceShortcutBook? = null,
    /** A plain text answer (a voice command's prompt on the audio path); null leaves voice commands to the model. */
    private val answerText: (suspend (String) -> String)? = null,
    private val defaultImageQuestion: () -> String = { sharedDefaultImageQuestion() },
) : SpokenPhotoQuestions {
    /**
     * Starts Live mode for a `[live]` reply; true when it started. Null (or false) speaks "Live is not available".
     * Set by the Live integration (com.fersaiyan.cyanbridge.shared.live); the flow passes the prompt to open with
     * and, for a photo question, the photo that may still be transferring.
     */
    var startLive: ((prompt: String, photo: LivePhoto?) -> Boolean)? = null

    /** The native plugins' voice tags (Android PluginVoiceCommands); set by the app controller. */
    var plugins: IosSpokenPlugins? = null

    private val conversation = IosRelayConversation { environment.deleteFile(it) }
    private var current: IosSpokenTurn? = null

    init {
        // The question photo of every family comes from the selected glasses' hooks, also the one taken while speaking.
        if (environment === IosSystemSpokenEnvironment) {
            IosQuestionPhotoPrefetch.selectedHooks = glassesHooks
            // A question asked while the iPhone was locked is answered when the app opens, if the on-device model had to wait.
            answerText?.let { answer ->
                IosLockedQuestions.install(scope, output) { question, image, onToken ->
                    if (image != null) IosLocalModels.describeImage(image, question, onToken) else answer(question)
                }
            }
        }
    }

    /** The microphone of the flow built last ([recordPhotoQuestion] records with it). */
    private var currentMicrophone: IosSpokenMicrophone? = null

    /** GlassesAssistant.spokenQuestions: the audio flow for this turn, or null for the transcript path. */
    fun flowForTurn(): SpokenQuestionFlow? = flowFor(photoQuestion = false)

    /**
     * SMART photo question (Android ImageQuestionFlow.decisionProvider): the same selection as a spoken question (Pro
     * with an audio questions model, or the on-device model with audio input; SMART routing; foreground), so the
     * recording and the photo go to the decision together. Null keeps the transcript image flow.
     */
    override fun flowForPhotoQuestion(): SpokenQuestionFlow? = flowFor(photoQuestion = true)

    private fun flowFor(photoQuestion: Boolean): SpokenQuestionFlow? {
        IosQuestionLatency.ensureBegun(if (photoQuestion) "photo" else "app")
        if (environment === IosSystemSpokenEnvironment) IosLockedQuestions.drop()
        environment.questionActivity()
        environment.refreshProModelsIfStale(scope)
        // The wake's photo for every question concerns spoken questions only.
        val inputs = environment.inputs().let { if (photoQuestion) it.copy(photoEveryQuestion = false) else it }
        val choice = SpokenQuestionSelection.choose(inputs)
        PlatformLogger.i(
            ASSISTANT_TAG,
            "${if (photoQuestion) "Photo" else "Spoken"} question → ${choice.path}: ${choice.reason} [${inputs.describe()}]",
        )
        val brainLabel = when (choice.path) {
            SpokenQuestionPath.AUDIO_PRO -> "pro:${inputs.proQuestionsModel}"
            SpokenQuestionPath.AUDIO_LOCAL -> "local:${inputs.localModelName}"
            SpokenQuestionPath.TRANSCRIPT -> when {
                inputs.proRouting -> "pro:${inputs.proQuestionsModel}"
                inputs.remoteServer -> "remote"
                inputs.localModelActive -> "local:${inputs.localModelName}"
                else -> "relay"
            }
        }
        IosQuestionLatency.describe(choice.path.name, brainLabel)
        if (photoQuestion) IosPhotoQuestionWait.begin(smart = choice.path != SpokenQuestionPath.TRANSCRIPT) else IosPhotoQuestionWait.end()
        if (choice.path == SpokenQuestionPath.TRANSCRIPT) {
            current = null
            currentMicrophone = null
            return null
        }
        val turn = IosSpokenTurn(choice.path, photoQuestion = photoQuestion)
        current = turn
        return buildFlow(turn, inputs)
    }

    /** The question about the photo, recorded with the photo flow's microphone (the beep and "Ask." first). */
    override suspend fun recordPhotoQuestion(onsetMs: Long): CapturedQuestion =
        currentMicrophone?.recordQuestion(onsetMs, followUp = false) ?: CapturedQuestion(null, heardSpeech = false)

    /**
     * A photo question on the decision flow, wrapped like [runTurn]. The on-device model decides on the recording while
     * the photo still transfers (Android startDecisionBeforePhoto); Pro waits for the photo and sends both in one
     * request, as Android does. Nothing heard returns false (the caller describes the photo); the photo stays with the
     * conversation for follow-ups and a new question soon after.
     */
    override suspend fun runPhotoQuestion(flow: SpokenQuestionFlow, captured: CapturedQuestion?, photo: Deferred<ByteArray?>): Boolean {
        val turn = current
        val audioPath = captured?.audioPath
        if (captured != null && captured.error == null && (!captured.heardSpeech || audioPath == null)) {
            audioPath?.let(environment::deleteFile)
            if (IosPhotoQuestionWait.hasFailed) {
                PlatformLogger.i(ASSISTANT_TAG, "Photo question: the photo failed, nothing to describe")
                turn?.notHeard = false
                runWrapped(turn) { environment.audioOut.interruptAndSay(photoFailedSentence()) }
                return true
            }
            PlatformLogger.i(ASSISTANT_TAG, "Photo question: nothing heard; the photo is described")
            if (current === turn) current = null
            return false
        }
        runWrapped(turn) {
            when {
                captured == null -> {
                    PlatformLogger.i(ASSISTANT_TAG, "Photo question: the glasses refused the photo")
                    // Glasses that report their failed photos: say so instead of ending in silence.
                    if (IosPhotoQuestionWait.hasFailed) environment.audioOut.interruptAndSay(photoFailedSentence())
                }
                captured.error != null -> {
                    audioPath?.let(environment::deleteFile)
                    environment.audioOut.interruptAndSay(captured.error)
                }
                else -> answerWithPhoto(flow, turn, audioPath!!, photo)
            }
        }
        return true
    }

    private suspend fun answerWithPhoto(flow: SpokenQuestionFlow, turn: IosSpokenTurn?, audioPath: String, photo: Deferred<ByteArray?>) {
        var saved: String? = null
        fun save(bytes: ByteArray): String? {
            turn?.photo = bytes
            return environment.savePhoto(bytes).also { saved = it }
        }
        val decideFirst = turn?.path == SpokenQuestionPath.AUDIO_LOCAL && !photo.isCompleted
        val photoFile: Deferred<String?> = if (decideFirst) {
            PlatformLogger.i(ASSISTANT_TAG, "Photo question: the recording came first; deciding on it while the photo transfers")
            scope.async {
                val bytes = IosPhotoQuestionWait.awaitPhoto(photo, settings.photoTimeoutMs)
                if (bytes == null) turn?.photoFailed = true
                bytes?.let(::save)
            }
        } else {
            val bytes = IosPhotoQuestionWait.awaitPhoto(photo, settings.photoTimeoutMs)
            if (bytes == null) {
                environment.deleteFile(audioPath)
                PlatformLogger.w(ASSISTANT_TAG, "Photo question: the photo never came")
                environment.audioOut.interruptAndSay(photoFailedSentence())
                return
            }
            CompletableDeferred(save(bytes))
        }
        try {
            flow.runWithPhoto(audioPath, photoFile)
        } finally {
            photoFile.cancel()
            // The conversation resends it with follow-ups (and deletes it when a new one starts); otherwise it goes.
            saved?.let { path -> if (!conversation.own(path)) environment.deleteFile(path) }
        }
    }

    /** Why there is no photo, as the glasses know it, else "I couldn't take the photo". */
    private fun photoFailedSentence(): String =
        glassesHooks().photoProblemCue() ?: TranscriptVisionIntent.photoFailedCue(environment.languageTag())

    /**
     * What an answer that should have had a photo says when the photo failed: the reason, as on the transcript path. The
     * model would describe a view it never saw. HeyCyan keeps its tested flow (null: the model answers without a photo).
     */
    private fun takeFailedPhotoSentence(turn: IosSpokenTurn): String? {
        if (!turn.photoFailed) return null
        turn.photoFailed = false
        return if (glassesHooks() is IosQuestionPhotoHooks) photoFailedSentence() else null
    }

    internal fun buildFlow(turn: IosSpokenTurn, inputs: SpokenPathInputs): SpokenQuestionFlow {
        val texts = IosSpokenTexts(environment.languageTag())
        val prompts = IosSpokenPrompts(environment::languageTag, environment::languageLabel, environment::currentContext, plugins) {
            environment.memory(onDevice = turn.path == SpokenQuestionPath.AUDIO_LOCAL)
        }
        val speech = IosSpokenSpeech(
            environment.audioOut, texts, glassesHooks, turn,
            // The screen went off while the on-device model answered: iOS stopped it, and nothing goes to the cloud instead.
            failedSentence = {
                if (turn.path == SpokenQuestionPath.AUDIO_LOCAL && environment.inputs().inBackground) texts.modelStoppedInBackground else texts.questionFailed
            },
            scope = scope,
        )
        val brain = when (turn.path) {
            SpokenQuestionPath.AUDIO_PRO -> IosProSpokenBrain(
                relay = environment.relay,
                model = inputs.proQuestionsModel.orEmpty(),
                prompts = prompts,
                conversation = conversation,
                texts = texts,
                turn = turn,
                readFile = environment::readFile,
                fileExists = environment::fileExists,
                heardOverride = { heard, reply -> heardOverride(turn, heard, reply) },
            )
            SpokenQuestionPath.AUDIO_LOCAL -> IosLocalSpokenBrain(
                model = environment.localModel,
                prompts = prompts,
                transcribe = { environment.transcribe(it) },
                // Android keeps the engine session between turns; the app keeps this conversation (follow-ups).
                conversation = conversation,
                transcribeHeard = { environment.transcribeOnDevice(it) },
                fileExists = environment::fileExists,
                scope = scope,
            )
            SpokenQuestionPath.TRANSCRIPT -> error("The transcript path does not use the spoken flow")
        }.let { model ->
            object : com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionBrain by model {
                override suspend fun answerRecording(
                    audioPath: String,
                    images: List<String>,
                    extraInstruction: String?,
                    onToken: (String) -> Unit,
                ): String = (if (images.isEmpty()) takeFailedPhotoSentence(turn) else null)
                    ?: model.answerRecording(audioPath, images, extraInstruction, onToken)
            }
        }
        val microphone = IosSpokenMicrophone(
            record = { onset, followUp, earlyStart -> environment.record(onset, followUp, earlyStart, if (turn.photoQuestion) "image" else "voice") },
            // The answer's last words still play on the glasses after the synthesizer reported its end.
            followUpTailMs = speechTailMs,
            // Android 2.6.0 GlassesQuestions.warmRelayForQuestion: the relay checks the login/quota and opens the
            // connection while the question is still being spoken.
            onCaptureStarted = { if (turn.path == SpokenQuestionPath.AUDIO_PRO) IosRelayPrepare.start() },
            afterRecording = { recording ->
                environment.afterRecording(recording)
                when {
                    recording.error != null -> Unit
                    recording.path == null -> turn.notHeard = true
                    else -> {
                        // Android QuestionMicrophone.onQuestionRecorded: "Initializing local model" if a cold load follows.
                        environment.armLocalModelLoadCue()
                        output.status(
                            if (turn.path == SpokenQuestionPath.AUDIO_PRO) "Thinking… (Pro ${inputs.proQuestionsModel})"
                            else "Thinking… (on-device ${inputs.localModelName})",
                        )
                        glassesHooks().beforeAnswer()
                    }
                }
            },
            deleteFile = environment::deleteFile,
        )
        currentMicrophone = microphone
        val actions = IosSpokenActions(
            questionPhoto = { glassesHooks().photoForQuestion().also { turn.photoFailed = it == null } },
            savePhoto = environment::savePhoto,
            deleteFile = environment::deleteFile,
            keepsPhoto = conversation::keeps,
            startLive = startLive,
            say = speech::say,
            texts = texts,
            turn = turn,
            weather = localAnswers?.let { local -> { query -> weatherFor(local, query) } },
            webSearch = environment::webSearch,
            plugins = plugins,
        )
        return SpokenQuestionFlow(
            generationScope = scope,
            generationContext = EmptyCoroutineContext,
            microphone = microphone,
            brain = brain,
            actions = actions,
            speech = speech,
            events = AssistantEvents { event, detail ->
                PlatformLogger.i(ASSISTANT_TAG, "Spoken flow $event: ${detail.take(240)}")
                if (event == "spoken_decision") {
                    val route = detail.substringAfter("route=", "").substringBefore(' ')
                    if (route.isNotBlank()) {
                        turn.route = route
                        IosQuestionLatency.route(route)
                    }
                }
            },
            // The follow-up window follows the shared setting (Settings, or "ligar/desligar continuação"), read per question;
            // early start follows Android's latency switch (used only by a model on the phone, prefillBeforeVerdict).
            settings = settings.copy(listenForFollowUps = followUps(), earlyStart = !turn.photoQuestion && latencyFeatures()),
        )
    }

    /**
     * SMART pre-checks on the Pro model's `[heard]` line ([SmartPreChecks.forHeard]): the audio path has no text before
     * the model, so they run once its reply (with the line) is in, and replace the reply: shortcut management → `[ignore]`
     * and the dialogue after the turn; a photo keyword or photo command → `[camera]` (with what to ask); a voice command →
     * its prompt answered as text; time, notifications, weather → `[answer]` with the phone's own answer. Null keeps it.
     */
    private suspend fun heardOverride(turn: IosSpokenTurn, heard: String?, reply: String): String? {
        val decision = SpokenDecisionParser.parse(reply)
        val canTakePhoto = glassesHooks().canTakeQuestionPhoto()
        val route = decision.route.takeIf { decision.tagged }
        val check = SmartPreChecks.forHeard(heard, route, shortcuts, localAnswers, canTakePhoto) ?: return null
        PlatformLogger.i(ASSISTANT_TAG, "SMART (audio, heard): ${check.description}; the model said [${decision.route.tag}]")
        val replacement = when (check) {
            is SmartPreCheck.Manage -> {
                turn.pendingManagement = check.action
                "[ignore]"
            }
            is SmartPreCheck.Command -> {
                val shortcut = check.match.shortcut
                val ask = VoiceShortcutTexts(environment.languageTag()).withDetail(shortcut.prompt ?: defaultImageQuestion(), check.match.context)
                when {
                    shortcut.photo && canTakePhoto -> {
                        turn.shortcutInstruction = shortcutNote(ask)
                        "[camera]"
                    }
                    answerText != null -> answerText.invoke(ask).takeUnless { it.isBlank() || it.startsWith("Error:") }?.let { "[answer] $it" }
                    else -> null
                }
            }
            is SmartPreCheck.Photo -> {
                turn.shortcutInstruction = shortcutNote(check.match.question ?: defaultImageQuestion())
                "[camera]"
            }
            is SmartPreCheck.Local -> {
                val local = localAnswers?.answer(check.intent) ?: return null
                turn.heardLocal.complete(local)
                if (local.chatText != local.spoken) turn.chatAnswer = local.chatText
                "[answer] ${local.spoken}"
            }
            is SmartPreCheck.Web -> null
            is SmartPreCheck.FollowUps -> {
                SpokenFollowUps.setEnabled(check.on)
                "[answer] ${SpokenFollowUps.confirmation(check.on, environment.languageTag())}"
            }
        }
        IosQuestionLatency.route("heard-" + when (check) {
            is SmartPreCheck.Manage -> "shortcuts"
            is SmartPreCheck.Command -> "command"
            is SmartPreCheck.Photo -> "explicit-photo"
            is SmartPreCheck.Local -> "local-${check.intent.label}"
            is SmartPreCheck.Web -> "web"
            is SmartPreCheck.FollowUps -> "follow-ups"
        })
        return replacement
    }

    /** The answer turn's note: what the user's photo keyword or voice command asks about the photo. */
    private fun shortcutNote(ask: String) =
        "The user's words were a photo command. Answer this about the photo from the glasses camera: \"$ask\""

    /** The phone's weather for a `[search]` query about the weather here (the on-device model has no `[heard]` line). */
    private suspend fun weatherFor(local: AssistantLocalAnswers, query: String): LocalAnswer? {
        val intent = local.match(query) as? LocalIntent.Weather ?: return null
        return local.answer(intent)
    }

    /** A management phrase heard on the audio path: the dialogue, then its last sentence on the answer route. */
    private suspend fun runPendingManagement(turn: IosSpokenTurn) {
        val action = turn.pendingManagement ?: return
        val book = shortcuts ?: return
        val dialogueVoice = environment.dialogueVoice ?: return
        val final = VoiceShortcutDialogue(book, dialogueVoice, defaultImageQuestion, log = { PlatformLogger.i(ASSISTANT_TAG, "SMART: $it") }).run(action)
        environment.usePlaybackRoute()
        val stream = environment.audioOut.stream { glassesHooks().beforeFirstChunk() }
        try {
            stream.append(final)
            stream.finish()
        } catch (failure: Throwable) {
            stream.cancel()
            throw failure
        }
        turn.answer = final
    }

    /**
     * GlassesAssistant.runSpokenQuestion: the flow, then the speech tail; always (also when replaced by a new
     * question) the glasses leave AI mode and the audio session is released (unless Live took it over), the answer
     * goes to the Glasses chat and the turn's latency line is logged.
     */
    suspend fun runTurn(flow: SpokenQuestionFlow) {
        output.status("Listening… ask your question")
        runWrapped(current) { flow.run() }
    }

    /** [block] (a flow's turn), then the speech tail; always the glasses release, the audio session, the chat entry. */
    private suspend fun runWrapped(turn: IosSpokenTurn?, block: suspend () -> Unit) {
        val hooks = glassesHooks()
        var outcome = "cancelled"
        try {
            block()
            turn?.let { runPendingManagement(it) }
            environment.awaitSpeechDone()
            // Android parity (GlassesAssistantSettings.speechTailMs): the glasses play the last words after the
            // synthesizer reported the end; the AI-mode release must not cut them off.
            delay(speechTailMs)
            outcome = turn?.outcome() ?: "done"
        } finally {
            withContext(NonCancellable) {
                environment.disarmLocalModelLoadCue()
                environment.questionActivity()
                runCatching { hooks.afterAnswer() }.onFailure { PlatformLogger.w(ASSISTANT_TAG, "Glasses AI-mode release failed: ${it.message}") }
                if (turn?.liveStarted == true) {
                    PlatformLogger.i(ASSISTANT_TAG, "Spoken question opened Live: the audio session stays with Live")
                } else {
                    environment.releaseAudio()
                }
                val answer = turn?.answer
                if (answer != null) {
                    output.status(answer)
                    runCatching { output.saveAnswer(turn.chatQuestion(), turn.chatAnswer ?: answer, turn.photo) }
                        .onFailure { PlatformLogger.w(ASSISTANT_TAG, "Spoken answer not saved: ${it.message}") }
                } else if (turn?.notHeard == true) {
                    output.status("No question heard")
                }
                IosQuestionLatency.finish(outcome)
                if (current === turn) current = null
            }
        }
    }

    private companion object {
        const val SPEECH_TAIL_MS = 500L
    }
}

/** The native plugins as the spoken questions see them (Android PluginVoiceCommands.offered / running / run). */
internal interface IosSpokenPlugins {
    fun offered(): Set<com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceRoute>

    fun running(): Set<com.fersaiyan.cyanbridge.shared.plugins.PluginVoiceRoute>

    /** Runs a plugin tag's command; the sentence to say, or null for a route that is not a plugin's. */
    suspend fun run(
        route: com.fersaiyan.cyanbridge.shared.assistant.SpokenRoute,
        command: com.fersaiyan.cyanbridge.shared.assistant.PluginCommand?,
    ): String?
}
