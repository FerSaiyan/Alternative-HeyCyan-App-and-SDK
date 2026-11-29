package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject

/**
 * Direct Gemini Live WebSocket client. The relay only issues the short-lived token.
 *
 * This client is instantiated only by the explicit Gemini Live flow. Being a Pro user does not
 * activate Live Mode or change routing for any other model/provider.
 *
 * It is the façade over [GeminiLiveProtocol] (wire format), [GeminiLiveAudioIo] (microphone,
 * playback, routing, focus), [GeminiLiveSessionState] (conversation state and metering),
 * [GeminiLiveVisualAudioHold] (turn-tail hold for fresh images) and [GeminiLiveRelayReporter]
 * (relay billing/diagnostics). It owns the socket, the timers and the lifecycle decisions.
 */
class GeminiLiveClient(
    context: Context,
    private val listener: Listener,
    private val tokenProvider: GeminiLiveTokenProvider? = null,
) {
    interface Listener {
        fun onStateChanged(state: GeminiLiveState, detail: String = "")
        fun onInterrupted()
        fun onNetworkChanged(available: Boolean)
        fun onUserSpeechActivity(active: Boolean) = Unit
        fun onTranscription(input: Boolean, text: String) = Unit
        fun onSetupComplete() = Unit
        fun onModelOutputStarted() = Unit
        fun onModelTurnComplete() = Unit
        fun onAnnouncement(kind: GeminiLiveAnnouncement) = Unit
        /** [GeminiLiveTools] names to request when a session (or a reconnect) is set up. */
        fun liveTools(): List<String> = emptyList()
        /** A Gemini function call; answer it with [sendToolResponse]. Called on a socket thread. */
        fun onToolCall(id: String, name: String, args: JSONObject) = Unit
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        // Live video binds the process to the glasses' Wi-Fi Direct network (no internet): the
        // websocket, token and relay reports must still use the phone's internet network.
        .socketFactory(com.fersaiyan.cyanbridge.network.InternetRoute.socketFactory(context))
        .dns(com.fersaiyan.cyanbridge.network.InternetRoute.dns(context))
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val session = GeminiLiveSessionState()
    private val audio = GeminiLiveAudioIo(
        context = appContext,
        scope = scope,
        onFocusLost = { stop() },
        onFocusLostTransiently = { pauseCapture() },
        onFocusGained = { resumeCapture() },
        onRouteChanged = { notifyRouteChange() },
        onCaptureError = { detail -> setState(GeminiLiveState.ERROR, detail) },
    )
    private val relay = GeminiLiveRelayReporter(appContext, http, scope)
    private val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val visualAudioHold = GeminiLiveVisualAudioHold()
    private val imageTurns = GeminiLiveImageTurns()
    private val speechDetector = GeminiLiveSpeechActivityDetector { speaking ->
        // Always retain the local energy state. During Gemini playback we suppress the
        // vision callback to avoid speaker echo triggering a picture, but the state is
        // still used to confirm that a server-side interruption was backed by local speech.
        session.speechActive.set(speaking)
        if (session.modelSpeaking.get()) {
            Log.d(TAG, "Local speech energy during Gemini playback active=$speaking (callback suppressed)")
        } else {
            Log.d(TAG, "Local speech energy active=$speaking")
            listener.onUserSpeechActivity(speaking)
        }
    }

    private val effectiveTokenProvider: GeminiLiveTokenProvider by lazy {
        tokenProvider ?: DefaultGeminiLiveTokenProvider(appContext, http)
    }
    private var socket: WebSocket? = null
    /** Bumped for every new socket and when a window is rotated: callbacks of older sockets are ignored. */
    @Volatile private var socketGeneration = 0
    private var reconnectJob: Job? = null
    private var renewJob: Job? = null
    private var windowRotationJob: Job? = null
    /** Google asked to go away (or the window ends) while Gemini was speaking: rotate after the turn. */
    @Volatile private var rotationPending = false
    private var sessionResumptionJob: Job? = null
    private var meteredSessionLimitJob: Job? = null
    private var visionReportJob: Job? = null
    private var visualHoldTimeoutJob: Job? = null
    /** Tools requested for the current session; the client-built setup declares the same ones. */
    @Volatile private var sessionTools: List<String> = emptyList()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            listener.onNetworkChanged(true)
            if (session.active.get() && socket == null) connectOrReconnect()
        }

        override fun onLost(network: Network) {
            if (!hasInternet()) {
                listener.onNetworkChanged(false)
                socket?.cancel()
            }
        }
    }

    init {
        connectivity.registerDefaultNetworkCallback(networkCallback)
        audio.registerDeviceCallback()
    }

    fun start(language: String, imagePrompt: String) {
        if (!session.active.compareAndSet(false, true)) return
        meteredSessionLimitJob?.cancel()
        meteredSessionLimitJob = null
        session.resetForStart()
        clearDelayedAudio()
        speechDetector.reset()
        // Store for setup to match token's bidiGenerateContentSetup
        session.language = language.ifBlank { "en" }
        session.imagePrompt = imagePrompt
        session.systemPrompt = ProSubscriptionAiPrefs.getSystemPrompt(appContext)
        setState(GeminiLiveState.REQUESTING_TOKEN, "Requesting secure Live session")
        Log.i(TAG, "Live start requested language=$language prompt_chars=${imagePrompt.length}")
        scope.launch {
            runCatching { requestToken(language, imagePrompt) }
                .onSuccess {
                    if (!session.active.get()) return@onSuccess
                    session.tokenConfig = it
                    session.visionReportConfig = it
                    Log.i(TAG, "Live token ok mode=${it.mode} fallbackFrom=${it.fallbackFrom} renewable=${it.renewable} proxy=${it.viaProxy} model=${it.model} reservation=${it.reservationId} expires=${it.expiresAtMs} apiKey=${if (it.apiKey.isNullOrBlank()) "none" else "present"}")
                    announceFallbackOnce(it)
                    connectOrReconnect()
                }
                .onFailure {
                    if (!session.active.get()) return@onFailure
                    session.active.set(false)
                    Log.e(TAG, "Live token failed", it)
                    val rejection = it as? LiveTokenRequestException
                    listener.onAnnouncement(GeminiLiveTokenFailures.announcement(rejection?.errorCode))
                    setState(GeminiLiveState.ERROR, tokenFailureDetail(it))
                }
        }
    }

    fun stop() {
        reportVisionDiagnostics()
        session.active.set(false)
        session.setupComplete.set(false)
        session.modelSpeaking.set(false)
        clearDelayedAudio()
        reconnectJob?.cancel()
        reconnectJob = null
        renewJob?.cancel()
        renewJob = null
        windowRotationJob?.cancel()
        windowRotationJob = null
        rotationPending = false
        sessionResumptionJob?.cancel()
        sessionResumptionJob = null
        meteredSessionLimitJob?.cancel()
        meteredSessionLimitJob = null
        socketGeneration++
        socket?.close(1000, "user_stopped")
        socket = null
        stopCapture()
        audio.stopPlayback()
        audio.endSession()
        session.sessionResumptionHandle = null
        // Every mode's reservation is ended (it also frees the shared free-queue slot).
        session.tokenConfig?.reservationId?.takeUnless { it == LiveTokenModes.PROXY_RESERVATION || it == "direct" }?.let { reservationId ->
            scope.launch {
                relay.releaseReservation(
                    reservationId = reservationId,
                    inputAudioMs = session.inputAudioMs,
                    outputAudioMs = session.outputAudioMs,
                    imageCount = session.visualInputCount,
                )
            }
        }
        session.tokenConfig = null
        setState(GeminiLiveState.STOPPED, "Stopped")
    }

    fun close() {
        stop()
        connectivity.unregisterNetworkCallback(networkCallback)
        audio.unregisterDeviceCallback()
    }

    fun pauseForBackground() = pauseCapture()

    fun resumeAfterForeground() {
        if (session.active.get() && session.setupComplete.get() && session.state == GeminiLiveState.LISTENING) resumeCapture()
    }

    /** Accepts raw glasses PCM if a device SDK exposes it. */
    fun offerGlassesPcm(pcm: ShortArray, sampleRateHz: Int) {
        if (!session.active.get() || !session.setupComplete.get() || !audio.captureEnabled.get()) return
        val normalized = PcmResampler.resampleMono16(pcm, sampleRateHz, GeminiLiveProtocol.INPUT_SAMPLE_RATE_HZ)
        val bytes = ByteArray(normalized.size * 2)
        normalized.forEachIndexed { index, sample ->
            bytes[index * 2] = (sample.toInt() and 0xff).toByte()
            bytes[index * 2 + 1] = ((sample.toInt() ushr 8) and 0xff).toByte()
        }
        sendPcm(bytes)
    }

    /** Direct 16 kHz mono signed little-endian PCM; no second AudioRecord. */
    fun offerMentraPcm(pcm: ByteArray) {
        if (audio.mentraMicActive && session.active.get() && session.setupComplete.get() &&
            audio.captureEnabled.get() && pcm.isNotEmpty() && pcm.size % 2 == 0
        ) sendPcm(pcm)
    }

    /** Backward-compatible name for explicit still images. */
    fun sendImage(jpegBytes: ByteArray) = sendVideoFrame(jpegBytes)

    fun sendTextTurn(text: String) {
        if (!session.active.get() || !session.setupComplete.get() || text.isBlank()) return
        socket?.send(GeminiLiveProtocol.buildClientTextTurn(text))
    }

    /**
     * A photo question. When the connected server announced that it accepts it
     * ([GeminiLiveImageTurns]: CyanBridge's Free/Economy proxy), the JPEG and its [prompt] go as
     * one ordered `clientContent` turn, so the model always has the image before the question.
     *
     * Otherwise (Private direct sessions, older proxies, or after a refusal) the JPEG goes as a
     * realtime video frame, then the prompt as a text turn after [IMAGE_INGEST_WAIT_MS]: the Live
     * API handles realtime video and text as concurrent streams with no ordering guarantee and
     * samples video at up to 1 frame/s, so a question sent right after the frame was answered
     * before the model had it. The prompt is sent even when the image is refused. Returns whether
     * the image was queued.
     */
    suspend fun sendImageQuestion(jpegBytes: ByteArray, prompt: String?): Boolean {
        val text = prompt?.takeIf { it.isNotBlank() }
        if (imageTurns.useSingleTurn(jpegBytes.size, hasPrompt = text != null) && text != null) {
            val accepted = queueImage(jpegBytes) {
                socket?.send(GeminiLiveProtocol.buildClientImageTurn(GeminiLiveProtocol.IMAGE_MIME_TYPE, jpegBytes, text)) == true
            }
            Log.i(TAG, "Live image question sent as one client turn=$accepted")
            if (accepted) imageTurns.onSingleTurnSent() else sendTextTurn(text)
            return accepted
        }
        val queued = sendVideoFrame(jpegBytes)
        text ?: return queued
        if (queued) delay(IMAGE_INGEST_WAIT_MS)
        Log.i(TAG, "Live image question: text turn after frameQueued=$queued")
        sendTextTurn(text)
        return queued
    }

    /** Sends one JPEG frame through the current realtimeInput.video field. */
    fun sendVideoFrame(jpegBytes: ByteArray): Boolean = queueImage(jpegBytes) {
        sendRealtimeBlob(GeminiLiveProtocol.REALTIME_VIDEO_FIELD, GeminiLiveProtocol.IMAGE_MIME_TYPE, jpegBytes)
    }

    /** Applies the per-session visual-input limit and diagnostics to one image send. */
    private fun queueImage(jpegBytes: ByteArray, enqueue: () -> Boolean): Boolean {
        val limit = visualInputLimit()
        if (session.visualInputCount >= limit) {
            setState(GeminiLiveState.LISTENING, "Live visual-input safety limit reached")
            // The session goes on with audio; the user hears once why photos stopped.
            if (!session.imageLimitAnnounced) {
                session.imageLimitAnnounced = true
                listener.onAnnouncement(GeminiLiveAnnouncement.IMAGE_LIMIT_REACHED)
            }
        }
        val accepted = session.visionDiagnostics.send(
            ready = session.active.get() && session.setupComplete.get(),
            bytes = jpegBytes,
            limit = limit,
            enqueue = enqueue,
        )
        Log.i(TAG, "Live image queued=$accepted diagnostics=${session.visionDiagnostics.snapshot()}")
        scheduleVisionDiagnosticsReport()
        return accepted
    }

    fun recordVisionCaptureStarted() {
        session.visionDiagnostics.captureStarted()
        scheduleVisionDiagnosticsReport()
    }

    fun recordVisionCaptureFinished(success: Boolean, error: Throwable? = null) {
        session.visionDiagnostics.captureFinished(success, error)
        Log.i(TAG, "Live capture success=$success diagnostics=${session.visionDiagnostics.snapshot()}")
        scheduleVisionDiagnosticsReport()
    }

    private fun scheduleVisionDiagnosticsReport() {
        synchronized(session.visionDiagnostics) {
            visionReportJob?.cancel()
            visionReportJob = scope.launch {
                delay(1_000)
                reportVisionDiagnostics()
            }
        }
    }

    private fun reportVisionDiagnostics() {
        val config = session.tokenConfig ?: session.visionReportConfig ?: return
        if (config.reservationId == "direct") return
        relay.reportVisionDiagnostics(config, session.visionReportId, session.visionDiagnostics.snapshot())
    }

    /** Prevents trailing silence from finalizing a turn before its fresh image is sent. */
    fun deferAudioForVisualContext() {
        visualAudioHold.defer(isLive = { session.isLive }) {
            Log.i(TAG, "Deferring Live turn completion until fresh visual context is ready")
            // A capture that stalls must not keep the user's turn from Gemini.
            visualHoldTimeoutJob?.cancel()
            visualHoldTimeoutJob = scope.launch {
                delay(VISUAL_HOLD_TIMEOUT_MS)
                Log.w(TAG, "Visual context took over ${VISUAL_HOLD_TIMEOUT_MS} ms; releasing the held turn")
                releaseAudioAfterVisualContext()
            }
        }
    }

    /** Sends the image first, then releases the held turn tail in socket order. */
    fun releaseAudioAfterVisualContext() {
        visualHoldTimeoutJob?.cancel()
        visualHoldTimeoutJob = null
        visualAudioHold.release(isLive = { session.isLive }, send = ::sendAudioPacket) { chunks ->
            Log.i(TAG, "Released deferred Live audio chunks=$chunks after visual context")
        }
    }

    fun cancelDeferredVisualContext() = clearDelayedAudio()

    private fun requestToken(language: String, imagePrompt: String): LiveTokenConfig {
        val tools = listener.liveTools()
        sessionTools = tools
        return kotlinx.coroutines.runBlocking { effectiveTokenProvider.requestToken(language, imagePrompt, tools) }
    }

    /** Tells the user once per session that Economy was served with a Private token. */
    private fun announceFallbackOnce(config: LiveTokenConfig) {
        if (config.fallbackFrom != LiveTokenModes.ECONOMY || session.fallbackAnnounced) return
        session.fallbackAnnounced = true
        listener.onAnnouncement(GeminiLiveAnnouncement.ECONOMY_FALLBACK_PRIVATE)
    }

    private fun tokenFailureDetail(error: Throwable): String =
        if ((error as? LiveTokenRequestException)?.errorCode == "live_free_queued" && error.serverMessage == null) {
            localizedFreeQueueMessage()
        } else {
            error.message ?: "Unable to start Gemini Live"
        }

    /**
     * Requests the next window's token for the running session (same mode, its reservation_id, and
     * the last socket failure if any), then connects with it and the last resumption handle.
     */
    private fun renewToken() {
        if (renewJob?.isActive == true) return
        val previous = session.tokenConfig ?: return
        val renewal = LiveTokenRenewal(previous.reservationId, previous.mode, session.pendingConnectError)
        setState(GeminiLiveState.RECONNECTING, "Renewing the Live session")
        renewJob = scope.launch {
            val result = runCatching {
                effectiveTokenProvider.requestToken(session.language, session.imagePrompt, sessionTools, renewal)
            }
            if (!session.active.get()) return@launch
            result.onSuccess { next ->
                Log.i(TAG, "Live window renewed mode=${next.mode} reservation=${next.reservationId} expires=${next.expiresAtMs}")
                session.pendingConnectError = null
                session.tokenConfig = next
                session.visionReportConfig = next
                session.tokenSpent = false
                announceFallbackOnce(next)
                connectOrReconnect()
            }.onFailure { error ->
                when (val outcome = GeminiLiveTokenFailures.renewal(error, session.reconnectAttempt)) {
                    GeminiLiveTokenFailures.Renewal.Retry -> {
                        Log.w(TAG, "Live renewal failed; retrying: ${error.message}")
                        scheduleReconnect("Renewing the Live session")
                    }
                    is GeminiLiveTokenFailures.Renewal.End -> {
                        Log.w(TAG, "Live renewal refused: ${error.message}")
                        listener.onAnnouncement(outcome.announcement)
                        stop()
                        setState(GeminiLiveState.ERROR, tokenFailureDetail(error))
                    }
                }
            }
        }
    }

    /**
     * Moves a renewable session to its next window: the current socket is retired (its callbacks are
     * ignored from now on) and the client connects again with a new token and the resumption handle.
     * Waits for the end of Gemini's turn when it is speaking.
     */
    private fun rotateWindow(reason: String) {
        if (!session.active.get()) return
        val config = session.tokenConfig ?: return
        if (!config.renewable) return
        if (session.modelSpeaking.get()) {
            rotationPending = true
            Log.i(TAG, "Live window rotation after the current turn ($reason)")
            return
        }
        rotationPending = false
        windowRotationJob?.cancel()
        windowRotationJob = null
        Log.i(TAG, "Rotating the Live window ($reason)")
        pauseCapture()
        val retired = socket
        socketGeneration++
        socket = null
        session.setupComplete.set(false)
        session.tokenSpent = true
        retired?.close(1000, "window_renewal")
        connectOrReconnect()
    }

    /** Rotates shortly before the token expires when Google's goAway did not come first. */
    private fun scheduleWindowRotation(config: LiveTokenConfig) {
        windowRotationJob?.cancel()
        val delayMs = (config.expiresAtMs - GeminiLiveSessionPolicy.RENEW_LEAD_MS - System.currentTimeMillis()).coerceAtLeast(0L)
        windowRotationJob = scope.launch {
            delay(delayMs)
            if (session.tokenConfig === config) rotateWindow("window ends")
        }
    }

    /** Answers a [Listener.onToolCall]; false when the socket is gone. */
    fun sendToolResponse(id: String, name: String, response: JSONObject): Boolean {
        val sent = socket?.send(GeminiLiveProtocol.buildToolResponse(id, name, response)) == true
        Log.i(TAG, "Live tool response name=$name sent=$sent")
        return sent
    }

    /** Images this session can still send before the relay's per-session limit. */
    fun remainingVisualInputs(): Int = visualInputLimit() - session.visualInputCount

    /** 20 images per session in every mode (the token's max_images_per_session), enforced here. */
    private fun visualInputLimit(): Int = GeminiLiveSessionPolicy.imageLimit(session.tokenConfig)

    private fun connectOrReconnect() {
        if (!session.active.get()) return
        val config = session.tokenConfig ?: return
        if (GeminiLiveSessionPolicy.requiresExplicitRestart(config) && session.meteredConnectionAttempted.get()) {
            Log.i(TAG, "Prevented repeat Free/Economy socket connection without new user request")
            return
        }
        // Direct tokens are single-use and last one window: a reconnect (window end, goAway, a drop)
        // needs the next window's token first.
        if (config.renewable && (session.tokenSpent || System.currentTimeMillis() >= config.expiresAtMs - EXPIRY_GUARD_MS)) {
            if (!hasInternet()) {
                setState(GeminiLiveState.RECONNECTING, "Waiting for network")
                return
            }
            renewToken()
            return
        }
        if (System.currentTimeMillis() >= config.expiresAtMs) {
            session.active.set(false)
            listener.onAnnouncement(GeminiLiveAnnouncement.SESSION_ENDED)
            setState(GeminiLiveState.ERROR, "Live session expired. Start a new session.")
            return
        }
        if (!hasInternet()) {
            setState(GeminiLiveState.RECONNECTING, "Waiting for network")
            return
        }

        session.setupComplete.set(false)
        clearDelayedAudio()
        socket?.cancel()
        setState(
            if (session.reconnectAttempt == 0) GeminiLiveState.CONNECTING else GeminiLiveState.RECONNECTING,
            "Connecting to Google",
        )
        imageTurns.onConnecting()
        val request = GeminiLiveProtocol.buildConnectRequest(
            config,
            session.visionReportId,
            requestImageTurns = imageTurns.requestCapabilities,
        ) {
            com.fersaiyan.cyanbridge.ui.localization.AppLanguagePreferences.selected(appContext).languageTag
                .ifBlank { java.util.Locale.getDefault().toLanguageTag() }
        }
        if (GeminiLiveSessionPolicy.requiresExplicitRestart(config) &&
            !session.meteredConnectionAttempted.compareAndSet(false, true)
        ) {
            Log.i(TAG, "Blocked racing duplicate Free/Economy WebSocket attempt")
            return
        }
        if (config.renewable) session.tokenSpent = true
        val generation = ++socketGeneration
        socket = http.newWebSocket(request, SocketListener(config, generation))
    }

    private inner class SocketListener(private val config: LiveTokenConfig, private val generation: Int) : WebSocketListener() {
        /** False once this socket was replaced or retired (window rotation, stop). */
        private val current: Boolean get() = generation == socketGeneration

        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (!session.active.get() || !current) {
                webSocket.close(1000, "stopped")
                return
            }
            socket = webSocket
            session.reconnectAttempt = 0
            sendSetup(webSocket, config)
            when {
                config.renewable -> scheduleWindowRotation(config)
                !GeminiLiveSessionPolicy.requiresExplicitRestart(config) -> scheduleSessionResumption(webSocket)
            }
            setState(GeminiLiveState.CONNECTING, "Connected; waiting for Gemini setup")
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleServerMessage(text, current)
        }

        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
            // Google's direct endpoint can send UTF-8 JSON in binary frames.
            // The free proxy converts these to text, which hid this missing callback.
            handleServerMessage(bytes.utf8(), current)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Log.w(TAG, "Gemini Live socket closing code=$code reason=$reason")
            webSocket.close(code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!current) {
                Log.i(TAG, "Retired Live socket closed code=$code")
                return
            }
            val wasSetupComplete = session.setupComplete.get()
            val listeningDurationMs = session.listeningDurationMs(System.currentTimeMillis())
            Log.w(TAG, "Gemini Live socket closed code=$code reason=$reason active=${session.active.get()} setupComplete=$wasSetupComplete")
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.warn(
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.LIVE, "socket closed",
                mapOf("code" to code.toString(), "reason" to reason.take(120), "setup_complete" to wasSetupComplete.toString(),
                    "listening_ms" to listeningDurationMs.toString()),
            )
            // A late close of a replaced socket must not reset the new connection's capabilities.
            if ((socket === webSocket || socket == null) && imageTurns.onSocketClosed(code, reason)) {
                Log.w(TAG, "Live server refused a photo+question turn; using frame + wait + text from now on")
            }
            if (socket === webSocket) socket = null
            session.setupComplete.set(false)
            if (config.renewable && session.active.get()) {
                renewAfterClose(config, wasSetupComplete, code, reason)
                return
            }
            if (failedBeforeSetup(config, wasSetupComplete, "Gemini Live connection failed ($code). Please try again.")) return
            if (session.active.get() && GeminiLiveSessionPolicy.requiresExplicitRestart(config)) {
                Log.i(TAG, "Metered Live socket closed; a new connection requires a user action")
                stop()
                return
            }
            reconnectAfterDrop(config, wasSetupComplete, listeningDurationMs, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!current) {
                Log.i(TAG, "Retired Live socket failed: ${t.message}")
                return
            }
            val wasSetupComplete = session.setupComplete.get()
            val listeningDurationMs = session.listeningDurationMs(System.currentTimeMillis())
            val currentSocket = socket === webSocket || socket == null
            if (socket === webSocket) socket = null
            session.setupComplete.set(false)
            Log.w(TAG, "Gemini Live socket failed code=${response?.code} msg=${response?.message} err=${t.message}", t)
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.warn(
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.LIVE, "socket failed",
                mapOf("http" to (response?.code?.toString() ?: "none"), "setup_complete" to wasSetupComplete.toString()), t,
            )
            if (currentSocket) imageTurns.onSocketClosed(null, t.message)
            val responseBody = if (GeminiLiveSocketFailurePolicy.shouldReadBody(response?.code)) {
                try { response?.body?.string().orEmpty() } catch (_: Exception) { "" }
            } else ""
            when (val outcome = GeminiLiveSocketFailurePolicy.classify(config, response?.code, responseBody, t.message)) {
                is GeminiLiveSocketFailurePolicy.Outcome.FreeDailyLimit -> {
                    listener.onAnnouncement(GeminiLiveAnnouncement.FREE_DAILY_LIMIT_REACHED)
                    session.active.set(false)
                    setState(GeminiLiveState.ERROR, outcome.detail)
                    return
                }
                is GeminiLiveSocketFailurePolicy.Outcome.EconomyRejected -> {
                    stop()
                    setState(GeminiLiveState.ERROR, outcome.detail)
                    return
                }
                is GeminiLiveSocketFailurePolicy.Outcome.FreeQueued -> {
                    val queuedDetail = outcome.detail ?: localizedFreeQueueMessage()
                    session.active.set(false)
                    listener.onAnnouncement(GeminiLiveAnnouncement.FREE_BUSY)
                    setState(GeminiLiveState.ERROR, queuedDetail)
                    return
                }
                GeminiLiveSocketFailurePolicy.Outcome.Retryable -> Unit
            }
            if (config.renewable && session.active.get()) {
                renewAfterClose(config, wasSetupComplete, response?.code, t.message)
                return
            }
            if (failedBeforeSetup(config, wasSetupComplete, "Gemini Live connection failed. Please try again.")) return
            if (session.active.get() && GeminiLiveSessionPolicy.requiresExplicitRestart(config)) {
                Log.i(TAG, "Metered Live socket failed; not automatically starting another session")
                stop()
                setState(GeminiLiveState.ERROR, "Live disconnected. Start a new session manually to continue.")
                return
            }
            reconnectAfterDrop(config, wasSetupComplete, listeningDurationMs, t.message.orEmpty())
        }
    }

    /**
     * A direct window's socket ended. An expiry renews at once; any other failure renews with
     * `connect_error` (the server moves to another key), after a backoff. Sockets that keep failing
     * before Gemini's setup end the session.
     */
    private fun renewAfterClose(config: LiveTokenConfig, wasSetupComplete: Boolean, code: Int?, reason: String?) {
        pauseCapture()
        session.tokenSpent = true
        if (GeminiLiveSessionPolicy.closedForExpiry(code, reason, config.expiresAtMs, System.currentTimeMillis())) {
            Log.i(TAG, "Live window ended (code=$code); renewing")
            session.preSetupFailures = 0
            connectOrReconnect()
            return
        }
        session.pendingConnectError = GeminiLiveSessionPolicy.connectError(code, reason)
        if (!wasSetupComplete && ++session.preSetupFailures > MAX_PRE_SETUP_FAILURES) {
            Log.w(TAG, "Live sockets keep failing before setup; ending the session")
            listener.onAnnouncement(GeminiLiveAnnouncement.GENERIC_FAILURE)
            stop()
            setState(GeminiLiveState.ERROR, "Gemini Live connection failed. Please try again.")
            return
        }
        scheduleReconnect()
    }

    /** A private reservation that never reached setupComplete is released and not retried. */
    private fun failedBeforeSetup(config: LiveTokenConfig, wasSetupComplete: Boolean, detail: String): Boolean {
        if (wasSetupComplete || !session.active.get() || config.viaProxy || config.reservationId == "direct") {
            return false
        }
        session.active.set(false)
        scope.launch {
            relay.releaseReservation(
                reservationId = config.reservationId,
                inputAudioMs = session.inputAudioMs,
                outputAudioMs = session.outputAudioMs,
                imageCount = session.visualInputCount,
            )
        }
        session.tokenConfig = null
        setState(GeminiLiveState.ERROR, detail)
        return true
    }

    private fun reconnectAfterDrop(config: LiveTokenConfig, wasSetupComplete: Boolean, listeningDurationMs: Long, reason: String) {
        if (!session.active.get()) return
        val announcement = GeminiLiveReconnectAnnouncementPolicy.resolve(
            proxySession = config.viaProxy,
            freeTier = config.freeTier,
            setupCompleted = wasSetupComplete,
            listeningDurationMs = listeningDurationMs,
            reason = reason,
        )
        announcement?.let(listener::onAnnouncement)
        scheduleReconnect(GeminiLiveReconnectAnnouncementPolicy.detail(announcement))
    }

    private fun localizedFreeQueueMessage(): String {
        val tag = runCatching {
            com.fersaiyan.cyanbridge.ui.localization.AppLanguagePreferences.selected(appContext).languageTag
                .ifBlank { java.util.Locale.getDefault().toLanguageTag() }
        }.getOrDefault("en")
        return GeminiLiveSocketFailurePolicy.freeQueueMessage(tag)
    }

    private fun sendSetup(webSocket: WebSocket, config: LiveTokenConfig) {
        val setup = GeminiLiveProtocol.buildSetup(
            config = config,
            sessionResumptionHandle = session.sessionResumptionHandle,
            language = session.language,
            imagePrompt = session.imagePrompt,
            systemPrompt = session.systemPrompt,
            storedSystemPrompt = { ProSubscriptionAiPrefs.getSystemPrompt(appContext) },
            tools = sessionTools,
        )
        // Do not log the user-provided system instruction or session-resumption handle.
        Log.i(TAG, "Sending Live setup model=${config.model} serverProvided=${setup.serverProvided} resuming=${!session.sessionResumptionHandle.isNullOrBlank()}")
        check(webSocket.send(setup.json)) {
            "Live setup could not be sent"
        }
    }

    /** [current]: from the live socket; a retired socket's last messages only report usage. */
    private fun handleServerMessage(raw: String, current: Boolean = true) {
        // Server messages carry transcripts and answers: log their size and top-level keys only.
        Log.d(TAG, "Live server message chars=${raw.length}")
        val events = GeminiLiveProtocol.parseServerMessage(raw) ?: run {
            Log.w(TAG, "Ignoring malformed Gemini Live message chars=${raw.length}")
            return
        }
        if (!current) {
            events.filterIsInstance<GeminiLiveServerEvent.UsageMetadata>().forEach { handleUsageMetadata(it.usage) }
            return
        }
        for (event in events) {
            when (event) {
                is GeminiLiveServerEvent.Error -> {
                    if (!event.quotaExhausted) listener.onAnnouncement(GeminiLiveAnnouncement.GENERIC_FAILURE)
                    stop()
                    val detail = if (event.quotaExhausted)
                        "Live quota exhausted. Please wait for quota reset or upgrade."
                    else "Gemini Live session failed. Please try again."
                    setState(GeminiLiveState.ERROR, detail)
                }
                GeminiLiveServerEvent.SetupComplete -> if (session.setupComplete.compareAndSet(false, true)) onSetupComplete()
                is GeminiLiveServerEvent.SessionResumptionUpdate -> session.sessionResumptionHandle = event.newHandle
                is GeminiLiveServerEvent.GoAway -> {
                    Log.i(TAG, "Gemini Live goAway received; timeLeft=${event.timeLeft}")
                    // Direct windows move to the next token now (after the current answer).
                    rotateWindow("goAway")
                }
                // Google-recommended metering: usageMetadata is the billed tokens for this turn
                // (includes re-billed sliding window). Forward it for server-side quota debit.
                is GeminiLiveServerEvent.UsageMetadata -> handleUsageMetadata(event.usage)
                is GeminiLiveServerEvent.Transcription -> {
                    if (!event.input) imageTurns.onModelResponse()
                    listener.onTranscription(event.input, event.text)
                }
                GeminiLiveServerEvent.Interrupted -> onServerInterrupted()
                is GeminiLiveServerEvent.ModelAudio -> {
                    imageTurns.onModelResponse()
                    playPcm(event.pcm)
                }
                is GeminiLiveServerEvent.ProxyCapabilities -> {
                    imageTurns.onCapabilities(event)
                    Log.i(TAG, "Live proxy accepts photo+question turns=${event.clientImageTurns} maxImageBytes=${event.maxImageBytes}")
                }
                is GeminiLiveServerEvent.ToolCall -> {
                    Log.i(TAG, "Live tool call name=${event.name}")
                    listener.onToolCall(event.id, event.name, event.args)
                }
                is GeminiLiveServerEvent.ToolCallCancellation -> Log.i(TAG, "Live tool calls cancelled count=${event.ids.size}")
                GeminiLiveServerEvent.TurnComplete -> if (session.active.get()) {
                    finishModelPlayback()
                    listener.onModelTurnComplete()
                    setState(GeminiLiveState.LISTENING, "Gemini Live is listening")
                    reportTurnUsageIfNeeded()
                    if (rotationPending) rotateWindow("after the turn")
                }
            }
        }
        // If message had only usageMetadata and no serverContent, billing already happened via handleUsageMetadata
    }

    private fun onSetupComplete() {
        session.socketListeningStartedAtMs = System.currentTimeMillis()
        session.preSetupFailures = 0
        session.tokenConfig?.takeIf { GeminiLiveSessionPolicy.requiresExplicitRestart(it) }?.let { config ->
            // The proxy/economy route can debit a daily allowance. Do not silently renew.
            if (meteredSessionLimitJob == null) {
                meteredSessionLimitJob = scope.launch {
                    delay(GeminiLiveSessionPolicy.METERED_SESSION_LIMIT_MS)
                    if (session.active.get()) {
                        Log.i(TAG, "Free/Economy Live reached five-minute limit; stopping without renewal")
                        listener.onAnnouncement(GeminiLiveAnnouncement.SESSION_ENDED)
                        stop()
                    }
                }
                Log.i(TAG, "Metered Live five-minute cap armed")
            }
        }
        startCapture()
        setState(GeminiLiveState.LISTENING, "Gemini Live is listening")
        listener.onSetupComplete()
    }

    private fun onServerInterrupted() {
        // A server interruption alone is not enough to refresh vision: it can be
        // caused by noise/echo. Require simultaneous local energy evidence so barge-in
        // speech still gets a fresh image without reintroducing spontaneous captures.
        val locallyConfirmedSpeech = session.speechActive.get()
        audio.interruptPlayback()
        finishModelPlayback()
        if (locallyConfirmedSpeech) listener.onUserSpeechActivity(true)
        listener.onInterrupted()
        // Interrupted still ends a turn — bill the partial turn via usageMetadata if present,
        // otherwise via audio ms delta.
        reportTurnUsageIfNeeded()
        if (rotationPending) rotateWindow("after the interrupted turn")
    }

    private fun handleUsageMetadata(usage: JSONObject) {
        if (!session.acceptUsageMetadata(usage)) return
        reportLiveUsage(usageMetadata = usage, deltaInputMs = 0, deltaOutputMs = 0, deltaImages = 0)
    }

    private fun reportTurnUsageIfNeeded() {
        // Google's usageMetadata already covered this turn: no audio-ms estimate on top of it.
        if (session.usageReportedThisTurn) {
            session.markTurnBilled()
            return
        }
        val usage = session.pendingTurnUsage() ?: return
        // If we just billed via usageMetadata for this turn, lastUsageTotalTokens will have been updated
        // and delta will be small; we still report delta as fallback but server will deduplicate via max logic.
        reportLiveUsage(usageMetadata = null, deltaInputMs = usage.deltaInputMs, deltaOutputMs = usage.deltaOutputMs, deltaImages = usage.deltaImages)
        session.markTurnBilled()
    }

    private fun reportLiveUsage(usageMetadata: JSONObject?, deltaInputMs: Long, deltaOutputMs: Long, deltaImages: Int) {
        val cfg = session.tokenConfig ?: return
        // Every direct mode (free included) reports its turns; the old proxy meters itself.
        if (cfg.viaProxy || cfg.reservationId == "direct") return
        relay.reportUsage(cfg, usageMetadata, deltaInputMs, deltaOutputMs, deltaImages) {
            session.active.set(false)
            setState(GeminiLiveState.ERROR, "Live quota exhausted. Please wait for quota reset or upgrade.")
            stop()
        }
    }

    private fun startCapture() {
        if (!session.setupComplete.get()) return
        if (!audio.hasRecordPermission()) {
            setState(GeminiLiveState.ERROR, "Microphone permission is required")
            return
        }
        if (!audio.captureEnabled.compareAndSet(false, true)) return
        audio.requestAudioFocus()
        if (!audio.microphoneAvailable) {
            // A spoken prompt owns the microphone; capture starts when it hands it back.
            audio.captureEnabled.set(false)
            Log.i(TAG, "Live capture waiting for the microphone")
            return
        }
        if (audio.usesVendorPcmInput()) {
            audio.startMentraInput(::offerMentraPcm)
            return
        }
        audio.startPhoneInput(keepRunning = { session.active.get() && session.setupComplete.get() }, onPcm = ::sendPcm)
    }

    private fun pauseCapture() {
        val wasCapturing = audio.captureEnabled.getAndSet(false)
        audio.stopMentraInput()
        speechDetector.reset()
        session.speechActive.set(false)
        audio.stopPhoneInput()

        flushDelayedAudio()

        // With automatic VAD enabled, Gemini asks clients to explicitly flush cached audio when
        // a stream is actually paused (background/audio-focus). This is not used as per-turn VAD.
        if (wasCapturing && session.active.get() && session.setupComplete.get() && socket != null) {
            sendAudioStreamEnd()
        }
    }

    private fun resumeCapture() {
        if (session.active.get() && session.setupComplete.get() && socket != null && session.state == GeminiLiveState.LISTENING) {
            startCapture()
        }
    }

    private fun stopCapture() = pauseCapture()

    private fun sendAudioStreamEnd() {
        socket?.send(GeminiLiveProtocol.buildAudioStreamEnd())
    }

    private fun sendPcm(bytes: ByteArray) {
        if (!session.setupComplete.get() || bytes.isEmpty()) return
        // The local detector schedules visual refreshes only. Gemini's server-side VAD must
        // receive the continuous stream so quiet speech and natural pauses are not discarded.
        speechDetector.offerPcm16Le(bytes)
        visualAudioHold.offer(bytes, isSpeaking = { session.speechActive.get() }, send = ::sendAudioPacket)
    }

    private fun flushDelayedAudio() {
        visualAudioHold.flush(isLive = { session.isLive }, send = ::sendAudioPacket)
    }

    private fun clearDelayedAudio() {
        visualHoldTimeoutJob?.cancel()
        visualHoldTimeoutJob = null
        visualAudioHold.clear()
    }

    private fun sendAudioPacket(bytes: ByteArray) {
        if (sendRealtimeBlob(GeminiLiveProtocol.REALTIME_AUDIO_FIELD, GeminiLiveProtocol.INPUT_AUDIO_MIME_TYPE, bytes)) {
            session.addInputAudioBytes(bytes.size)
        }
    }

    private fun sendRealtimeBlob(field: String, mimeType: String, bytes: ByteArray): Boolean =
        socket?.send(GeminiLiveProtocol.buildRealtimeBlob(field, mimeType, bytes)) == true

    private fun playPcm(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        if (session.modelSpeaking.compareAndSet(false, true)) {
            listener.onModelOutputStarted()
            val wasUserSpeaking = session.speechActive.getAndSet(false)
            speechDetector.reset()
            if (wasUserSpeaking) listener.onUserSpeechActivity(false)
        }
        audio.play(bytes, onWritten = session::addOutputAudioBytes)
    }

    private fun finishModelPlayback() {
        if (!session.modelSpeaking.getAndSet(false)) return
        audio.setMentraOwnAudioPlaying(false)
        speechDetector.reset()
        session.speechActive.set(false)
    }

    private fun scheduleReconnect(detail: String? = null) {
        if (reconnectJob?.isActive == true) return
        pauseCapture()
        reconnectJob = scope.launch {
            session.reconnectAttempt++
            val delayMs = (1_000L shl (session.reconnectAttempt - 1).coerceAtMost(4)).coerceAtMost(15_000L)
            setState(GeminiLiveState.RECONNECTING, detail ?: "Reconnecting in ${delayMs / 1000}s")
            delay(delayMs)
            connectOrReconnect()
        }
    }

    /**
     * Ephemeral tokens are single-use for new sessions. Google permits reconnecting with the
     * same token only when the server-issued resumption handle is used before 10 minutes.
     */
    private fun scheduleSessionResumption(webSocket: WebSocket) {
        sessionResumptionJob?.cancel()
        sessionResumptionJob = scope.launch {
            delay(SESSION_RESUMPTION_RECONNECT_MS)
            if (!session.active.get() || socket !== webSocket) return@launch
            if (session.sessionResumptionHandle.isNullOrBlank()) {
                stop()
                setState(GeminiLiveState.ERROR, "Live session renewal was unavailable. Start a new session.")
                return@launch
            }
            webSocket.close(1000, "session_resumption")
        }
    }

    private fun hasInternet(): Boolean = connectivity.activeNetwork?.let { network ->
        connectivity.getNetworkCapabilities(network)
            ?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    } == true

    private fun notifyRouteChange() {
        if (session.active.get() && session.state == GeminiLiveState.LISTENING) {
            setState(GeminiLiveState.LISTENING, "Audio route changed")
        }
    }

    private fun setState(next: GeminiLiveState, detail: String) {
        session.state = next
        Log.i(TAG, "state=$next detail=$detail")
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.record(
            if (next == GeminiLiveState.ERROR) com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticLevel.ERROR
            else com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticLevel.INFO,
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.LIVE, "state $next", mapOf("detail" to detail.take(160)),
        )
        listener.onStateChanged(next, detail)
    }

    private companion object {
        const val TAG = "GeminiLiveClient"
        const val SESSION_RESUMPTION_RECONNECT_MS = 9 * 60 * 1000L
        /** Renew a direct token this long before it expires when reconnecting. */
        const val EXPIRY_GUARD_MS = 5_000L
        /** Sockets of renewed windows that may fail before setup (each renewal asks for another key). */
        const val MAX_PRE_SETUP_FAILURES = 2
        /** Longest a turn waits for its fresh image ([deferAudioForVisualContext]). */
        const val VISUAL_HOLD_TIMEOUT_MS = 6_000L
        /** Time for a realtime photo frame to reach the model before its question (video is sampled at <= 1 frame/s). */
        const val IMAGE_INGEST_WAIT_MS = 1_500L
    }
}
