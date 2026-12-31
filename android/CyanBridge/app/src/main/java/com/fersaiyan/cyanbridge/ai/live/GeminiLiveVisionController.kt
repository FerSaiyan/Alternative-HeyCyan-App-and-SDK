package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.media.rtsp.QuietVideo
import com.fersaiyan.cyanbridge.plugins.walkingaid.GlassesVideoRefusedException
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidLiveVideoCapture
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidVideoMode
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.VisionFrame
import com.fersaiyan.cyanbridge.shared.glasses.GlassesVideoRefusal
import com.fersaiyan.cyanbridge.shared.live.LiveVideoPause
import com.fersaiyan.cyanbridge.shared.live.LiveSceneSignature
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicReference
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.ai.image.ImageThumbnailQuality
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Feeds visual context only while Gemini Live itself is active.
 * Other Pro models/providers never instantiate or call this controller.
 *
 * Mutable scheduling state is owned by [scope] on the main dispatcher. Audio activity can arrive
 * from an IO coroutine, so it is dispatched onto this scope before touching that state.
 */
class GeminiLiveVisionController(
    context: Context,
    private val client: GeminiLiveClient,
    /** The glasses give no live video until the user does something: told aloud. */
    private val onVideoRefused: (GlassesVideoRefusal) -> Unit,
    private val onStatus: (String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val captureInProgress = AtomicBoolean(false)
    private val encodingInProgress = AtomicBoolean(false)

    @Volatile
    private var active = false
    private var userSpeaking = false
    @Volatile
    private var lastAutomaticStillMs = 0L
    private var lastVideoFrameSentMs = 0L
    private var metaFramePendingForSpeechWindow = false
    private var latestMetaFrame: Bitmap? = null
    private var stillJob: Job? = null
    private var frameJob: Job? = null
    private var metaManager: MetaRaybanManager? = null
    private var startedMetaSession = false
    private var startedMetaStream = false

    /** Live video mode: the newest glasses frame, replaced as frames arrive; taken (owned) when sent. */
    private val latestStreamFrame = AtomicReference<VisionFrame?>(null)
    private var streamJob: Job? = null
    @Volatile private var streamFailed = false

    /** Closes the glasses' live video while Gemini speaks; null when this session keeps it open. */
    @Volatile private var quietVideo: QuietVideo? = null
    /** When that is; main thread. */
    private val videoPause = LiveVideoPause(SystemClock::elapsedRealtime)
    private var videoPauseJob: Job? = null
    /** The user's turn or the photo button waits for the first picture after quiet video. */
    @Volatile private var frameWanted: FrameUse? = null

    /** The open stream has delivered pictures: the next one is not far. */
    @Volatile private var streamSeen = false

    private enum class FrameUse { TURN, BUTTON }

    /** Shared with the physical photo button so two captures never run on the glasses at once. */
    val captureLock = Mutex()
    @Volatile private var lastManualImageMs = 0L
    private var budgetNoticeShown = false
    /** 8x8 grey signature of the last automatic image Gemini received ([sceneChanged]). */
    private var lastSentSignature: IntArray? = null

    val deviceClass: DeviceClass
        get() = DeviceProfileStore.selectedClass(appContext)

    val capabilities: GeminiLiveVisionCapabilities
        get() = GeminiLiveVisionPolicy.forDevice(deviceClass)

    private val automaticRefreshIntervalMs: Long?
        get() = GeminiLiveVisionPreferences.automaticRefreshIntervalMs(appContext)

    fun start() {
        if (active) return
        active = true
        val streamMode = liveVideoMode()
        if (streamMode != null) {
            startGlassesStream(streamMode)
            return
        }
        if (automaticRefreshIntervalMs == null) {
            onStatus("Glasses vision: only the initial image; manual AI-photo button remains available")
            return
        }
        when (capabilities.mode) {
            GeminiLiveVisionCapabilities.Mode.LIVE_FRAMES -> startMetaLiveFrames()
            GeminiLiveVisionCapabilities.Mode.OPPORTUNISTIC_STILL -> {
                onStatus("Glasses vision: fresh stills on eligible speech turns")
            }
            GeminiLiveVisionCapabilities.Mode.MANUAL_STILL -> {
                onStatus("Glasses vision: manual still images")
            }
            GeminiLiveVisionCapabilities.Mode.NONE -> {
                onStatus("Glasses vision: no compatible live camera source detected")
            }
        }
    }

    fun stop() {
        active = false
        userSpeaking = false
        metaFramePendingForSpeechWindow = false
        stillJob?.cancel()
        stillJob = null
        client.cancelDeferredVisualContext()
        frameJob?.cancel()
        frameJob = null
        streamJob?.cancel()
        streamJob = null
        streamFailed = false
        frameWanted = null
        videoPauseJob?.cancel()
        latestStreamFrame.getAndSet(null)?.bitmap?.recycle()
        lastSentSignature = null
        captureInProgress.set(false)
        encodingInProgress.set(false)
        latestMetaFrame = null

        metaManager?.let { manager ->
            if (startedMetaStream) manager.stopStreaming()
            if (startedMetaSession) manager.stopSession()
        }
        startedMetaStream = false
        startedMetaSession = false
        metaManager = null
    }

    fun close() {
        stop()
        scope.cancel()
    }

    fun onSpeechActivity(speaking: Boolean) {
        scope.launch {
            if (!active) return@launch
            val changedToSpeaking = speaking && !userSpeaking
            val changedToSilent = !speaking && userSpeaking
            userSpeaking = speaking
            videoPause.onSpeech(speaking)
            updateVideoPause()
            // While video runs no photo interrupts the mic, so a frame goes at the start of speech as usual.
            if ((streamJob == null || streamFailed) && photoAtSpeechEnd()) {
                // HeyCyan over its own mic: the glasses drop mic audio while a photo transfers, so the
                // still is taken once the user stops talking. The turn is held from the end of speech;
                // speech that resumes within the debounce cancels the photo and keeps streaming.
                if (changedToSpeaking) {
                    endPhotoJob?.cancel()
                    endPhotoJob = null
                    if (!captureInProgress.get()) client.releaseAudioAfterVisualContext()
                } else if (changedToSilent &&
                    capabilities.mode == GeminiLiveVisionCapabilities.Mode.OPPORTUNISTIC_STILL
                ) {
                    client.deferAudioForVisualContext()
                    endPhotoJob?.cancel()
                    endPhotoJob = scope.launch {
                        delay(END_PHOTO_DEBOUNCE_MS)
                        Log.i(TAG, "Speech ended ${END_PHOTO_DEBOUNCE_MS} ms ago; taking the turn's photo (glasses mic)")
                        maybeCaptureAutomaticStill()
                    }
                }
                return@launch
            }
            if (!changedToSpeaking) return@launch

            if (streamJob != null && !streamFailed) {
                sendLatestStreamFrame()
                return@launch
            }
            when (capabilities.mode) {
                GeminiLiveVisionCapabilities.Mode.LIVE_FRAMES -> {
                    val now = System.currentTimeMillis()
                    val due = GeminiLiveVisionPolicy.shouldSendVideoFrame(
                        capabilities = capabilities,
                        userSpeaking = true,
                        nowMs = now,
                        lastFrameSentMs = lastVideoFrameSentMs,
                        encodingInProgress = encodingInProgress.get(),
                        refreshIntervalMs = automaticRefreshIntervalMs,
                    )
                    if (due) {
                        metaFramePendingForSpeechWindow = true
                        maybeSendLatestMetaFrame()
                    }
                }
                GeminiLiveVisionCapabilities.Mode.OPPORTUNISTIC_STILL -> maybeCaptureAutomaticStill()
                else -> Unit
            }
        }
    }

    private var endPhotoJob: Job? = null

    /**
     * Photo at the end of each speech turn instead of its start: HeyCyan and MoYoung Live on the glasses'
     * own (BLE) mic, whose audio stops during a photo transfer. Debug builds:
     * `debug.cyanbridge.live_photo_at` = `start` keeps the usual order.
     */
    private fun photoAtSpeechEnd(): Boolean {
        if (deviceClass != DeviceClass.HEY_CYAN && deviceClass != DeviceClass.MOYOUNG_W620) return false
        if (!client.glassesBleInputActive) return false
        if (!com.fersaiyan.cyanbridge.BuildConfig.DEBUG) return true
        return runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.live_photo_at"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("") != "start"
    }

    fun onVisualContextSent() {
        scope.launch {
            val now = System.currentTimeMillis()
            lastAutomaticStillMs = now
            lastVideoFrameSentMs = now
        }
    }

    /** The physical photo button sent an image: automatic images skip the next few seconds. */
    fun onManualImageSent() {
        lastManualImageMs = System.currentTimeMillis()
        onVisualContextSent()
    }

    private fun liveVideoMode(): WalkingAidVideoMode? {
        if (!GeminiLiveVisionPreferences.liveVideoEnabled(appContext)) return null
        return when (deviceClass) {
            DeviceClass.HEY_CYAN -> WalkingAidVideoMode.HEYCYAN_VIDEO
            DeviceClass.EYEVUE -> WalkingAidVideoMode.EYEVUE_VIDEO
            DeviceClass.MENTRA_LIVE -> WalkingAidVideoMode.MENTRA_VIDEO
            DeviceClass.TUNEBUDS -> WalkingAidVideoMode.TUNEBUDS_VIDEO
            DeviceClass.MOYOUNG_W620 -> WalkingAidVideoMode.MOYOUNG_VIDEO
            else -> null // Meta keeps its DAT stream path (LIVE_FRAMES); others fall back to stills.
        }
    }

    /** Keeps the glasses' video open for the session; only the newest frame is kept. */
    private fun startGlassesStream(mode: WalkingAidVideoMode) {
        streamFailed = false
        quietVideo = null
        streamSeen = false
        videoPause.onSpeech(false)
        videoPause.onReply(false)
        videoPause.onPictureDone()
        onStatus("Glasses vision: starting live video; the newest frame goes to Gemini when you speak")
        streamJob = scope.launch {
            val quiet = withContext(Dispatchers.IO) { newQuietVideo(mode) }.also { quietVideo = it }
            var lastRestart = false
            while (true) try {
                if (mode == WalkingAidVideoMode.TUNEBUDS_VIDEO) {
                    val micFirst = client.awaitGlassesMicBeforeVideo(TUNEBUDS_MIC_BEFORE_VIDEO_MS)
                    Log.i(TAG, "TuneBuds video starts after the glasses mic check (glasses mic streaming=$micFirst)")
                }
                val capture = WalkingAidLiveVideoCapture(
                    appContext, LiveVideoUser.GEMINI_LIVE, quietVideo = quiet?.takeUnless { it.gaveUp },
                )
                capture.collect(mode) { frame ->
                    if (!active) {
                        frame.bitmap.recycle()
                        return@collect
                    }
                    latestStreamFrame.getAndSet(frame)?.bitmap?.recycle()
                    streamSeen = true
                    if (frameWanted != null) scope.launch { sendWantedFrame() }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                streamSeen = false
                val byQuietVideo = quiet != null && error !is GlassesVideoRefusedException &&
                    (quiet.isBroken || quiet.sinceQuietMs?.let { it < QUIET_VIDEO_BLAME_MS } == true)
                if (active && quiet != null && byQuietVideo && !lastRestart) {
                    // Glasses that leave live mode without a viewer: start it again. The last time, the video stays open.
                    quiet.onFailure("the video stopped: ${error.message}")
                    lastRestart = quiet.gaveUp
                    Log.w(TAG, "Starting the live video again after quiet video", error)
                    delay(STREAM_RESTART_DELAY_MS)
                    continue
                }
                streamFailed = true
                latestStreamFrame.getAndSet(null)?.bitmap?.recycle()
                pictureDone()
                Log.w(TAG, "Live video unavailable; using photos on speech instead", error)
                if (active && error is GlassesVideoRefusedException) onVideoRefused(error.reason)
                if (active) onStatus("Glasses vision: live video unavailable (${error.message}); photos on speech instead")
                return@launch
            }
        }
    }

    /** Gemini's voice starts or stops playing. */
    fun onReplyPlayback(playing: Boolean) {
        scope.launch {
            if (!active) return@launch
            videoPause.onReply(playing)
            if (playing && frameWanted == FrameUse.TURN) pictureDone()
            updateVideoPause()
        }
    }

    /** Closes or reopens the glasses' video as [videoPause] says, now and when its waits are over. */
    private fun updateVideoPause() {
        val quiet = quietVideo ?: return
        videoPauseJob?.cancel()
        val pause = active && videoPause.pausesVideo
        // The next turn needs a picture of its own, not the last one before the pause.
        if (pause && !quiet.isQuiet) latestStreamFrame.getAndSet(null)?.bitmap?.recycle()
        quiet.set(pause)
        val recheckMs = videoPause.recheckMs ?: return
        videoPauseJob = scope.launch {
            delay(recheckMs)
            updateVideoPause()
        }
    }

    /** Waits for the first picture after quiet video. The user's turn does not end before it is in. */
    private fun awaitPicture(use: FrameUse) {
        frameWanted = use
        videoPause.onPictureWanted(forButton = use == FrameUse.BUTTON)
        if (use == FrameUse.TURN) client.deferAudioForVisualContext(PICTURE_WAIT_AFTER_SPEECH_MS)
        updateVideoPause()
    }

    /** The picture went out, or cannot. */
    private fun pictureDone() {
        val waited = frameWanted
        frameWanted = null
        videoPause.onPictureDone()
        if (waited == FrameUse.TURN) client.releaseAudioAfterVisualContext()
        updateVideoPause()
    }

    /**
     * Debug builds: `debug.cyanbridge.live_quiet_video` = 0 keeps the video open while Gemini speaks; a list such as
     * `heycyan,eyevue` closes it only on those glasses.
     */
    private fun newQuietVideo(mode: WalkingAidVideoMode): QuietVideo? {
        val family = when (mode) {
            WalkingAidVideoMode.HEYCYAN_VIDEO -> "heycyan"
            WalkingAidVideoMode.EYEVUE_VIDEO -> "eyevue"
            WalkingAidVideoMode.TUNEBUDS_VIDEO -> "tunebuds"
            else -> return null
        }
        val switch = if (!com.fersaiyan.cyanbridge.BuildConfig.DEBUG) "" else runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.live_quiet_video"))
                .inputStream.bufferedReader().use { it.readText() }
        }.getOrDefault("")
        return if (QuietVideo.enabledFor(family, switch)) QuietVideo(family) else null
    }

    private fun sendWantedFrame() {
        when (frameWanted) {
            FrameUse.TURN -> sendLatestStreamFrame()
            FrameUse.BUTTON -> if (!sendNewestFrameForButton()) pictureDone()
            null -> Unit
        }
    }

    /**
     * A JPEG of what the glasses see, for Gemini's greeting: waits up to [maxMs] for the first live frame. Null
     * without live video, or when none came. Photo modes take no photo for it.
     */
    suspend fun awaitOpeningFrame(maxMs: Long): ByteArray? = withContext(Dispatchers.Main.immediate) {
        if (streamJob == null && metaManager == null) return@withContext null
        withTimeoutOrNull(maxMs) {
            while (active && !streamFailed) {
                // Meta's stream keeps its newest frame; the others hand theirs over.
                val streamed = if (streamJob != null) latestStreamFrame.getAndSet(null)?.bitmap else null
                (streamed ?: latestMetaFrame)?.let { bitmap ->
                    return@withTimeoutOrNull withContext(Dispatchers.Default) { bitmap.toGeminiLiveJpeg() }
                        .also { streamed?.recycle() }
                }
                delay(OPENING_FRAME_POLL_MS)
            }
            null
        }?.takeIf { it.isNotEmpty() }
    }

    private fun sendLatestStreamFrame() {
        val frame = latestStreamFrame.getAndSet(null)
        val now = System.currentTimeMillis()
        if (frame == null || now - frame.timestampMs > STREAM_FRAME_MAX_AGE_MS) {
            Log.i(TAG, "Speech turn: no fresh stream frame (newest age=${frame?.let { now - it.timestampMs }} ms)")
            frame?.bitmap?.recycle()
            if (quietVideo?.isBroken == false && streamSeen && automaticImageAllowed()) {
                awaitPicture(FrameUse.TURN)
                return
            }
            pictureDone()
            // The video holds the glasses (no stills while it runs); it is still starting or stalled.
            onStatus("Glasses vision: live video not delivering frames yet")
            return
        }
        if (encodingInProgress.get()) {
            frame.bitmap.recycle()
            return
        }
        if (!automaticImageAllowed()) {
            frame.bitmap.recycle()
            pictureDone()
            return
        }
        val signature = frame.bitmap.signature()
        if (!sceneChanged(signature)) {
            frame.bitmap.recycle()
            pictureDone()
            onStatus("Glasses vision: same view as the last image; not resent")
            return
        }
        encodingInProgress.set(true)
        videoPause.onPictureWanted(forButton = false)
        frameJob = scope.launch {
            try {
                val jpeg = withContext(Dispatchers.Default) { frame.bitmap.toGeminiLiveJpeg() }
                if (active && jpeg.isNotEmpty() && client.sendVideoFrame(jpeg)) {
                    lastSentSignature = signature
                    lastVideoFrameSentMs = System.currentTimeMillis()
                    Log.i(TAG, "Speech turn: stream frame sent (${jpeg.size} bytes, age ${now - frame.timestampMs} ms)")
                    onStatus("Glasses vision: newest live frame sent")
                }
            } finally {
                frame.bitmap.recycle()
                encodingInProgress.set(false)
                pictureDone()
            }
        }
    }

    /**
     * The physical photo button while live video runs (the video holds the glasses, so no photo can
     * be taken): sends the newest frame at once. False when there is no live frame to send.
     */
    fun sendNewestFrameForButton(): Boolean {
        if (!active || streamJob == null || streamFailed) return false
        if (quietVideo?.isPaused == true) {
            // Pressed while Gemini speaks: the video comes back now, and its first picture goes out.
            scope.launch { awaitPicture(FrameUse.BUTTON) }
            return true
        }
        val frame = latestStreamFrame.getAndSet(null) ?: return false
        if (System.currentTimeMillis() - frame.timestampMs > STREAM_FRAME_MAX_AGE_MS || client.remainingVisualInputs() <= 0) {
            frame.bitmap.recycle()
            return false
        }
        val signature = frame.bitmap.signature()
        scope.launch {
            try {
                val jpeg = withContext(Dispatchers.Default) { frame.bitmap.toGeminiLiveJpeg() }
                if (active && jpeg.isNotEmpty() && client.sendVideoFrame(jpeg)) {
                    lastSentSignature = signature
                    onManualImageSent()
                    onStatus("Glasses vision: photo button sent the newest live frame")
                }
            } finally {
                frame.bitmap.recycle()
                pictureDone()
            }
        }
        return true
    }

    /** Free/Economy sessions allow ten images; keep [RESERVED_FOR_MANUAL] for the photo button. */
    private fun automaticImageAllowed(): Boolean {
        if (System.currentTimeMillis() - lastManualImageMs < MANUAL_IMAGE_DEDUPE_MS) return false
        if (client.remainingVisualInputs() <= RESERVED_FOR_MANUAL) {
            if (!budgetNoticeShown) onStatus("Glasses vision: image budget kept for the photo button")
            budgetNoticeShown = true
            return false
        }
        return true
    }

    private fun sceneChanged(signature: IntArray): Boolean = LiveSceneSignature.changed(lastSentSignature, signature)

    private fun Bitmap.signature(): IntArray {
        val small = Bitmap.createScaledBitmap(this, SIGNATURE_EDGE, SIGNATURE_EDGE, true)
        val pixels = IntArray(SIGNATURE_EDGE * SIGNATURE_EDGE)
        small.getPixels(pixels, 0, SIGNATURE_EDGE, 0, 0, SIGNATURE_EDGE, SIGNATURE_EDGE)
        if (small !== this) small.recycle()
        return LiveSceneSignature.of(pixels)
    }

    private fun maybeCaptureAutomaticStill() {
        val now = System.currentTimeMillis()
        if (!automaticImageAllowed()) return
        if (!GeminiLiveVisionPolicy.shouldCaptureAutomaticStill(
                capabilities = capabilities,
                nowMs = now,
                lastAutomaticStillMs = lastAutomaticStillMs,
                captureInProgress = captureInProgress.get(),
                refreshIntervalMs = automaticRefreshIntervalMs,
            )
        ) return
        if (!captureLock.tryLock()) return // The photo button is capturing; that image covers this turn.
        if (!captureInProgress.compareAndSet(false, true)) {
            captureLock.unlock()
            return
        }

        // HeyCyan makes an audible shutter sound when the capture command is issued. Start the
        // cooldown on the attempt, not on successful transfer, so a BLE/thumbnail failure cannot
        // make the next utterance immediately trigger another shutter.
        lastAutomaticStillMs = now
        client.deferAudioForVisualContext()
        stillJob = scope.launch {
            client.recordVisionCaptureStarted()
            var captured = false
            var captureError: Throwable? = null
            try {
                onStatus("Glasses vision: capturing a fresh still while you speak")
                // EyeVue over its BLE mic: the reply's tail on A2DP would slow the BLE photo.
                if (client.glassesBleInputActive) client.awaitReplyAudioDrained(REPLY_DRAIN_WAIT_MS)
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        // Live stills arrive while the user speaks: no larger than Clearer, so they land
                        // before the turn ends (Detailed doubles the BLE download).
                        val chosen = ImageQuestionPreferences.thumbnailQuality(appContext)
                        val live = if (chosen.sdkValue > ImageThumbnailQuality.CLEARER.sdkValue) ImageThumbnailQuality.CLEARER else chosen
                        GeminiLiveGlassesImageCapture(appContext).capture(live)
                    }
                }
                result.onSuccess { jpeg ->
                    captured = true
                    if (active) {
                        val sent = if (client.labelledStills()) client.sendLabelledStill(jpeg) else client.sendVideoFrame(jpeg)
                        if (sent) onStatus("Glasses vision: fresh still queued")
                        else onStatus("Glasses vision: image was not queued; Live connection is not ready")
                    }
                }.onFailure { error ->
                    captureError = error
                    if (active) onStatus("Glasses vision: ${error.message ?: "automatic still unavailable"}")
                }
            } finally {
                client.recordVisionCaptureFinished(captured, captureError)
                captureInProgress.set(false)
                captureLock.unlock()
                if (active) client.releaseAudioAfterVisualContext()
                else client.cancelDeferredVisualContext()
            }
        }
    }

    private fun startMetaLiveFrames() {
        val manager = MetaRaybanManager.getInstance(appContext)
        metaManager = manager
        manager.initialize()

        if (manager.isStreaming.value) {
            // MetaRaybanManager currently owns one frame callback for its stream, so stealing an
            // already-active stream would break the feature that started it.
            onStatus("Meta camera is already in use; Gemini Live video sampling is paused")
            return
        }

        manager.checkCameraPermission(
            onGranted = {
                if (!active) return@checkCameraPermission
                val hadSession = manager.deviceSessionState.value.name == "STARTED"
                manager.startSession(
                    onSuccess = {
                        if (!active) return@startSession
                        startedMetaSession = !hadSession
                        manager.startStreaming(
                            onFrame = { frame -> onMetaFrame(frame) },
                            onSuccess = {
                                if (!active) return@startStreaming
                                startedMetaStream = true
                                onStatus("Meta camera live: one fresh frame on each eligible speech turn")
                            },
                            onError = { message ->
                                if (active) onStatus("Meta live camera unavailable: $message")
                            },
                        )
                    },
                    onError = { message ->
                        if (active) onStatus("Meta camera session unavailable: $message")
                    },
                )
            },
            onRequestNeeded = {
                if (active) onStatus("Meta camera permission is required before Live vision can start")
            },
            onError = { message ->
                if (active) onStatus("Meta camera permission check failed: $message")
            },
        )
    }

    private fun onMetaFrame(bitmap: Bitmap) {
        if (!active) return
        latestMetaFrame = bitmap
        if (metaFramePendingForSpeechWindow) maybeSendLatestMetaFrame()
    }

    private fun maybeSendLatestMetaFrame() {
        val frame = latestMetaFrame ?: return
        val now = System.currentTimeMillis()
        val due = GeminiLiveVisionPolicy.shouldSendVideoFrame(
            capabilities = capabilities,
            userSpeaking = userSpeaking,
            nowMs = now,
            lastFrameSentMs = lastVideoFrameSentMs,
            encodingInProgress = encodingInProgress.get(),
            refreshIntervalMs = automaticRefreshIntervalMs,
        )
        if (!due || !automaticImageAllowed()) return
        val signature = frame.signature()
        if (!sceneChanged(signature)) {
            metaFramePendingForSpeechWindow = false
            return
        }
        if (!encodingInProgress.compareAndSet(false, true)) return
        metaFramePendingForSpeechWindow = false

        frameJob = scope.launch {
            val jpeg = withContext(Dispatchers.Default) { frame.toGeminiLiveJpeg() }
            if (active && userSpeaking && jpeg.isNotEmpty()) {
                if (client.sendVideoFrame(jpeg)) {
                    lastVideoFrameSentMs = System.currentTimeMillis()
                    lastSentSignature = signature
                }
            }
            encodingInProgress.set(false)
        }
    }

    private fun Bitmap.toGeminiLiveJpeg(): ByteArray {
        val longest = maxOf(width, height)
        val target = if (longest > MAX_FRAME_EDGE_PX) {
            val scale = MAX_FRAME_EDGE_PX.toFloat() / longest.toFloat()
            Bitmap.createScaledBitmap(
                this,
                (width * scale).toInt().coerceAtLeast(1),
                (height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else {
            this
        }
        return ByteArrayOutputStream().use { output ->
            target.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
            if (target !== this) target.recycle()
            output.toByteArray()
        }
    }

    private companion object {
        const val TUNEBUDS_MIC_BEFORE_VIDEO_MS = 12_000L
        const val END_PHOTO_DEBOUNCE_MS = 400L
        const val TAG = "GeminiLiveVision"
        const val MAX_FRAME_EDGE_PX = 768
        const val JPEG_QUALITY = 72
        /** A live frame older than this is stale (stream stalled); a still is taken instead. */
        const val STREAM_FRAME_MAX_AGE_MS = 3_000L
        /** A turn whose picture is late (the video just reopened) waits this long after the user's last word. */
        const val PICTURE_WAIT_AFTER_SPEECH_MS = 6_500L
        /** A stream that fails this soon after quiet video failed because of it. */
        const val QUIET_VIDEO_BLAME_MS = 30_000L
        const val STREAM_RESTART_DELAY_MS = 1_000L
        const val OPENING_FRAME_POLL_MS = 100L
        const val RESERVED_FOR_MANUAL = 2
        /** Longest a per-turn photo waits for the reply audio to finish. */
        const val REPLY_DRAIN_WAIT_MS = 1_500L
        const val MANUAL_IMAGE_DEDUPE_MS = 4_000L
        const val SIGNATURE_EDGE = LiveSceneSignature.EDGE
    }
}
