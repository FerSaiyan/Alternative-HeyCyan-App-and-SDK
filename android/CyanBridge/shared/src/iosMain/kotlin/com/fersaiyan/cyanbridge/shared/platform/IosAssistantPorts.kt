package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ai.ChatAiService
import com.fersaiyan.cyanbridge.shared.ai.ChatMessage
import com.fersaiyan.cyanbridge.shared.ai.ImageAiService
import com.fersaiyan.cyanbridge.shared.assistant.AssistantBrain
import com.fersaiyan.cyanbridge.shared.assistant.AssistantGlassesHooks
import com.fersaiyan.cyanbridge.shared.assistant.AssistantSpeechStream
import com.fersaiyan.cyanbridge.shared.assistant.AssistantVoice
import com.fersaiyan.cyanbridge.shared.assistant.HeardQuestion
import com.fersaiyan.cyanbridge.shared.assistant.QuestionRoutingSetting
import com.fersaiyan.cyanbridge.shared.assistant.SpokenDecisionParser
import com.fersaiyan.cyanbridge.shared.assistant.SpokenRoute
import com.fersaiyan.cyanbridge.shared.assistant.TranscriptVisionIntent
import com.fersaiyan.cyanbridge.shared.assistant.VisionReplyPolicy
import com.fersaiyan.cyanbridge.shared.ble.VendorAiSpeakMode
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesBridge
import com.fersaiyan.cyanbridge.shared.ble.VendorGlassesMode
import com.fersaiyan.cyanbridge.shared.ble.awaitAiSpeakMode
import com.fersaiyan.cyanbridge.shared.ble.awaitModeAccepted
import com.fersaiyan.cyanbridge.shared.ui.sharedDefaultImageQuestion

/** Speech recognition and synthesis for the glasses assistant on iOS. */
internal object IosAssistantVoice : AssistantVoice {
    override suspend fun listen(initialTimeoutMs: Long): String? =
        IosVoiceQuestion.ask(initialTimeoutMs).also { IosQuestionLatency.mark(QuestionLatencyStage.RECORDING_END) }

    /** A follow-up is a new turn in the log; with the screen off it opens the glasses' microphone at once. */
    override suspend fun listenForFollowUp(initialTimeoutMs: Long): String? {
        IosQuestionLatency.begin("follow-up")
        IosQuestionLatency.step("follow-up window")
        return IosVoiceQuestion.ask(initialTimeoutMs, followUp = true).also { heard ->
            IosQuestionLatency.mark(QuestionLatencyStage.RECORDING_END)
            if (!heard.isNullOrBlank()) {
                // Free cloud: a follow-up in the open conversation is not counted as a new question (FreeCloudFollowup).
                IosFreeCloud.markNextContinues()
                IosLocalModelLoadCue.arm()
            }
        }
    }

    /**
     * With "Answer only my voice": another voice is not transcribed by a server or answered. Once a question was heard
     * (or a photo question's silence asks for the description), "Initializing local model" is armed (Android
     * QuestionMicrophone.onQuestionRecorded).
     */
    override suspend fun listenChecked(initialTimeoutMs: Long, flow: String): HeardQuestion =
        IosVoiceQuestion.askChecked(initialTimeoutMs, flow).also { heard ->
            IosQuestionLatency.mark(QuestionLatencyStage.RECORDING_END)
            if (heard is HeardQuestion.Text || (flow == "image" && heard is HeardQuestion.Silence)) IosLocalModelLoadCue.arm()
        }

    override fun stopSpeaking() = IosChatPlatform.stopSpeaking()

    /** The wait cue after a question plays as a short closing tone ([SPOKEN_WAIT_CUE]); other text is spoken. */
    override fun say(text: String) = IosQuestionCues.say(text)

    override fun waitCue(): String = IosChatPlatform.waitCue()

    override fun questionCue(): String = IosChatPlatform.questionCue()

    override fun usePlaybackRoute() = IosRecordingGuard.usePlaybackRoute()

    /** The voice shortcut dialogue: its questions play on the route that is up (the glasses' HFP after listening). */
    override fun notHeardCue(): String =
        if (IosVoiceQuestion.permissionMissing) IosSpokenTexts(platformLanguageTag()).speechPermission else super.notHeardCue()

    override suspend fun speakAndWait(text: String) = IosChatPlatform.speak(text)

    override suspend fun listenFor(initialTimeoutMs: Long, maxDurationMs: Long): String? =
        IosVoiceQuestion.ask(initialTimeoutMs, maxDurationMs, dialogue = true)

