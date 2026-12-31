package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.json.optInt
import com.fersaiyan.cyanbridge.shared.json.optString
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import kotlin.coroutines.cancellation.CancellationException
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

// ── Platform ports ──────────────────────────────────────────────────────────────────────────────

/** One open WebSocket. Implementations are thread-safe and never block. */
interface LiveSocket {
    /** Queues a text frame; false when the socket is closed or its send queue is full. */
    fun send(text: String): Boolean

    /** Starts a graceful close. */
    fun close(code: Int, reason: String)

    /** Drops the connection at once. */
    fun cancel()
}

/**
 * Callbacks of one socket, from any thread. A socket ends with exactly one of [onClosed] (a close
 * frame) or [onFailure] (a refused upgrade or a transport error).
 */
interface LiveSocketListener {
    fun onOpen()

    /** One text frame, or a binary frame decoded as UTF-8 (Google's direct endpoint sends JSON in binary frames). */
    fun onMessage(text: String)

    fun onClosed(code: Int, reason: String)

    /** [httpStatus] of a refused upgrade; [body] only where the platform can read it (iOS cannot: null). */
    fun onFailure(httpStatus: Int?, message: String?, body: String?)
}

fun interface LiveSocketFactory {
    fun connect(request: LiveConnectRequest, listener: LiveSocketListener): LiveSocket
}

/** Audio-session events a platform reports while Live holds the microphone (any thread). */
interface LiveAudioEvents {
    /** Another audio session (a phone call, Siri) took the microphone ([began]) or gave it back. */
    fun onInterruption(began: Boolean)

    fun onRouteChanged(description: String)

    /** Capture cannot continue; the session ends with this detail. */
    fun onCaptureError(detail: String)

    /** The platform changed how it captures (e.g. fell back to the iPhone microphone); shown as the status detail. */
    fun onInputNotice(detail: String) {}

    /** Echo cancellation was turned off (or on) for the rest of the session. */
    fun onEchoCancellation(available: Boolean) {}
}

/** Microphone counters for one log window ([LiveAudioPort.takeInputStats]). */
data class LiveInputStats(
    /** Tap buffers in the window, and how many of them could be converted. */
    val buffers: Int,
    val usableBuffers: Int,
    val frames: Long,
    val sampleRate: Int,
    /** Loudest buffer and mean level of the window, in dBFS (-200 for digital silence). */
    val maxDbfs: Double,
    val meanDbfs: Double,
    val totalBuffers: Long,
    /** How the platform captures right now (input, voice processing, rebuilds). */
    val capture: String,
) {
    override fun toString(): String =
        "buffers=$buffers usable=$usableBuffers frames=$frames @${sampleRate}Hz max=${fmtDb(maxDbfs)} dBFS " +
            "mean=${fmtDb(meanDbfs)} dBFS total=$totalBuffers [$capture]"

    private fun fmtDb(db: Double): String = if (db <= -199.0) "-inf" else ((db * 10).toLong() / 10.0).toString()
}

/**
 * Microphone and speaker of a Live session (Android: GeminiLiveAudioIo). Capture runs for the whole
 * session; [LiveSessionEngine] decides what reaches Gemini.
 */
interface LiveAudioPort {
    /**
     * Opens the audio session (Bluetooth headset preferred) and starts capture and playback.
     * [onPcm16k] receives 16 kHz mono PCM16 little-endian in any packet size, from any thread.
     * Returns null on success, otherwise what failed.
     */
    suspend fun begin(onPcm16k: (ByteArray) -> Unit, events: LiveAudioEvents): String?

    /** Queues 24 kHz mono PCM16 little-endian model speech; never blocks. */
    fun play(pcm24k: ByteArray)

    /** Drops queued model speech (barge-in). */
    fun interruptPlayback()

    /** True while queued model speech is still being played. */
    val isPlaying: Boolean

    /** Stops capture and playback and gives the audio route back. Idempotent; safe before [begin]. */
    fun end()

    /** One line about the current route for logs and the UI. */
    fun describeRoute(): String = ""

    /** Microphone counters since the previous call (the engine logs them every 5 s), or null when unknown. */
    fun takeInputStats(): LiveInputStats? = null

    /** Whole-session capture summary for the end-of-session log line. */
    fun captureSummary(): String = ""
}

/** Fresh glasses photos for Live (Android: GeminiLiveGlassesImageCapture). */
fun interface LiveImageSource {
    /** A new JPEG from the glasses, or null. May take seconds and make the glasses' shutter sound. */
    suspend fun capture(reason: String): ByteArray?
}

/** What the platform does around a session: spoken notices and the end (Android: the service's TTS and stopLive). */
interface LiveEngineListener {
    /** Speaks [kind] and returns when it was spoken (or at once). Terminal ones play before the audio route is released. */
    suspend fun announce(kind: LiveAnnouncement) {}

    /** The next words of the wearer's ([input]) or Gemini's transcript. */
    fun onTranscription(input: Boolean, text: String) {}

    /** The session is over ([GeminiLiveState.STOPPED] or [GeminiLiveState.ERROR]) and the audio route was given back. */
    fun onEnded(state: GeminiLiveState, detail: String) {}
}

// ── Requests, settings, state ────────────────────────────────────────────────────────────────────

data class LiveStartRequest(
    /** App language tag, e.g. "pt-BR": the setup's default language and Accept-Language. */
    val language: String,
    /** Default image question (Android ImageQuestionPromptResolver.baseQuestion). */
    val imagePrompt: String,
    /** The Pro instructions; blank uses [LiveProtocol.DEFAULT_ASSISTANT_PROMPT]. */
    val systemPrompt: String = "",
    /** The user's question that started Live, sent once the session is set up (after the opening photo, if any). */
    val openingPrompt: String? = null,
    /** A photo already taken for the opening turn (a photo question routed to Live). */
    val openingImage: ByteArray? = null,
    /** Take a glasses photo for the opening turn now ([LiveVisionSettings.takesOpeningPhoto]). */
    val captureOpeningPhoto: Boolean = true,
    /**
     * A photo question routed to Live before its photo was in (Android GeminiLiveOpeningImage): the
     * session starts at once and the photo opens it when it comes within [LiveOpeningPhoto.waitMs].
     * Takes the place of [captureOpeningPhoto]. While a session runs, the photo is added to it.
     */
    val openingPhoto: LiveOpeningPhoto? = null,
)

/** How echo of Gemini's own voice is kept out of the microphone stream. */
enum class LiveEchoMode {
    /** Android behaviour: the microphone always streams; the platform's echo cancellation and Gemini's VAD handle barge-in. */
    FULL_DUPLEX,

    /**
     * The microphone has no echo cancellation (the glasses' HFP link): Android 2.6.0's
     * [PlaybackEchoGate] replaces microphone audio with silence of the same length while Gemini's
     * reply plays and for [LiveEngineSettings.echoTailMs] after it, with no barge-in pass-through.
     * The stream stays continuous for Gemini's VAD.
     */
    HALF_DUPLEX,
}

data class LiveEngineSettings(
    val vision: LiveVisionSettings = LiveVisionSettings(),
    /** [LiveTools] names to request; iOS has no Local Agent, so only end_session. */
    val tools: List<String> = listOf(LiveTools.END_SESSION),
    val echo: LiveEchoMode = LiveEchoMode.FULL_DUPLEX,
    /** Android arms the 60 s idle close only after an answer; iOS also arms it when the session is first ready. */
    val idleTimeoutFromSetup: Boolean = true,
    val idleTimeoutMs: Long = LiveSessionPolicy.POST_RESPONSE_IDLE_MS,
    val maxSessionMs: Long = LiveSessionPolicy.MAX_SESSION_DURATION_MS,
    /** Speak [LiveAnnouncement.ENDED] when Live closes by itself (idle, goodbye). */
    val announceAutomaticEnd: Boolean = true,
    /** Transcripts are never logged unless this is on (they end up in support logs). */
    val logTranscripts: Boolean = false,
    /** When the platform turns echo cancellation off, gate the microphone while Gemini speaks instead of risking self-interruption. */
    val halfDuplexWithoutEchoCancellation: Boolean = true,
    /** Microphone level and packet log interval while the session runs. */
    val levelLogIntervalMs: Long = 5_000L,
    val phoneTaskUnavailableMessage: String = "Phone control is not available in the iPhone app. Tell the user it cannot be done from here.",
    /**
     * How long after the wearer stops speaking a turn waits for its fresh still (Android
     * visualHoldTimeoutMs): 3 s, HeyCyan [LiveSessionPolicy.HEYCYAN_VISUAL_HOLD_TIMEOUT_MS] (its AI photo is slower).
     */
    val visualHoldAfterSpeechMs: Long = LiveSessionPolicy.VISUAL_HOLD_TIMEOUT_MS,
    /** Hard cap of a held turn from the start of speech. */
    val visualHoldMaxMs: Long = LiveSessionPolicy.VISUAL_HOLD_MAX_MS,
    /** Per-turn stills as labelled, in-order `clientContent` notes where the connection takes client images (Android labelledStills). */
    val labelledStills: Boolean = true,
    /**
     * The microphone streams from the start and across window rotations: what it hears before
     * Gemini's setupComplete is kept (at most [LivePreSetupAudio.MAX_BYTES]) and sent right after.
     * Never while Live's own spoken cues play (plus [echoTailMs]).
     */
    val captureBeforeSetup: Boolean = true,
    /** Echo tail after Gemini's reply ([LiveEchoMode.HALF_DUPLEX]) and after Live's own spoken cues. */
    val echoTailMs: Long = LiveSessionPolicy.HEADSET_ECHO_TAIL_MS,
)

enum class LivePhase { IDLE, CONNECTING, LISTENING, SPEAKING, ENDED }

/** What a Live status UI shows. */
data class LiveUiState(
    val state: GeminiLiveState = GeminiLiveState.IDLE,
    val detail: String = "",
    val route: LiveConnectionRoute? = null,
    val modelSpeaking: Boolean = false,
    val userSpeaking: Boolean = false,
    val listeningSinceMs: Long = 0L,
    val imagesSent: Int = 0,
    val vision: String = "",
    val audioRoute: String = "",
    val userText: String = "",
    val modelText: String = "",
) {
    val active: Boolean
        get() = state == GeminiLiveState.REQUESTING_TOKEN || state == GeminiLiveState.CONNECTING ||
            state == GeminiLiveState.LISTENING || state == GeminiLiveState.RECONNECTING

    val phase: LivePhase
        get() = when (state) {
            GeminiLiveState.IDLE -> LivePhase.IDLE
            GeminiLiveState.STOPPED, GeminiLiveState.ERROR -> LivePhase.ENDED
            GeminiLiveState.LISTENING -> if (modelSpeaking) LivePhase.SPEAKING else LivePhase.LISTENING
            else -> LivePhase.CONNECTING
        }
}

/** Window rotations of the current (or last) session (Android GeminiLiveClient.WindowDiagnostics). */
data class LiveWindowDiagnostics(
    val rotations: Int = 0,
    /** Renewals that used the token fetched ahead of the rotation. */
    val prefetchedRenewals: Int = 0,
    /** Renewals that had to fetch their token when they started. */
    val fetchedRenewals: Int = 0,
    /** [LiveSessionEngine]'s clock when the last rotation retired its socket; 0 before the first. */
    val lastRotationAtMs: Long = 0L,
)

