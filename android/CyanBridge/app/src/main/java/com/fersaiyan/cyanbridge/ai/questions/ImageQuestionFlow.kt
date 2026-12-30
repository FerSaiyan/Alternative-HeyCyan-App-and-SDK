package com.fersaiyan.cyanbridge.ai.questions

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.util.Log
import android.widget.Toast
import com.fersaiyan.cyanbridge.shared.ai.RelayStreamException
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks
import com.fersaiyan.cyanbridge.ai.image.ImageQuestionSource
import com.fersaiyan.cyanbridge.ai.image.ImageQuestionSourcePolicy
import com.fersaiyan.cyanbridge.ai.router.AssistantIntent
import com.fersaiyan.cyanbridge.ai.router.CliRelayClient
import com.fersaiyan.cyanbridge.ai.router.MediaInferenceRoutingPolicy
import com.fersaiyan.cyanbridge.ai.router.QuestionDecisionShadow
import com.fersaiyan.cyanbridge.ai.router.QuestionRoutingPrefs
import com.fersaiyan.cyanbridge.ai.router.RelayErrorLocalizer
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionDefaults
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPromptResolver
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionRoute
import com.fersaiyan.cyanbridge.ai.vision.ResolvedImageQuestionPrompt
import com.fersaiyan.cyanbridge.localagent.memory.RagProfile
import com.fersaiyan.cyanbridge.media.sync.TransferProgressPresenter
import com.fersaiyan.cyanbridge.shared.ai.GlassesAssistantRoute
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.assistant.AssistantQuestionRouting
import com.fersaiyan.cyanbridge.shared.assistant.CapturedQuestion
import com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionFlow
import com.fersaiyan.cyanbridge.shared.assistant.VisionReply
import com.fersaiyan.cyanbridge.shared.assistant.VisionReplyPolicy
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.settings.QuestionRoutingMode
import com.fersaiyan.cyanbridge.shared.assistant.QuestionProblem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The answer half of an image question: the spoken question asked while the photo transfers (or
 * right after it), the photo checks, the chosen provider's answer spoken aloud, and follow-up
 * questions while the user keeps asking. Gemini Live and the phone assistant take over before the
 * in-app answer when they are the route.
 *
 * With the SMART decision (Settings ▸ Question routing) a recorded question on the local model or an
 * audio-capable Pro questions model runs the shared [SpokenQuestionFlow] with the photo attached
 * ([runDecisionPhotoQuestion]): its reply starts with a route tag (answer about the photo, search, phone, live,
 * ignore) and follow-ups go through the same decision (a `[camera]` follow-up takes a new photo). Classic mode,
 * transcribed (STT) questions, the Tasker relay and the default description keep the single answer below, with
 * follow-ups about the same photo.
 */