    /** The end of a transcript-path turn (GlassesAssistant releases audio after every answer): its latency line. */
    override fun releaseAudio() {
        IosRecordingGuard.releaseAudio()
        IosQuestionLatency.finish("transcript turn ended")
        // Android GlassesQuestions.finish: a later load (chat, Keep AI ready) stays silent.
        IosLocalModelLoadCue.disarm()
        IosModelResidency.questionActivity()
    }

    override fun streamingSpeech(beforeFirstChunk: suspend () -> Unit): AssistantSpeechStream =
        IosStreamingSpeech(beforeFirstChunk)
}

/**
 * The selected on-device model, unless Pro, free cloud ([IosFreeCloud]: no usable model and no plan), a custom remote
 * provider or the relay should answer.
 */
internal class IosAssistantBrain(
    private val chatAiService: ChatAiService,
    private val imageAiService: ImageAiService,
) : AssistantBrain {
    private val useLocalModel: Boolean
        get() = IosLocalModels.isActive && !IosRemoteModelSettings.isActive && !IosFreeCloud.relayAnswers

    /** The photo answered last: a follow-up about the same photo is no new free cloud question. */
    private var lastImage: ByteArray? = null

    override suspend fun preload() {
        IosModelResidency.questionActivity()
        // Pro: the relay checks the account and warms up while the user is still speaking (Android RelayPrepare).
        // Free cloud: the account its free questions are counted on is created on first use, the relay prepares, and
        // the day's offer appears (Android GlassesQuestions.warmRelayForQuestion).
        if (useLocalModel) {
            IosLocalModels.preload()
        } else if (IosProRouting.isActive) {
            IosRelayPrepare.start()
        } else if (IosFreeCloud.isActive) {
            IosFreeCloud.onQuestionStarting()
        }
    }

    override suspend fun answerImage(image: ByteArray, question: String, onToken: (String) -> Unit): String {
        IosPhotoQuestionWait.end() // The photo is here: a failure reported later is about another one.
        return answerOrKeep(question, image, onToken) { describePhoto(image, question, onToken) }
    }

    private suspend fun describePhoto(image: ByteArray, question: String, onToken: (String) -> Unit): String =
        if (useLocalModel) {
            IosQuestionLatency.step("model request: photo + question (on-device)")
            IosLocalModels.describeImage(image, question, firstTokenMarked(onToken))
        } else if (IosFreeCloud.relayAnswers) {
            // Pro (and free cloud) streams the answer (Android 2.6.0 ImageQuestionFlow); a whole reply still gets the apology rule.
            val free = !IosProRouting.isActive
            // Free cloud: a follow-up about the same photo continues the conversation (Android ImageQuestionFlow.offerFollowUp).
            if (free && image === lastImage) IosFreeCloud.markNextContinues()
            lastImage = image
            IosQuestionLatency.step("model request: photo (${image.size} bytes) + question (${if (free) "free cloud" else "Pro"}, streamed)")
            var streamed = false
            val forward = firstTokenMarked(onToken)
            IosProRelay.analyzeImage(image, question, "image/jpeg") { delta ->
                streamed = true
                forward(delta)
            }.let { reply ->
                if (streamed || reply.startsWith("Error:")) reply else VisionReplyPolicy.relayReply(reply, detectVisionFailure = true).spoken
            }
        } else {
            // Like Android's relay answers: an empty or "please upload the image" reply becomes a short apology.
            IosQuestionLatency.step("model request: photo (${image.size} bytes) + question (cloud)")
            imageAiService.analyzeImage(image, question).let { reply ->
                if (reply.startsWith("Error:")) reply else VisionReplyPolicy.relayReply(reply, detectVisionFailure = true).spoken
            }
        }.also { IosQuestionLatency.mark(QuestionLatencyStage.FIRST_TOKEN) }

    override suspend fun answerText(question: String, onToken: (String) -> Unit): String {
        IosQuestionLatency.step("model request: question" + if (useLocalModel) " (on-device)" else if (IosFreeCloud.isActive) " (free cloud)" else " (cloud)")
        return if (useLocalModel) {
            answerOrKeep(question, image = null, onToken) { answerOnDevice(question, firstTokenMarked(onToken)) }
        } else if (IosFreeCloud.relayAnswers) {
            IosProRelay.chat(memoryTurn(question) + ChatMessage("user", question), glassesQuestionsModel(), firstTokenMarked(onToken))
        } else {
            chatAiService.chat(memoryTurn(question) + ChatMessage("user", question), glassesQuestionsModel()).message.content
        }.also { IosQuestionLatency.mark(QuestionLatencyStage.FIRST_TOKEN) }
    }

    /**
     * The on-device model takes the memory in its system prompt (LiteRT-LM takes no other system turn), like Android's
     * local transcript questions. When it has to wait for the app, [IosLocalModels.chat] decides: the cloud if a user
     * setting allows it, else [IosLocalModels.OnDeviceModelWaits] ([answerOrKeep]).
     */
    private suspend fun answerOnDevice(question: String, onToken: (String) -> Unit): String =
        try {
            IosLocalModels.generateSpoken(
                systemPrompt = listOf(IosLocalAgentMemory.forTranscript(question, onDevice = true), IosLocalModels.systemPrompt)
                    .filter { it.isNotBlank() }.joinToString("\n\n"),
                text = question,
                audioPath = null, imagePath = null, imageNote = null, maxTokens = null,
                onToken = onToken,
            ).ifBlank { error("The model returned an empty reply") }
        } catch (waits: IosLocalModels.OnDeviceModelWaits) {
            IosLocalModels.chat(memoryTurn(question) + ChatMessage("user", question), onToken = onToken)
        }

    /**
     * Runs [answer]; when the on-device model has to wait for the app (iPhone locked, GPU model, no cloud answers allowed),
     * the question is kept for when the app opens and the glasses say so. Nothing is sent to the cloud.
     */
    private suspend fun answerOrKeep(question: String, image: ByteArray?, onToken: (String) -> Unit, answer: suspend () -> String): String =
        try {
            answer()
        } catch (waits: IosLocalModels.OnDeviceModelWaits) {
            IosLockedQuestions.keep(question, image).also(onToken)
        }

    /**
     * What the app knows about the user, as a system turn for a cloud answer (Android: the transcript questions'
     * memory-aware prompt): only with Settings ▸ Pro ▸ "Use my memory with cloud models" on and the memory vault unlocked.
     */
    private fun memoryTurn(question: String): List<ChatMessage> =
        IosLocalAgentMemory.forTranscript(question, onDevice = false)
            .takeIf { it.isNotBlank() }
            ?.let { listOf(ChatMessage("system", it)) }
            .orEmpty()

    /**
     * The routing / no-web note as a system turn before the question (the relay forwards system messages after the Pro
     * instructions, as Android's RelayConversation does). The on-device model gets the plain question: its own system
     * prompt stays, and the keyword classifier is its camera check.
     */
    override suspend fun answerTextWithInstruction(question: String, instruction: String, onToken: (String) -> Unit): String {
        if (useLocalModel) return answerText(question, onToken)
        // One system turn, memory first (AssistantSystemPrompt's order).
        val system = (memoryTurn(question).map { it.content } + instruction).joinToString("\n\n")
        val messages = listOf(ChatMessage("system", system), ChatMessage("user", question))
        val free = IosFreeCloud.isActive
        IosQuestionLatency.step("model request: question with the SMART instruction (${if (free) "free cloud" else "cloud"})")
        val reply = if (IosFreeCloud.relayAnswers) {
            IosProRelay.chat(messages, glassesQuestionsModel(), firstTokenMarked(onToken))
        } else {
            chatAiService.chat(messages, glassesQuestionsModel()).message.content
        }
        // Free cloud: the `[camera]` answer is the second request of the same question (Android
        // AndroidSpokenQuestionPorts.answerRecording), so the relay does not count it again (FreeCloudFollowup).
        if (free && SpokenDecisionParser.routeOf(reply) == SpokenRoute.CAMERA) IosFreeCloud.markNextContinues()
        return reply.also { IosQuestionLatency.mark(QuestionLatencyStage.FIRST_TOKEN) }
    }

    /**
     * The model decides `[camera]` / `[live]` with the answer when the relay or Pro answers (not on-device, not a custom
     * server), with Settings ▸ Question routing on SMART; Classic keeps the keyword classifier (Android's transcript
     * router) as the only camera check.
     */
    override fun routesTextQuestions(): Boolean =
        SMART_MODEL_ROUTING && !QuestionRoutingSetting.isClassic() && !useLocalModel &&
            (IosFreeCloud.relayAnswers || !IosRemoteModelSettings.isActive)

    /**
     * Pro: the Questions model answers every glasses question, also a transcribed one (Android
     * AssistantProviderQueries); auto or a Live model leave it to the Requests model. Null outside Pro.
     */
    private fun glassesQuestionsModel(): String? = when {
        IosProRouting.isActive -> IosProSettingsStore.imageQuestionsModel
        IosFreeCloud.isActive -> IosFreeCloud.MODEL // free cloud: the relay's cheap router, never the Pro choice
        else -> null
    }

    /** Streams [onToken] and marks the turn's first token (IosQuestionLatency; relay replies are marked on arrival). */
    private fun firstTokenMarked(onToken: (String) -> Unit): (String) -> Unit {
        var first = true
        return { piece ->
            if (first) {
                first = false
                IosQuestionLatency.mark(QuestionLatencyStage.FIRST_TOKEN)
            }
            onToken(piece)
        }
    }

    override fun defaultImageQuestion(): String = sharedDefaultImageQuestion()
}