/**
 * One Gemini Live conversation without platform code: token, socket lifecycle, setup, audio
 * streaming, model speech, images, tools, idle/limit timers, reconnects and billing reports.
 *
 * Ported from Android 2.6.0:
 * - `GeminiLiveClient` (socket, setup, server events, capture gating, direct-token windows and their
 *   rotation, renewal prefetch, reconnect/resumption, the microphone before setup, the echo gate, metering),
 * - `GeminiLiveSessionState` (flags, counters, billing watermarks),
 * - `GeminiLiveForegroundService` (60 s idle close, 15 min maximum, tool calls, end-after-reply, opening turns),
 * - `GeminiLiveVisionController` (automatic stills, labelled stills, image budget, photo-button images).
 *
 * Every mode (Free, Economy, Private) runs on a direct Google token from a current server: each
 * token is single-use and lasts one window ([LiveSessionConfig.renewable]); the session moves to the
 * next window with a new token and its resumption handle ([LiveSessionPolicy.RENEW_LEAD_MS] before
 * the expiry, or at Google's goAway, after Gemini's turn). The microphone and the platform audio keep
 * running across a rotation. An old server's proxy session ([LiveSessionConfig.viaProxy]) keeps the
 * explicit restart and the five-minute cap.
 *
 * Threading: every method may be called from any thread; work runs on [scope], which must be
 * confined to one thread at a time (e.g. `Dispatchers.Default.limitedParallelism(1)`), so the
 * state below needs no locks. One engine runs one session at a time and can be started again
 * after it ended.
 */
