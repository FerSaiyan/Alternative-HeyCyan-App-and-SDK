package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.bridge.core.GlassesBridge
import com.fersaiyan.cyanbridge.shared.assistant.LivePhoto
import com.fersaiyan.cyanbridge.shared.billing.isActiveLocally
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.display.LiveSubtitles
import com.fersaiyan.cyanbridge.shared.platform.IosBackgroundExecution
import com.fersaiyan.cyanbridge.shared.platform.IosGlassesVoiceStream
import com.fersaiyan.cyanbridge.shared.platform.IosMediaPlatform
import com.fersaiyan.cyanbridge.shared.platform.IosProAccountPlatform
import com.fersaiyan.cyanbridge.shared.platform.IosProSettingsStore
import com.fersaiyan.cyanbridge.shared.platform.PlatformHttpTransport
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import com.fersaiyan.cyanbridge.shared.platform.platformLanguageTag
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.ui.sharedDefaultImageQuestion
import kotlin.concurrent.Volatile
import kotlin.coroutines.resume
import kotlinx.cinterop.ObjCSignatureOverride
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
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
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_account_check_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_stopped
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_video_live_no_internet
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_video_live_no_mobile_data
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_video_live_photos
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_video_live_ready
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_video_live_starting
import com.fersaiyan.cyanbridge.shared.live.video.IosGlassesLiveVideo
import com.fersaiyan.cyanbridge.shared.live.video.IosMobileData
import com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoSource
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoState
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