/**
 * HeyCyan glasses through QCSDK. Like Android, answers only release the glasses' AI voice mode at the end
 * (SPEECH_RECOGNITION_STOP, Android glassesControl [02 01 0b]); without it the camera button stops reporting
 * photos until a restart.
 *
 * The QCSDK AI-speak indicator modes (THINKING_START/STOP, START/STOP) are off: Android never sends them, and
 * on a HeyCyan M02 (iPhone 13, 2026-11-25) they made the glasses play their own tone in the middle of the
 * answer (device notify 0x0c, "voice broadcast paused"), ducking the speech. They were removed for the same
 * reason in ea0887cd/596c42ee and came back with the shared-assistant refactor (03343cca).
 *
 * SMART "Hey Cyan": with [questionPhoto], a spoken question about the view ([TranscriptVisionIntent])
 * gets one AI photo from the glasses and is answered about it; every decision is logged.
 */
internal class QcsdkAssistantHooks(
    private val bridge: VendorGlassesBridge,
    private val sendAiSpeakModes: Boolean = SEND_AI_SPEAK_MODES,
    /** Takes one AI photo for a spoken question (IosHeyCyanGlasses); null keeps spoken questions voice-only. */
    private val questionPhoto: (suspend () -> ByteArray?)? = null,
    /** Why the last photo failed, to say (IosHeyCyanGlasses: low battery). */
    private val photoProblem: () -> String? = { null },
) : AssistantGlassesHooks {
    override suspend fun beforeAnswer() {
        setSpeakMode(VendorAiSpeakMode.THINKING_START)
    }

    override suspend fun beforeFirstChunk() {
        setSpeakMode(VendorAiSpeakMode.THINKING_STOP)
        setSpeakMode(VendorAiSpeakMode.START)
    }

    override suspend fun afterAnswer() {
        setSpeakMode(VendorAiSpeakMode.THINKING_STOP)
        setSpeakMode(VendorAiSpeakMode.STOP)
        releaseAiMode()
    }

    /** Logged so a glasses tone can be matched against IosSpeech start/finish in the console log. */
    private suspend fun setSpeakMode(mode: Int) {
        if (!sendAiSpeakModes) return
        PlatformLogger.i("IosGlassesAssistant", "AI speak mode -> $mode")
        bridge.awaitAiSpeakMode(mode)
    }

    override suspend fun onNoQuestion() {
        releaseAiMode()
    }

    override fun photoQuestionIs(ask: String) = IosQuestionPhotoPrefetch.hintQuestion(ask)

    override fun photoTakenAtWake(): Boolean = IosQuestionPhotoPrefetch.everyQuestion && questionPhoto != null

    override fun wantsPhotoFor(question: String): Boolean {
        IosQuestionPhotoPrefetch.hintQuestion(question)
        if (questionPhoto == null || !SMART_SPOKEN_QUESTIONS) return false
        if (IosQuestionPhotoPrefetch.everyQuestion) {
            PlatformLogger.i(ASSISTANT_TAG, "SMART: camera for \"$question\" (photo with every question)")
            IosQuestionLatency.step("SMART: camera (photo with every question)")
            IosQuestionLatency.route("wake-photo")
            return true
        }
        return questionWantsPhoto(question)
    }

    override suspend fun photoForQuestion(): ByteArray? = questionPhoto?.invoke()

    override fun canTakeQuestionPhoto(): Boolean = questionPhoto != null && SMART_SPOKEN_QUESTIONS

    override fun photoProblemCue(): String? = photoProblem()

    /** Leaves the glasses' AI voice mode, or the camera button stops reporting photos. True when the glasses accepted. */
    suspend fun releaseAiMode(): Boolean {
        val released = bridge.awaitModeAccepted(VendorGlassesMode.SPEECH_RECOGNITION_STOP)
        PlatformLogger.i("IosGlassesAssistant", "Glasses AI mode released=$released")
        return released
    }
}

/** Android parity: off. Flip to compare on a device; every mode change is then logged. */
private const val SEND_AI_SPEAK_MODES = false

/** SMART "Hey Cyan": spoken questions about the view take a glasses photo. False answers all of them by voice. */
internal const val SMART_SPOKEN_QUESTIONS = true

/**
 * SMART transcript routing by the model (relay / Pro): the question goes with a short routing note and the reply is the
 * answer or `[camera]` / `[live]`. False keeps the keyword classifier as the only camera check on the transcript path.
 */
internal const val SMART_MODEL_ROUTING = true
