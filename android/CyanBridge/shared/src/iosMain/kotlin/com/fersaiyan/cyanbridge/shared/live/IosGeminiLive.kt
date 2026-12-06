package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.platform.IosProAccountPlatform
import com.fersaiyan.cyanbridge.shared.platform.IosProSettingsStore
import com.fersaiyan.cyanbridge.shared.platform.PlatformHttpTransport
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.ui.sharedDefaultImageQuestion
import kotlin.concurrent.Volatile
import kotlin.coroutines.resume
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import platform.AVFAudio.AVSpeechBoundary
import platform.AVFAudio.AVSpeechSynthesisVoice
import platform.AVFAudio.AVSpeechSynthesizer
import platform.AVFAudio.AVSpeechSynthesizerDelegateProtocol
import platform.AVFAudio.AVSpeechUtterance
import platform.UIKit.UIApplication
import platform.UIKit.UIBackgroundTaskInvalid
import platform.darwin.NSObject

/** What the next [IosGeminiLive.start] uses. */
data class IosLiveOptions(
    /** Photos Live takes by itself; see [LiveVisionMode] (default: one photo when Live starts). */
    val vision: LiveVisionSettings = LiveVisionSettings(),
    /**
     * Half duplex by default: over the glasses' HFP link there is no echo cancellation (voice processing
     * stopped the engine on the M02), so the microphone is muted while Gemini speaks plus a 400 ms tail.
     * FULL_DUPLEX allows barge-in; watch for "Gemini interrupted; local speech energy=false" (self-interruption).
     */
    val echo: LiveEchoMode = LiveEchoMode.HALF_DUPLEX,
    val audio: IosLiveAudioOptions = IosLiveAudioOptions(),
    /** "Initializing Live." / "Live ended." and the failure notices, spoken through the glasses. */
    val spokenCues: Boolean = true,
    /** Debug only: transcripts in the log (they reach support logs). */
    val logTranscripts: Boolean = false,
)

/**
 * The iOS entry point of Gemini Live: a real-time spoken conversation with Gemini through the
 * glasses (Bluetooth HFP microphone and speakers), with glasses photos as visual context.
 *
 * ```
 * IosGeminiLive.start(scope, imageProvider = { selectedDevice.requestAiPhoto() }) { state -> … }
 * IosGeminiLive.offerGlassesPhoto(bytes)   // from the app's glasses-photo callback; true = Live took it
 * IosGeminiLive.stop()
 * ```
 *
 * Route (same rules as Android): the signed-in account's plan decides Free (CyanBridge proxy),
 * Economy (proxy, `mode=economy`; the default for paid plans) or Private (Google ephemeral token).
 * Without a signed-in account Live says so and ends.
 *
 * The session ends by voice ("tchau", "pode encerrar": Gemini's `end_session` tool, after its
 * goodbye), 60 s after the last exchange, at the Free/Economy five-minute cap or the 15-minute
 * maximum, on [stop], or on an error. It then gives the audio route back ([IosLiveAudio.end]).
 *
 * Logs: tags GeminiLive (session), GeminiLiveIos (this entry point, app state), GeminiLiveAudio
 * (route, engine), GeminiLiveSocket (WebSocket). Transcripts are not logged.
 */
object IosGeminiLive {
    private const val TAG = "GeminiLiveIos"

    /** Confined to one thread at a time, as [LiveSessionEngine] requires. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val engineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _state = MutableStateFlow(LiveUiState())

    /** The current (or last) session, for [IosGeminiLiveCard] and the integration. */
    val state: StateFlow<LiveUiState> = _state.asStateFlow()

    /** Read at each [start]; change it from Settings or a debug screen. */
    var options: IosLiveOptions = IosLiveOptions()

    /**
     * Gives the audio session back when Live ends. Null: deactivate it and set Ambient, exactly
     * like IosChatPlatform.releaseAudioSession. The integration may point it at the assistant's
     * own route restore once the background-audio work lands.
     */
    var restoreAudioRoute: (() -> Unit)? = null

    /** True from [start] until the session ended and released the audio route. */
    val isRunning: Boolean get() = sessionOpen

    @Volatile private var sessionOpen = false
    @Volatile private var engine: LiveSessionEngine? = null
    @Volatile private var camera: LiveGlassesPhotoSource? = null
    private var mirrorJob: Job? = null
    private var statusJob: Job? = null
    private var logJob: Job? = null
    private var backgroundTask: ULong = UIBackgroundTaskInvalid
    private val speaker = IosLiveSpeaker()

