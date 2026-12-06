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
)

/** How echo of Gemini's own voice is kept out of the microphone stream. */
enum class LiveEchoMode {
    /** Android behaviour: the microphone always streams; the platform's echo cancellation and Gemini's VAD handle barge-in. */
    FULL_DUPLEX,

    /** Microphone audio is dropped while Gemini's speech plays: no barge-in, but no self-interruption by echo. */
    HALF_DUPLEX,
}

data class LiveEngineSettings(
    val vision: LiveVisionSettings = LiveVisionSettings(),
    /** [LiveTools] names to request; iOS has no Local Agent, so only end_session. */
    val tools: List<String> = listOf(LiveTools.END_SESSION),
    val echo: LiveEchoMode = LiveEchoMode.FULL_DUPLEX,
    /** Android arms the 60 s idle close only after an answer; iOS also arms it when the session is ready. */
    val idleTimeoutFromSetup: Boolean = true,
    val idleTimeoutMs: Long = LiveSessionPolicy.POST_RESPONSE_IDLE_MS,
    val maxSessionMs: Long = LiveSessionPolicy.MAX_SESSION_DURATION_MS,
    /** Speak [LiveAnnouncement.ENDED] when Live closes by itself (idle, goodbye). */
    val announceAutomaticEnd: Boolean = true,
    /** Transcripts are never logged unless this is on (they end up in support logs). */
    val logTranscripts: Boolean = false,
    /** When the platform turns echo cancellation off, mute the microphone while Gemini speaks instead of risking self-interruption. */
    val halfDuplexWithoutEchoCancellation: Boolean = true,
    /** Microphone level and packet log interval while the session runs. */
    val levelLogIntervalMs: Long = 5_000L,
    val phoneTaskUnavailableMessage: String = "Phone control is not available in the iPhone app. Tell the user it cannot be done from here.",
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

/**
 * One Gemini Live conversation without platform code: token, socket lifecycle, setup, audio
 * streaming, model speech, images, tools, idle/limit timers, reconnects and billing reports.
 *
 * Ported from Android:
 * - `GeminiLiveClient` (socket, setup, server events, capture gating, reconnect/resumption, metering),
 * - `GeminiLiveSessionState` (flags, counters, billing watermarks),
 * - `GeminiLiveForegroundService` (60 s idle close, 15 min maximum, tool calls, end-after-reply, opening turns),
 * - `GeminiLiveVisionController` (automatic stills, image budget, photo-button images).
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
    private var socketGeneration = 0

    // Metering (GeminiLiveSessionState)
    private var inputAudioMs = 0L
    private var outputAudioMs = 0L
    private var imagesQueued = 0
    private var imageSendFailures = 0
    /** 40 ms microphone packets that reached the engine, and those sent to Gemini (input_ms counts the sent ones). */
    private var micPackets = 0L
    private var packetsSent = 0L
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
    private var sessionResumptionJob: Job? = null
    private var meteredLimitJob: Job? = null
    private var maxDurationJob: Job? = null
    private var idleJob: Job? = null
    private var visualHoldTimeoutJob: Job? = null
    private var openingJob: Job? = null
    private var stillJob: Job? = null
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
    private val captureLock = Mutex()

    /** Serializes a start (which suspends while the audio route opens) with the audio release of a teardown. */
    private val lifecycleLock = Mutex()
    private var captureInProgress = false
    private var openingPhotoPending = false
    private var visionUserSpeaking = false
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
                if (active) teardown(GeminiLiveState.ERROR, detail)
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
                    PlatformLogger.w(TAG, "Echo cancellation is off: microphone muted while Gemini speaks (half duplex) for this session")
                }
            }
        }
    }

    // ── Public API (any thread) ──

    /**
     * Starts a session. While one runs, a start carrying [LiveStartRequest.openingImage] adds that
     * photo question to it (Android LiveStartDecision.ADD_TO_SESSION); other repeats are ignored.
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
            if (next.openingImage != null && next.openingImage.isNotEmpty()) {
                PlatformLogger.i(TAG, "Adding a photo question to the running Live session prompt=${next.openingPrompt != null}")
                cancelIdle("new photo question")
                questions.offer(LiveQuestionTurn(next.openingImage, next.openingPrompt))?.let { sendQuestionTurns(listOf(it)) }
            } else {
                PlatformLogger.i(TAG, "Ignoring duplicate Live start while a session is active")
            }
            return
        }
        resetForStart()
        active = true
        stopping = false
        request = next
        setState(GeminiLiveState.REQUESTING_TOKEN, "Requesting secure Live session")
        PlatformLogger.i(
            TAG,
            "Live start requested language=${next.language} prompt_chars=${next.imagePrompt.length} " +
                "opening_prompt=${next.openingPrompt != null} opening_image=${next.openingImage != null} " +
                "vision=${settings.vision.mode} echo=${settings.echo} tools=${settings.tools}",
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
            teardown(GeminiLiveState.ERROR, audioError)
            return
        }
        val route = audio.describeRoute()
        PlatformLogger.i(TAG, "Live audio ready route=$route")
        _ui.update { it.copy(audioRoute = route) }
        // Spoken over the session's route while the socket connects; capture waits for it (the cue is not a question).
        cueJob = scope.launch { listener.announce(LiveAnnouncement.INITIALIZING) }
    }

    private suspend fun requestTokenAndConnect(next: LiveStartRequest) {
        val result = try {
            Result.success(tokens.requestSession(next.language.ifBlank { "en" }, next.imagePrompt, settings.tools))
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
            connectOrReconnect()
        }.onFailure { error ->
            PlatformLogger.e(TAG, "Live token failed: ${error.message}")
            val announcement = when {
                error is LiveTokenRejection -> error.announcement
                error.message == LiveTokenClient.SIGN_IN_REQUIRED -> LiveAnnouncement.SIGN_IN_REQUIRED
                else -> LiveAnnouncement.GENERIC_FAILURE
            }
            teardown(GeminiLiveState.ERROR, error.message ?: "Unable to start Gemini Live", announcement)
        }
    }

    private fun queueOpeningTurn(next: LiveStartRequest) {
        val given = next.openingImage?.takeIf { it.isNotEmpty() }
        val source = images
        when {
            given != null -> questions.offer(LiveQuestionTurn(given, next.openingPrompt))
            next.captureOpeningPhoto && settings.vision.takesOpeningPhoto && source != null -> {
                // GeminiLiveOpeningImage: the session starts at once; the photo opens it when it
                // comes by the deadline (queued until setup, or sent right away after), else the
                // plain prompt does.
                openingPhotoPending = true
                setVision("Glasses vision: taking the opening photo")
                openingJob = scope.launch {
                    val startedAt = clock()
                    val capture = async { captureForSession(source, "opening") }
                    val photo = withTimeoutOrNull(settings.vision.openingPhotoWaitMs) { capture.await() }
                    openingPhotoPending = false
                    if (!active) return@launch
                    PlatformLogger.i(TAG, "Live opening turn image=${photo != null} bytes=${photo?.size ?: 0} after ${clock() - startedAt} ms")
                    val ready = questions.offer(LiveQuestionTurn(photo, next.openingPrompt))
                    // A held first turn is released right after its photo went out (or at once without one).
                    if (ready != null) sendQuestionTurns(listOf(ready))
                    if ((ready == null || photo == null) && hold.isHolding) releaseAudioAfterVisualContext()
                    if (photo != null) return@launch
                    setVision("Glasses vision: opening photo still on its way")
                    PlatformLogger.i(TAG, "Opening photo not in after ${settings.vision.openingPhotoWaitMs} ms; Live goes on and sends it when it arrives")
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
            else -> {
                questions.offer(LiveQuestionTurn(null, next.openingPrompt))
                setVision(
                    when {
                        source == null -> "Glasses vision: no camera source"
                        settings.vision.mode == LiveVisionMode.EVERY_TURN -> "Glasses vision: a fresh photo each time you speak"
                        else -> "Glasses vision: photo button only"
                    },
                )
            }
        }
    }

    private fun resetForStart() {
        reconnectAttempt = 0
        meteredConnectionAttempted = false
        inputAudioMs = 0L
        outputAudioMs = 0L
        imagesQueued = 0
        imageSendFailures = 0
        micPackets = 0L
        packetsSent = 0L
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
        sessionResumptionHandle = null
        config = null
        listeningStartedAtMs = 0L
        questions.reset()
        hold.clear()
        chunker.reset()
        detector.reset()
        captureInProgress = false
        openingPhotoPending = false
        visionUserSpeaking = false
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
        if (current.metered && meteredConnectionAttempted) {
            PlatformLogger.i(TAG, "Prevented repeat Free/Economy socket connection without new user request")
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
            if (current.metered) "Connecting to the CyanBridge Live relay" else "Connecting to Google",
        )
        imageTurns.onConnecting()
        val connectRequest = LiveProtocol.buildConnectRequest(current, visionReportId, imageTurns.requestCapabilities, languageTag)
        if (current.metered) meteredConnectionAttempted = true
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
            scope.launch { if (generation == socketGeneration) handleServerMessage(text) }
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
        if (!callbacks.config.metered) scheduleSessionResumption(callbacks.generation)
        setState(GeminiLiveState.CONNECTING, "Connected; waiting for Gemini setup")
    }

    private fun handleClosed(callbacks: SocketCallbacks, code: Int, reason: String) {
        if (callbacks.generation != socketGeneration) {
            PlatformLogger.d(TAG, "Replaced Live socket #${callbacks.generation} closed code=$code")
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
        if (failedBeforeSetup(callbacks.config, wasSetupComplete, "Gemini Live connection failed ($code). Please try again.")) return
        if (active && callbacks.config.metered) {
            PlatformLogger.i(TAG, "Metered Live socket closed; a new connection requires a user action")
            teardown(GeminiLiveState.STOPPED, "Live disconnected (${reason.ifBlank { "code $code" }.take(60)})", LiveAnnouncement.SESSION_ENDED)
            return
        }
        reconnectAfterDrop(callbacks.config, wasSetupComplete, listeningMs, reason)
    }

    private fun handleFailure(callbacks: SocketCallbacks, httpStatus: Int?, message: String?, body: String?) {
        if (callbacks.generation != socketGeneration) {
            PlatformLogger.d(TAG, "Replaced Live socket #${callbacks.generation} failed: $message")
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
            is LiveSocketFailurePolicy.Outcome.FreeDailyLimit -> {
                teardown(GeminiLiveState.ERROR, outcome.detail, LiveAnnouncement.FREE_DAILY_LIMIT_REACHED)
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
        val status = httpStatus?.let { " (HTTP $it)" }.orEmpty()
        if (failedBeforeSetup(callbacks.config, wasSetupComplete, "Gemini Live connection failed$status. Please try again.")) return
        if (active && callbacks.config.metered) {
            PlatformLogger.i(TAG, "Metered Live socket failed; not automatically starting another session")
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

    /** A Private reservation that never reached setupComplete is released and not retried. */
    private fun failedBeforeSetup(config: LiveSessionConfig, wasSetupComplete: Boolean, detail: String): Boolean {
        if (wasSetupComplete || !active || !config.hasBilledReservation) return false
        teardown(GeminiLiveState.ERROR, detail, LiveAnnouncement.GENERIC_FAILURE)
        return true
    }

    private fun reconnectAfterDrop(config: LiveSessionConfig, wasSetupComplete: Boolean, listeningMs: Long, reason: String) {
        if (!active) return
        val announcement = LiveReconnectAnnouncementPolicy.resolve(
            proxySession = config.reservationId == LiveSessionConfig.FREE_PROXY_RESERVATION,
            freeTier = config.freeTier,
            setupCompleted = wasSetupComplete,
            listeningDurationMs = listeningMs,
            reason = reason,
        )
        announcement?.let { kind -> scope.launch { listener.announce(kind) } }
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

    /** Ephemeral tokens resume a session only with the server-issued handle, before 10 minutes. */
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

    // ── Server messages (GeminiLiveClient.handleServerMessage) ──

    private fun handleServerMessage(raw: String) {
        val events = LiveProtocol.parseServerMessage(raw) ?: run {
            PlatformLogger.w(TAG, "Ignoring malformed Gemini Live message chars=${raw.length}")
            return
        }
        for (event in events) {
            if (!active) return
            when (event) {
                is LiveServerEvent.Error -> {
                    PlatformLogger.e(TAG, "Live server error quotaExhausted=${event.quotaExhausted}")
                    if (event.quotaExhausted) {
                        teardown(GeminiLiveState.ERROR, "Live quota exhausted. Please wait for quota reset or upgrade.")
                    } else {
                        teardown(GeminiLiveState.ERROR, "Gemini Live session failed. Please try again.", LiveAnnouncement.GENERIC_FAILURE)
                    }
                }
                LiveServerEvent.SetupComplete -> if (!setupComplete) {
                    setupComplete = true
                    onSetupComplete()
                }
                is LiveServerEvent.SessionResumptionUpdate -> sessionResumptionHandle = event.newHandle
                is LiveServerEvent.GoAway -> PlatformLogger.i(TAG, "Gemini Live goAway received; timeLeft=${event.timeLeft}")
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
        val current = config
        PlatformLogger.i(TAG, "Live setup complete route=${current?.route} audio=${audio.describeRoute()}")
        if (current?.metered == true && meteredLimitJob == null) {
            // The proxy/economy route can debit a daily allowance. Do not silently renew.
            meteredLimitJob = scope.launch {
                delay(LiveSessionPolicy.METERED_SESSION_LIMIT_MS)
                if (active) {
                    PlatformLogger.i(TAG, "Free/Economy Live reached five-minute limit; stopping without renewal")
                    teardown(GeminiLiveState.STOPPED, "Free/Economy Live sessions last five minutes", LiveAnnouncement.SESSION_ENDED)
                }
            }
            PlatformLogger.i(TAG, "Metered Live five-minute cap armed")
        }
        startCapture()
        setState(GeminiLiveState.LISTENING, "Gemini Live is listening")
        _ui.update { if (it.listeningSinceMs == 0L) it.copy(listeningSinceMs = listeningStartedAtMs) else it }
        val turns = questions.onSetupComplete()
        sendQuestionTurns(turns)
        // The first question usually comes right away: hold its end until the opening photo is in.
        if (openingPhotoPending) deferAudioForVisualContext()
        if (settings.idleTimeoutFromSetup && turns.none { !it.prompt.isNullOrBlank() }) scheduleIdleTimeout("session ready")
        if (settings.vision.mode == LiveVisionMode.INTERVAL && intervalJob == null) startIntervalVision()
        if (levelsJob == null) startLevelLog()
    }

    /** Every few seconds: what the microphone delivered and what reached Gemini, so a device log shows whether audio flows. */
    private fun startLevelLog() {
        levelsJob = scope.launch {
            var lastSent = 0L
            var lastMic = 0L
            while (active) {
                delay(settings.levelLogIntervalMs)
                if (!active) break
                val stats = audio.takeInputStats()
                PlatformLogger.i(
                    TAG,
                    "Mic ${settings.levelLogIntervalMs / 1000}s: ${stats ?: "no platform stats"} | engine packets=+${micPackets - lastMic} " +
                        "sent=+${packetsSent - lastSent} (packets_sent=$packetsSent input_ms=$inputAudioMs) capture=$captureEnabled " +
                        "paused=$capturePaused echo=$echoMode speaking=${modelSpeaking || audio.isPlaying} state=$state",
                )
                lastSent = packetsSent
                lastMic = micPackets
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
    }

    private fun onServerInterrupted() {
        // An interruption alone can be echo; local energy at the same time says the user spoke.
        val locallyConfirmedSpeech = speechActive
        interruptions++
        PlatformLogger.i(TAG, "Gemini interrupted; local speech energy=$locallyConfirmedSpeech (false repeatedly = echo of Gemini's voice)")
        audio.interruptPlayback()
        finishModelPlayback()
        playbackWatchJob?.cancel()
        _ui.update { it.copy(modelSpeaking = false, detail = "Gemini was interrupted. Listening for you.") }
        newModelTurn = true
        if (locallyConfirmedSpeech) onUserSpeechActivity(true)
        reportTurnUsageIfNeeded()
    }

    private fun onTranscription(input: Boolean, text: String) {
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
        val cue = cueJob
        if (cue != null && cue.isActive) {
            // The "Initializing Live" cue is still playing; the microphone would send it as a question.
            scope.launch {
                cue.join()
                if (isLive && !capturePaused) startCapture()
            }
            return
        }
        if (!captureEnabled) PlatformLogger.i(TAG, "Live microphone streaming to Gemini (${audio.describeRoute()})")
        captureEnabled = true
    }

    private fun pauseCapture() {
        val wasCapturing = captureEnabled
        captureEnabled = false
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

    private fun onPcm(pcm: ByteArray) {
        if (!active || !setupComplete || !captureEnabled) {
            chunker.reset()
            return
        }
        chunker.append(pcm, ::sendPcm)
    }

    private fun sendPcm(packet: ByteArray) {
        if (!setupComplete || packet.isEmpty()) return
        micPackets++
        if (echoMode == LiveEchoMode.HALF_DUPLEX && (modelSpeaking || audio.isPlaying)) return
        // The local detector schedules visual refreshes only; Gemini's server VAD receives the
        // continuous stream so quiet speech and natural pauses are not discarded.
        detector.offerPcm16Le(packet)
        hold.offer(packet, isSpeaking = { speechActive }, send = ::sendAudioPacket)
    }

    private fun sendAudioPacket(bytes: ByteArray) {
        if (socket?.send(LiveProtocol.buildRealtimeBlob(LiveProtocol.REALTIME_AUDIO_FIELD, LiveProtocol.INPUT_AUDIO_MIME_TYPE, bytes)) == true) {
            packetsSent++
            inputAudioMs += LivePcm.durationMs(bytes.size, LiveProtocol.INPUT_SAMPLE_RATE_HZ)
        }
    }

    private fun onLocalSpeech(speaking: Boolean) {
        speechActive = speaking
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
        visionUserSpeaking = speaking
        if (!speaking) return
        // The local detector only cancels the inactivity timer; it never ends a Gemini turn.
        cancelIdle("microphone activity")
        if (changedToSpeaking && settings.vision.mode == LiveVisionMode.EVERY_TURN) maybeCaptureAutomaticStill()
    }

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
        outputAudioMs += LivePcm.durationMs(pcm.size, LiveProtocol.OUTPUT_SAMPLE_RATE_HZ)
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
                if (!isLive) return@launch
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

    /**
     * A photo question. Where the proxy announced it, the JPEG and its [prompt] go as one ordered
     * `clientContent` turn. Otherwise the JPEG goes as a realtime video frame, then the prompt as a
     * text turn after [LiveSessionPolicy.IMAGE_INGEST_WAIT_MS]. Returns whether the image was queued.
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

    /** Applies the per-session visual-input limit to one image send. */
    private fun queueImage(jpeg: ByteArray, enqueue: () -> Boolean): Boolean {
        val limit = LiveSessionPolicy.visualInputLimit(config)
        if (imagesQueued >= limit) setState(GeminiLiveState.LISTENING, "Live visual-input safety limit reached")
        val accepted = isLive && jpeg.isNotEmpty() && imagesQueued < limit && enqueue()
        if (accepted) imagesQueued++ else imageSendFailures++
        _ui.update { it.copy(imagesSent = imagesQueued) }
        PlatformLogger.i(TAG, "Live image queued=$accepted bytes=${jpeg.size} sent=$imagesQueued/$limit failures=$imageSendFailures")
        return accepted
    }

    private fun sendTextTurn(text: String) {
        if (!isLive || text.isBlank()) return
        socket?.send(LiveProtocol.buildClientTextTurn(text))
    }

    private fun remainingVisualInputs(): Int = LiveSessionPolicy.visualInputLimit(config) - imagesQueued

    private fun onVisualContextSent() {
        lastAutomaticStillMs = clock()
    }

    private fun onManualPhoto(jpeg: ByteArray) {
        if (!isLive || state != GeminiLiveState.LISTENING) {
            PlatformLogger.i(TAG, "Glasses photo arrived while Live is not listening; dropped")
            return
        }
        cancelIdle("manual glasses image")
        if (sendVideoFrame(jpeg)) {
            lastManualImageMs = clock()
            onVisualContextSent()
            setVision("Glasses vision: manual AI-photo queued")
            _ui.update { it.copy(detail = "Image queued for Gemini Live") }
        } else {
            setVision("Glasses vision: image was not queued")
        }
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

    /** EVERY_TURN: a fresh still when the wearer starts speaking (GeminiLiveVisionController.maybeCaptureAutomaticStill). */
    private fun maybeCaptureAutomaticStill() {
        val source = images ?: return
        val now = clock()
        if (!automaticImageAllowed(now)) return
        if (!LiveVisionPolicy.shouldCaptureAutomaticStill(now, lastAutomaticStillMs, captureInProgress, LiveVisionPolicy.speechRefreshIntervalMs(settings.vision.mode))) return
        if (captureLock.isLocked) return // A photo is being taken; it covers this turn.
        // The shutter sounds when the capture is issued: start the cooldown on the attempt, and
        // claim the capture now so a second speech start cannot launch another one.
        lastAutomaticStillMs = now
        captureInProgress = true
        deferAudioForVisualContext()
        stillJob = scope.launch {
            try {
                setVision("Glasses vision: capturing a fresh still while you speak")
                val photo = captureForSession(source, "speech")
                if (active && photo != null) {
                    setVision(if (sendVideoFrame(photo)) "Glasses vision: fresh still queued" else "Glasses vision: image was not queued")
                } else if (active) {
                    setVision("Glasses vision: automatic still unavailable")
                }
            } finally {
                if (active) releaseAudioAfterVisualContext() else clearDelayedAudio()
            }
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

    // ── Visual audio hold (GeminiLiveClient.deferAudioForVisualContext / releaseAudioAfterVisualContext) ──

    private fun deferAudioForVisualContext() {
        hold.defer(isLive = { isLive }) {
            PlatformLogger.i(TAG, "Deferring Live turn completion until fresh visual context is ready")
            visualHoldTimeoutJob?.cancel()
            visualHoldTimeoutJob = scope.launch {
                delay(LiveSessionPolicy.VISUAL_HOLD_TIMEOUT_MS)
                PlatformLogger.w(TAG, "Visual context took over ${LiveSessionPolicy.VISUAL_HOLD_TIMEOUT_MS} ms; releasing the held turn")
                releaseAudioAfterVisualContext()
            }
        }
    }

    private fun releaseAudioAfterVisualContext() {
        visualHoldTimeoutJob?.cancel()
        visualHoldTimeoutJob = null
        hold.release(isLive = { isLive }, send = ::sendAudioPacket) { chunks ->
            PlatformLogger.i(TAG, "Released deferred Live audio chunks=$chunks after visual context")
        }
    }

    private fun flushDelayedAudio() = hold.flush(isLive = { isLive }, send = ::sendAudioPacket)

    private fun clearDelayedAudio() {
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

    // ── Billing (Private reservations only) ──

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
        return true
    }

    private fun reportTurnUsageIfNeeded() {
        val deltaInput = inputAudioMs - lastBilledInputMs
        val deltaOutput = outputAudioMs - lastBilledOutputMs
        val deltaImages = imagesQueued - lastBilledImages
        if (deltaInput <= 0 && deltaOutput <= 0 && deltaImages <= 0) return
        reportLiveUsage(null, deltaInput, deltaOutput, deltaImages)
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
                teardown(GeminiLiveState.ERROR, "Live quota exhausted. Please wait for quota reset or upgrade.")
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

    /**
     * Ends the session (Android GeminiLiveClient.stop + GeminiLiveForegroundService.stopLive): no
     * more audio or images go out at once; [announcement] is spoken over the still-open route, then
     * the audio route is given back, a Private reservation is released and [final] is published.
     */
    private fun teardown(final: GeminiLiveState, detail: String, announcement: LiveAnnouncement? = null) {
        if (stopping) return
        stopping = true
        active = false
        setupComplete = false
        captureEnabled = false
        modelSpeaking = false
        val endedConfig = config
        PlatformLogger.i(
            TAG,
            "Live session summary: state=$final detail=$detail route=${endedConfig?.route} listening_ms=${listeningDurationMs()} " +
                "mic_packets=$micPackets packets_sent=$packetsSent input_ms=$inputAudioMs output_ms=$outputAudioMs images=$imagesQueued " +
                "model_turns=$modelTurns interruptions=$interruptions echo=$echoMode capture=[${audio.captureSummary()}]",
        )
        listOf(
            tokenJob, reconnectJob, sessionResumptionJob, meteredLimitJob, maxDurationJob, idleJob, visualHoldTimeoutJob,
            openingJob, stillJob, intervalJob, turnSenderJob, playbackWatchJob, pendingEndTimeout, cueJob, levelsJob,
        ).forEach { it?.cancel() }
        levelsJob = null
        tokenJob = null; reconnectJob = null; sessionResumptionJob = null; meteredLimitJob = null; maxDurationJob = null
        idleJob = null; visualHoldTimeoutJob = null; openingJob = null; stillJob = null; intervalJob = null
        turnSenderJob = null; playbackWatchJob = null; pendingEndTimeout = null; cueJob = null
        pendingEndAction = null
        hold.clear()
        chunker.reset()
        socket?.close(1000, "user_stopped")
        socket = null
        socketGeneration++
        sessionResumptionHandle = null
        audio.interruptPlayback()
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
        if (endedConfig != null && endedConfig.hasBilledReservation) {
            try {
                relay?.releaseReservation(endedConfig.reservationId, inputAudioMs, outputAudioMs, imagesQueued)
            } catch (e: Throwable) {
                PlatformLogger.w(TAG, "Could not release the Live reservation: ${e.message}")
            }
        }
        config = null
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
    }
}