/** What the next [IosGeminiLive.start] uses. */
data class IosLiveOptions(
    /**
     * Photos Live takes by itself; see [LiveVisionMode]. [IosGeminiLive.start] replaces it with the stored
     * "Live images" choice ([LiveVisionChoice.photoSettings]); live video, when it opens, sends its newest picture
     * each turn instead.
     */
    val vision: LiveVisionSettings = LiveVisionSettings(),
    /**
     * Half duplex by default: over the glasses' HFP link there is no echo cancellation (voice processing
     * stopped the engine on the M02, so the HFP microphone keeps running without it). Android 2.6.0's echo
     * gate replaces the microphone audio with silence while Gemini speaks plus a 1 s tail, so the stream
     * stays continuous. FULL_DUPLEX allows barge-in; watch for "Gemini interrupted; local speech
     * energy=false" (self-interruption).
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
 * Route (same rules as Android 2.6.0): the signed-in account's plan decides Free, Economy (the
 * default for paid plans) or Private. A current server answers every mode with a direct Google
 * token that lasts one window; the session renews it before each window ends and keeps the audio
 * running. An old server answers Free/Economy with its proxy (five minutes, no renewal). Without a
 * signed-in account Live says so and ends.
 *
 * The session ends by voice ("tchau", "pode encerrar": Gemini's `end_session` tool, after its
 * goodbye), 60 s after the last exchange, at the old proxy's five-minute cap or the 15-minute
 * maximum, on [stop], or on an error. It then gives the audio route back ([IosLiveAudio.end]).
 *
 * Logs: tags GeminiLive (session), GeminiLiveIos (this entry point, app state), GeminiLiveAudio
 * (route, engine), GeminiLiveSocket (WebSocket). Transcripts are not logged.
 */
object IosGeminiLive {
    private const val TAG = "GeminiLiveIos"

    /** The wake word's photo is usually in about 2 s after the question; a later one still goes as context. */
    private const val WAKE_SHOT_WAIT_MS = 8_000L

    /** Starting the glasses' hotspot and joining it; after this the user is better off talking now, with photos. */
    private const val VIDEO_START_LIMIT_MS = 40_000L
    private const val VIDEO_STOP_LIMIT_MS = 10_000L

    /** [state] follows the engine with a short delay. */
    private const val SPEECH_STATE_SETTLE_MS = 300L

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

    /** The glasses' own fast still for Live (HeyCyan: the AI thumbnail); null or failing: [camera]'s AI photo. */
    @Volatile private var liveStill: (suspend () -> ByteArray?)? = null
    @Volatile private var stillsEnded: (() -> Unit)? = null
    /** Live video is being opened; the session connects after it. */
    private var preparing: Job? = null
    private var videoJob: Job? = null

    /** Closes the video during Gemini's answers; null without live video. Main thread. */
    private var videoPause: LiveVideoPauseDriver? = null
    private var pauseJob: Job? = null
    private val _notice = MutableStateFlow<String?>(null)

    /** Whether this session has live video, or why it takes photos; null when live video was not asked for. */
    val notice: StateFlow<String?> = _notice.asStateFlow()
    private var mirrorJob: Job? = null
    private var statusJob: Job? = null
    private var logJob: Job? = null
    private var backgroundTask: ULong = UIBackgroundTaskInvalid
    private val speaker = IosLiveSpeaker()

    /** The Stop button's detail line in the app language, resolved at [start] (Stop itself must not wait). */
    @Volatile private var stoppedDetail: String? = null

    /**
     * Starts Live (call on the main thread). [imageProvider] asks the glasses for an AI photo (true
     * when they accepted); the photo itself must come back through [offerGlassesPhoto]. Null: no
     * glasses camera, Live is voice-only (button photos still go in). [onStatus] receives every
     * state change on the main thread while [scope] lives. [openingPrompt]/[openingImage] start
     * Live with a question (a photo question routed to Live); while Live runs, a start with an
     * [openingImage] adds that photo question to the session. [openingPhoto]: a photo question routed
     * to Live before its photo was in (SpokenQuestionFlow's `[live]` route); Live starts at once and the
     * photo opens it when it comes within [LivePhoto.waitMs] (with [LivePhoto.prompt]), else
     * [openingPrompt] does; while Live runs, the photo is added once it arrives. [deviceClass]: the
     * selected glasses, for the "Live images" default and the turn hold (null: HeyCyan). [openingShot]: the photo
     * the wake word took ("Hey Cyan, Live mode" with photo with every question), the session's opening image when it
     * comes within [WAKE_SHOT_WAIT_MS]. Returns false when Live was already running and nothing was added.
     */
    fun start(
        scope: CoroutineScope,
        imageProvider: (suspend () -> Boolean)?,
        onStatus: (LiveUiState) -> Unit = {},
        openingPrompt: String? = null,
        openingImage: ByteArray? = null,
        openingPhoto: LivePhoto? = null,
        deviceClass: DeviceClass? = null,
        openingShot: Deferred<ByteArray?>? = null,
        stillProvider: (suspend () -> ByteArray?)? = null,
        /** The session ended: the glasses release what [stillProvider] kept open (Meta: the camera video). */
        onStillsEnded: (() -> Unit)? = null,
        /** The glasses' live camera: with "Live video" chosen, each turn's image is its newest frame. */
        liveVideo: GlassesLiveVideoSource? = null,
    ): Boolean {
        // While the live video opens, [engine] is still the previous session's.
        if (preparing?.isActive == true) {
            PlatformLogger.i(TAG, "Live is already starting (live video first); start ignored")
            return false
        }
        val running = engine
        val handed = openingPhoto?.toOpeningPhoto(openingPrompt) ?: openingShot?.let { shot ->
            LiveOpeningPhoto(
                waitMs = WAKE_SHOT_WAIT_MS,
                promptWithPhoto = openingPrompt,
                promptWithoutPhoto = openingPrompt,
                photo = { shot.await() },
            )
        }
        if (sessionOpen && running != null) {
            if (openingImage == null && handed == null) {
                PlatformLogger.i(TAG, "Live is already running; start ignored")
                return false
            }
            running.start(request(openingPrompt, openingImage, captureOpeningPhoto = false, openingPhoto = handed))
            return true
        }
        sessionOpen = true
        _notice.value = null
        mainScope.launch { stoppedDetail = getString(Res.string.i18n_ios_live_stopped) }
        val glasses = deviceClass ?: DeviceClass.HEY_CYAN
        // The Live images choice (Glasses ▸ Live images, or accessible Settings ▸ Live mode), as on Android 2.6.0.
        val current = options.copy(vision = LiveVisionChoice.photoSettings(glasses))
        PlatformLogger.i(
            TAG,
            "Gemini Live start app=${appStateName()} signedIn=${IosProAccountPlatform.apiToken().isNotBlank()} " +
                "plan=${IosProAccountPlatform.entitlement.plan} economy=${AssistantPrefs.GeminiLive.proEconomy.get()} " +
                "camera=${imageProvider != null} glasses=$glasses vision=${current.vision.mode} echo=${current.echo} " +
                "openingPhoto=${handed != null}",
        )
        beginBackgroundTask()
        statusJob?.cancel()
        statusJob = scope.launch(Dispatchers.Main) { state.collect(onStatus) }
        camera = imageProvider?.let { LiveGlassesPhotoSource(it) }
        liveStill = stillProvider
        stillsEnded = onStillsEnded
        val begin = { video: Boolean -> beginSession(current, glasses, openingPrompt, openingImage, handed, video) }
        // The decoder needs the app on the screen; behind the lock screen Live takes photos.
        if (liveVideo == null || !LiveVisionChoice.opensVideo(glasses) || IosBackgroundExecution.isInBackground) {
            begin(false)
            return true
        }
        _state.value = LiveUiState(state = GeminiLiveState.CONNECTING)
        // Joining the glasses' Wi-Fi changes the phone's network, which would cut a session that is already connected.
        preparing = mainScope.launch {
            val video = openLiveVideo(liveVideo, handed, current.spokenCues)
            preparing = null
            begin(video)
        }
        return true
    }

    /**
     * Opens the glasses' video for Live and checks that Gemini can be reached beside it. False: Live takes photos, and
     * [notice] says why.
     */
    private suspend fun openLiveVideo(source: GlassesLiveVideoSource, handed: LiveOpeningPhoto?, speak: Boolean): Boolean {
        val starting = getString(Res.string.i18n_ios_live_video_live_starting)
        _state.value = LiveUiState(state = GeminiLiveState.CONNECTING, detail = starting)
        // A photo that is already on its way needs the glasses first.
        if (handed != null) withTimeoutOrNull(handed.waitMs) { runCatching { handed.photo() } }
        val alreadyOn = IosGlassesLiveVideo.state.value is LiveVideoState.Playing
        if (!alreadyOn && !IosMobileData.isAvailable()) return photosInstead(Res.string.i18n_ios_live_video_live_no_mobile_data)
        if (speak && !alreadyOn) mainScope.launch { speaker.speak(starting) }
        IosGlassesLiveVideo.start(LiveVideoUser.GEMINI_LIVE, source)
        if (!IosGlassesLiveVideo.awaitPlaying(VIDEO_START_LIMIT_MS)) {
            val state = IosGlassesLiveVideo.state.value
            PlatformLogger.w(TAG, "Live video did not start: $state")
            (state as? LiveVideoState.Failed)?.refusal?.text(platformLanguageTag())?.let { text ->
                // Said before Live opens its microphone.
                if (speak) speaker.speak(text)
                return photosInstead(text)
            }
            return photosInstead(Res.string.i18n_ios_live_video_live_photos)
        }
        if (IosGlassesLiveVideo.onGlassesHotspot && !IosMobileData.reachesInternet()) {
            return photosInstead(Res.string.i18n_ios_live_video_live_no_internet)
        }
        _notice.value = getString(Res.string.i18n_ios_live_video_live_ready)
        return true
    }

    /** Leaves the glasses' network before Live connects, so the session gets the phone's own one. */
    private suspend fun photosInstead(reason: StringResource): Boolean = photosInstead(getString(reason))

    private suspend fun photosInstead(text: String): Boolean {
        IosGlassesLiveVideo.stop(LiveVideoUser.GEMINI_LIVE)
        withTimeoutOrNull(VIDEO_STOP_LIMIT_MS) { IosGlassesLiveVideo.state.first { !it.holdsGlasses || it is LiveVideoState.Playing } }
        PlatformLogger.w(TAG, "Live without video: $text")
        _notice.value = text
        return false
    }

    /** The video broke during the session: from now on each turn takes a photo ([LiveVideoStills]). */
    private fun watchLiveVideo() {
        videoJob?.cancel()
        videoJob = mainScope.launch {
            IosGlassesLiveVideo.state.first { it is LiveVideoState.Failed || it == LiveVideoState.Idle }
            _notice.value = getString(Res.string.i18n_ios_live_video_live_photos)
        }
    }

    private fun beginSession(
        current: IosLiveOptions,
        glasses: DeviceClass,
        openingPrompt: String?,
        openingImage: ByteArray?,
        handed: LiveOpeningPhoto?,
        video: Boolean,
    ) {
        // Screen off: iOS refuses to start the phone's microphone, so Live hears the glasses' own stream over Bluetooth.
        // The glasses cannot stream it and send a photo at once: each turn's photo is taken when the user stops speaking,
        // with the stream closed and the turn held until it is in (AFTER_SPEECH, as Android); the wake word's photo,
        // when there is one, opens the session.
        // EyeVue uses that microphone with the app open too, as on Android.
        val glassesMic = IosGlassesVoiceStream.preferredInForeground ||
            (IosBackgroundExecution.isInBackground && IosGlassesVoiceStream.isAvailable)
        val glassesAudio = if (glassesMic) IosLiveGlassesAudio() else null
        val chosen = if (video) {
            current.copy(vision = LiveVisionSettings(mode = LiveVisionMode.EVERY_TURN))
        } else if (glassesMic && current.vision.mode != LiveVisionMode.OFF) {
            current.copy(vision = current.vision.copy(mode = LiveVisionMode.AFTER_SPEECH))
        } else {
            current
        }
        if (glassesMic) {
            PlatformLogger.i(TAG, "Gemini Live app=${appStateName()}: glasses microphone over Bluetooth, vision=${chosen.vision.mode}")
        }
        videoPause?.end()
        // The glasses' voice and Wi-Fi share one antenna: their video pauses while Gemini speaks, as on Android.
        videoPause = if (video) LiveVideoPauseDriver(mainScope, ::platformElapsedRealtimeMillis, IosGlassesLiveVideo::setQuiet) else null
        val session = buildEngine(chosen, glasses, glassesAudio, video)
        engine = session
        videoPause?.let { pause ->
            pauseJob?.cancel()
            pauseJob = mainScope.launch { session.ui.collect(pause::onState) }
        }

        mirrorJob?.cancel()
        mirrorJob = engineScope.launch { session.ui.collect { _state.value = it } }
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
        // A handed-over photo is the opening photo: no second shutter.
        session.start(request(openingPrompt, openingImage, captureOpeningPhoto = camera != null && handed == null, openingPhoto = handed))
        if (video) watchLiveVideo()
    }

    /** Ends the session (the UI's Stop button). */
    fun stop() {
        PlatformLogger.i(TAG, "Stop requested app=${appStateName()}")
        preparing?.let { starting ->
            starting.cancel()
            preparing = null
            IosGlassesLiveVideo.stop(LiveVideoUser.GEMINI_LIVE)
            sessionOpen = false
            camera = null
            liveStill = null
            stillsEnded?.invoke()
            stillsEnded = null
            _state.value = LiveUiState(state = GeminiLiveState.STOPPED, detail = stoppedDetail.orEmpty())
            endBackgroundTask()
            return
        }
        engine?.let { running -> stoppedDetail?.let(running::stop) ?: running.stop() }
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

    private fun request(
        openingPrompt: String?,
        openingImage: ByteArray?,
        captureOpeningPhoto: Boolean,
        openingPhoto: LiveOpeningPhoto? = null,
    ): LiveStartRequest {
        val language = platformLanguageTag()
        return LiveStartRequest(
            language = language,
            imagePrompt = sharedDefaultImageQuestion(),
            systemPrompt = IosProSettingsStore.systemPrompt,
            openingPrompt = openingPrompt?.takeIf { it.isNotBlank() },
            openingImage = openingImage,
            captureOpeningPhoto = captureOpeningPhoto,
            openingPhoto = openingPhoto,
        )
    }

    /** SpokenQuestionFlow's pending photo (a file path) as the engine's opening photo (the JPEG bytes). */
    private fun LivePhoto.toOpeningPhoto(promptWithoutPhoto: String?): LiveOpeningPhoto {
        val pending = photo
        return LiveOpeningPhoto(
            waitMs = waitMs,
            promptWithPhoto = prompt.takeIf { it.isNotBlank() },
            promptWithoutPhoto = promptWithoutPhoto?.takeIf { it.isNotBlank() },
            photo = {
                val path = pending.await()
                if (path.isNullOrBlank()) null else withContext(Dispatchers.Default) { IosMediaPlatform.readFile(path) }
            },
        )
    }

    private fun buildEngine(current: IosLiveOptions, glasses: DeviceClass, glassesAudio: IosLiveGlassesAudio? = null, video: Boolean = false): LiveSessionEngine {
        val transport = PlatformHttpTransport()
        val photo: suspend (String) -> ByteArray? = { reason -> camera?.let { liveStill?.invoke() ?: it.capture(reason) } }
        // After the video broke: images are asked for when speech starts, but closing the microphone then would cut the question.
        val photoAfterVideo: suspend (String) -> ByteArray? = { reason ->
            if (glassesAudio == null) {
                photo(reason)
            } else {
                delay(SPEECH_STATE_SETTLE_MS)
                withTimeoutOrNull(LiveSessionPolicy.VISUAL_HOLD_MAX_MS) { state.first { !it.userSpeaking } }
                glassesAudio.withMicrophonePaused(reason) { photo(reason) }
            }
        }
        val videoStills =
            if (video) LiveVideoStills(
                videoState = { IosGlassesLiveVideo.state.value },
                newestFrame = IosGlassesLiveVideo::newestJpeg,
                photo = photoAfterVideo,
                signature = IosGlassesLiveVideo::sceneSignature,
                awaitFrame = IosGlassesLiveVideo::awaitFreshFrame,
                onTaking = { taking -> mainScope.launch { videoPause?.run { if (taking) onPictureWanted() else onPictureDone() } } },
            ) else null
        val subtitles = LiveSubtitles(GlassesBridge.display)
        val callAudio = IosLiveAudio(current.audio, restoreRoute = restoreAudioRoute)
        return LiveSessionEngine(
            scope = engineScope,
            tokens = LiveTokenClient(
                transport = transport,
                relayBaseUrl = { IosProAccountPlatform.relayBaseUrl },
                account = ::signedInAccount,
                economyPreferred = { AssistantPrefs.GeminiLive.proEconomy.get() },
                systemPrompt = { IosProSettingsStore.systemPrompt },
                // Android 2.6.0's fast path: a stored token with a locally active paid plan (or any
                // renewal) asks for the Live token at once; /auth/me only when it is refused or unknown.
                storedAccount = ::storedAccount,
                languageTag = ::platformLanguageTag,
            ),
            sockets = IosLiveSocketFactory,
            // iOS opens the call microphone only for an app on the screen.
            audio = when {
                glassesAudio == null -> callAudio
                IosBackgroundExecution.isInBackground -> glassesAudio
                else -> FallbackLiveAudio(glassesAudio, callAudio)
            },
            images = videoStills ?: LiveImageSource { reason ->
                val take: suspend () -> ByteArray? = { photo(reason) }
                if (glassesAudio != null) glassesAudio.withMicrophonePaused(reason) { take() } else take()
            },
            relay = LiveRelayClient(transport, { IosProAccountPlatform.relayBaseUrl }, { IosProAccountPlatform.apiToken() }),
            settings = LiveEngineSettings(
                vision = current.vision,
                echo = current.echo,
                logTranscripts = current.logTranscripts,
                announceAutomaticEnd = current.spokenCues,
                // HeyCyan AI photos take longer (photo + BLE download): its turn waits longer for the still.
                // So does a photo that only starts once the glasses' microphone is closed.
                visualHoldAfterSpeechMs = if (glasses == DeviceClass.HEY_CYAN || glassesAudio != null) {
                    LiveSessionPolicy.HEYCYAN_VISUAL_HOLD_TIMEOUT_MS
                } else {
                    LiveSessionPolicy.VISUAL_HOLD_TIMEOUT_MS
                },
            ),
            listener = object : LiveEngineListener {
                override suspend fun announce(kind: LiveAnnouncement) {
                    if (!current.spokenCues) return
                    speaker.speak(LiveAnnouncementMessages.text(kind, platformLanguageTag()))
                }

                override fun onTranscription(input: Boolean, text: String) = subtitles.onText(input, text)

                override fun onEnded(state: GeminiLiveState, detail: String) {
                    subtitles.close()
                    mainScope.launch {
                        PlatformLogger.i(TAG, "Gemini Live ended state=$state detail=$detail app=${appStateName()}")
                        sessionOpen = false
                        camera = null
                        liveStill = null
                        stillsEnded?.invoke()
                        stillsEnded = null
                        videoJob?.cancel()
                        pauseJob?.cancel()
                        videoPause?.end()
                        videoPause = null
                        IosGlassesLiveVideo.stop(LiveVideoUser.GEMINI_LIVE)
                        endBackgroundTask()
                    }
                }
            },
            languageTag = ::platformLanguageTag,
        )
    }

    /** The account stored on this phone (no network call), for the token fast path; null when signed out. */
    private fun storedAccount(): LiveAccount? {
        val token = IosProAccountPlatform.apiToken()
        if (token.isBlank()) return null
        val entitlement = IosProAccountPlatform.entitlement
        return LiveAccount(token, entitlement.plan, activeLocally = entitlement.isActiveLocally())
    }

    /** The relay account with its current plan (GET /auth/me), like Android's fetchAccountInfo: the fallback of [storedAccount]. */
    private suspend fun signedInAccount(): LiveAccount {
        val stored = IosProAccountPlatform.apiToken()
        if (stored.isBlank()) return LiveAccount("", "none")
        val account = IosProAccountPlatform.client.fetchAccount()
            .getOrElse { throw IllegalStateException(getString(Res.string.i18n_ios_live_account_check_failed, "${it.message}")) }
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