    /**
     * Starts Live (call on the main thread). [imageProvider] asks the glasses for an AI photo (true
     * when they accepted); the photo itself must come back through [offerGlassesPhoto]. Null: no
     * glasses camera, Live is voice-only (button photos still go in). [onStatus] receives every
     * state change on the main thread while [scope] lives. [openingPrompt]/[openingImage] start
     * Live with a question (a photo question routed to Live); while Live runs, a start with an
     * [openingImage] adds that photo question to the session. Returns false when Live was already
     * running and nothing was added.
     */
    fun start(
        scope: CoroutineScope,
        imageProvider: (suspend () -> Boolean)?,
        onStatus: (LiveUiState) -> Unit = {},
        openingPrompt: String? = null,
        openingImage: ByteArray? = null,
    ): Boolean {
        val running = engine
        if (sessionOpen && running != null) {
            if (openingImage == null) {
                PlatformLogger.i(TAG, "Live is already running; start ignored")
                return false
            }
            running.start(request(openingPrompt, openingImage, captureOpeningPhoto = false))
            return true
        }
        sessionOpen = true
        // The Live images choice (Glasses ▸ Live images, or accessible Settings ▸ Live mode), as on Android.
        val current = options.copy(vision = LiveVisionChoice.settings(LiveVisionChoice.stored()))
        PlatformLogger.i(
            TAG,
            "Gemini Live start app=${appStateName()} signedIn=${IosProAccountPlatform.apiToken().isNotBlank()} " +
                "plan=${IosProAccountPlatform.entitlement.plan} economy=${AssistantPrefs.GeminiLive.proEconomy.get()} " +
                "camera=${imageProvider != null} vision=${current.vision.mode} echo=${current.echo}",
        )
        beginBackgroundTask()
        camera = imageProvider?.let { LiveGlassesPhotoSource(it) }
        val session = buildEngine(current)
        engine = session

        mirrorJob?.cancel()
        mirrorJob = engineScope.launch { session.ui.collect { _state.value = it } }
        statusJob?.cancel()
        statusJob = scope.launch(Dispatchers.Main) { state.collect(onStatus) }
        logJob?.cancel()
        logJob = mainScope.launch {
            var lastPhase: LivePhase? = null
            state.collect { ui ->
                if (ui.phase != lastPhase) {
                    lastPhase = ui.phase
                    PlatformLogger.i(TAG, "phase=${ui.phase} state=${ui.state} app=${appStateName()} route=${ui.route} audio=${ui.audioRoute} detail=${ui.detail}")
                    // Once listening, the running audio engine keeps the app alive (UIBackgroundModes audio).
                    if (ui.phase == LivePhase.LISTENING || ui.phase == LivePhase.ENDED) endBackgroundTask()
                }
            }
        }
        session.start(request(openingPrompt, openingImage, captureOpeningPhoto = camera != null))
        return true
    }

    /** Ends the session (the UI's Stop button). */
    fun stop() {
        PlatformLogger.i(TAG, "Stop requested app=${appStateName()}")
        engine?.stop("Stopped")
    }

    /**
     * A photo from the glasses while Live runs: it completes Live's own photo request, or goes in
     * as a photo the user took with the glasses' button. False when Live is not running, so the
     * app's usual image question handles it.
     */
    fun offerGlassesPhoto(jpeg: ByteArray): Boolean {
        if (!sessionOpen) return false
        if (camera?.offerPhoto(jpeg) == true) {
            PlatformLogger.i(TAG, "Glasses photo (${jpeg.size} bytes) delivered to Live's photo request")
            return true
        }
        PlatformLogger.i(TAG, "Glasses photo (${jpeg.size} bytes) sent to Live as a button photo")
        engine?.offerManualPhoto(jpeg)
        return true
    }

    /** A typed question into the running session. */
    fun sendText(text: String) {
        engine?.sendText(text)
    }

    private fun request(openingPrompt: String?, openingImage: ByteArray?, captureOpeningPhoto: Boolean): LiveStartRequest {
        val language = platformLanguageTag()
        return LiveStartRequest(
            language = language,
            imagePrompt = sharedDefaultImageQuestion(),
            systemPrompt = IosProSettingsStore.systemPrompt,
            openingPrompt = openingPrompt?.takeIf { it.isNotBlank() },
            openingImage = openingImage,
            captureOpeningPhoto = captureOpeningPhoto,
        )
    }

