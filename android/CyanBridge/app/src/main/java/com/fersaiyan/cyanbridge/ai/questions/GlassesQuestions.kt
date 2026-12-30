package com.fersaiyan.cyanbridge.ai.questions

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs as AutomationPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionRelayClient
import com.fersaiyan.cyanbridge.ai.AiQuestionForegroundService
import com.fersaiyan.cyanbridge.ai.AiWakeWordPreferences
import com.fersaiyan.cyanbridge.ai.image.ImageQuestionSource
import com.fersaiyan.cyanbridge.ai.image.ImageQuestionSourcePolicy
import com.fersaiyan.cyanbridge.ai.image.ImageThumbnailQuality
import com.fersaiyan.cyanbridge.ai.router.AssistantTestKind
import com.fersaiyan.cyanbridge.ai.router.AssistantTestReadiness
import com.fersaiyan.cyanbridge.ai.router.QuestionRoutingPrefs
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.shared.settings.QuestionRoutingMode
import com.fersaiyan.cyanbridge.ai.router.RelayPrepare
import com.fersaiyan.cyanbridge.ai.router.FreeCloudOffer
import com.fersaiyan.cyanbridge.ai.router.FreeCloudRoute
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionDefaults
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.bridge.core.DisplayCommand
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridge
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager
import com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider
import com.fersaiyan.cyanbridge.localmodels.readiness.ProOfferNotice
import com.fersaiyan.cyanbridge.localmodels.session.LocalModelLoadAnnouncer
import com.fersaiyan.cyanbridge.shared.ai.GlassesAssistantRoute
import com.fersaiyan.cyanbridge.shared.ai.GlassesAssistantRoutingPolicy
import com.fersaiyan.cyanbridge.shared.assistant.AssistantQuestionRouting
import com.fersaiyan.cyanbridge.shared.assistant.WakeQuestion
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfile
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadiness
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.ui.main.GlassesSessionGuard
import com.fersaiyan.cyanbridge.ui.main.assistantSetupBlockingMessage
import com.oudmon.ble.base.communication.LargeDataHandler
import com.fersaiyan.cyanbridge.shared.assistant.QuestionProblem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/** Foreground and lock-screen steps around a question. */
internal interface QuestionForegroundWork {
    fun prepareForLockScreen()

    /** Shows over the lock screen and asks to dismiss the keyguard (voice questions). */
    fun wakeScreen()

    fun begin(status: String)

    fun finish()

    /** Once the question is recorded: "Initializing local model" if a cold load follows. */
    fun armLocalModelLoadCue()
}

/**
 * The glasses questions on Android: image questions (glasses AI-photo button, dashboard test,
 * wake words), spoken questions (Classic transcript route or the shared decision-model flow) and
 * the external routes (phone assistant, Tasker, Gemini Live). Process-wide: the main screen
 * attaches as [GlassesQuestionHost] for permissions, dialogs and its devices, and glasses buttons
 * can start questions without it ([askByVoiceInBackground], [askAboutPhotoInBackground]).
 */
internal class GlassesQuestions private constructor(context: Context) : QuestionEnvironment, QuestionForegroundWork {
    override val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile override var host: GlassesQuestionHost? = null
        private set

    override val context: Context get() = host?.activity ?: appContext

    @Volatile private var hostScope = newScope()
    override val scope: CoroutineScope get() = hostScope

    /** Outlives the main screen: background starts, display updates and command-timeout warnings. */
    private val processScope = newScope()

    val speaker: AssistantSpeaker = AssistantSpeaker(appContext)
    private val guard: GlassesSessionGuard = GlassesSessionGuard(appContext, ::selectedProfile, processScope)

    /** The dashboard's assistant mode, read from preferences when the screen is created. */
    @Volatile var assistantMode: GlassesAssistantMode = AutomationPrefs.getGlassesAssistantMode(appContext)