@OptIn(ExperimentalUuidApi::class)
class LiveSessionEngine(
    private val scope: CoroutineScope,
    private val tokens: LiveTokenSource,
    private val sockets: LiveSocketFactory,
    private val audio: LiveAudioPort,
    private val images: LiveImageSource? = null,
    private val relay: LiveRelayReporter? = null,
    private val settings: LiveEngineSettings = LiveEngineSettings(),
    private val listener: LiveEngineListener = object : LiveEngineListener {},
    private val clock: () -> Long = ::platformCurrentTimeMillis,
    private val newSessionId: () -> String = { Uuid.random().toString() },
    private val imageTurns: LiveImageTurns = LiveImageTurns(),
    private val languageTag: () -> String = { "" },
) {
    private val _ui = MutableStateFlow(LiveUiState())
    val ui: StateFlow<LiveUiState> = _ui.asStateFlow()

    /** Window rotations of the current (or last) session, for logs and tests. */
    var windowDiagnostics: LiveWindowDiagnostics = LiveWindowDiagnostics()
        private set

    // Lifecycle (GeminiLiveSessionState)
    private var active = false
    private var stopping = false
    private var setupComplete = false
    private var speechActive = false
    private var modelSpeaking = false
    private var meteredConnectionAttempted = false
    private var captureEnabled = false
    private var capturePaused = false
    private var state = GeminiLiveState.IDLE
    private var config: LiveSessionConfig? = null
    private var request: LiveStartRequest? = null
    private var sessionResumptionHandle: String? = null
    private var reconnectAttempt = 0
    private var listeningStartedAtMs = 0L
    private var socket: LiveSocket? = null
    /** Bumped for every new socket, a window rotation and the end: callbacks of older sockets are ignored. */
    private var socketGeneration = 0

    // Direct-token windows (GeminiLiveSessionState / GeminiLiveClient 2.6.0)
    /** The current direct token already opened a socket (tokens are single-use): the next connect renews it. */
    private var tokenSpent = false
    /** Why the last window's socket failed (not an expiry), sent with the next renewal. */
    private var pendingConnectError: String? = null
    /** Consecutive sockets that failed before Gemini's setupComplete. */
    private var preSetupFailures = 0
    /** Google asked to go away (or the window ends) while Gemini was speaking: rotate after the turn. */
    private var rotationPending = false
    private var fallbackAnnounced = false
    private var imageLimitAnnounced = false
    /** Google's usageMetadata was reported since the last billed turn (no audio-ms estimate needed). */
    private var usageReportedThisTurn = false
    /** The session reached its first setupComplete (later ones are window rotations or reconnects). */
    private var firstSetupDone = false
    private var prefetchedRenewal: PrefetchedRenewal? = null
    /** True while [renewalPrefetchJob] waits for the relay (not while it waits for its time). */
    private var renewalPrefetchFetching = false

    /** A renewal token for the window after [forConfig]; [requestedAtMs] bounds its age. */
    private class PrefetchedRenewal(val forConfig: LiveSessionConfig, val requestedAtMs: Long, val next: LiveSessionConfig)

    // Metering (GeminiLiveSessionState)
    private var inputAudioMs = 0L
    private var outputAudioMs = 0L
    private var imagesQueued = 0
    private var imageSendFailures = 0
    /** 40 ms microphone packets that reached the engine, and those sent to Gemini (input_ms counts the sent ones). */
    private var micPackets = 0L
    private var packetsSent = 0L
    /** Packets the echo gate (or a spoken cue) replaced with silence. */
    private var packetsSilenced = 0L
    private var modelTurns = 0
    private var interruptions = 0
    /** [LiveEngineSettings.echo], switched to half duplex when the platform loses echo cancellation. */
    private var echoMode = settings.echo
    private var visionReportId = ""
    private var lastBilledInputMs = 0L
    private var lastBilledOutputMs = 0L
    private var lastBilledImages = 0
    private var lastUsageTotalTokens = 0

    // Jobs
    private var tokenJob: Job? = null
    private var reconnectJob: Job? = null
    private var renewJob: Job? = null
    private var windowRotationJob: Job? = null
    private var renewalPrefetchJob: Job? = null
    private var sessionResumptionJob: Job? = null
    private var meteredLimitJob: Job? = null
    private var maxDurationJob: Job? = null
    private var idleJob: Job? = null
    private var visualHoldTimeoutJob: Job? = null
    private var openingJob: Job? = null
    private var stillJob: Job? = null
    private var endPhotoJob: Job? = null
    private var intervalJob: Job? = null
    private var turnSenderJob: Job? = null
    private var playbackWatchJob: Job? = null
    private var pendingEndTimeout: Job? = null
    private var cueJob: Job? = null
    private var levelsJob: Job? = null
    private var pendingEndAction: (suspend () -> Unit)? = null

    // Audio and vision helpers
    private val hold = LiveVisualAudioHold()
    private val chunker = LivePcmChunker()
    private val questions = LiveQuestionTurnQueue()
    private val detector = LiveSpeechActivityDetector { speaking -> onLocalSpeech(speaking) }
    private val preSetupAudio = LivePreSetupAudio()
    /** Android's headset setting: the HFP microphone has no echo canceller, so no barge-in pass-through. */
    private val echoGate = PlaybackEchoGate(clock, tailMs = settings.echoTailMs, minBargeInRms = Double.MAX_VALUE)
    private val captureLock = Mutex()

    /** Serializes a start (which suspends while the audio route opens) with the audio release of a teardown. */
    private val lifecycleLock = Mutex()
    private var captureInProgress = false
    private var openingPhotoPending = false
    private var visionUserSpeaking = false
    private var visualHoldArmed = false
    /** True while the microphone runs before `setupComplete` (session start, window rotation): packets go to [preSetupAudio]. */
    private var captureBeforeSetup = false
    /** Live's own spoken cues playing now, and the end of their echo tail ([cueGating]). */
    private var cuesSpeaking = 0
    private var cueGateUntilMs = 0L
    private var lastAutomaticStillMs = 0L
    private var lastManualImageMs = 0L
    private var budgetNoticeShown = false
    private var newUserTurn = true
    private var newModelTurn = true

    private val isLive: Boolean get() = active && setupComplete

    private val audioEvents = object : LiveAudioEvents {
        override fun onInterruption(began: Boolean) {
            scope.launch { onAudioInterruption(began) }
        }

        override fun onRouteChanged(description: String) {
            scope.launch {
                PlatformLogger.i(TAG, "Audio route changed: $description")
                _ui.update { it.copy(audioRoute = description) }
                if (active && state == GeminiLiveState.LISTENING) setState(GeminiLiveState.LISTENING, "Audio route changed")
            }
        }

        override fun onCaptureError(detail: String) {
            scope.launch {
                PlatformLogger.e(TAG, "Live capture error: $detail")
                // Said aloud: with the screen off the user only hears the glasses (it was silent before).
                if (active) teardown(GeminiLiveState.ERROR, detail, LiveAnnouncement.GENERIC_FAILURE)
            }
        }

        override fun onInputNotice(detail: String) {
            scope.launch {
                PlatformLogger.w(TAG, "Live input notice: $detail")
                if (active) _ui.update { it.copy(detail = detail, audioRoute = audio.describeRoute()) }
            }
        }

        override fun onEchoCancellation(available: Boolean) {
            scope.launch {
                if (!available && echoMode == LiveEchoMode.FULL_DUPLEX && settings.halfDuplexWithoutEchoCancellation) {
                    echoMode = LiveEchoMode.HALF_DUPLEX
                    PlatformLogger.w(TAG, "Echo cancellation is off: microphone gated while Gemini speaks (echo gate) for this session")
                }
            }
        }
    }

    // ── Public API (any thread) ──

    /**
     * Starts a session. While one runs, a start carrying [LiveStartRequest.openingImage] (or an
     * [LiveStartRequest.openingPhoto] that arrives) adds that photo question to it (Android
     * LiveStartDecision.ADD_TO_SESSION); other repeats are ignored.
     */
    fun start(request: LiveStartRequest) {
        scope.launch { handleStart(request) }
    }

    fun stop(detail: String = "Stopped") {
        scope.launch {
            if (active) teardown(GeminiLiveState.STOPPED, detail)
        }
    }

    /** 16 kHz mono PCM16 LE from the microphone, any packet size. */
    fun offerPcm(pcm16k: ByteArray) {
        if (pcm16k.isEmpty()) return
        scope.launch { onPcm(pcm16k) }
    }

    /** A photo the user took with the glasses' button while Live runs: it goes in as visual context. */
    fun offerManualPhoto(jpeg: ByteArray) {
        scope.launch { onManualPhoto(jpeg) }
    }

    /** A typed question while Live runs. */
    fun sendText(text: String) {
        scope.launch { sendTextTurn(text) }
    }

    // ── Start ──

    private suspend fun handleStart(next: LiveStartRequest) = lifecycleLock.withLock { startLocked(next) }

    private suspend fun startLocked(next: LiveStartRequest) {
        if (active) {
            val handed = next.openingPhoto
            if (next.openingImage != null && next.openingImage.isNotEmpty()) {
                PlatformLogger.i(TAG, "Adding a photo question to the running Live session prompt=${next.openingPrompt != null}")
                cancelIdle("new photo question")
                questions.offer(LiveQuestionTurn(next.openingImage, next.openingPrompt))?.let { sendQuestionTurns(listOf(it)) }
            } else if (handed != null) {
                addHandedPhotoToSession(handed, next.openingPrompt)
            } else {
                PlatformLogger.i(TAG, "Ignoring duplicate Live start while a session is active")
            }
            return
        }
        resetForStart()
        active = true
        stopping = false
        request = next
        // The microphone streams from the start; what it hears before setupComplete is sent right after it.
        captureBeforeSetup = settings.captureBeforeSetup
        setState(GeminiLiveState.REQUESTING_TOKEN, "Requesting secure Live session")
        PlatformLogger.i(
            TAG,
            "Live start requested language=${next.language} prompt_chars=${next.imagePrompt.length} " +
                "opening_prompt=${next.openingPrompt != null} opening_image=${next.openingImage != null} " +
                "opening_photo=${next.openingPhoto != null} vision=${settings.vision.mode} echo=${settings.echo} " +
                "tools=${settings.tools} capture_before_setup=$captureBeforeSetup",
        )
        maxDurationJob = scope.launch {
            delay(settings.maxSessionMs)
            PlatformLogger.w(TAG, "Live max duration (${settings.maxSessionMs / 60_000L} min) reached, stopping")
            listener.announce(LiveAnnouncement.SESSION_ENDED)
            delay(LiveSessionPolicy.MAX_DURATION_ANNOUNCEMENT_GRACE_MS)
            teardown(GeminiLiveState.STOPPED, "Live reached its ${settings.maxSessionMs / 60_000L}-minute maximum")
        }
        queueOpeningTurn(next)

        // The token and the socket are set up while the audio route (Bluetooth HFP) settles.
        tokenJob = scope.launch { requestTokenAndConnect(next) }

        val audioError = try {
            audio.begin(onPcm16k = ::offerPcm, events = audioEvents)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            e.message ?: "Live audio could not start"
        }
        if (stopping || !active) {
            audio.end()
            return
        }
        if (audioError != null) {
            PlatformLogger.e(TAG, "Live audio did not start: $audioError")
            // Said aloud: a start from the locked phone otherwise ended with the glasses' beep and nothing else.
            teardown(GeminiLiveState.ERROR, audioError, LiveAnnouncement.GENERIC_FAILURE)
            return
        }
        val route = audio.describeRoute()
        PlatformLogger.i(TAG, "Live audio ready route=$route")
        _ui.update { it.copy(audioRoute = route) }
        // Spoken over the session's route while the socket connects. The microphone is gated while
        // it plays and for its echo tail ([cueGating]): the cue is not a question.
        cueJob = speakCue(LiveAnnouncement.INITIALIZING)
    }

    private suspend fun requestTokenAndConnect(next: LiveStartRequest) {
        val result = try {
            Result.success(tokens.requestSession(next.language.ifBlank { "en" }, next.imagePrompt, settings.tools, null))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
        if (!active) return
        result.onSuccess { granted ->
            config = granted
            _ui.update { it.copy(route = granted.route) }
            PlatformLogger.i(TAG, "Live token ok $granted")
            announceFallbackOnce(granted)
            connectOrReconnect()
        }.onFailure { error ->
            PlatformLogger.e(TAG, "Live token failed: ${error.message}")
            val announcement = when {
                error.message == LiveTokenClient.SIGN_IN_REQUIRED -> LiveAnnouncement.SIGN_IN_REQUIRED
                else -> LiveTokenFailures.announcement((error as? LiveTokenRejection)?.errorCode)
            }
            teardown(GeminiLiveState.ERROR, LiveTokenFailures.detail(error, request?.language.orEmpty()), announcement)
        }
    }

    /** Tells the user once per session that Economy was served with a Private token. */
    private fun announceFallbackOnce(granted: LiveSessionConfig) {
        if (granted.fallbackFrom != LiveTokenModes.ECONOMY || fallbackAnnounced) return
        fallbackAnnounced = true
        PlatformLogger.i(TAG, "Economy Live was full; this session runs on a Private token at the Economy price")
        speakCue(LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE)
    }

    private fun queueOpeningTurn(next: LiveStartRequest) {
        val given = next.openingImage?.takeIf { it.isNotEmpty() }
        val handed = next.openingPhoto
        val source = images
        when {
            given != null -> questions.offer(LiveQuestionTurn(given, next.openingPrompt))
            handed != null -> awaitOpeningPhoto(
                label = "handed-over",
                waitMs = handed.waitMs,
                promptWithPhoto = handed.promptWithPhoto ?: next.openingPrompt,
                promptWithoutPhoto = handed.promptWithoutPhoto ?: next.openingPrompt,
                fetch = handed.photo,
            )
            next.captureOpeningPhoto && settings.vision.takesOpeningPhoto && source != null -> awaitOpeningPhoto(
                label = "opening",
                waitMs = settings.vision.openingPhotoWaitMs,
                promptWithPhoto = next.openingPrompt,
                promptWithoutPhoto = next.openingPrompt,
                fetch = { captureForSession(source, "opening") },
            )
            else -> {
                questions.offer(LiveQuestionTurn(null, next.openingPrompt))
                setVision(
                    when {
                        source == null -> "Glasses vision: no camera source"
                        settings.vision.mode == LiveVisionMode.EVERY_TURN -> "Glasses vision: a fresh photo each time you speak"
                        settings.vision.mode == LiveVisionMode.AFTER_SPEECH -> "Glasses vision: a fresh photo when you stop speaking"
                        else -> "Glasses vision: photo button only"
                    },
                )
            }
        }
    }

    /**
     * GeminiLiveOpeningImage: the session starts at once; the photo opens it when it comes within
     * [waitMs] (queued until setup, or sent right away after) with [promptWithPhoto], else
     * [promptWithoutPhoto] does. A photo that comes later still goes in as visual context.
     */
    private fun awaitOpeningPhoto(
        label: String,
        waitMs: Long,
        promptWithPhoto: String?,
        promptWithoutPhoto: String?,
        fetch: suspend () -> ByteArray?,
    ) {
        openingPhotoPending = true
        setVision(if (label == "opening") "Glasses vision: taking the opening photo" else "Glasses vision: waiting for the question's photo")
        openingJob = scope.launch {
            val startedAt = clock()
            val capture = async { fetchPhoto(label, fetch) }
            val photo = withTimeoutOrNull(waitMs) { capture.await() }
            openingPhotoPending = false
            if (!active) return@launch
            PlatformLogger.i(TAG, "Live opening turn image=${photo != null} bytes=${photo?.size ?: 0} source=$label after ${clock() - startedAt} ms")
            val ready = questions.offer(LiveQuestionTurn(photo, if (photo != null) promptWithPhoto else promptWithoutPhoto))
            // A held first turn is released right after its photo went out (or at once without one).
            if (ready != null) sendQuestionTurns(listOf(ready))
            if ((ready == null || photo == null) && hold.isHolding) releaseAudioAfterVisualContext()
            if (photo != null) return@launch
            setVision("Glasses vision: opening photo still on its way")
            PlatformLogger.i(TAG, "Opening photo not in after $waitMs ms; Live goes on and sends it when it arrives")
            // The photo still matters as visual context for the next question.
            val late = capture.await()
            if (late == null) {
                setVision("Glasses vision: no opening photo (glasses busy or not connected)")
                PlatformLogger.w(TAG, "Opening photo never arrived (${clock() - startedAt} ms)")
                return@launch
            }
            if (!active) return@launch
            val lateTurn = questions.offer(LiveQuestionTurn(late, null))
            PlatformLogger.i(TAG, "Opening photo arrived late (${clock() - startedAt} ms, ${late.size} bytes); sending it as visual context")
            if (lateTurn != null) sendQuestionTurns(listOf(lateTurn))
            setVision("Glasses vision: late opening photo sent")
        }
    }

    /** A photo question for the running session whose photo is still on its way: added when it arrives. */
    private fun addHandedPhotoToSession(handed: LiveOpeningPhoto, openingPrompt: String?) {
        PlatformLogger.i(TAG, "A photo question for the running Live session; adding it when its photo arrives")
        cancelIdle("new photo question")
        scope.launch {
            val photo = fetchPhoto("handed-over", handed.photo)
            if (!active) return@launch
            if (photo == null) {
                PlatformLogger.w(TAG, "The photo question's photo never arrived; nothing added to the running session")
                return@launch
            }
            questions.offer(LiveQuestionTurn(photo, handed.promptWithPhoto ?: openingPrompt))?.let { sendQuestionTurns(listOf(it)) }
        }
    }

    private suspend fun fetchPhoto(label: String, fetch: suspend () -> ByteArray?): ByteArray? = try {
        fetch()?.takeIf { it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        PlatformLogger.w(TAG, "Live $label photo failed: ${e.message}")
        null
    }

    private fun resetForStart() {
        reconnectAttempt = 0
        meteredConnectionAttempted = false
        tokenSpent = false
        pendingConnectError = null
        preSetupFailures = 0
        rotationPending = false
        fallbackAnnounced = false
        imageLimitAnnounced = false
        usageReportedThisTurn = false
        firstSetupDone = false
        prefetchedRenewal = null
        renewalPrefetchFetching = false
        windowDiagnostics = LiveWindowDiagnostics()
        inputAudioMs = 0L
        outputAudioMs = 0L
        imagesQueued = 0
        imageSendFailures = 0
        micPackets = 0L
        packetsSent = 0L
        packetsSilenced = 0L
        modelTurns = 0
        interruptions = 0
        echoMode = settings.echo
        visionReportId = newSessionId()
        lastBilledInputMs = 0L
        lastBilledOutputMs = 0L
        lastBilledImages = 0
        lastUsageTotalTokens = 0
        setupComplete = false
        speechActive = false
        modelSpeaking = false
        captureEnabled = false
        capturePaused = false
        captureBeforeSetup = false
        sessionResumptionHandle = null
        config = null
        listeningStartedAtMs = 0L
        questions.reset()
        hold.clear()
        chunker.reset()
        detector.reset()
        preSetupAudio.clear()
        echoGate.reset()
        captureInProgress = false
        openingPhotoPending = false
        visionUserSpeaking = false
        visualHoldArmed = false
        cuesSpeaking = 0
        cueGateUntilMs = 0L
        lastAutomaticStillMs = 0L
        lastManualImageMs = 0L
        budgetNoticeShown = false
        newUserTurn = true
        newModelTurn = true
        pendingEndAction = null
        _ui.value = LiveUiState()
    }

    // ── Connection (GeminiLiveClient.connectOrReconnect and the socket listener) ──

    private fun connectOrReconnect() {
        if (!active) return
        val current = config ?: return
        if (LiveSessionPolicy.requiresExplicitRestart(current) && meteredConnectionAttempted) {
            PlatformLogger.i(TAG, "Prevented repeat Free/Economy proxy connection without new user request")
            return
        }
        // Direct tokens are single-use and last one window: a reconnect (window end, goAway, a drop)
        // needs the next window's token first.
        if (current.renewable && (tokenSpent || clock() >= current.expiresAtMs - LiveSessionPolicy.EXPIRY_GUARD_MS)) {
            renewToken()
            return
        }
        if (clock() >= current.expiresAtMs) {
            teardown(GeminiLiveState.ERROR, "Live session expired. Start a new session.", LiveAnnouncement.SESSION_ENDED)
            return
        }
        setupComplete = false
        clearDelayedAudio()
        socket?.cancel()
        socket = null
        setState(
            if (reconnectAttempt == 0) GeminiLiveState.CONNECTING else GeminiLiveState.RECONNECTING,
            if (current.viaProxy) "Connecting to the CyanBridge Live relay" else "Connecting to Google",
        )
        imageTurns.onConnecting(direct = !current.viaProxy)
        val connectRequest = LiveProtocol.buildConnectRequest(current, visionReportId, imageTurns.requestCapabilities, languageTag)
        if (LiveSessionPolicy.requiresExplicitRestart(current)) meteredConnectionAttempted = true
        if (current.renewable) tokenSpent = true
        val callbacks = SocketCallbacks(++socketGeneration, current)
        PlatformLogger.i(TAG, "Opening Live socket #${callbacks.generation} $connectRequest")
        socket = try {
            sockets.connect(connectRequest, callbacks)
        } catch (e: Throwable) {
            PlatformLogger.e(TAG, "Live socket could not be opened: ${e.message}")
            teardown(GeminiLiveState.ERROR, "Gemini Live connection failed. Please try again.")
            return
        }
    }

    private inner class SocketCallbacks(val generation: Int, val config: LiveSessionConfig) : LiveSocketListener {
        override fun onOpen() {
            scope.launch { handleOpen(this@SocketCallbacks) }
        }

        override fun onMessage(text: String) {
            // A retired socket's last messages only report usage.
            scope.launch { handleServerMessage(text, current = generation == socketGeneration) }
        }

        override fun onClosed(code: Int, reason: String) {
            scope.launch { handleClosed(this@SocketCallbacks, code, reason) }
        }

        override fun onFailure(httpStatus: Int?, message: String?, body: String?) {
            scope.launch { handleFailure(this@SocketCallbacks, httpStatus, message, body) }
        }
    }

    private fun handleOpen(callbacks: SocketCallbacks) {
        val current = socket
        if (callbacks.generation != socketGeneration || current == null) return
        if (!active) {
            current.close(1000, "stopped")
            return
        }
        reconnectAttempt = 0
        val setup = LiveProtocol.buildSetup(
            config = callbacks.config,
            sessionResumptionHandle = sessionResumptionHandle,
            language = request?.language?.ifBlank { "en" } ?: "en",
            imagePrompt = request?.imagePrompt.orEmpty(),
            systemPrompt = request?.systemPrompt.orEmpty(),
            tools = settings.tools,
        )
        // Never log the user's instructions or the resumption handle.
        PlatformLogger.i(
            TAG,
            "Socket #${callbacks.generation} open; sending Live setup model=${callbacks.config.model} " +
                "serverProvided=${setup.serverProvided} resuming=${!sessionResumptionHandle.isNullOrBlank()}",
        )
        if (!current.send(setup.json)) {
            handleFailure(callbacks, null, "Live setup could not be sent", null)
            return
        }
        when {
            callbacks.config.renewable -> scheduleWindowRotation(callbacks.config)
            !LiveSessionPolicy.requiresExplicitRestart(callbacks.config) -> scheduleSessionResumption(callbacks.generation)
        }
        setState(GeminiLiveState.CONNECTING, "Connected; waiting for Gemini setup")
    }

    private fun handleClosed(callbacks: SocketCallbacks, code: Int, reason: String) {
        if (callbacks.generation != socketGeneration) {
            PlatformLogger.d(TAG, "Retired Live socket #${callbacks.generation} closed code=$code")
            return
        }
        val wasSetupComplete = setupComplete
        val listeningMs = listeningDurationMs()
        PlatformLogger.w(TAG, "Live socket closed code=$code reason=${reason.take(120)} active=$active setupComplete=$wasSetupComplete listening_ms=$listeningMs")
        if (imageTurns.onSocketClosed(code, reason)) {
            PlatformLogger.w(TAG, "Live server refused a photo+question turn; using frame + wait + text from now on")
        }
        socket = null
        setupComplete = false
        if (callbacks.config.renewable && active) {
            renewAfterClose(callbacks.config, wasSetupComplete, code, reason)
            return
        }
        if (failedBeforeSetup(callbacks.config, wasSetupComplete, "Gemini Live connection failed ($code). Please try again.")) return
        if (active && LiveSessionPolicy.requiresExplicitRestart(callbacks.config)) {
            PlatformLogger.i(TAG, "Proxy Live socket closed; a new connection requires a user action")
            teardown(GeminiLiveState.STOPPED, "Live disconnected (${reason.ifBlank { "code $code" }.take(60)})", LiveAnnouncement.SESSION_ENDED)
            return
        }
        reconnectAfterDrop(callbacks.config, wasSetupComplete, listeningMs, reason)
    }

    private fun handleFailure(callbacks: SocketCallbacks, httpStatus: Int?, message: String?, body: String?) {
        if (callbacks.generation != socketGeneration) {
            PlatformLogger.d(TAG, "Retired Live socket #${callbacks.generation} failed: $message")
            return
        }
        val wasSetupComplete = setupComplete
        val listeningMs = listeningDurationMs()
        socket?.cancel()
        socket = null
        setupComplete = false
        PlatformLogger.w(TAG, "Live socket failed http=${httpStatus ?: "none"} setupComplete=$wasSetupComplete err=$message")
        imageTurns.onSocketClosed(null, message)
        val readableBody = if (LiveSocketFailurePolicy.shouldReadBody(httpStatus)) body.orEmpty() else ""
        when (val outcome = LiveSocketFailurePolicy.classify(callbacks.config, httpStatus, readableBody, message)) {
            LiveSocketFailurePolicy.Outcome.FreeDailyLimit -> {
                endForUsageLimit(LiveAnnouncement.FREE_DAILY_LIMIT_REACHED)
                return
            }
            LiveSocketFailurePolicy.Outcome.QuotaExhausted -> {
                endForUsageLimit(LiveAnnouncement.quotaExhausted(callbacks.config.plan))
                return
            }
            is LiveSocketFailurePolicy.Outcome.EconomyRejected -> {
                teardown(GeminiLiveState.ERROR, outcome.detail)
                return
            }
            is LiveSocketFailurePolicy.Outcome.FreeQueued -> {
                // iOS cannot read the 429 body: the daily limit and a full queue look the same.
                val detail = outcome.detail ?: if (body == null) {
                    "Free Live is busy or today's free Live minutes are used up (HTTP 429). Try again later."
                } else {
                    LiveSocketFailurePolicy.freeQueueMessage(request?.language.orEmpty())
                }
                teardown(GeminiLiveState.ERROR, detail, LiveAnnouncement.FREE_BUSY)
                return
            }
            LiveSocketFailurePolicy.Outcome.Retryable -> Unit
        }
        if (callbacks.config.renewable && active) {
            renewAfterClose(callbacks.config, wasSetupComplete, httpStatus, message)
            return
        }
        val status = httpStatus?.let { " (HTTP $it)" }.orEmpty()
        if (failedBeforeSetup(callbacks.config, wasSetupComplete, "Gemini Live connection failed$status. Please try again.")) return
        if (active && LiveSessionPolicy.requiresExplicitRestart(callbacks.config)) {
            PlatformLogger.i(TAG, "Proxy Live socket failed; not automatically starting another session")
            val detail = when (httpStatus) {
                401, 403 -> "The relay refused this account$status. Sign in to CyanBridge again."
                null -> if (wasSetupComplete) "Live disconnected. Start a new session manually to continue." else "Could not reach the Live relay: ${message.orEmpty().take(80)}"
                else -> "Live disconnected$status. Start a new session manually to continue."
            }
            teardown(GeminiLiveState.ERROR, detail, LiveAnnouncement.GENERIC_FAILURE)
            return
        }
        reconnectAfterDrop(callbacks.config, wasSetupComplete, listeningMs, message.orEmpty())
    }

    /**
     * A direct window's socket ended. An expiry renews at once; any other failure renews with
     * `connect_error` (the server moves to another key), after a backoff. Sockets that keep failing
     * before Gemini's setup end the session.
     */
    private fun renewAfterClose(config: LiveSessionConfig, wasSetupComplete: Boolean, code: Int?, reason: String?) {
        pauseCapture()
        tokenSpent = true
        if (LiveSessionPolicy.closedForExpiry(code, reason, config.expiresAtMs, clock())) {
            PlatformLogger.i(TAG, "Live window ended (code=$code); renewing")
            preSetupFailures = 0
            connectOrReconnect()
            return
        }
        pendingConnectError = LiveSessionPolicy.connectError(code, reason)
        if (!wasSetupComplete && !sessionResumptionHandle.isNullOrBlank() && LiveSessionPolicy.resumptionRejected(code, reason)) {
            // Resuming kept failing until the session ended (2026-12-11 18:16, three windows): Gemini forgets the
            // conversation, but the session goes on.
            PlatformLogger.w(TAG, "Gemini does not know the resumed session (code=$code $reason); the next window starts a new one")
            sessionResumptionHandle = null
        }
        if (!wasSetupComplete && ++preSetupFailures > LiveSessionPolicy.MAX_PRE_SETUP_FAILURES) {
            PlatformLogger.w(TAG, "Live sockets keep failing before setup; ending the session")
            teardown(GeminiLiveState.ERROR, "Gemini Live connection failed. Please try again.", LiveAnnouncement.GENERIC_FAILURE)
            return
        }
        scheduleReconnect(null)
    }

    /** A reservation of a non-renewable direct token that never reached setupComplete is released and not retried. */
    private fun failedBeforeSetup(config: LiveSessionConfig, wasSetupComplete: Boolean, detail: String): Boolean {
        if (wasSetupComplete || !active || !config.hasBilledReservation) return false
        teardown(GeminiLiveState.ERROR, detail, LiveAnnouncement.GENERIC_FAILURE)
        return true
    }

    private fun reconnectAfterDrop(config: LiveSessionConfig, wasSetupComplete: Boolean, listeningMs: Long, reason: String) {
        if (!active) return
        val announcement = LiveReconnectAnnouncementPolicy.resolve(
            proxySession = config.viaProxy,
            freeTier = config.freeTier,
            setupCompleted = wasSetupComplete,
            listeningDurationMs = listeningMs,
            reason = reason,
        )
        announcement?.let(::speakCue)
        scheduleReconnect(LiveReconnectAnnouncementPolicy.detail(announcement))
    }

    private fun scheduleReconnect(detail: String?) {
        if (reconnectJob?.isActive == true) return
        pauseCapture()
        reconnectJob = scope.launch {
            reconnectAttempt++
            val delayMs = LiveSessionPolicy.reconnectDelayMs(reconnectAttempt)
            setState(GeminiLiveState.RECONNECTING, detail ?: "Reconnecting in ${delayMs / 1000}s")
            delay(delayMs)
            connectOrReconnect()
        }
    }

    /** Ephemeral tokens of an old server resume a session only with the server-issued handle, before 10 minutes. */
    private fun scheduleSessionResumption(generation: Int) {
        sessionResumptionJob?.cancel()
        sessionResumptionJob = scope.launch {
            delay(LiveSessionPolicy.SESSION_RESUMPTION_RECONNECT_MS)
            if (!active || generation != socketGeneration) return@launch
            if (sessionResumptionHandle.isNullOrBlank()) {
                teardown(GeminiLiveState.ERROR, "Live session renewal was unavailable. Start a new session.", LiveAnnouncement.SESSION_ENDED)
                return@launch
            }
            PlatformLogger.i(TAG, "Renewing the Live socket with its resumption handle")
            socket?.close(1000, "session_resumption")
        }
    }

    // ── Direct-token windows (GeminiLiveClient 2.6.0: renewToken, rotateWindow, prefetch) ──

    /**
     * Requests the next window's token for the running session (same mode, its reservation_id, and
     * the last socket failure if any), then connects with it and the last resumption handle.
     */
    private fun renewToken() {
        if (renewJob?.isActive == true) return
        val previous = config ?: return
        val renewal = LiveTokenRenewal(previous.reservationId, previous.mode, pendingConnectError)
        setState(GeminiLiveState.RECONNECTING, "Renewing the Live session")
        renewJob = scope.launch {
            // A socket failure (connect_error) asks the server for another key: no prefetched token then.
            val prefetched = takePrefetchedRenewal(previous, usable = renewal.connectError == null)
            val result = if (prefetched != null) {
                Result.success(prefetched)
            } else {
                try {
                    val language = request?.language?.ifBlank { "en" } ?: "en"
                    Result.success(tokens.requestSession(language, request?.imagePrompt.orEmpty(), settings.tools, renewal))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            }
            if (!active) return@launch
            result.onSuccess { next ->
                PlatformLogger.i(TAG, "Live window renewed prefetched=${prefetched != null} $next")
                windowDiagnostics = windowDiagnostics.let {
                    if (prefetched != null) it.copy(prefetchedRenewals = it.prefetchedRenewals + 1)
                    else it.copy(fetchedRenewals = it.fetchedRenewals + 1)
                }
                pendingConnectError = null
                config = next
                tokenSpent = false
                _ui.update { it.copy(route = next.route) }
                announceFallbackOnce(next)
                connectOrReconnect()
            }.onFailure { error ->
                when (val outcome = LiveTokenFailures.renewal(error, reconnectAttempt)) {
                    LiveTokenFailures.Renewal.Retry -> {
                        PlatformLogger.w(TAG, "Live renewal failed; retrying: ${error.message}")
                        scheduleReconnect("Renewing the Live session")
                    }
                    is LiveTokenFailures.Renewal.End -> {
                        PlatformLogger.w(TAG, "Live renewal refused: ${error.message}")
                        teardown(GeminiLiveState.ERROR, LiveTokenFailures.detail(error, request?.language.orEmpty()), outcome.announcement)
                    }
                }
            }
        }
    }

    /**
     * Moves a renewable session to its next window: the current socket is retired (its callbacks are
     * ignored from now on, except its usage) and the engine connects again with a new token and the
     * resumption handle. Waits for the end of Gemini's turn when it is speaking. The platform audio
     * keeps running (on iOS the running engine is what keeps the app alive in the background).
     */
    private fun rotateWindow(reason: String) {
        if (!active) return
        val current = config ?: return
        if (!current.renewable) return
        if (modelSpeaking) {
            rotationPending = true
            PlatformLogger.i(TAG, "Live window rotation after the current turn ($reason)")
            return
        }
        rotationPending = false
        windowRotationJob?.cancel()
        windowRotationJob = null
        PlatformLogger.i(TAG, "Rotating the Live window ($reason)")
        windowDiagnostics = windowDiagnostics.let { it.copy(rotations = it.rotations + 1, lastRotationAtMs = clock()) }
        val retired = socket
        if (captureEnabled) {
            // The microphone keeps running: what is said until the next window's setupComplete is
            // buffered and sent to it. The old window gets its held audio and the stream end.
            captureBeforeSetup = settings.captureBeforeSetup
            flushDelayedAudio()
            retired?.send(LiveProtocol.buildAudioStreamEnd())
        } else {
            pauseCapture()
        }
        // Before the close: the iOS socket reports its close synchronously.
        socketGeneration++
        socket = null
        setupComplete = false
        tokenSpent = true
        retired?.close(1000, "window_renewal")
        connectOrReconnect()
    }

    /** Rotates shortly before the token expires when Google's goAway did not come first. */
    private fun scheduleWindowRotation(window: LiveSessionConfig) {
        windowRotationJob?.cancel()
        val delayMs = LiveSessionPolicy.windowRotationDelayMs(window.expiresAtMs, clock())
        windowRotationJob = scope.launch {
            delay(delayMs)
            if (config === window) rotateWindow("window ends")
        }
        scheduleRenewalPrefetch(window)
    }

    /**
     * Fetches the next window's token [LiveSessionPolicy.RENEWAL_PREFETCH_LEAD_MS] before [window]
     * expires (the same renewal request as [renewToken]), so the rotation does not wait for the
     * relay. A failure only means the rotation fetches it itself.
     */
    private fun scheduleRenewalPrefetch(window: LiveSessionConfig) {
        renewalPrefetchJob?.cancel()
        prefetchedRenewal = null
        val delayMs = LiveSessionPolicy.renewalPrefetchDelayMs(window.expiresAtMs, clock())
        renewalPrefetchJob = scope.launch {
            delay(delayMs)
            if (!active || config !== window) return@launch
            val renewal = LiveTokenRenewal(window.reservationId, window.mode, pendingConnectError)
            val requestedAtMs = clock()
            renewalPrefetchFetching = true
            val result = try {
                val language = request?.language?.ifBlank { "en" } ?: "en"
                Result.success(tokens.requestSession(language, request?.imagePrompt.orEmpty(), settings.tools, renewal))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure(e)
            } finally {
                renewalPrefetchFetching = false
            }
            result.onSuccess { next ->
                if (active && config === window) {
                    prefetchedRenewal = PrefetchedRenewal(window, requestedAtMs, next)
                    PlatformLogger.i(TAG, "Live next window token prefetched expires=${next.expiresAtMs}")
                }
            }.onFailure { error ->
                PlatformLogger.w(TAG, "Live next window prefetch failed; the rotation fetches it: ${error.message}")
            }
        }
    }

    /**
     * Ends the prefetch for this renewal: waits for a request already at the relay, cancels one
     * still waiting for its time, and returns the prefetched token for the window after [current]
     * when it is [usable] and still fresh enough to open a socket ([LiveSessionPolicy.prefetchedTokenUsable]).
     */
    private suspend fun takePrefetchedRenewal(current: LiveSessionConfig, usable: Boolean): LiveSessionConfig? {
        renewalPrefetchJob?.let { job -> if (renewalPrefetchFetching) job.join() else job.cancel() }
        renewalPrefetchJob = null
        val prefetched = prefetchedRenewal ?: return null
        prefetchedRenewal = null
        if (!usable || prefetched.forConfig !== current) return null
        if (!LiveSessionPolicy.prefetchedTokenUsable(prefetched.requestedAtMs, clock())) {
            PlatformLogger.i(TAG, "Live prefetched token is too old to open a socket; fetching a fresh one")
            return null
        }
        return prefetched.next
    }

    // ── Server messages (GeminiLiveClient.handleServerMessage) ──

    /** [current]: from the live socket; a retired socket's last messages only report usage. */
    private fun handleServerMessage(raw: String, current: Boolean = true) {
        val events = LiveProtocol.parseServerMessage(raw) ?: run {
            PlatformLogger.w(TAG, "Ignoring malformed Gemini Live message chars=${raw.length}")
            return
        }
        if (!current) {
            if (active) events.filterIsInstance<LiveServerEvent.UsageMetadata>().forEach { handleUsageMetadata(it.usage) }
            return
        }
        for (event in events) {
            if (!active) return
            when (event) {
                is LiveServerEvent.Error -> {
                    PlatformLogger.e(TAG, "Live server error quotaExhausted=${event.quotaExhausted}")
                    if (event.quotaExhausted) {
                        endForUsageLimit(LiveAnnouncement.quotaExhausted(config?.plan))
                    } else {
                        teardown(GeminiLiveState.ERROR, "Gemini Live session failed. Please try again.", LiveAnnouncement.GENERIC_FAILURE)
                    }
                }
                LiveServerEvent.SetupComplete -> if (!setupComplete) {
                    setupComplete = true
                    onSetupComplete()
                }
                is LiveServerEvent.SessionResumptionUpdate -> sessionResumptionHandle = event.newHandle
                is LiveServerEvent.GoAway -> {
                    PlatformLogger.i(TAG, "Gemini Live goAway received; timeLeft=${event.timeLeft}")
                    // Direct windows move to the next token now (after the current answer).
                    rotateWindow("goAway")
                }
                is LiveServerEvent.UsageMetadata -> handleUsageMetadata(event.usage)
                is LiveServerEvent.Transcription -> {
                    if (!event.input) imageTurns.onModelResponse()
                    onTranscription(event.input, event.text)
                }
                LiveServerEvent.Interrupted -> onServerInterrupted()
                is LiveServerEvent.ModelAudio -> {
                    imageTurns.onModelResponse()
                    playPcm(event.pcm)
                }
                is LiveServerEvent.ProxyCapabilities -> {
                    imageTurns.onCapabilities(event)
                    PlatformLogger.i(TAG, "Live proxy accepts photo+question turns=${event.clientImageTurns} maxImageBytes=${event.maxImageBytes}")
                }
                is LiveServerEvent.ToolCall -> {
                    PlatformLogger.i(TAG, "Live tool call name=${event.name}")
                    onToolCall(event.id, event.name, event.args)
                }
                is LiveServerEvent.ToolCallCancellation -> PlatformLogger.i(TAG, "Live tool calls cancelled count=${event.ids.size}")
                LiveServerEvent.TurnComplete -> onTurnComplete()
            }
        }
    }

    private fun onSetupComplete() {
        listeningStartedAtMs = clock()
        preSetupFailures = 0
        val current = config
        val first = !firstSetupDone
        firstSetupDone = true
        PlatformLogger.i(
            TAG,
            "Live setup complete route=${current?.route} first=$first preSetupPackets=${preSetupAudio.size} audio=${audio.describeRoute()}",
        )
        if (current != null && LiveSessionPolicy.requiresExplicitRestart(current) && meteredLimitJob == null) {
            // The old proxy can debit a daily allowance. Do not silently renew.
            meteredLimitJob = scope.launch {
                delay(LiveSessionPolicy.METERED_SESSION_LIMIT_MS)
                if (active) {
                    PlatformLogger.i(TAG, "Free/Economy proxy Live reached five-minute limit; stopping without renewal")
                    teardown(GeminiLiveState.STOPPED, "Free/Economy Live sessions last five minutes", LiveAnnouncement.SESSION_ENDED)
                }
            }
            PlatformLogger.i(TAG, "Proxy Live five-minute cap armed")
        }
        startCapture()
        // The first question usually comes right away: hold its end until the opening photo is in
        // (also the tail of what was said before setup).
        if (openingPhotoPending) deferAudioForVisualContext()
        captureBeforeSetup = false
        drainPreSetupAudio()
        setState(GeminiLiveState.LISTENING, "Gemini Live is listening")
        _ui.update { if (it.listeningSinceMs == 0L) it.copy(listeningSinceMs = listeningStartedAtMs) else it }
        val turns = questions.onSetupComplete()
        sendQuestionTurns(turns)
        if (first && settings.idleTimeoutFromSetup && turns.none { !it.prompt.isNullOrBlank() }) scheduleIdleTimeout("session ready")
        if (settings.vision.mode == LiveVisionMode.INTERVAL && intervalJob == null) startIntervalVision()
        if (levelsJob == null) startLevelLog()
    }

    /** Every few seconds: what the microphone delivered and what reached Gemini, so a device log shows whether audio flows. */
    private fun startLevelLog() {
        levelsJob = scope.launch {
            var lastSent = 0L
            var lastMic = 0L
            var lastSilenced = 0L
            while (active) {
                delay(settings.levelLogIntervalMs)
                if (!active) break
                val stats = audio.takeInputStats()
                PlatformLogger.i(
                    TAG,
                    "Mic ${settings.levelLogIntervalMs / 1000}s: ${stats ?: "no platform stats"} | engine packets=+${micPackets - lastMic} " +
                        "sent=+${packetsSent - lastSent} silenced=+${packetsSilenced - lastSilenced} (packets_sent=$packetsSent " +
                        "input_ms=$inputAudioMs) capture=$captureEnabled beforeSetup=$captureBeforeSetup paused=$capturePaused " +
                        "echo=$echoMode speaking=${modelSpeaking || audio.isPlaying} vad=${detector.currentThreshold} state=$state",
                )
                lastSent = packetsSent
                lastMic = micPackets
                lastSilenced = packetsSilenced
            }
        }
    }

    private fun onTurnComplete() {
        if (!active) return
        modelTurns++
        finishModelPlayback()
        newUserTurn = true
        newModelTurn = true
        setState(GeminiLiveState.LISTENING, "Gemini Live is listening")
        reportTurnUsageIfNeeded()
        // iOS queues the whole answer at once: wait until it was heard before ending or idling.
        playbackWatchJob?.cancel()
        playbackWatchJob = scope.launch {
            awaitPlaybackDrained(PLAYBACK_DRAIN_LIMIT_MS)
            _ui.update { it.copy(modelSpeaking = false) }
            if (!runPendingEndAction("goodbye spoken")) scheduleIdleTimeout("model turn completed")
        }
        if (rotationPending) rotateWindow("after the turn")
    }

    private fun onServerInterrupted() {
        // An interruption alone can be echo; local energy at the same time says the user spoke.
        val locallyConfirmedSpeech = speechActive
        interruptions++
        PlatformLogger.i(TAG, "Gemini interrupted; local speech energy=$locallyConfirmedSpeech (false repeatedly = echo of Gemini's voice)")
        audio.interruptPlayback()
        echoGate.onPlaybackFlushed()
        finishModelPlayback()
        playbackWatchJob?.cancel()
        _ui.update { it.copy(modelSpeaking = false, detail = "Gemini was interrupted. Listening for you.") }
        newModelTurn = true
        if (locallyConfirmedSpeech) onUserSpeechActivity(true)
        reportTurnUsageIfNeeded()
        if (rotationPending) rotateWindow("after the interrupted turn")
    }

    private fun onTranscription(input: Boolean, text: String) {
        listener.onTranscription(input, text)
        if (input) {
            cancelIdle("user transcription")
            val reset = newUserTurn
            newUserTurn = false
            _ui.update { it.copy(userText = ((if (reset) "" else it.userText) + text).takeLast(TRANSCRIPT_CHARS)) }
        } else {
            val reset = newModelTurn
            newModelTurn = false
            _ui.update { it.copy(modelText = ((if (reset) "" else it.modelText) + text).takeLast(TRANSCRIPT_CHARS)) }
        }
        val who = if (input) "User" else "Gemini"
        if (settings.logTranscripts) PlatformLogger.d(TAG, "$who transcription: $text")
        else PlatformLogger.d(TAG, "$who transcription chars=${text.length}")
    }

    // ── Tools (GeminiLiveForegroundService.onToolCall) ──

    private fun onToolCall(id: String, name: String, args: JsonObject) {
        when (name) {
            LiveTools.END_SESSION -> {
                sendToolResponse(id, name, LiveTools.endingResponse())
                endAfterReply {
                    teardown(GeminiLiveState.STOPPED, "Ended by voice", if (settings.announceAutomaticEnd) LiveAnnouncement.ENDED else null)
                }
            }
            LiveTools.PHONE_TASK -> {
                val task = args.optString(LiveTools.PHONE_TASK_ARG).trim()
                if (task.isEmpty()) {
                    sendToolResponse(id, name, LiveTools.errorResponse("No task was given; ask the user what to do."))
                } else {
                    sendToolResponse(id, name, LiveTools.unavailableResponse(settings.phoneTaskUnavailableMessage))
                }
            }
            else -> sendToolResponse(id, name, LiveTools.errorResponse("Unknown tool"))
        }
    }

    private fun sendToolResponse(id: String, name: String, response: JsonObject): Boolean {
        val sent = socket?.send(LiveProtocol.buildToolResponse(id, name, response)) == true
        PlatformLogger.i(TAG, "Live tool response name=$name sent=$sent")
        return sent
    }

    /** Runs [action] when Gemini's reply to the tool call has been heard, or after a short timeout. */
    private fun endAfterReply(action: suspend () -> Unit) {
        pendingEndAction = action
        pendingEndTimeout?.cancel()
        pendingEndTimeout = scope.launch {
            delay(LiveSessionPolicy.END_AFTER_REPLY_TIMEOUT_MS)
            awaitPlaybackDrained(PLAYBACK_DRAIN_LIMIT_MS)
            runPendingEndAction("no reply after the tool call")
        }
    }

    private suspend fun runPendingEndAction(reason: String): Boolean {
        val action = pendingEndAction ?: return false
        pendingEndAction = null
        pendingEndTimeout?.cancel()
        pendingEndTimeout = null
        PlatformLogger.i(TAG, "Ending Live after a tool call: $reason")
        action()
        return true
    }

    // ── Microphone (GeminiLiveClient.startCapture / pauseCapture / sendPcm) ──

    private fun startCapture() {
        if (!setupComplete || capturePaused) return
        if (!captureEnabled) PlatformLogger.i(TAG, "Live microphone streaming to Gemini (${audio.describeRoute()})")
        captureEnabled = true
    }

    private fun pauseCapture() {
        val wasCapturing = captureEnabled
        captureEnabled = false
        captureBeforeSetup = false
        preSetupAudio.clear()
        chunker.reset()
        detector.reset()
        speechActive = false
        flushDelayedAudio()
        // With automatic VAD, Gemini asks clients to flush cached audio when the stream really pauses.
        if (wasCapturing && active && setupComplete && socket != null) socket?.send(LiveProtocol.buildAudioStreamEnd())
    }

    private fun onAudioInterruption(began: Boolean) {
        if (!active) return
        if (began) {
            PlatformLogger.i(TAG, "Live microphone suspended for another audio session")
            capturePaused = true
            pauseCapture()
            audio.interruptPlayback()
            echoGate.onPlaybackFlushed()
            _ui.update { it.copy(detail = "Paused: another app is using the microphone") }
        } else {
            PlatformLogger.i(TAG, "Live microphone available again")
            capturePaused = false
            if (setupComplete && state == GeminiLiveState.LISTENING) {
                startCapture()
                _ui.update { it.copy(detail = "Gemini Live is listening") }
            }
        }
    }

    /** Live setup is complete and capture runs, or the microphone runs ahead of setup ([captureBeforeSetup]). */
    private fun acceptingPcm(): Boolean =
        active && !capturePaused && if (setupComplete) captureEnabled else captureBeforeSetup

    private fun onPcm(pcm: ByteArray) {
        if (!acceptingPcm()) {
            chunker.reset()
            return
        }
        chunker.append(pcm, ::sendPcm)
    }

    /**
     * One 40 ms packet. Live's own spoken cues (and their tail) and, half duplex, Gemini's reply
     * (and its tail, [PlaybackEchoGate]) become silence of the same length. Before setupComplete the
     * packet is buffered ([LivePreSetupAudio]), except while a cue plays.
     */
    private fun sendPcm(packet: ByteArray) {
        if (packet.isEmpty()) return
        micPackets++
        val cueGated = cueGating()
        val bytes = when {
            cueGated -> ByteArray(packet.size)
            echoMode == LiveEchoMode.HALF_DUPLEX -> echoGate.filter(packet, playingNow = modelSpeaking || audio.isPlaying)
            else -> packet
        }
        val silenced = bytes !== packet
        if (!setupComplete) {
            // Never the "Initializing Live" cue: it would reach Gemini as the user's first question.
            if (captureBeforeSetup && active && !cueGated) preSetupAudio.add(bytes)
            return
        }
        drainPreSetupAudio()
        if (silenced) packetsSilenced++
        forwardPcm(bytes, silenced)
    }

    /** Sends audio captured before setupComplete, in order, through the normal packet path. */
    private fun drainPreSetupAudio() {
        if (preSetupAudio.isEmpty || !setupComplete) return
        PlatformLogger.i(TAG, "Sending ${preSetupAudio.size} microphone packets captured before setup")
        preSetupAudio.drain { forwardPcm(it, silenced = false) }
    }

    private fun forwardPcm(bytes: ByteArray, silenced: Boolean) {
        // The local detector schedules visual refreshes only; Gemini's server VAD receives the
        // continuous stream so quiet speech and natural pauses are not discarded. Gated silence is
        // not offered to it (it would drag the tracked background level to zero).
        if (!silenced) detector.offerPcm16Le(bytes)
        hold.offer(bytes, voiced = !silenced && detector.lastChunkSpeechLike, nowMs = clock(), send = ::sendAudioPacket)
    }

    private fun sendAudioPacket(bytes: ByteArray) {
        if (socket?.send(LiveProtocol.buildRealtimeBlob(LiveProtocol.REALTIME_AUDIO_FIELD, LiveProtocol.INPUT_AUDIO_MIME_TYPE, bytes)) == true) {
            packetsSent++
            inputAudioMs += LivePcm.durationMs(bytes.size, LiveProtocol.INPUT_SAMPLE_RATE_HZ)
        }
    }

    private fun onLocalSpeech(speaking: Boolean) {
        // Always retained: it confirms that a server interruption was backed by local speech.
        speechActive = speaking
        onSpeechEdgeForVisualHold(speaking)
        if (modelSpeaking || audio.isPlaying) {
            PlatformLogger.d(TAG, "Local speech energy during Gemini playback active=$speaking (callback suppressed)")
        } else {
            PlatformLogger.d(TAG, "Local speech energy active=$speaking")
            onUserSpeechActivity(speaking)
        }
    }

    private fun onUserSpeechActivity(speaking: Boolean) {
        _ui.update { it.copy(userSpeaking = speaking) }
        val changedToSpeaking = speaking && !visionUserSpeaking
        val changedToSilent = !speaking && visionUserSpeaking
        visionUserSpeaking = speaking
        if (settings.vision.mode == LiveVisionMode.AFTER_SPEECH) onSpeechEdgeForEndPhoto(changedToSpeaking, changedToSilent)
        if (!speaking) return
        // The local detector only cancels the inactivity timer; it never ends a Gemini turn.
        cancelIdle("microphone activity")
        if (changedToSpeaking && settings.vision.mode == LiveVisionMode.EVERY_TURN) maybeCaptureAutomaticStill()
    }

    // ── Live's own spoken cues ──

    /**
     * Speaks [kind] over the session's route. While it plays, and for [LiveEngineSettings.echoTailMs]
     * after it when something was spoken, the microphone is gated ([cueGating]): the glasses' HFP
     * microphone has no echo cancellation, so the cue would reach Gemini as speech.
     */
    private fun speakCue(kind: LiveAnnouncement): Job = scope.launch {
        cuesSpeaking++
        val startedAt = clock()
        try {
            listener.announce(kind)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            PlatformLogger.w(TAG, "Live announcement $kind failed: ${e.message}")
        } finally {
            cuesSpeaking = (cuesSpeaking - 1).coerceAtLeast(0)
            val now = clock()
            if (now - startedAt >= CUE_SPOKEN_MIN_MS) cueGateUntilMs = maxOf(cueGateUntilMs, now + settings.echoTailMs)
        }
    }

    private fun cueGating(): Boolean = cuesSpeaking > 0 || clock() < cueGateUntilMs

    // ── Model speech ──

    private fun playPcm(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        if (!modelSpeaking) {
            modelSpeaking = true
            cancelIdle("Gemini responding")
            playbackWatchJob?.cancel()
            _ui.update { it.copy(modelSpeaking = true) }
            val wasUserSpeaking = speechActive
            speechActive = false
            detector.reset()
            if (wasUserSpeaking) onUserSpeechActivity(false)
        }
        audio.play(pcm)
        val durationMs = LivePcm.durationMs(pcm.size, LiveProtocol.OUTPUT_SAMPLE_RATE_HZ)
        echoGate.onPlayback(durationMs)
        outputAudioMs += durationMs
    }

    private fun finishModelPlayback() {
        if (!modelSpeaking) return
        modelSpeaking = false
        detector.reset()
        speechActive = false
    }

    private suspend fun awaitPlaybackDrained(limitMs: Long) {
        withTimeoutOrNull(limitMs) {
            while (audio.isPlaying) delay(PLAYBACK_POLL_MS)
        }
    }

    // ── Images (GeminiLiveClient.sendImageQuestion / queueImage, GeminiLiveVisionController) ──

    private fun sendQuestionTurns(turns: List<LiveQuestionTurn>) {
        if (turns.isEmpty()) return
        val previous = turnSenderJob
        // One sender in arrival order: an image and its prompt never interleave with the next question.
        turnSenderJob = scope.launch {
            previous?.join()
            for (turn in turns) {
                // A window rotation takes a moment: the turn goes to the next window.
                if (!awaitLive()) {
                    PlatformLogger.w(TAG, "Live question turn dropped: the session is not connected")
                    return@launch
                }
                PlatformLogger.i(TAG, "Sending Live question turn image=${turn.hasImage} prompt=${turn.prompt != null}")
                val image = turn.image
                if (image != null && image.isNotEmpty()) {
                    val queued = sendImageQuestion(image, turn.prompt) {
                        // The image is in the socket before the held turn tail (GeminiLiveClient.releaseAudioAfterVisualContext).
                        if (hold.isHolding) releaseAudioAfterVisualContext()
                    }
                    if (queued) onVisualContextSent()
                } else {
                    turn.prompt?.let(::sendTextTurn)
                }
            }
        }
    }

    /** Waits (up to [TURN_WAIT_FOR_LIVE_MS]) while a window rotation or a reconnect is under way. */
    private suspend fun awaitLive(): Boolean {
        if (isLive) return true
        withTimeoutOrNull(TURN_WAIT_FOR_LIVE_MS) {
            while (active && !isLive) delay(PLAYBACK_POLL_MS)
        }
        return isLive
    }

    /**
     * A photo question. Where the connection accepts it ([LiveImageTurns]: direct Google sessions,
     * or a proxy that announced it), the JPEG and its [prompt] go as one ordered `clientContent`
     * turn. Otherwise the JPEG goes as a realtime video frame, then the prompt as a text turn after
     * [LiveSessionPolicy.IMAGE_INGEST_WAIT_MS]. Returns whether the image was queued.
     */
    private suspend fun sendImageQuestion(jpeg: ByteArray, prompt: String?, onImageQueued: () -> Unit = {}): Boolean {
        val text = prompt?.takeIf { it.isNotBlank() }
        if (text != null && imageTurns.useSingleTurn(jpeg.size, hasPrompt = true)) {
            val accepted = queueImage(jpeg) {
                socket?.send(LiveProtocol.buildClientImageTurn(LiveProtocol.IMAGE_MIME_TYPE, jpeg, text)) == true
            }
            PlatformLogger.i(TAG, "Live image question sent as one client turn=$accepted")
            if (accepted) imageTurns.onSingleTurnSent() else sendTextTurn(text)
            onImageQueued()
            return accepted
        }
        val queued = sendVideoFrame(jpeg)
        onImageQueued()
        text ?: return queued
        if (queued) delay(LiveSessionPolicy.IMAGE_INGEST_WAIT_MS)
        PlatformLogger.i(TAG, "Live image question: text turn after frameQueued=$queued")
        sendTextTurn(text)
        return queued
    }

    private fun sendVideoFrame(jpeg: ByteArray): Boolean = queueImage(jpeg) {
        socket?.send(LiveProtocol.buildRealtimeBlob(LiveProtocol.REALTIME_VIDEO_FIELD, LiveProtocol.IMAGE_MIME_TYPE, jpeg)) == true
    }

    /**
     * A per-turn still. Where the connection takes client images, as a labelled, in-order part of
     * the user's open turn (Android sendLabelledStill: answers followed the new photo every turn,
     * against realtime frames sometimes answered from an older one); otherwise a realtime frame.
     */
    private fun sendStill(jpeg: ByteArray): Boolean {
        if (!settings.labelledStills || !imageTurns.acceptsClientImage(jpeg.size)) return sendVideoFrame(jpeg)
        return queueImage(jpeg) {
            PlatformLogger.i(TAG, "Live still sent as labelled context bytes=${jpeg.size}")
            socket?.send(LiveProtocol.buildClientImageNote(LiveProtocol.IMAGE_MIME_TYPE, jpeg, LiveProtocol.STILL_NOTE_TEXT)) == true
        }
    }

    /** Applies the per-session image limit to one image send; the held turn tail waits for its ingestion. */
    private fun queueImage(jpeg: ByteArray, enqueue: () -> Boolean): Boolean {
        val limit = LiveSessionPolicy.imageLimit(config)
        if (imagesQueued >= limit) {
            setState(GeminiLiveState.LISTENING, "Live visual-input safety limit reached")
            // The session goes on with audio; the user hears once why photos stopped.
            if (!imageLimitAnnounced) {
                imageLimitAnnounced = true
                speakCue(LiveAnnouncement.IMAGE_LIMIT_REACHED)
            }
        }
        val accepted = isLive && jpeg.isNotEmpty() && imagesQueued < limit && enqueue()
        if (accepted) {
            imagesQueued++
            hold.onFrameQueued(clock())
        } else {
            imageSendFailures++
        }
        _ui.update { it.copy(imagesSent = imagesQueued) }
        PlatformLogger.i(TAG, "Live image queued=$accepted bytes=${jpeg.size} sent=$imagesQueued/$limit failures=$imageSendFailures")
        return accepted
    }

    private fun sendTextTurn(text: String) {
        if (!isLive || text.isBlank()) return
        socket?.send(LiveProtocol.buildClientTextTurn(text))
    }

    private fun remainingVisualInputs(): Int = LiveSessionPolicy.imageLimit(config) - imagesQueued

    private fun onVisualContextSent() {
        lastAutomaticStillMs = clock()
    }

    private fun onManualPhoto(jpeg: ByteArray) {
        if (!isLive || state != GeminiLiveState.LISTENING) {
            PlatformLogger.i(TAG, "Glasses photo arrived while Live is not listening; dropped")
            return
        }
        cancelIdle("manual glasses image")
        // The user usually asks right around the button: the turn's end waits until Gemini took the photo in.
        deferAudioForVisualContext()
        if (sendVideoFrame(jpeg)) {
            lastManualImageMs = clock()
            onVisualContextSent()
            setVision("Glasses vision: manual AI-photo queued")
            _ui.update { it.copy(detail = "Image queued for Gemini Live") }
        } else {
            setVision("Glasses vision: image was not queued")
        }
        releaseAudioAfterVisualContext()
    }

    private fun automaticImageAllowed(now: Long): Boolean {
        val allowed = LiveVisionPolicy.automaticImageAllowed(now, lastManualImageMs, remainingVisualInputs())
        if (!allowed && remainingVisualInputs() <= LiveVisionPolicy.RESERVED_FOR_MANUAL && !budgetNoticeShown) {
            budgetNoticeShown = true
            setVision("Glasses vision: image budget kept for the photo button")
        }
        return allowed
    }

    /** One glasses capture at a time (Android captureLock shared with the photo button). */
    private suspend fun captureForSession(source: LiveImageSource, reason: String): ByteArray? = captureLock.withLock {
        captureInProgress = true
        val startedAt = clock()
        try {
            val photo = source.capture(reason)
            PlatformLogger.i(TAG, "Glasses $reason photo ${if (photo != null) "${photo.size} bytes" else "missing"} after ${clock() - startedAt} ms")
            photo
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            PlatformLogger.w(TAG, "Glasses $reason photo failed: ${e.message}")
            null
        } finally {
            captureInProgress = false
        }
    }

    /**
     * EVERY_TURN: a fresh still when the wearer starts speaking; AFTER_SPEECH: when they stop
     * (GeminiLiveVisionController.maybeCaptureAutomaticStill). False when no capture started.
     */
    private fun maybeCaptureAutomaticStill(): Boolean {
        val source = images ?: return false
        val now = clock()
        if (!automaticImageAllowed(now)) return false
        if (!LiveVisionPolicy.shouldCaptureAutomaticStill(now, lastAutomaticStillMs, captureInProgress, LiveVisionPolicy.speechRefreshIntervalMs(settings.vision.mode))) return false
        if (captureLock.isLocked) return false // A photo is being taken; it covers this turn.
        // The shutter sounds when the capture is issued: start the cooldown on the attempt, and
        // claim the capture now so a second speech start cannot launch another one.
        lastAutomaticStillMs = now
        captureInProgress = true
        deferAudioForVisualContext()
        stillJob = scope.launch {
            try {
                val afterSpeech = settings.vision.mode == LiveVisionMode.AFTER_SPEECH
                setVision(if (afterSpeech) "Glasses vision: capturing the turn's photo" else "Glasses vision: capturing a fresh still while you speak")
                val photo = captureForSession(source, if (afterSpeech) "turn" else "speech")
                if (active && photo != null) {
                    setVision(if (sendStill(photo)) "Glasses vision: fresh still queued" else "Glasses vision: image was not queued")
                } else if (active) {
                    setVision("Glasses vision: automatic still unavailable")
                }
            } finally {
                if (active) releaseAudioAfterVisualContext() else clearDelayedAudio()
            }
        }
        return true
    }

    /**
     * AFTER_SPEECH (Android GeminiLiveVisionController.onSpeechActivity, photoAtSpeechEnd): the turn is held from the end
     * of speech and its photo taken [LiveVisionPolicy.SPEECH_END_PHOTO_DEBOUNCE_MS] later; speech that resumes first
     * cancels the photo and lets the held audio go. The image source closes the glasses' microphone around the photo,
     * after the question, and the held turn reaches Gemini with the photo before it.
     */
    private fun onSpeechEdgeForEndPhoto(changedToSpeaking: Boolean, changedToSilent: Boolean) {
        if (changedToSpeaking || (changedToSilent && modelSpeaking)) {
            endPhotoJob?.cancel()
            endPhotoJob = null
            if (!captureInProgress) releaseAudioAfterVisualContext()
            return
        }
        if (!changedToSilent || images == null || captureInProgress) return
        val now = clock()
        if (!automaticImageAllowed(now) || captureLock.isLocked) return
        deferAudioForVisualContext()
        endPhotoJob?.cancel()
        endPhotoJob = scope.launch {
            delay(LiveVisionPolicy.SPEECH_END_PHOTO_DEBOUNCE_MS)
            endPhotoJob = null
            PlatformLogger.i(TAG, "Speech ended ${LiveVisionPolicy.SPEECH_END_PHOTO_DEBOUNCE_MS} ms ago; taking the turn's photo (glasses microphone)")
            if (!maybeCaptureAutomaticStill()) releaseAudioAfterVisualContext()
        }
    }

    /** INTERVAL: one photo every interval while listening and Gemini is not speaking. */
    private fun startIntervalVision() {
        val source = images ?: return
        val interval = settings.vision.effectiveIntervalMs
        setVision("Glasses vision: a photo every ${interval / 1000} s")
        intervalJob = scope.launch {
            while (active) {
                delay(interval)
                if (!isLive || state != GeminiLiveState.LISTENING) continue
                if (modelSpeaking || audio.isPlaying || captureInProgress || captureLock.isLocked) continue
                val now = clock()
                if (!automaticImageAllowed(now)) continue
                lastAutomaticStillMs = now
                val photo = captureForSession(source, "interval")
                if (active && photo != null) {
                    setVision(if (sendVideoFrame(photo)) "Glasses vision: interval photo queued" else "Glasses vision: image was not queued")
                }
            }
        }
    }

    // ── Visual audio hold (GeminiLiveClient 2.6.0 deferAudioForVisualContext / releaseAudioAfterVisualContext) ──

    /** Keeps the turn's trailing silence from finalizing it before its fresh image is sent. */
    private fun deferAudioForVisualContext() {
        hold.defer(isLive = { isLive }) {
            PlatformLogger.i(TAG, "Deferring Live turn completion until fresh visual context is ready")
            visualHoldArmed = true
            // A capture that stalls must not keep the user's turn from Gemini: a long cap from the start of
            // speech, and a short one from its end (onSpeechEdgeForVisualHold, on each pause in speech).
            visualHoldTimeoutJob?.cancel()
            visualHoldTimeoutJob = scope.launch {
                delay(settings.visualHoldMaxMs)
                PlatformLogger.w(TAG, "Visual context took over ${settings.visualHoldMaxMs} ms; releasing the held turn")
                releaseAudioAfterVisualContext()
            }
        }
    }

    /** The user paused (or resumed): wait at most [LiveEngineSettings.visualHoldAfterSpeechMs] after the end of speech. */
    private fun onSpeechEdgeForVisualHold(speaking: Boolean) {
        if (!visualHoldArmed) return
        visualHoldTimeoutJob?.cancel()
        val holdMs = if (speaking) settings.visualHoldMaxMs else settings.visualHoldAfterSpeechMs
        visualHoldTimeoutJob = scope.launch {
            delay(holdMs)
            PlatformLogger.w(TAG, "No fresh still $holdMs ms after the ${if (speaking) "turn started" else "user stopped speaking"}; releasing the held turn")
            releaseAudioAfterVisualContext()
        }
    }

    /**
     * Releases the held turn tail after the image: at once when no frame was queued, else once
     * Gemini has had [LiveVisualAudioHold.IMAGE_INGEST_MARGIN_MS] to take the frame in.
     */
    private fun releaseAudioAfterVisualContext() {
        visualHoldArmed = false
        visualHoldTimeoutJob?.cancel()
        visualHoldTimeoutJob = null
        val waitMs = hold.release(isLive = { isLive }, nowMs = clock(), send = ::sendAudioPacket) { chunks ->
            PlatformLogger.i(TAG, "Released deferred Live audio chunks=$chunks after visual context")
        }
        if (waitMs > 0) {
            visualHoldTimeoutJob = scope.launch {
                delay(waitMs)
                releaseAudioAfterVisualContext()
            }
        }
    }

    private fun flushDelayedAudio() {
        visualHoldArmed = false
        visualHoldTimeoutJob?.cancel()
        visualHoldTimeoutJob = null
        hold.flush(isLive = { isLive }, send = ::sendAudioPacket)
    }

    private fun clearDelayedAudio() {
        visualHoldArmed = false
        visualHoldTimeoutJob?.cancel()
        visualHoldTimeoutJob = null
        hold.clear()
    }

    // ── Idle close (GeminiLiveForegroundService.scheduleResponseIdleTimeout) ──

    private fun scheduleIdleTimeout(reason: String) {
        cancelIdle(reason)
        if (stopping || !active) return
        idleJob = scope.launch {
            delay(settings.idleTimeoutMs)
            if (active && !stopping) {
                PlatformLogger.i(TAG, "Closing Live after ${settings.idleTimeoutMs / 1_000L} seconds without interaction ($reason)")
                teardown(
                    GeminiLiveState.STOPPED,
                    "Closed after ${settings.idleTimeoutMs / 1_000L} s without conversation",
                    if (settings.announceAutomaticEnd) LiveAnnouncement.ENDED else null,
                )
            }
        }
        PlatformLogger.i(TAG, "${settings.idleTimeoutMs / 1_000L}-second idle timeout armed ($reason)")
    }

    private fun cancelIdle(reason: String) {
        if (idleJob != null) PlatformLogger.d(TAG, "Live idle timeout cancelled: $reason")
        idleJob?.cancel()
        idleJob = null
    }

    // ── Billing (every direct mode's reservation; the old proxy meters itself) ──

    private fun handleUsageMetadata(usage: JsonObject) {
        if (!acceptUsageMetadata(usage)) return
        reportLiveUsage(usage, 0L, 0L, 0)
    }

    /** True when [usage] carries billable tokens not already reported for this turn. */
    private fun acceptUsageMetadata(usage: JsonObject): Boolean {
        val total = usage.optInt("totalTokenCount", 0)
        if (total <= 0) {
            val prompt = usage.optInt("promptTokenCount", 0)
            val response = usage.optInt("responseTokenCount", 0)
            if (prompt <= 0 && response <= 0) return false
        }
        val totalForDedup = usage.optInt("totalTokenCount", usage.optInt("promptTokenCount", 0) + usage.optInt("responseTokenCount", 0))
        if (totalForDedup == lastUsageTotalTokens && totalForDedup != 0) return false
        lastUsageTotalTokens = totalForDedup
        usageReportedThisTurn = true
        return true
    }

    private fun reportTurnUsageIfNeeded() {
        // Google's usageMetadata already covered this turn: no audio-ms estimate on top of it.
        if (!usageReportedThisTurn) {
            val deltaInput = inputAudioMs - lastBilledInputMs
            val deltaOutput = outputAudioMs - lastBilledOutputMs
            val deltaImages = imagesQueued - lastBilledImages
            if (deltaInput <= 0 && deltaOutput <= 0 && deltaImages <= 0) return
            reportLiveUsage(null, deltaInput, deltaOutput, deltaImages)
        }
        usageReportedThisTurn = false
        lastBilledInputMs = inputAudioMs
        lastBilledOutputMs = outputAudioMs
        lastBilledImages = imagesQueued
    }

    private fun reportLiveUsage(usage: JsonObject?, deltaInputMs: Long, deltaOutputMs: Long, deltaImages: Int) {
        val current = config ?: return
        val reporter = relay ?: return
        if (!current.hasBilledReservation) return
        scope.launch {
            val result = reporter.reportUsage(current.reservationId, usage, deltaInputMs, deltaOutputMs, deltaImages)
            if (result == LiveUsageResult.QUOTA_EXHAUSTED && active) {
                PlatformLogger.w(TAG, "Live quota exhausted mid-session, stopping")
                endForUsageLimit(LiveAnnouncement.quotaExhausted(current.plan))
            } else if (result == LiveUsageResult.FAILED) {
                PlatformLogger.w(TAG, "Live usage report failed")
            }
        }
    }

    // ── State and teardown ──

    private fun setVision(text: String) {
        PlatformLogger.i(TAG, text)
        _ui.update { it.copy(vision = text) }
    }

    private fun setState(next: GeminiLiveState, detail: String, force: Boolean = false) {
        if (stopping && !force) return
        state = next
        PlatformLogger.i(TAG, "state=$next detail=$detail")
        _ui.update { it.copy(state = next, detail = detail) }
    }

    private fun listeningDurationMs(): Long = if (listeningStartedAtMs > 0L) clock() - listeningStartedAtMs else 0L

    /** Says why, and shows the same text. */
    private fun endForUsageLimit(limit: LiveAnnouncement) =
        teardown(GeminiLiveState.ERROR, LiveAnnouncementMessages.text(limit, request?.language.orEmpty()), limit)

    /**
     * Ends the session (Android GeminiLiveClient.stop + GeminiLiveForegroundService.stopLive): no
     * more audio or images go out at once; [announcement] is spoken over the still-open route, then
     * the audio route is given back, the reservation is released and [final] is published.
     */
    private fun teardown(final: GeminiLiveState, detail: String, announcement: LiveAnnouncement? = null) {
        if (stopping) return
        stopping = true
        active = false
        setupComplete = false
        captureEnabled = false
        captureBeforeSetup = false
        modelSpeaking = false
        rotationPending = false
        val endedConfig = config
        PlatformLogger.i(
            TAG,
            "Live session summary: state=$final detail=$detail route=${endedConfig?.route} mode=${endedConfig?.mode} " +
                "renewable=${endedConfig?.renewable} listening_ms=${listeningDurationMs()} mic_packets=$micPackets " +
                "packets_sent=$packetsSent silenced=$packetsSilenced input_ms=$inputAudioMs output_ms=$outputAudioMs " +
                "images=$imagesQueued model_turns=$modelTurns interruptions=$interruptions echo=$echoMode " +
                "windows=$windowDiagnostics capture=[${audio.captureSummary()}]",
        )
        listOf(
            tokenJob, reconnectJob, renewJob, windowRotationJob, renewalPrefetchJob, sessionResumptionJob, meteredLimitJob,
            maxDurationJob, idleJob, visualHoldTimeoutJob, openingJob, stillJob, endPhotoJob, intervalJob, turnSenderJob,
            playbackWatchJob, pendingEndTimeout, cueJob, levelsJob,
        ).forEach { it?.cancel() }
        tokenJob = null; reconnectJob = null; renewJob = null; windowRotationJob = null; renewalPrefetchJob = null
        sessionResumptionJob = null; meteredLimitJob = null; maxDurationJob = null; idleJob = null; visualHoldTimeoutJob = null
        openingJob = null; stillJob = null; endPhotoJob = null; intervalJob = null; turnSenderJob = null; playbackWatchJob = null
        pendingEndTimeout = null; cueJob = null; levelsJob = null
        pendingEndAction = null
        prefetchedRenewal = null
        visualHoldArmed = false
        hold.clear()
        chunker.reset()
        preSetupAudio.clear()
        // Before the close: the iOS socket reports its close synchronously.
        socketGeneration++
        socket?.close(1000, "user_stopped")
        socket = null
        sessionResumptionHandle = null
        audio.interruptPlayback()
        echoGate.reset()
        _ui.update { it.copy(detail = detail, modelSpeaking = false, userSpeaking = false) }
        scope.launch {
            withContext(NonCancellable) {
                lifecycleLock.withLock { releaseAfterTeardown(final, detail, announcement, endedConfig) }
            }
        }
    }

    private suspend fun releaseAfterTeardown(
        final: GeminiLiveState,
        detail: String,
        announcement: LiveAnnouncement?,
        endedConfig: LiveSessionConfig?,
    ) {
        if (announcement != null) {
            try {
                listener.announce(announcement)
            } catch (e: Throwable) {
                PlatformLogger.w(TAG, "Live announcement failed: ${e.message}")
            }
        }
        audio.end()
        // Every mode's reservation is ended (it also frees the shared free-queue slot).
        if (endedConfig != null && endedConfig.hasBilledReservation) {
            try {
                relay?.releaseReservation(endedConfig.reservationId, inputAudioMs, outputAudioMs, imagesQueued)
            } catch (e: Throwable) {
                PlatformLogger.w(TAG, "Could not release the Live reservation: ${e.message}")
            }
        }
        config = null
        cuesSpeaking = 0
        cueGateUntilMs = 0L
        setState(final, detail, force = true)
        stopping = false
        listener.onEnded(final, detail)
    }

    private companion object {
        const val TAG = "GeminiLive"
        const val TRANSCRIPT_CHARS = 300
        const val PLAYBACK_POLL_MS = 100L
        /** Longest wait for queued model speech to finish before ending or idling. */
        const val PLAYBACK_DRAIN_LIMIT_MS = 30_000L
        /** Longest a question turn waits for a rotating (or reconnecting) session. */
        const val TURN_WAIT_FOR_LIVE_MS = 15_000L
        /** A cue that returned sooner spoke nothing (spoken cues off): no echo tail then. */
        const val CUE_SPOKEN_MIN_MS = 50L
    }
}