    private fun buildEngine(current: IosLiveOptions): LiveSessionEngine {
        val transport = PlatformHttpTransport()
        return LiveSessionEngine(
            scope = engineScope,
            tokens = LiveTokenClient(
                transport = transport,
                relayBaseUrl = { IosProAccountPlatform.relayBaseUrl },
                account = ::signedInAccount,
                economyPreferred = { AssistantPrefs.GeminiLive.proEconomy.get() },
                systemPrompt = { IosProSettingsStore.systemPrompt },
            ),
            sockets = IosLiveSocketFactory,
            audio = IosLiveAudio(current.audio, restoreRoute = restoreAudioRoute),
            images = LiveImageSource { reason -> camera?.capture(reason) },
            relay = LiveRelayClient(transport, { IosProAccountPlatform.relayBaseUrl }, { IosProAccountPlatform.apiToken() }),
            settings = LiveEngineSettings(
                vision = current.vision,
                echo = current.echo,
                logTranscripts = current.logTranscripts,
                announceAutomaticEnd = current.spokenCues,
            ),
            listener = object : LiveEngineListener {
                override suspend fun announce(kind: LiveAnnouncement) {
                    if (!current.spokenCues) return
                    speaker.speak(LiveAnnouncementMessages.text(kind, platformLanguageTag()))
                }

                override fun onEnded(state: GeminiLiveState, detail: String) {
                    mainScope.launch {
                        PlatformLogger.i(TAG, "Gemini Live ended state=$state detail=$detail app=${appStateName()}")
                        sessionOpen = false
                        camera = null
                        endBackgroundTask()
                    }
                }
            },
            languageTag = ::platformLanguageTag,
        )
    }

    /** The relay account with its current plan (GET /auth/me), like Android's fetchAccountInfo. */
    private suspend fun signedInAccount(): LiveAccount {
        val stored = IosProAccountPlatform.apiToken()
        if (stored.isBlank()) return LiveAccount("", "none")
        val account = IosProAccountPlatform.client.fetchAccount()
            .getOrElse { throw IllegalStateException("Could not check the CyanBridge account: ${it.message}") }
        PlatformLogger.i(TAG, "Live account plan=${account.plan} status=${account.subscriptionStatus}")
        return LiveAccount(account.apiToken.ifBlank { stored }, account.plan)
    }

    /** Keeps a start from the locked phone alive until the audio engine runs (then `audio` mode does). */
    private fun beginBackgroundTask() {
        if (backgroundTask != UIBackgroundTaskInvalid) return
        backgroundTask = UIApplication.sharedApplication.beginBackgroundTaskWithName("Gemini Live start") {
            PlatformLogger.w(TAG, "Background time for the Live start expired app=${appStateName()}")
            endBackgroundTask()
        }
        PlatformLogger.i(TAG, "Background task for the Live start: ${if (backgroundTask == UIBackgroundTaskInvalid) "refused" else backgroundTask.toString()}")
    }

    private fun endBackgroundTask() {
        val task = backgroundTask
        if (task == UIBackgroundTaskInvalid) return
        backgroundTask = UIBackgroundTaskInvalid
        UIApplication.sharedApplication.endBackgroundTask(task)
        PlatformLogger.i(TAG, "Background task $task ended app=${appStateName()}")
    }
}

/** Live's spoken cues: its own synthesizer over the session's current route (the glasses over HFP while Live runs). */
internal class IosLiveSpeaker {
    private val synthesizer = AVSpeechSynthesizer()
    private val delegate = IosLiveSpeechDelegate()

    suspend fun speak(text: String) {
        if (text.isBlank()) return
        withContext(Dispatchers.Main) {
            withTimeoutOrNull(SPEECH_LIMIT_MS) {
                suspendCancellableCoroutine { continuation ->
                    val utterance = AVSpeechUtterance.speechUtteranceWithString(text)
                    val language = platformLanguageTag()
                    utterance.voice = AVSpeechSynthesisVoice.voiceWithLanguage(language)
                        ?: AVSpeechSynthesisVoice.voiceWithLanguage(language.substringBefore('-'))
                    delegate.waiters[utterance] = { if (continuation.isActive) continuation.resume(Unit) }
                    synthesizer.delegate = delegate
                    PlatformLogger.i("GeminiLiveIos", "Cue: $text")
                    synthesizer.speakUtterance(utterance)
                    continuation.invokeOnCancellation {
                        delegate.waiters.remove(utterance)
                        synthesizer.stopSpeakingAtBoundary(AVSpeechBoundary.AVSpeechBoundaryImmediate)
                    }
                }
            } ?: PlatformLogger.w("GeminiLiveIos", "Cue did not finish within $SPEECH_LIMIT_MS ms")
        }
    }

    private companion object {
        const val SPEECH_LIMIT_MS = 10_000L
    }
}

private class IosLiveSpeechDelegate : NSObject(), AVSpeechSynthesizerDelegateProtocol {
    val waiters = mutableMapOf<AVSpeechUtterance, () -> Unit>()

    @ObjCSignatureOverride
    override fun speechSynthesizer(synthesizer: AVSpeechSynthesizer, didFinishSpeechUtterance: AVSpeechUtterance) {
        waiters.remove(didFinishSpeechUtterance)?.invoke()
    }

    @ObjCSignatureOverride
    override fun speechSynthesizer(synthesizer: AVSpeechSynthesizer, didCancelSpeechUtterance: AVSpeechUtterance) {
        waiters.remove(didCancelSpeechUtterance)?.invoke()
    }
}