    private val microphone: QuestionMicrophone = QuestionMicrophone(
        context = appContext,
        speaker = speaker,
        scope = { scope },
        languageTag = ::languageTag,
        // HeyCyan A/B (debug): questions record from the glasses' own stream, SCO as fallback.
        deviceAudio = { QuestionMicrophone.questionAudioProfile(appContext) },
        onQuestionRecorded = ::armLocalModelLoadCue,
        audioGoesToModel = { voice.questionAudioGoesToModel() },
        onCaptureStarted = ::warmRelayForQuestion,
        awaitGlassesQuiet = { audioStop.awaitQuiet() },
    )
    private val providers: AssistantProviderQueries = AssistantProviderQueries({ context }, ::languageTag)
    private val live: GeminiLiveQuestions = GeminiLiveQuestions(this, ::currentRoute, ::languageTag)
    val external: ExternalAssistantHandoff = ExternalAssistantHandoff(
        env = this,
        speaker = speaker,
        route = ::currentRoute,
        stopGlassesAiAudio = ::stopGlassesAiAudio,
        wakeScreen = ::wakeScreen,
        prepareForLockScreen = ::prepareForLockScreen,
        watchScope = processScope,
    )
    private val audioStop = GlassesAudioStop(
        acquire = guard::acquireBackgroundGlassesCommand,
        command = { onAnswer ->
            LargeDataHandler.getInstance().glassesControl(byteArrayOf(0x02, 0x01, 0x0b)) { _, _ -> onAnswer() }
        },
        watch = { permit -> guard.warnIfBackgroundGlassesCommandTimesOut(permit) },
    )
    val imageCapture: ImageQuestionCapture =
        ImageQuestionCapture(this, guard, { imageFlow }, this, awaitAudioStop = { audioStop.awaitAnswered() })
    val imageFlow: ImageQuestionFlow = ImageQuestionFlow(
        env = this,
        capture = { imageCapture },
        speaker = speaker,
        microphone = microphone,
        providers = providers,
        live = live,
        external = external,
        foreground = this,
        route = ::currentRoute,
        spokenQuestionProvider = { voice.spokenQuestionProvider() },
        stopGlassesAiAudio = ::stopGlassesAiAudio,
        cancelLocalStreamingSpeech = ::cancelLocalStreamingSpeech,
        languageTag = ::languageTag,
        startLocalAgent = { goal -> voice.startLocalAgentFromVoice(goal) },
        requestDecisionPhoto = { voice.requestDecisionPhoto() },
    )
    private val voice: VoiceQuestionFlow = VoiceQuestionFlow(
        env = this,
        speaker = speaker,
        microphone = microphone,
        providers = providers,
        live = live,
        external = external,
        imageFlow = imageFlow,
        imageCapture = imageCapture,
        foreground = this,
        route = ::currentRoute,
        isGlassesCommandBlocked = guard::isGlassesCommandBlocked,
        isImageQuestionWorkActive = ::isImageQuestionWorkActive,
        stopGlassesAiAudio = ::stopGlassesAiAudio,
        cancelLocalStreamingSpeech = ::cancelLocalStreamingSpeech,
        languageTag = ::languageTag,
    )

    init {
        speaker.answerShown = { text ->
            showAnswerOnDisplay(text)
            // Accessible mode's "Last answer" and "All answers" (a repeat of the same text is merged).
            com.fersaiyan.cyanbridge.shared.assistant.AssistantAnswerLog.record(text)
        }
        SpokenSystemTurnPrimer.registerPackageWatcher(appContext)
        com.fersaiyan.cyanbridge.localagent.memory.LocalAgentMemoryStore.onSpokenMemoryWritten = SpokenSystemTurnPrimer::onMemoryChanged
    }

    /**
     * Primes the current decision system turn (with or without [phone]) in the loaded local model, in the background
     * (SpokenSystemTurnPrimer). A question in flight runs first.
     */
    /** As [primeSpokenSystemTurn], waiting for it (the preparation step saves the CPU prime to disk this way). */
    suspend fun primeSpokenSystemTurnNow() {
        runCatching {
            com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider()
                .primeSpokenSystemTurn(appContext, providers.spokenDecisionSystemTurn())
        }.onFailure { Log.w("SpokenSystemTurn", "System turn not primed: ${it.message}") }
    }

