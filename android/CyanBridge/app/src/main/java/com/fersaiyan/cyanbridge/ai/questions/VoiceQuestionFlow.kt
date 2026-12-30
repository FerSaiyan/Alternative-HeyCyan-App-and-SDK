package com.fersaiyan.cyanbridge.ai.questions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.agent.LocalAgentPrefs as AutomationPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks
import com.fersaiyan.cyanbridge.ai.router.AssistantIntent
import com.fersaiyan.cyanbridge.ai.router.AssistantRequest
import com.fersaiyan.cyanbridge.ai.router.AssistantRequestSource
import com.fersaiyan.cyanbridge.ai.router.CliRelayClient
import com.fersaiyan.cyanbridge.ai.router.QuestionDecisionShadow
import com.fersaiyan.cyanbridge.ai.router.QuestionRoutingPrefs
import com.fersaiyan.cyanbridge.ai.router.RelayErrorLocalizer
import com.fersaiyan.cyanbridge.localagent.LocalAgentController
import com.fersaiyan.cyanbridge.localagent.memory.RagProfile
import com.fersaiyan.cyanbridge.shared.ai.AssistantSpeechPolicy
import com.fersaiyan.cyanbridge.shared.ai.GlassesAssistantRoute
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.shared.assistant.AssistantQuestionRouting
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionFlow
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionSettings
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.settings.QuestionRoutingMode
import com.fersaiyan.cyanbridge.tasker.TaskerIntegrationManager
import com.hjq.permissions.OnPermissionCallback
import com.hjq.permissions.Permission as HjqPermission
import com.hjq.permissions.XXPermissions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.shared.ai.RelayStreamException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext

/**
 * Spoken glasses questions: the AI button's voice route (Classic: on-device transcript and the
 * transcript router, or the recording for a model that hears it), the phone agent, and the
 * decision-model questions, which run the shared [SpokenQuestionFlow] over Android ports.
 */