internal class ImageQuestionFlow(
    private val env: QuestionEnvironment,
    private val capture: () -> ImageQuestionCapture,
    private val speaker: AssistantSpeaker,
    private val microphone: QuestionMicrophone,
    private val providers: AssistantProviderQueries,
    private val live: GeminiLiveQuestions,
    private val external: ExternalAssistantHandoff,
    private val foreground: QuestionForegroundWork,
    private val route: () -> GlassesAssistantRoute,
    private val spokenQuestionProvider: () -> AgentProviderType,
    private val stopGlassesAiAudio: (source: String) -> Unit,
    private val cancelLocalStreamingSpeech: (reason: String) -> Unit,
    private val languageTag: () -> String,
    /** The Local Agent start of a `[phone]` route (VoiceQuestionFlow.startLocalAgentFromVoice). */
    private val startLocalAgent: (goal: String) -> Unit = {},
    /** A new glasses photo for a `[camera]` follow-up (VoiceQuestionFlow.requestDecisionPhoto). */
    private val requestDecisionPhoto: () -> CompletableDeferred<String?> = { CompletableDeferred(null) },
) : QuestionPhotoReceiver {
    /** A voice question routed to the camera (Classic ANALYZE_IMAGE): asked again with the photo. */
    @Volatile var pendingVoiceImageQuestion: String? = null

    /** Receives the next captured glasses photo for a decide-once question instead of the image flow. */
    @Volatile var pendingPhotoSink: CompletableDeferred<String?>? = null

    val imageQueryInProgress = AtomicBoolean(false)
    private var lastImageQueryAtMs: Long = 0L
    private var activeParallelAudioQuestionDeferred: CompletableDeferred<CapturedQuestion?>? = null
    private var activeParallelAudioQuestionJob: Job? = null

    val parallelQuestionActive: Boolean get() = activeParallelAudioQuestionJob?.isActive == true

    /** The photo of the current question once it arrived (the parallel recording may still be running). */
    @Volatile private var photoForQuestion: String? = null

    /**
     * SMART, recording first: the decision already runs on the recording ([startDecisionBeforePhoto]); the photo
     * goes here when it arrives (a `[camera]` reply waits for it). Guarded by [photoLock] with [photoForQuestion].
     */
    private var decisionPhotoSink: CompletableDeferred<String?>? = null
    private val photoLock = Any()

    /**
     * The photo and the spoken question arrive in parallel, in either order. For the local model, whichever comes
     * first is prefilled while the other is still coming (LiteRtLocalInferenceEngine.prepareFirstPart).
     */
    private fun localPrefillEligible(): Boolean = runCatching {
        AssistantQuestionRouting.imageQuestionProvider(
            route = route(),
            recordedQuestion = true,
            spokenProvider = spokenQuestionProvider,
            mediaProvider = { MediaInferenceRoutingPolicy.resolveForGlassesQuestion(env.context) },
        ) == AgentProviderType.LOCAL_AGENT
    }.getOrDefault(false)

    private fun prefillFirstPart(imagePath: String?, audioPath: String?) {
        val decision = decisionProvider() != null
        env.scope.launch(Dispatchers.IO) {
            val prepared = providers.prepareLocalPhotoQuestion(imagePath, audioPath, decisionRoutes = decision)
            Log.i("ImageQuestion", "First part prefilled=$prepared part=${if (imagePath != null) "photo" else "recording"} decision=$decision")
        }
    }

    /**
     * The provider of a recorded photo question that goes through the spoken decision (route tags,
     * [runDecisionPhotoQuestion]), or null: SMART routing, on the local model (LiteRT or llama.cpp) or an
     * audio-capable Pro questions model (the relay takes the route list in system_context and the photo note in
     * turn_note), not handed to Gemini Live or the phone assistant.
     */
    private fun decisionProvider(): AgentProviderType? = runCatching {
        if (QuestionRoutingPrefs.mode(env.context) == QuestionRoutingMode.CLASSIC || external.usesExternalAssistantUi()) return@runCatching null
        AssistantQuestionRouting.imageQuestionProvider(
            route = route(),
            recordedQuestion = true,
            spokenProvider = spokenQuestionProvider,
            mediaProvider = { MediaInferenceRoutingPolicy.resolveForGlassesQuestion(env.context) },
        )?.takeIf {
            it == AgentProviderType.LOCAL_AGENT || (it == AgentProviderType.PRO_SUBSCRIPTION && !live.shouldUseForQuestions(it))
        }
    }.getOrNull()

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(env.context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @OptIn(ExperimentalCoroutinesApi::class)
    fun cancelParallelAudioQuestion() {
        val job = activeParallelAudioQuestionJob
        activeParallelAudioQuestionJob = null
        job?.cancel()
        val deferred = activeParallelAudioQuestionDeferred
        activeParallelAudioQuestionDeferred = null
        if (deferred?.isCompleted == true) runCatching { deferred.getCompleted()?.audioPath?.let { File(it).delete() } }
        if (deferred?.isCompleted == false) {
            deferred.complete(null)
        }
        // A question decided before its photo: no photo will come for it now.
        synchronized(photoLock) { decisionPhotoSink.also { decisionPhotoSink = null } }?.complete(null)
    }

    override fun startParallelAudioQuestionIfEligible(offerSpokenQuestion: Boolean, settleMs: Long) {
        // Gemini Live handles voice continuously after the session is listening.
        // Skipping the recorded Ask window here keeps local/tasker/
        // non-Live Pro (e.g. gemini 3.7 flash) parallel behavior unchanged while
        // Live takes a photo and says "Starting Live" instead.
        if (live.isRoutedForImageQuestion()) {
            cancelParallelAudioQuestion()
            capture().pendingOfferSpokenQuestion = false
            Log.i("ImageQuestionAudio", "Skipping parallel Ask window for Gemini Live route")
            return
        }
        cancelParallelAudioQuestion()
        if (
            offerSpokenQuestion &&
            pendingVoiceImageQuestion.isNullOrBlank() &&
            hasMicrophonePermission()
        ) {
            val deferred = CompletableDeferred<CapturedQuestion?>()
            photoForQuestion = null
            activeParallelAudioQuestionDeferred = deferred
            activeParallelAudioQuestionJob = env.scope.launch(Dispatchers.Main) {
                // Settling delay for the photo command and the shutter sound; none once the photo is in.
                if (settleMs > 0) delay(settleMs)
                if (!deferred.isCompleted && !deferred.isCancelled) {
                    askNowToast()
                    val spokenQuestion = microphone.capture(timeoutMs = INITIAL_LISTENING_TIMEOUT_MS)
                    val recording = spokenQuestion.audioPath.takeIf { spokenQuestion.error == null && spokenQuestion.heardSpeech }
                    if (!deferred.complete(spokenQuestion)) {
                        spokenQuestion.audioPath?.let { File(it).delete() }
                    } else if (
                        recording != null && spokenQuestion.text.isNullOrBlank() && decisionProvider() == AgentProviderType.LOCAL_AGENT
                    ) {
                        // SMART: the question is in before the photo; decide on it now (see startDecisionBeforePhoto).
                        // Pro waits for the photo: one relay request with both beats a decision and a second request.
                        // When the photo got in first after all, the photo path below picks the recording up.
                        startDecisionBeforePhoto(deferred, recording)
                    } else if (recording != null && photoForQuestion == null && localPrefillEligible()) {
                        // The question is in before the photo: prefill it while the photo transfers.
                        prefillFirstPart(null, recording)
                    }
                }
            }
        }
    }

    private fun askNowToast() {
        Toast.makeText(
            env.context,
            "Ask about the image now, or wait for the default description.",
            Toast.LENGTH_SHORT,
        ).show()
    }

    override fun clearPendingVoiceImageQuestion(sourceTag: String) {
        if (sourceTag == VOICE_REQUEST_TAG) {
            pendingVoiceImageQuestion = null
        }
        if (sourceTag == DECIDE_ONCE_PHOTO_TAG) {
            pendingPhotoSink?.complete(null)
            pendingPhotoSink = null
        }
        capture().pendingOfferSpokenQuestion = false
        cancelParallelAudioQuestion()
    }

    private data class ImageMetrics(
        val width: Int,
        val height: Int,
        val bytes: Long,
    )

    private fun readImageMetrics(file: File): ImageMetrics? {
        if (!file.exists() || file.length() <= 0L) return null
        return runCatching {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) {
                null
            } else {
                ImageMetrics(options.outWidth, options.outHeight, file.length())
            }
        }.getOrNull()
    }

    fun isDecodableImageFile(file: File): Boolean = readImageMetrics(file) != null

    /**
     * SMART, the recording came before the photo: the decision runs on the recording now, as a spoken question (the
     * same cached system turn), while the photo transfers; the photo is delivered to [decisionPhotoSink] for a
     * `[camera]` reply. False when the photo got in first (the caller then prefills or waits as before).
     */
    private fun startDecisionBeforePhoto(recordingDeferred: CompletableDeferred<CapturedQuestion?>, recording: String): Boolean {
        val sink = synchronized(photoLock) {
            if (photoForQuestion != null || activeParallelAudioQuestionDeferred !== recordingDeferred) return false
            activeParallelAudioQuestionDeferred = null
            activeParallelAudioQuestionJob = null
            CompletableDeferred<String?>().also { decisionPhotoSink = it }
        }
        Log.i("ImageQuestion", "Recording before the photo: deciding on it while the photo transfers")
        runDecisionPhotoQuestion(sink, recording, capture().pendingImageQuestionSource)
        return true
    }

    override fun onImageReadyForQuestion(
        imagePath: String,
        source: ImageQuestionSource,
        transferDurationMs: Long,
    ) {
        pendingPhotoSink?.let { sink ->
            // A decide-once question asked for this photo; it answers in its own conversation.
            pendingPhotoSink = null
            val usable = readImageMetrics(File(imagePath)) != null
            Log.i("AIHijack", "Photo delivered to decide-once question usable=$usable")
            if (!sink.complete(if (usable) imagePath else null)) File(imagePath).delete()
            return
        }
        // The question was decided before its photo arrived (SMART, recording first): the photo is for its [camera].
        val decisionSink = synchronized(photoLock) {
            decisionPhotoSink.also { decisionPhotoSink = null } ?: null.also { photoForQuestion = imagePath }
        }
        if (decisionSink != null) {
            val file = File(imagePath)
            val ageMs = System.currentTimeMillis() - file.lastModified()
            val usable = readImageMetrics(file) != null && ageMs in 0..MAX_IMAGE_AGE_MS
            Log.i("ImageQuestion", "Photo delivered to the question decided before it usable=$usable")
            if (!usable) {
                env.runOnUiThread { Toast.makeText(env.context, "Image transfer was incomplete. Please try again.", Toast.LENGTH_LONG).show() }
            }
            decisionSink.complete(if (usable) imagePath else null)
            return
        }
        val context = env.context
        val imageFile = File(imagePath)
        val metrics = readImageMetrics(imageFile)
        if (metrics == null) {
            pendingVoiceImageQuestion = null
            Log.e("AIHijack", "Image file is missing or invalid: $imagePath (${imageFile.length()} bytes)")
            cancelParallelAudioQuestion()
            env.tellUser(QuestionProblem.PHOTO_TRANSFER) { foreground.finish() }
            return
        }

        val ageMs = System.currentTimeMillis() - imageFile.lastModified()
        if (ageMs > MAX_IMAGE_AGE_MS || ageMs < 0) {
            pendingVoiceImageQuestion = null
            Log.w("AIHijack", "Image too old: age=${ageMs / 1000}s, path=$imagePath")
            cancelParallelAudioQuestion()
            env.tellUser(QuestionProblem.PHOTO_TRANSFER) { foreground.finish() }
            return
        }

        val recordingNow = activeParallelAudioQuestionDeferred
        if (recordingNow != null && !recordingNow.isCompleted && localPrefillEligible()) {
            // The photo is in before the question: prefill it while the user is still speaking.
            prefillFirstPart(imagePath, null)
        }

        val thumbnailQuality = capture().pendingThumbnailQuality
        val sourceLabel = if (source == ImageQuestionSource.FAST_PREVIEW) {
            "${thumbnailQuality.label} BLE preview"
        } else {
            source.label
        }
        val transferSummary = "$sourceLabel: ${metrics.width}x${metrics.height}, " +
            "${TransferProgressPresenter.formatTransferBytes(metrics.bytes)}, ${transferDurationMs.coerceAtLeast(0L)} ms"
        Log.i(
            "ImageQuestion",
            "Ready for AI provider: source=${source.wireName}, dimensions=${metrics.width}x${metrics.height}, " +
                "thumbnailQuality=${thumbnailQuality.label}, bytes=${metrics.bytes}, " +
                "transferDurationMs=${transferDurationMs.coerceAtLeast(0L)}, path=$imagePath",
        )
        env.runOnUiThread {
            Toast.makeText(context, transferSummary, Toast.LENGTH_LONG).show()
        }

        env.scope.launch(Dispatchers.IO) {
            var initialQuestion = pendingVoiceImageQuestion
            var captured: CapturedQuestion? = null
            pendingVoiceImageQuestion = null
            // Live routes own their continuous microphone session.
            // Non-Live (local, tasker, gemini 3.7 flash) keeps the parallel + sequential windows.
            val isLiveRoute = withContext(Dispatchers.Main) { live.isRoutedForImageQuestion() }
            if (isLiveRoute) {
                withContext(Dispatchers.Main) { cancelParallelAudioQuestion() }
                Log.i("ImageQuestion", "Live route: skipping legacy Ask windows, using system image prompt")
            } else if (initialQuestion.isNullOrBlank()) {
                val parallelDeferred = activeParallelAudioQuestionDeferred
                activeParallelAudioQuestionDeferred = null
                activeParallelAudioQuestionJob = null
                if (parallelDeferred != null) {
                    Log.i("ImageQuestion", "Awaiting parallel audio question recording...")
                    captured = parallelDeferred.await()
                    initialQuestion = captured?.text
                } else if (hasMicrophonePermission()) {
                    withContext(Dispatchers.Main) { askNowToast() }
                    captured = microphone.capture(timeoutMs = INITIAL_LISTENING_TIMEOUT_MS)
                    initialQuestion = captured.text
                }
            } else {
                cancelParallelAudioQuestion()
            }
            if (captured?.error != null) {
                withContext(Dispatchers.Main) { speaker.speak(captured.error!!); foreground.finish() }
                return@launch
            }
            if (!initialQuestion.isNullOrBlank() && QuestionRoutingPrefs.mode(env.context) == QuestionRoutingMode.SHADOW) {
                val shadowText = initialQuestion
                env.scope.launch(Dispatchers.Default) {
                    QuestionDecisionShadow.log(shadowText, flow = "image", classic = AssistantIntent.ANALYZE_IMAGE)
                }
            }
            val externalAutomation = external.usesExternalAssistantUi()
            // A recording the model hears (no transcript) is decided with route tags in SMART mode.
            val recording = captured?.takeIf { it.heardSpeech && it.text.isNullOrBlank() }?.audioPath
            val decided = decisionProvider()
            if (!isLiveRoute && recording != null && initialQuestion.isNullOrBlank() && decided != null) {
                withContext(Dispatchers.Main) { runDecisionPhotoQuestion(CompletableDeferred(imagePath), recording, source, decided) }
                return@launch
            }
            var followUpsHeard = 0
            fun offerFollowUp() {
                // "Continue conversation" is off, or enough in a row (SpokenFollowUps.MAX_IN_A_ROW).
                val followUps = com.fersaiyan.cyanbridge.shared.assistant.SpokenFollowUps
                if (!followUps.enabled() || followUpsHeard++ >= followUps.MAX_IN_A_ROW) return
                // The follow-up window is part of the question: listening plugins stay paused until it closes.
                val pauseKey = com.fersaiyan.cyanbridge.plugins.PluginQuestionPause.acquireFollowUp()
                env.scope.launch {
                    try {
                        val followUp = microphone.capture(
                            timeoutMs = FOLLOW_UP_LISTENING_TIMEOUT_MS,
                            cue = ImageQuestionDefaults.followUpCueForLanguage(ImageQuestionPreferences.get(env.context).appLanguageTag),
                            followUp = true,
                        )
                        val error = followUp.error
                        if (error != null) {
                            speaker.speak(error)
                        } else if (followUp.heardSpeech) {
                            // Free cloud: a follow-up about the same photo is not counted as a new question.
                            com.fersaiyan.cyanbridge.shared.ai.FreeCloudFollowup.markNextContinues(System.currentTimeMillis())
                            triggerAssistantImageQuery(
                                imagePath = imagePath,
                                userQuestion = followUp.text,
                                audioPath = followUp.audioPath,
                                source = source,
                                onReplySpoken = ::offerFollowUp,
                            )
                        }
                    } finally {
                        com.fersaiyan.cyanbridge.plugins.PluginQuestionPause.release(pauseKey)
                    }
                }
            }
            // External assistant apps own response playback and their own conversation UI. They get the photo and
            // text; a recording without a transcript must not send the photo to the in-app model instead.
            if (externalAutomation) captured?.audioPath?.let { File(it).delete() }
            triggerAssistantImageQuery(
                imagePath = imagePath,
                userQuestion = initialQuestion,
                audioPath = captured?.audioPath.takeUnless { externalAutomation },
                source = source,
                onReplySpoken = if (externalAutomation) null else ::offerFollowUp,
            )
        }
    }

    private fun resolvePrompt(userQuestion: String?): ResolvedImageQuestionPrompt =
        ImageQuestionPromptResolver.resolve(
            settings = ImageQuestionPreferences.get(env.context),
            userQuestion = userQuestion,
        )

    /**
     * The debounce and the one-question-at-a-time guard of an image question; false (the recording deleted) when
     * this one is dropped. Otherwise the question holds [imageQueryInProgress] and the foreground work.
     */
    private fun beginImageQuery(audioPath: String?): Boolean {
        // Debounce: prevent duplicate requests within 5 seconds
        val now = System.currentTimeMillis()
        if (now - lastImageQueryAtMs < 5000) {
            audioPath?.let { File(it).delete() }
            Log.w("AIHijack", "Image query debounced (last was ${now - lastImageQueryAtMs}ms ago)")
            // Its capture started the foreground work; a question still running keeps it.
            if (!imageQueryInProgress.get()) foreground.finish()
            return false
        }

        // Guard against concurrent requests
        if (!imageQueryInProgress.compareAndSet(false, true)) {
            audioPath?.let { File(it).delete() }
            Log.w("AIHijack", "Image query already in progress; treating duplicate action as barge-in")
            cancelLocalStreamingSpeech("duplicate image-query action")
            imageQueryInProgress.set(false)
            return false
        }
        foreground.begin("Analyzing glasses image")
        foreground.armLocalModelLoadCue()
        lastImageQueryAtMs = now
        return true
    }

    /**
     * A recorded photo question with the SMART decision: the shared [SpokenQuestionFlow] decides with the photo
     * attached (the spoken questions' system turn, so the 2.5.1 prefill cache and the either-order prefill of
     * [prefillFirstPart] still apply) and acts on the route; follow-ups continue its conversation. The photo stays
     * where the image flow keeps it; the recordings are deleted by the flow.
     */
    private fun runDecisionPhotoQuestion(
        photo: kotlinx.coroutines.Deferred<String?>,
        audioPath: String,
        source: ImageQuestionSource,
        provider: AgentProviderType = AgentProviderType.LOCAL_AGENT,
    ) {
        if (!beginImageQuery(audioPath)) {
            synchronized(photoLock) { if (decisionPhotoSink === photo) decisionPhotoSink = null }
            return
        }
        GlassesQuestionTestHooks.emit("image_query", "question=true audio=true source=${source.wireName} decision=true provider=$provider")
        val ports = AndroidSpokenQuestionPorts(
            env = env,
            provider = provider,
            speaker = speaker,
            providers = providers,
            live = live,
            languageTag = languageTag,
            requestPhoto = requestDecisionPhoto,
            startLocalAgent = startLocalAgent,
            photoQuestion = true,
        )
        val flow = SpokenQuestionFlow(
            generationScope = env.scope,
            generationContext = Dispatchers.IO,
            microphone = microphone,
            brain = ports,
            actions = ports,
            speech = ports,
            events = GlassesQuestionTestHooks::emit,
            // The shared "Continue conversation" setting (Settings, or the iOS voice command).
            settings = com.fersaiyan.cyanbridge.shared.assistant.SpokenQuestionSettings(
                listenForFollowUps = com.fersaiyan.cyanbridge.shared.assistant.SpokenFollowUps.enabled(),
            ),
        )
        env.scope.launch {
            try {
                flow.runWithPhoto(audioPath, photo)
            } finally {
                imageQueryInProgress.set(false)
                foreground.finish()
            }
        }
    }

    fun triggerAssistantImageQuery(
        imagePath: String,
        userQuestion: String? = null,
        audioPath: String? = null,
        source: ImageQuestionSource = ImageQuestionSourcePolicy.defaultSource(),
        onReplySpoken: (() -> Unit)? = null,
    ) {
        val context = env.context
        if (!beginImageQuery(audioPath)) return
        GlassesQuestionTestHooks.emit(
            "image_query",
            "question=${!userQuestion.isNullOrBlank()} audio=${audioPath != null} source=${source.wireName}",
        )
        val resolvedPrompt = resolvePrompt(userQuestion)

        val externalReason = if (audioPath == null) external.imageAutomationUnsupportedReason() else null
        if (externalReason != null) {
            audioPath?.let { File(it).delete() }
            UsageAnalytics.recorder?.questionFailed("setup_assistant")
            env.runOnUiThread { Toast.makeText(context, externalReason, Toast.LENGTH_LONG).show() }
            speaker.speak(externalReason)
            imageQueryInProgress.set(false)
            foreground.finish()
            return
        }

        val internalProvider = AssistantQuestionRouting.imageQuestionProvider(
            route = route(),
            recordedQuestion = audioPath != null,
            spokenProvider = spokenQuestionProvider,
            mediaProvider = { MediaInferenceRoutingPolicy.resolveForGlassesQuestion(context) },
        )
        if (internalProvider != null) {
            triggerChosenProviderImageQuery(
                imagePath = imagePath,
                providerType = internalProvider,
                resolvedPrompt = resolvedPrompt,
                audioPath = audioPath,
                onReplySpoken = onReplySpoken,
            )
            return
        }

        Log.i("AIHijack", "Handing image query to external assistant: $imagePath")
        try {
            stopGlassesAiAudio("image-query command")
            external.handOffImage(
                imagePath = imagePath,
                userQuestion = userQuestion,
                source = source,
            )
        } catch (error: Exception) {
            Log.e("AIHijack", "Failed to hand image to external assistant: ${error.message}", error)
            env.tellUser(QuestionProblem.PHOTO_NOT_SHARED, external.selectedImageAutomationTarget().label)
        } finally {
            imageQueryInProgress.set(false)
            foreground.finish()
        }
    }

    private fun triggerChosenProviderImageQuery(
        imagePath: String,
        providerType: AgentProviderType,
        resolvedPrompt: ResolvedImageQuestionPrompt,
        audioPath: String? = null,
        onReplySpoken: (() -> Unit)? = null,
    ) {
        Log.i("AIHijack", "Running image query with RAG disabled for chosen provider $providerType: $imagePath")

        if (live.shouldUseForQuestions(providerType)) {
            // Live systemInstruction is permissive (97 languages, switch on request) - use base question
            // without strict "Answer only in X". Single-shot PRO_RELAY keeps strict via forRoute.
            val liveBasePrompt = ImageQuestionPromptResolver.baseQuestion(
                settings = ImageQuestionPreferences.get(env.context),
                userQuestion = null,
            ).ifBlank { resolvedPrompt.text.substringBefore("\n\n") }
            live.launch(
                prompt = liveBasePrompt,
                imagePath = imagePath,
                onLaunched = {
                    imageQueryInProgress.set(false)
                    foreground.finish()
                },
            )
            return
        }

        val streaming = speaker.streaming
        val onSpeechCompleted: () -> Unit = {
            foreground.finish()
            onReplySpoken?.invoke()
            Unit
        }
        // Local and Pro answers speak phrase by phrase while they are written (the relay streams its reply).
        val streamsSpeech = providerType == AgentProviderType.LOCAL_AGENT || providerType == AgentProviderType.PRO_SUBSCRIPTION
        val localSpeechSessionId = if (streamsSpeech) {
            speaker.answerPlayback(true)
            streaming.startNewSession(
                languageTag = ImageQuestionPreferences.get(env.context).appLanguageTag,
                onSpeechCompleted = {
                    speaker.answerPlayback(false)
                    onSpeechCompleted()
                },
            )
        } else {
            null
        }

        // A Walking Aid session is running: its goal is context for the cloud model (see WalkingAidService).
        val walkingAidNote = com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidService.sessionContextNote(cloud = true)
            ?.takeIf { providerType != AgentProviderType.LOCAL_AGENT }
            ?.also { GlassesQuestionTestHooks.emit("turn_context", it) }
        val queryJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                var relayStreamed = false
                val finalReply = when (providerType) {
                    AgentProviderType.PRO_SUBSCRIPTION -> {
                        val context = env.context
                        // Continuous Gemini Live selections return before this one-shot query is
                        // created. Match main for an active Pro user's selected non-Live model.
                        val questionsModel = ProSubscriptionAiPrefs.questionsModelForRequest(context)
                        // A spoken question recorded with the photo goes along as audio (photo + bare audio).
                        val visionResult = CliRelayClient.imageQuery(
                            context = context,
                            imagePath = imagePath,
                            prompt = if (audioPath == null) {
                                listOfNotNull(walkingAidNote, resolvedPrompt.forRoute(ImageQuestionRoute.PRO_RELAY)).joinToString("\n\n")
                            } else null,
                            modelOverride = questionsModel,
                            audioPath = audioPath,
                            spokenQuestion = audioPath != null,
                            systemContext = audioPath?.let {
                                ImageQuestionDefaults.spokenQuestionInstruction(languageTag()) + " " +
                                    ImageQuestionDefaults.currentContextInstruction()
                            },
                            turnNote = walkingAidNote?.takeIf { audioPath != null },
                            onDelta = { fragment ->
                                relayStreamed = true
                                localSpeechSessionId?.let { streaming.onModelTokenDelta(fragment, it) }
                            },
                        )
                        relayReply(visionResult, detectVisionFailure = true, streamed = relayStreamed)
                    }

                    AgentProviderType.LOCAL_AGENT -> {
                        var receivedModelText = false
                        providers.query(
                            // A spoken question goes as photo + bare audio (spokenQuestionInstruction).
                            userPrompt = if (audioPath == null) resolvedPrompt.forRoute(ImageQuestionRoute.LOCAL_GEMMA) else "",
                            providerType = AgentProviderType.LOCAL_AGENT,
                            ragProfile = RagProfile.NONE,
                            imagePaths = listOf(imagePath),
                            audioPath = audioPath,
                            onToken = { fragment ->
                                receivedModelText = true
                                localSpeechSessionId?.let { sessionId ->
                                    streaming.onModelTokenDelta(fragment, sessionId)
                                }
                            },
                        )
                            .also { reply ->
                                if (!receivedModelText) {
                                    localSpeechSessionId?.let { sessionId ->
                                        streaming.onModelTokenDelta(reply, sessionId)
                                    }
                                }
                            }
                    }

                    AgentProviderType.TASKER -> {
                        val visionResult = CliRelayClient.imageQuery(
                            context = env.context,
                            imagePath = imagePath,
                            prompt = listOfNotNull(walkingAidNote, resolvedPrompt.forRoute(ImageQuestionRoute.TASKER_GEMINI)).joinToString("\n\n"),
                        )
                        relayReply(visionResult, detectVisionFailure = false)
                    }
                }

                // A relay failure was counted in relayReply; a second result is ignored.
                UsageAnalytics.recorder?.run { if (isLocalModelError(finalReply)) questionFailed("assistant_error") else questionAnswered() }
                val replyToSpeak = VisionReplyPolicy.spoken(finalReply)
                if (providerType == AgentProviderType.LOCAL_AGENT && finalReply.isBlank()) {
                    localSpeechSessionId?.let { sessionId ->
                        streaming.onModelTokenDelta(replyToSpeak, sessionId)
                    }
                }
                // A relay that did not stream (an older server, or a failure) is spoken in one piece.
                if (providerType == AgentProviderType.PRO_SUBSCRIPTION && !relayStreamed) {
                    localSpeechSessionId?.let { sessionId -> streaming.onModelTokenDelta(replyToSpeak, sessionId) }
                }
                Log.i(
                    "AIHijack",
                    "Image query completed provider=$providerType replyLength=${replyToSpeak.length}",
                )
                // Same debug seam as AssistantProviderQueries: emulator tests wait for the answer here.
                GlassesQuestionTestHooks.emit(
                    "reply",
                    "provider=$providerType images=1 audio=${audioPath != null} text=$replyToSpeak",
                )
                env.runOnUiThread {
                    if (streamsSpeech) {
                        speaker.answerShown(replyToSpeak)
                        localSpeechSessionId?.let(streaming::onModelGenerationCompleted)
                    } else {
                        speaker.speakVision(replyToSpeak, onDone = onSpeechCompleted)
                    }
                }
            } finally {
                audioPath?.let { File(it).delete() }
                imageQueryInProgress.set(false)
            }
        }
        localSpeechSessionId?.let { sessionId ->
            streaming.attachGenerationJob(sessionId, queryJob)
        }
    }

    /** A relay photo answer: failures and unusable replies become a short sentence and a toast. */
    private fun relayReply(result: Result<String>, detectVisionFailure: Boolean, streamed: Boolean = false): String {
        val context = env.context
        val partial = (result.exceptionOrNull() as? RelayStreamException)?.partialText.orEmpty()
        if (streamed && partial.isNotBlank()) {
            // Part of the answer was already spoken: keep it and show the error.
            val error = result.exceptionOrNull()!!
            Log.e("AIHijack", "Image query stream failed after ${partial.length} chars: ${error.message}")
            val message = RelayErrorLocalizer.localizedMessage(context, error)
            env.runOnUiThread { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
            return partial
        }
        val reply: VisionReply = if (result.isFailure) {
            val throwable = result.exceptionOrNull() ?: Exception("unknown error")
            UsageAnalytics.recorder?.questionFailed(if (RelayErrorLocalizer.isQuotaError(throwable)) "limit" else "service_error")
            Log.e("AIHijack", "Image query failed: ${throwable.message}")
            VisionReplyPolicy.relayFailure(
                isQuota = RelayErrorLocalizer.isQuotaError(throwable),
                localizedMessage = RelayErrorLocalizer.localizedMessage(context, throwable),
                errorMessage = throwable.message,
            )
        } else {
            VisionReplyPolicy.relayReply(result.getOrNull(), detectVisionFailure).also {
                if (it.toast != null) {
                    UsageAnalytics.recorder?.questionFailed("photo_not_readable")
                    Log.w("AIHijack", "Vision relay couldn't process image. Reply chars=${result.getOrNull()?.trim()?.length ?: 0}")
                }
            }
        }
        reply.toast?.let { message ->
            env.runOnUiThread { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
        }
        return reply.spoken
    }

    companion object {
        const val VOICE_REQUEST_TAG = "voice_request"
        const val DECIDE_ONCE_PHOTO_TAG = "decide_once"
        private const val MAX_IMAGE_AGE_MS = 3L * 60L * 1000L
        const val INITIAL_LISTENING_TIMEOUT_MS = 3_300L
        /** Follow-up window after an answer, the same for every glasses family. */
        const val FOLLOW_UP_LISTENING_TIMEOUT_MS = 4_000L
    }
}