    fun primeSpokenSystemTurn() {
        // Free cloud chosen on the weak-phone screen: a model the chat or a plugin loaded is not primed for questions.
        if (com.fersaiyan.cyanbridge.ai.router.FreeCloudRoute.loadDeferred(appContext)) return
        CoroutineScope(Dispatchers.IO).launch {
            runCatching {
                com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider()
                    .primeSpokenSystemTurn(appContext, providers.spokenDecisionSystemTurn())
            }.onFailure { Log.w("SpokenSystemTurn", "System turn not primed: ${it.message}") }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // The main screen
    // ---------------------------------------------------------------------------------------------

    /** The main screen was created: it hosts the questions and owns the speech engine. */
    fun attachHost(host: GlassesQuestionHost) {
        this.host = host
        assistantMode = AutomationPrefs.getGlassesAssistantMode(host.activity)
    }

    /** Creates the speech engine on the screen (it used to be the screen's own engine). */
    fun startSpeech(host: GlassesQuestionHost) {
        speaker.start(host.activity)
    }

    /** The screen is being destroyed: its questions end, as they did with its lifecycle scope. */
    fun onHostDestroying(host: GlassesQuestionHost) {
        if (this.host !== host) return
        hostScope.cancel()
        hostScope = newScope()
        cancelLocalStreamingSpeech("activity destroyed")
        // Cancelling the screen's scope closes a listening question's audio session, which
        // restores the Bluetooth route unless another session (a meeting, Live) still uses it.
        val voiceQueryWasActive = voice.voiceQueryInProgress.getAndSet(null) != null
        if (voiceQueryWasActive) finish()
    }

    /** After the screen's own teardown: its speech engine stops. */
    fun detachHost(host: GlassesQuestionHost) {
        if (this.host !== host) return
        speaker.shutdown()
        this.host = null
    }

    override fun runOnUiThread(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else mainHandler.post(block)
    }

    // ---------------------------------------------------------------------------------------------
    // Routing state
    // ---------------------------------------------------------------------------------------------

    /**
     * Pro answers come from the relay: prepare it (check, ticket, connection) while the question is recorded or shot.
     * A free cloud question (no usable local model, no plan) first makes sure the relay account exists and brings the
     * day's download/trial offer (FreeCloudOffer).
     */
    override fun warmRelayForQuestion() {
        if (currentRoute() != GlassesAssistantRoute.PRO) return
        if (!FreeCloudRoute.active(appContext)) {
            RelayPrepare.start(appContext)
            return
        }
        DiagnosticEvents.info(DiagnosticSubsystem.QUESTION, "free cloud question")
        processScope.launch(Dispatchers.IO) {
            if (FreeCloudRoute.ensureAccount(appContext)) RelayPrepare.start(appContext)
        }
        FreeCloudOffer.onFreeQuestion(appContext, host?.activity)
    }

    /** [FreeCloudRoute]: without a usable local model and a paid plan, glasses questions use the free cloud questions. */
    fun currentRoute(): GlassesAssistantRoute =
        GlassesAssistantRoutingPolicy.resolve(
            mode = assistantMode,
            customProvider = AutomationPrefs.getProviderType(context),
            proActive = ProSubscriptionPrefs.isActiveLocally(context),
            freeCloud = FreeCloudRoute.active(appContext),
        )

    fun selectedProfile(): GlassesFamilyProfile = GlassesFamilyProfiles.forClass(DeviceProfileStore.selectedClass(appContext))

    fun languageTag(): String {
        val context = context
        return ImageQuestionPreferences.get(context).appLanguageTag.ifBlank {
            context.resources.configuration.locales[0]?.toLanguageTag().orEmpty()
                .ifBlank { Locale.getDefault().toLanguageTag() }
        }
    }

    fun isImageQuestionWorkActive(): Boolean {
        val screen = host
        return imageFlow.imageQueryInProgress.get() ||
            imageCapture.captureStarting.get() ||
            imageCapture.imageCaptureAwaitingNotification.get() ||
            imageCapture.thumbnailRequestInProgress.get() ||
            screen?.questionPhotoBlocksVoice() == true ||
            screen?.highQualityImageRequestActive == true ||
            imageFlow.parallelQuestionActive
    }

    // ---------------------------------------------------------------------------------------------
    // Entry points
    // ---------------------------------------------------------------------------------------------

    /** The dashboard's Test voice button (also the MemoMind and Mentra buttons while the screen exists). */
    fun startVoiceQuestionFromUi() {
        if (host?.showAssistantSetupIfNeeded(AssistantTestKind.VOICE) == true) {
            announceSetupIssue(AssistantTestKind.VOICE, offerPro = false)
            return
        }
        askVoiceQuestion()
    }

    /**
     * A spoken question from a button: the decision model (SMART) when the answering model hears the
     * recording, like the wake word, else the Classic transcript route.
     */
    private fun askVoiceQuestion() {
        if (QuestionRoutingPrefs.mode(appContext) != QuestionRoutingMode.CLASSIC && voice.questionAudioGoesToModel()) {
            Log.i("AIHijack", "Spoken decision question from a button (provider=${voice.spokenQuestionProvider()})")
            voice.triggerSpokenDecisionQuestion()
        } else {
            voice.triggerAssistantVoiceQuery()
        }
    }

    /** The dashboard's Test image button. */
    fun startImageQuestionFromUi() {
        if (host?.showAssistantSetupIfNeeded(AssistantTestKind.IMAGE) == true) {
            announceSetupIssue(AssistantTestKind.IMAGE, offerPro = false)
            return
        }
        if (external.showImageRequirementsWarningIfNeeded()) return
        imageCapture.handleGlassesImageButtonPressed(
            triggerCapture = true,
            sourceTag = "test_button",
            thumbnailQuality = imageCapture.pendingThumbnailQuality,
        )
    }

    /**
     * A glasses button asked a spoken question without the main screen (MemoMind, Mentra Live):
     * the same voice question as Test voice, with setup problems shown as a toast.
     */
    fun askByVoiceInBackground(source: String) {
        processScope.launch {
            Log.i("AIHijack", "Background voice question source=$source screen=${host != null}")
            if (!blockedInBackground(AssistantTestKind.VOICE, source)) runOnUiThread { askVoiceQuestion() }
        }
    }

    /** A glasses button asked about what the glasses see, without the main screen ([photo] takes it). */
    fun askAboutPhotoInBackground(source: String, photo: QuestionPhotoSource) {
        processScope.launch {
            Log.i("AIHijack", "Background image question source=$source screen=${host != null}")
            if (blockedInBackground(AssistantTestKind.IMAGE, source) || external.showImageRequirementsWarningIfNeeded()) return@launch
            imageCapture.handleGlassesImageButtonPressed(
                triggerCapture = true,
                sourceTag = "${source}_button",
                thumbnailQuality = imageCapture.pendingThumbnailQuality,
                photo = photo,
            )
        }
    }

    /** The speech engine is ready, and the route needs no setup the user must do on the screen. */
    private suspend fun blockedInBackground(kind: AssistantTestKind, source: String): Boolean {
        if (!speaker.awaitStarted()) Log.w("AIHijack", "Speech engine not ready for the background question")
        val screen = host
        if (screen != null) {
            if (!screen.showAssistantSetupIfNeeded(kind)) return false
            announceSetupIssue(kind, offerPro = true)
            return true
        }
        val message = assistantSetupBlockingMessage(appContext, currentRoute(), kind) ?: return false
        Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
        announceSetupIssue(kind, offerPro = true)
        return true
    }

    /**
     * A question that can't run because the local model isn't ready (downloading, being prepared, failed, missing,
     * or this phone can't run one): the glasses say so and the question waits. Without a paid plan, glasses questions
     * with no usable model use free cloud instead ([currentRoute], FreeCloudRoute, since 2.6.1), so what reaches here is
     * mostly a model's first preparation. On a phone that can't run a model, [offerPro] posts the Pro offer
     * (ProOfferNotice). Returns true when the question is blocked.
     */
    private fun announceSetupIssue(kind: AssistantTestKind, offerPro: Boolean): Boolean {
        val issue = AssistantTestReadiness.blockingIssue(appContext, currentRoute(), kind) ?: return false
        Log.i("AIHijack", "Question blocked (${issue.readiness ?: issue.title}); telling the glasses")
        UsageAnalytics.recorder?.questionRefused(
            if (kind == AssistantTestKind.IMAGE) UsageFeature.IMAGE_QUESTION else UsageFeature.VOICE_QUESTION,
            when (issue.readiness) {
                is LocalModelReadiness.Downloading -> "setup_model_downloading"
                LocalModelReadiness.Verifying, LocalModelReadiness.Preparing -> "setup_model_preparing"
                is LocalModelReadiness.Failed -> "setup_model_failed"
                LocalModelReadiness.NotSelected -> "setup_no_model"
                LocalModelReadiness.Unsupported -> "setup_phone_unsupported"
                LocalModelReadiness.Ready, null -> "setup_assistant"
            },
        )
        val language = languageTag()
        issue.spokenCue(language)?.let { cue ->
            Log.i("AIHijack", "Setup cue: $cue")
            speaker.speak(text = cue, languageTag = language, utteranceId = "local_model_not_ready_${System.nanoTime()}")
        }
        if (offerPro && issue.readiness == LocalModelReadiness.Unsupported) ProOfferNotice.show(appContext)
        return true
    }

    /** Wake word or AI button: a decision-model question, the voice route or a photo question. */
    fun handleAiWakeWordActivation(source: String) {
        if (host?.isAiHijackEnabled == false) return
        val route = AiWakeWordPreferences.route(appContext)
        Log.i("AIHijack", "AI wake activation source=$source route=$route")
        runOnUiThread {
            val wakeQuestion = AssistantQuestionRouting.wakeQuestion(route, QuestionRoutingPrefs.mode(appContext), voice::questionAudioGoesToModel)
            // HeyCyan's button already opened the microphone this question records from: it stays open.
            val keepsMicrophone = source == "heycyan" && wakeQuestion == WakeQuestion.SPOKEN_DECISION &&
                com.fersaiyan.cyanbridge.devices.heycyan.HeyCyanLinkTuning.keepsButtonMicrophone() &&
                !isQuestionActive() && AssistantTestReadiness.blockingIssue(appContext, currentRoute(), AssistantTestKind.VOICE) == null
            if (keepsMicrophone) {
                audioStop.onGlassesWoke()
                com.fersaiyan.cyanbridge.devices.heycyan.HeyCyanBleMicrophone.onGlassesOpened()
            } else {
                releaseGlassesWake(source)
            }
            // The same setup check as the other entry points: a local model that isn't ready makes the glasses say so.
            val kind = if (wakeQuestion == WakeQuestion.IMAGE_QUESTION) AssistantTestKind.IMAGE else AssistantTestKind.VOICE
            if (announceSetupIssue(kind, offerPro = true)) return@runOnUiThread
            // A voice question goes to the decision model whenever the answering model hears audio
            // (local Gemma 4, or an audio-capable Pro model); Settings > Question routing = Classic forces
            // the transcript router. A photo-mapped wake keeps the photo flow: photo + recording, no decision.
            when (wakeQuestion) {
                WakeQuestion.SPOKEN_DECISION -> {
                    Log.i("AIHijack", "Spoken decision question (route=$route provider=${voice.spokenQuestionProvider()})")
                    voice.triggerSpokenDecisionQuestion()
                }
                WakeQuestion.VOICE_QUESTION -> voice.triggerAssistantVoiceQuery()
                WakeQuestion.IMAGE_QUESTION -> imageCapture.handleGlassesImageButtonPressed(
                    triggerCapture = true,
                    sourceTag = "${source}_wake_word",
                    source = ImageQuestionSourcePolicy.defaultSource(),
                    thumbnailQuality = ImageQuestionSourcePolicy.defaultThumbnailQuality(),
                    offerSpokenQuestion = true,
                )
            }
        }
    }

    /** The phone answers a wake: end what the glasses started on their own (EyeVue recognition, TuneBuds AI chat). */
    private fun releaseGlassesWake(source: String) {
        when (source) {
            "eyevue" -> EyevueManager.getInstance(appContext).stopVoiceRecognition()
            // The phone answers; close the AI chat the glasses opened on their wake word.
            "tunebuds" -> com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager.getInstance(appContext).closeAiChat()
            else -> {
                if (source == "heycyan") audioStop.onGlassesWoke()
                stopGlassesAiAudio("$source wake-word route")
            }
        }
    }

    /**
     * A wake (AI button or wake word) from glasses whose events arrive in the family manager (TuneBuds, EyeVue)
     * while the main screen does not exist: Android destroyed it, or the user swiped the app away while the
     * connection stayed. Same routing as [handleAiWakeWordActivation], through the background entry points
     * (setup problems as a spoken cue and a toast). [photo] takes the family's AI photo for a photo-mapped wake.
     */
    fun handleWakeInBackground(source: String, photo: () -> QuestionPhotoSource) {
        val route = AiWakeWordPreferences.route(appContext)
        val wakeQuestion = AssistantQuestionRouting.wakeQuestion(route, QuestionRoutingPrefs.mode(appContext), voice::questionAudioGoesToModel)
        Log.i("AIHijack", "Background wake source=$source route=$route question=$wakeQuestion")
        DiagnosticEvents.info(
            DiagnosticSubsystem.QUESTION,
            "glasses wake without screen",
            mapOf("source" to source, "question" to wakeQuestion.name),
        )
        runOnUiThread { releaseGlassesWake(source) }
        val tag = "${source}_wake_word"
        when (wakeQuestion) {
            WakeQuestion.IMAGE_QUESTION -> askAboutPhotoInBackground(tag, photo())
            WakeQuestion.SPOKEN_DECISION, WakeQuestion.VOICE_QUESTION -> processScope.launch {
                if (blockedInBackground(AssistantTestKind.VOICE, tag)) return@launch
                runOnUiThread {
                    if (wakeQuestion == WakeQuestion.SPOKEN_DECISION) voice.triggerSpokenDecisionQuestion()
                    else voice.triggerAssistantVoiceQuery()
                }
            }
        }
    }

    /** The dashboard's Start Gemini Live button (also offered where no local model runs). */
    fun startLiveNow() = live.startNow()

    /** Debug builds: the glasses' AI photo button as instrumentation fires it. */
    fun debugPhotoButton() {
        imageCapture.handleGlassesImageButtonPressed(
            triggerCapture = false,
            sourceTag = "debug_photo_button",
            offerSpokenQuestion = true,
        )
    }

    /** HeyCyan's 0x02 notification: the AI photo is ready on the glasses. */
    fun onHeyCyanPhotoReady(payload: ByteArray) {
        // The glasses' AI photo button is a photo question: the same setup check as the other entry points.
        if (host?.isAiHijackEnabled != false && announceSetupIssue(AssistantTestKind.IMAGE, offerPro = true)) return
        imageCapture.onHeyCyanPhotoReady(
            payload = payload,
            isAiHijackEnabled = host?.isAiHijackEnabled ?: true,
            showImageRequirementsWarning = external::showImageRequirementsWarningIfNeeded,
        )
    }

    // Media sync callbacks (HeyCyan's Wi-Fi high-quality image).
    val pendingCaptureStartedAtMs: Long get() = imageCapture.pendingCaptureStartedAtMs
    var pendingImageQuestionSource: ImageQuestionSource
        get() = imageCapture.pendingImageQuestionSource
        set(value) {
            imageCapture.pendingImageQuestionSource = value
        }
    var thumbnailQuality: ImageThumbnailQuality
        get() = imageCapture.pendingThumbnailQuality
        set(value) {
            imageCapture.pendingThumbnailQuality = value
        }

    fun onImageReadyForQuestion(imagePath: String, source: ImageQuestionSource, transferDurationMs: Long) =
        imageFlow.onImageReadyForQuestion(imagePath, source, transferDurationMs)

    fun cancelParallelAudioQuestion() = imageFlow.cancelParallelAudioQuestion()

    fun requestImageThumbnailForQuestion(sourceTag: String) = imageCapture.requestImageThumbnailForQuestion(sourceTag)

    fun clearPendingVoiceImageQuestion(sourceTag: String) = imageFlow.clearPendingVoiceImageQuestion(sourceTag)

    fun isDecodableImageFile(file: File): Boolean = imageFlow.isDecodableImageFile(file)

    // ---------------------------------------------------------------------------------------------
    // Around a question
    // ---------------------------------------------------------------------------------------------

    override fun tellUser(problem: QuestionProblem, vararg args: Any, then: () -> Unit) {
        DiagnosticEvents.info(DiagnosticSubsystem.QUESTION, "question ended", mapOf("reason" to problem.name))
        UsageAnalytics.recorder?.questionFailed(problem.name)
        processScope.launch {
            try {
                val text = problem.text(*args)
                Log.w("AIHijack", "Telling the user: ${problem.name}")
                Toast.makeText(appContext, text, Toast.LENGTH_LONG).show()
                speaker.awaitStarted()
                speaker.speak(text, languageTag = languageTag(), utteranceId = "question_problem_${System.nanoTime()}")
            } finally {
                then()
            }
        }
    }

    /**
     * Tells HeyCyan glasses to stop their own AI audio before the app answers. Does not wait for their answer; a photo
     * does ([GlassesAudioStop.awaitAnswered]).
     */
    fun stopGlassesAiAudio(source: String) {
        if (DeviceProfileStore.selectedClass(appContext) == DeviceClass.META_RAYBAN) {
            // Meta audio is managed by DAT/Android audio routing; never send Oudmon
            // command bytes to a Meta wearable.
            Log.d("AIHijack", "Skipping HeyCyan AI-audio stop for Meta ($source)")
            return
        }
        // MoYoung glasses do not understand HeyCyan commands either.
        if (DeviceProfileStore.selectedClass(appContext) == DeviceClass.MOYOUNG_W620) return
        if (guard.isGlassesCommandBlocked(source)) return
        audioStop.send(source)
    }

    fun cancelLocalStreamingSpeech(reason: String) {
        val streaming = speaker.streaming
        if (streaming.activeSessionId == 0L) return
        Log.i("AIHijack", "Cancelling local streaming speech: $reason")
        streaming.cancelActiveStreamingResponse()
        CoroutineScope(Dispatchers.IO).launch {
            LocalModelsProvider().cancelGeneration(com.fersaiyan.cyanbridge.localmodels.provider.LocalGenerationOwner.QUESTION)
        }
    }

    override fun prepareForLockScreen() {
        val activity = host?.activity ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            activity.setShowWhenLocked(true)
            activity.setTurnScreenOn(true)
        }
    }

    override fun wakeScreen() {
        val activity = host?.activity ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            activity.setShowWhenLocked(true)
            activity.setTurnScreenOn(true)
            val keyguardManager = activity.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            keyguardManager.requestDismissKeyguard(activity, null)
        }
    }