internal class VoiceQuestionFlow(
    private val env: QuestionEnvironment,
    private val speaker: AssistantSpeaker,
    private val microphone: QuestionMicrophone,
    private val providers: AssistantProviderQueries,
    private val live: GeminiLiveQuestions,
    private val external: ExternalAssistantHandoff,
    private val imageFlow: ImageQuestionFlow,
    private val imageCapture: ImageQuestionCapture,
    private val foreground: QuestionForegroundWork,
    private val route: () -> GlassesAssistantRoute,
    private val isGlassesCommandBlocked: (source: String) -> Boolean,
    private val isImageQuestionWorkActive: () -> Boolean,
    private val stopGlassesAiAudio: (source: String) -> Unit,
    private val cancelLocalStreamingSpeech: (reason: String) -> Unit,
    private val languageTag: () -> String,
) {
    private val context: Context get() = env.context
    val voiceQueryInProgress = AtomicReference<Any?>(null)
    private val decideOnceInProgress = AtomicBoolean(false)
    /** A spoken question (Classic or decision) is being recorded, decided or answered. */
    fun isActive(): Boolean = voiceQueryInProgress.get() != null || decideOnceInProgress.get()

    /** The model that hears a recorded question (PRO only when its questions model hears audio). */
    fun spokenQuestionProvider(): AgentProviderType =
        AssistantQuestionRouting.spokenQuestionProvider(route()) { proQuestionsModelHearsAudio() }

    fun questionAudioGoesToModel(): Boolean = AssistantQuestionRouting.questionAudioGoesToModel(
        route(),
        hasLocalAudioModel = { com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider.hasLocalAudioModel(context) },
        proQuestionsModelHearsAudio = ::proQuestionsModelHearsAudio,
    )

    private fun proQuestionsModelHearsAudio(): Boolean =
        !live.shouldUseForQuestions(AgentProviderType.PRO_SUBSCRIPTION) && ProSubscriptionAiPrefs.questionsModelHearsAudio(context)

    fun triggerAssistantVoiceQuery() {
        if (isGlassesCommandBlocked("voice-query command")) return
        val effectiveMode = external.effectiveAssistantMode()
        Log.i("AIHijack", "Triggering Voice Query for $effectiveMode")

        val currentRoute = route()
        val provider = AssistantQuestionRouting.voiceQuestionProvider(currentRoute)
        when {
            provider != null -> triggerCliRelayVoiceQuery(memoryAwareChosenProvider = true, chosenProviderType = provider)
            currentRoute == GlassesAssistantRoute.TASKER_EXTERNAL_UI -> external.triggerTaskerVoiceAutomation()
            else -> external.launchPhoneAssistant()
        }
    }

    private fun triggerCliRelayVoiceQuery(
        memoryAwareChosenProvider: Boolean = false,
        chosenProviderType: AgentProviderType? = null,
    ) {
        if (isGlassesCommandBlocked("voice-query command")) return
        if (isImageQuestionWorkActive()) {
            Log.i("AIHijack", "Ignoring voice query while an image question is active")
            Toast.makeText(context, "An image question is already active", Toast.LENGTH_SHORT).show()
            return
        }
        cancelLocalStreamingSpeech("new voice query")
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val activity = env.host?.activity
            if (activity == null) {
                // No screen to ask for the microphone from.
                microphoneRequiredToast(context)
                return
            }
            XXPermissions.with(activity)
                .permission(HjqPermission.RECORD_AUDIO)
                .request(object : OnPermissionCallback {
                    override fun onGranted(permissions: MutableList<String>, all: Boolean) {
                        if (all) {
                            triggerCliRelayVoiceQuery(memoryAwareChosenProvider, chosenProviderType)
                        } else {
                            microphoneRequiredToast(activity)
                        }
                    }

                    override fun onDenied(permissions: MutableList<String>, never: Boolean) {
                        super.onDenied(permissions, never)
                        microphoneRequiredToast(activity)
                        if (never) {
                            XXPermissions.startPermissionActivity(activity, permissions)
                        }
                    }
                })
            return
        }
        // Before anything lights the screen: the count says whether it was off.
        if (voiceQueryInProgress.get() == null) UsageAnalytics.recorder?.started(UsageFeature.VOICE_QUESTION)
        foreground.prepareForLockScreen()
        val voiceQueryToken = Any()
        if (!voiceQueryInProgress.compareAndSet(null, voiceQueryToken)) {
            Log.i("AIHijack", "Ignoring duplicate voice query while another query is active")
            Toast.makeText(context, "A voice question is already active", Toast.LENGTH_SHORT).show()
            return
        }
        foreground.begin("Listening for glasses voice question")
        // Wake up screen if locked
        foreground.wakeScreen()

        // Tell glasses to stop proprietary AI audio stream
        stopGlassesAiAudio("voice-query command")

        fun finishVoiceQueryWork() {
            if (voiceQueryInProgress.compareAndSet(voiceQueryToken, null)) {
                foreground.finish()
            }
        }

        Toast.makeText(context, "Listening for voice query…", Toast.LENGTH_SHORT).show()

        fun processVoicePrompt(prompt: String) {
            if (prompt.isBlank()) {
                UsageAnalytics.recorder?.questionFailed("not_heard")
                finishVoiceQueryWork()
                return
            }

            Toast.makeText(context, "Asking: $prompt", Toast.LENGTH_SHORT).show()

            env.scope.launch(Dispatchers.IO) {
                try {
                    val selectedProvider = chosenProviderType
                        ?: AutomationPrefs.getProviderType(context)
                    val routingProvider = if (memoryAwareChosenProvider) {
                        selectedProvider
                    } else {
                        // This legacy branch is retained only for direct callers outside the
                        // two-mode Glasses dashboard.
                        AgentProviderType.TASKER
                    }
                    val routing = providers.requestRouter.route(
                        context = context,
                        request = AssistantRequest(
                            text = prompt,
                            source = AssistantRequestSource.GLASSES_VOICE,
                        ),
                        providerType = routingProvider,
                    )
                    GlassesQuestionTestHooks.emit("route", routing.intent.name)
                    com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
                        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.QUESTION, "classic route decided",
                        mapOf("intent" to routing.intent.name, "provider" to routingProvider.toString()),
                    )
                    if (QuestionRoutingPrefs.mode(context) == QuestionRoutingMode.SHADOW) {
                        env.scope.launch(Dispatchers.Default) {
                            QuestionDecisionShadow.log(prompt, flow = "voice", classic = routing.intent)
                        }
                    }

                    when (routing.intent) {
                        AssistantIntent.ANSWER_QUESTION -> {
                            if (
                                memoryAwareChosenProvider &&
                                live.shouldUseForQuestions(selectedProvider)
                            ) {
                                withContext(Dispatchers.Main) {
                                    finishVoiceQueryWork()
                                    live.launch(prompt = prompt)
                                }
                                return@launch
                            }
                            // Pro and Local answers are spoken phrase by phrase while they stream.
                            val streams = memoryAwareChosenProvider || selectedProvider == AgentProviderType.PRO_SUBSCRIPTION
                            speakAnswer(selectedProvider.takeIf { streams }, onDone = ::finishVoiceQueryWork) { onToken ->
                                if (memoryAwareChosenProvider) {
                                    providers.query(
                                        userPrompt = prompt,
                                        providerType = selectedProvider,
                                        ragProfile = RagProfile.LIGHT,
                                        onToken = onToken,
                                    )
                                } else {
                                    val modelOverride = if (selectedProvider == AgentProviderType.PRO_SUBSCRIPTION) {
                                        ProSubscriptionAiPrefs.questionsModelForRequest(context)
                                    } else {
                                        null
                                    }

                                    CliRelayClient.voiceQuery(
                                        context = context,
                                        prompt = prompt,
                                        modelOverride = modelOverride,
                                        onDelta = onToken,
                                    ).getOrElse { error ->
                                        // Text already spoken from a stream that failed later stays the answer.
                                        (error as? RelayStreamException)?.partialText?.takeIf { it.isNotBlank() } ?: run {
                                            UsageAnalytics.recorder?.questionFailed(if (RelayErrorLocalizer.isQuotaError(error)) "limit" else "service_error")
                                            RelayErrorLocalizer.localizedMessage(context, error)
                                        }
                                    }
                                }
                            }
                        }

                        AssistantIntent.ANALYZE_IMAGE -> env.runOnUiThread {
                            // The image flow now owns the shared foreground service. Release
                            // only this voice-query guard without stopping that service.
                            voiceQueryInProgress.compareAndSet(voiceQueryToken, null)
                            imageFlow.pendingVoiceImageQuestion = routing.normalizedGoal ?: prompt
                            speaker.speak("Okay. I'll check what you see.")
                            imageCapture.handleGlassesImageButtonPressed(
                                triggerCapture = true,
                                sourceTag = ImageQuestionFlow.VOICE_REQUEST_TAG,
                            )
                        }

                        AssistantIntent.EXECUTE_UI_TASK -> env.runOnUiThread {
                            finishVoiceQueryWork()
                            UsageAnalytics.recorder?.questionAnswered("phone")
                            startLocalAgentFromVoice(routing.normalizedGoal ?: prompt)
                        }

                        AssistantIntent.CLARIFY -> env.runOnUiThread {
                            finishVoiceQueryWork()
                            UsageAnalytics.recorder?.questionAnswered("clarify")
                            speaker.speak(
                                AssistantSpeechPolicy.clarification(routing.clarification),
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    UsageAnalytics.recorder?.questionStopped("cancelled")
                    finishVoiceQueryWork()
                    throw cancelled
                } catch (error: Exception) {
                    Log.e("AIHijack", "Voice query processing failed", error)
                    UsageAnalytics.recorder?.questionFailed("assistant_error")
                    env.runOnUiThread {
                        finishVoiceQueryWork()
                        speaker.speak("I couldn't process that voice question. Please try again.")
                    }
                }
            }
        }

        val provider = chosenProviderType ?: AutomationPrefs.getProviderType(context)
        if (memoryAwareChosenProvider && live.shouldUseForQuestions(provider)) {
            finishVoiceQueryWork()
            live.launch(prompt = "Listen to the user's spoken question and answer it.")
            return
        }
        env.scope.launch {
            var originalAudio: String? = null
            try {
                val captured = microphone.capture(SpokenQuestionSettings().questionOnsetMs, voiceOnly = true)
                originalAudio = captured.audioPath
                val error = captured.error
                val transcript = captured.text
                when {
                    error != null -> {
                        UsageAnalytics.recorder?.questionFailed("recording")
                        finishVoiceQueryWork()
                        speaker.speak(error)
                    }
                    !captured.heardSpeech -> {
                        UsageAnalytics.recorder?.questionFailed("not_heard")
                        finishVoiceQueryWork()
                        speaker.speak(com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionTexts.notHeard(languageTag()))
                    }
                    transcript != null -> processVoicePrompt(transcript)
                    captured.audioPath != null -> {
                        // Transcription failure keeps the original question; raw audio is never
                        // sent for cloud transcription or replaced with a generic question.
                        val provider = spokenQuestionProvider()
                        withContext(Dispatchers.IO) {
                            speakAnswer(provider, onDone = ::finishVoiceQueryWork) { onToken ->
                                providers.query(
                                    userPrompt = "",
                                    providerType = provider,
                                    ragProfile = RagProfile.NONE,
                                    audioPath = captured.audioPath,
                                    onToken = onToken,
                                )
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                UsageAnalytics.recorder?.questionStopped("cancelled")
                finishVoiceQueryWork()
                throw cancelled
            } catch (error: Exception) {
                Log.e("AIHijack", "Voice audio query failed", error)
                UsageAnalytics.recorder?.questionFailed("assistant_error")
                finishVoiceQueryWork()
                speaker.speak("I couldn't process that voice question. Please try again.")
            } finally {
                originalAudio?.let { File(it).delete() }
            }
        }
    }

    /**
     * Speaks an answer. For a Pro or Local [streamingProvider] each chunk of the reply goes to the
     * phrase-by-phrase TTS session as it arrives (like photo questions); a reply that did not stream
     * (older server, error) is spoken in one piece. Other providers, or null, speak the whole reply.
     */
    private suspend fun speakAnswer(
        streamingProvider: AgentProviderType?,
        onDone: () -> Unit,
        query: suspend (onToken: ((String) -> Unit)?) -> String,
    ) {
        val streams = streamingProvider == AgentProviderType.PRO_SUBSCRIPTION ||
            streamingProvider == AgentProviderType.LOCAL_AGENT
        if (!streams) {
            val reply = query(null)
            countAnswer(reply)
            withContext(Dispatchers.Main) { speaker.speakVision(reply) { onDone() } }
            return
        }
        val streaming = speaker.streaming
        val sessionId = withContext(Dispatchers.Main) {
            speaker.answerPlayback(true)
            streaming.startNewSession(
                languageTag = ImageQuestionPreferences.get(context).appLanguageTag,
                onSpeechCompleted = {
                    speaker.answerPlayback(false)
                    onDone()
                },
            )
        }
        currentCoroutineContext()[Job]?.let { streaming.attachGenerationJob(sessionId, it) }
        var streamed = false
        val reply = query { fragment ->
            if (fragment.isNotEmpty()) {
                streamed = true
                streaming.onModelTokenDelta(fragment, sessionId)
            }
        }
        countAnswer(reply)
        if (!streamed) streaming.onModelTokenDelta(reply, sessionId)
        withContext(Dispatchers.Main) {
            speaker.answerShown(reply)
            streaming.onModelGenerationCompleted(sessionId)
        }
    }

    /** A failed relay call was counted where it failed; a second result is ignored. */
    private fun countAnswer(reply: String) {
        UsageAnalytics.recorder?.run { if (isLocalModelError(reply)) questionFailed("assistant_error") else questionAnswered("answer") }
    }

    private fun microphoneRequiredToast(context: Context) {
        UsageAnalytics.recorder?.questionRefused(UsageFeature.VOICE_QUESTION, "permission")
        Toast.makeText(context, "Microphone permission is required for voice questions", Toast.LENGTH_SHORT).show()
    }

    /**
     * Hands a spoken phone task to the local agent (Tasker), after the same checks as before. The agent
     * asks for spoken confirmation before high-risk actions (calls, messages, email, alarms).
     */
    fun startLocalAgentFromVoice(goal: String) {
        val context = context
        when {
            goal.isBlank() -> speaker.speak("Sorry, what should I do on the phone?")
            !AutomationPrefs.isLocalAgentAutomationEnabled(context) -> speaker.speak("Enable Local Agent phone control in CyanBridge settings first.")
            external.isDeviceLocked() -> speaker.speak("Unlock your phone before I control it.")
            !TaskerIntegrationManager.inspect(context).automationEnvironmentReady ->
                speaker.speak("Complete Tasker and AutoInput setup in CyanBridge Plugins first.")
            LocalAgentController.start(context, goal).ok -> speaker.speak("Okay. I'll do that.")
            else -> speaker.speak("I couldn't start phone control.")
        }
    }

    /**
     * A spoken question with the decision model (default whenever the answering model hears audio: a
     * local Gemma 4 or an audio-capable Pro model), run by the shared [SpokenQuestionFlow]. Models that
     * cannot hear audio keep on-device STT and the transcript router (Classic).
     */
    fun triggerSpokenDecisionQuestion() {
        if (isGlassesCommandBlocked("voice-query command")) return
        if (isImageQuestionWorkActive() || !decideOnceInProgress.compareAndSet(false, true)) {
            Log.i("AIHijack", "Spoken decision question ignored: another question is active")
            return
        }
        // Before anything lights the screen: the count says whether it was off.
        UsageAnalytics.recorder?.started(UsageFeature.VOICE_QUESTION)
        foreground.begin("Listening for question")
        val provider = spokenQuestionProvider()
        // Not while free cloud chosen (weak-phone screen or Settings) defers the model's load (FreeCloudLoadDeferral).
        if (provider == AgentProviderType.LOCAL_AGENT && LatencyExperiments.enabled(context) &&
            !com.fersaiyan.cyanbridge.ai.router.FreeCloudRoute.loadDeferred(context)
        ) primeAfterLoad()
        val ports = AndroidSpokenQuestionPorts(
            env = env,
            provider = provider,
            speaker = speaker,
            providers = providers,
            live = live,
            languageTag = languageTag,
            requestPhoto = ::requestDecisionPhoto,
            startLocalAgent = ::startLocalAgentFromVoice,
        )
        val flow = SpokenQuestionFlow(
            generationScope = env.scope,
            generationContext = Dispatchers.IO,
            microphone = microphone,
            brain = ports,
            actions = ports,
            speech = ports,
            events = GlassesQuestionTestHooks::emit,
            settings = SpokenQuestionSettings(
                earlyStart = LatencyExperiments.enabled(context),
                photoAtSpeechEnd = com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs.QuestionRouting.photoAtSpeechEnd[context],
                // The shared "Continue conversation" setting (Settings, or the iOS voice command).
                listenForFollowUps = com.fersaiyan.cyanbridge.shared.assistant.SpokenFollowUps.enabled(),
            ),
        )
        env.scope.launch {
            try {
                flow.run()
            } finally {
                if (decideOnceInProgress.compareAndSet(true, false)) foreground.finish()
            }
        }
    }

    /**
     * LatencyExperiments (test flag): nothing primes the spoken questions' system turn after a model load, so the first
     * question after it prefilled it itself. Waits for the load the question's foreground service started at the press
     * (or loads), then primes in the background, queued after the audio warm-up. Voice questions only: a photo question
     * prefills the system turn with its photo (prepareFirstPart), and a prime first delayed that by 5 s on the CPU.
     */
    private fun primeAfterLoad() {
        env.scope.launch(Dispatchers.IO) {
            runCatching {
                val provider = com.fersaiyan.cyanbridge.localmodels.provider.LocalModelsProvider()
                provider.prepareSelectedModel(context) ?: return@runCatching
                provider.primeSpokenSystemTurn(context, providers.spokenDecisionSystemTurn())
            }.onFailure { Log.w("AIHijack", "System turn not primed after load: ${it.message}") }
        }
    }

    /** Starts a glasses photo whose file goes to the returned deferred (null if capture fails). */
    fun requestDecisionPhoto(): kotlinx.coroutines.CompletableDeferred<String?> {
        val sink = kotlinx.coroutines.CompletableDeferred<String?>()
        imageFlow.pendingPhotoSink?.complete(null)
        imageFlow.pendingPhotoSink = sink
        imageCapture.handleGlassesImageButtonPressed(
            triggerCapture = true,
            sourceTag = ImageQuestionFlow.DECIDE_ONCE_PHOTO_TAG,
            offerSpokenQuestion = false,
        )
        return sink
    }
}