    override fun begin(status: String) {
        // Listening plugins pause until the question is over (its answer spoken, its follow-up window closed).
        com.fersaiyan.cyanbridge.plugins.PluginQuestionPause.acquire(com.fersaiyan.cyanbridge.shared.plugins.QuestionPluginPause.QUESTION)
        AiQuestionForegroundService.start(context, status)
        // Which Pro models hear audio (relay /models), refreshed daily without delaying this question.
        if (currentRoute() == GlassesAssistantRoute.PRO && ProSubscriptionAiPrefs.audioCapableModelsStale(context)) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { ProSubscriptionRelayClient.fetchModelCatalog(appContext) }
            }
        }
    }

    override fun finish() {
        LocalModelLoadAnnouncer.shared.disarm()
        AiQuestionForegroundService.stop(context)
        com.fersaiyan.cyanbridge.plugins.PluginQuestionPause.release(com.fersaiyan.cyanbridge.shared.plugins.QuestionPluginPause.QUESTION)
    }

    /**
     * Once the question is recorded, say "Initializing local model" if this question has to wait
     * for a cold load (already running, or started later by the decision or the answer). Warm
     * models stay silent. Queued, so it never cuts off a cue that is still playing.
     */
    override fun armLocalModelLoadCue() {
        LocalModelLoadAnnouncer.shared.arm { modelId ->
            Log.i("AIHijack", "Cold load during question model=$modelId; speaking initializing cue")
            val languageTag = languageTag()
            runOnUiThread {
                speaker.speak(
                    text = ImageQuestionDefaults.initializingLocalModelCueForLanguage(languageTag),
                    languageTag = languageTag,
                    utteranceId = "initializing_local_model_${System.nanoTime()}",
                    queueMode = android.speech.tts.TextToSpeech.QUEUE_ADD,
                )
            }
        }
    }

    /** Glasses with a display show the spoken answer too (MemoMind: the teleprompter or Web Bridge text). */
    private fun showAnswerOnDisplay(text: String) {
        if (text.isBlank() || !selectedProfile().showsAssistantAnswers) return
        processScope.launch(Dispatchers.IO) {
            GlassesBridge.showText(DisplayCommand.Text(text))
                .onFailure { Log.w("AIHijack", "Answer not shown on the glasses display", it) }
        }
    }

    /** A short spoken answer: its transcript, or why there is none ([blockedByVoiceFilter]: another voice answered). */
    data class ShortAnswer(val text: String?, val blockedByVoiceFilter: Boolean, val error: String?)

    /**
     * The wearer's spoken reply to a prompt the caller already spoke (Local Agent and Studio Bridge approvals, with
     * "Answer only my voice" on): beep, record on the question microphone and route, the speaker check
     * (flow=approval), then the on-device transcript (Android's on-device recognizer on Android 13+, else Parakeet).
     * Nothing leaves the phone. Another voice gives [ShortAnswer.blockedByVoiceFilter] and no text.
     */
    suspend fun recordApprovalReply(timeoutMs: Long): ShortAnswer {
        val captured = microphone.capture(
            timeoutMs, voiceOnly = true, transcribe = true, cue = QuestionMicrophone.NO_CUE,
            announceModelLoad = false, flow = "approval",
        )
        var text = captured.text?.takeIf { captured.error == null && it.isNotBlank() }
        if (text == null && captured.error == null) captured.audioPath?.let { text = fallbackTranscript(java.io.File(it), allowRelay = false) }
        captured.audioPath?.let(microphone::deleteRecording)
        val notWearer = ImageQuestionDefaults.notWearerCueForLanguage(ImageQuestionPreferences.get(appContext).appLanguageTag)
        return ShortAnswer(text = text, blockedByVoiceFilter = captured.error != null && captured.error == notWearer, error = captured.error)
    }

    /** True when a recorded reply can be transcribed on this phone ([recordApprovalReply]); takes up to ~3 s. */
    suspend fun canTranscribeRepliesOnDevice(): Boolean {
        val language = languageTag()
        if (com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetTranscriptionProvider(appContext, NoTranscription).willUseParakeet(language)) return true
        return com.fersaiyan.cyanbridge.ai.transcription.OfflineQuestionTranscriber(appContext).installedLocale(language) != null
    }

    private suspend fun fallbackTranscript(audio: java.io.File, allowRelay: Boolean = true): String? = kotlinx.coroutines.withTimeoutOrNull(20_000L) {
        runCatching {
            val language = languageTag()
            val relay = com.fersaiyan.cyanbridge.ai.transcription.RelayAudioTranscriptionProvider(appContext)
            // Without the relay (spoken approvals) a Parakeet failure gives no transcript instead of an upload.
            val local = com.fersaiyan.cyanbridge.ai.transcription.parakeet.ParakeetTranscriptionProvider(
                appContext, if (allowRelay) relay else NoTranscription,
            )
            when {
                local.willUseParakeet(language) -> local.transcribe(audio, "audio/wav", language)
                allowRelay && currentRoute() == GlassesAssistantRoute.PRO -> relay.transcribe(audio, "audio/wav", language)
                else -> null
            }
        }.onFailure { Log.w("ImageQuestionAudio", "Short answer fallback transcription failed: ${it.message}") }
            .getOrNull()?.trim()?.takeIf { it.isNotBlank() }
    }

    /**
     * A question is being recorded, decided, photographed or answered (Walking Aid holds its narration meanwhile).
     */
    fun isQuestionActive(): Boolean = microphone.isCapturing || voice.isActive() || isImageQuestionWorkActive()

    companion object {
        @Volatile private var instance: GlassesQuestions? = null

        fun get(context: Context): GlassesQuestions =
            instance ?: synchronized(this) {
                instance ?: GlassesQuestions(context).also { instance = it }
            }

        private fun newScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }
}

/** A transcription fallback that transcribes nothing (no upload). */
private object NoTranscription : com.fersaiyan.cyanbridge.ai.transcription.TranscriptionProvider {
    override val name: String = "none"
    override suspend fun transcribe(audioFile: java.io.File, mimeType: String, language: String?): String = ""
}
