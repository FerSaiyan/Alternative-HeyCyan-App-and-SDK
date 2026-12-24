package com.fersaiyan.cyanbridge.shared.live.video

import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.PixelImage
import com.fersaiyan.cyanbridge.shared.live.LiveSceneSignature
import kotlinx.coroutines.withContext
import androidx.compose.runtime.Composable
import com.fersaiyan.cyanbridge.bridge.core.LivePreviewTransport
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_video_picture
import com.fersaiyan.cyanbridge.shared.glasses.InlineLiveVideo
import com.fersaiyan.cyanbridge.shared.glasses.LivePreviewUiState
import com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoController
import com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoSource
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoEndpoint
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoNetwork
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoPresentation
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoSink
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoState
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser
import com.fersaiyan.cyanbridge.shared.platform.IosBackgroundExecution
import com.fersaiyan.cyanbridge.shared.platform.IosGlassesDevice
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.stringResource
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification

/**
 * Live video of the selected glasses on the iPhone: the one [GlassesLiveVideoController] with its decoder, the
 * dashboard's preview, and the newest frame for Gemini Live ([newestJpeg]) and Walking Aid
 * ([IosLiveVideoPlayer.newestPixels], [IosLiveVideoPlayer.useNewestFrame]). Main thread, except the frames.
 */
internal object IosGlassesLiveVideo {
    private const val TAG = "GlassesLiveVideo"
    /** A Bluetooth gap this short does not end the video; its family may end it earlier. */
    private const val LINK_GAP_MS = 12_000L
    private const val STOP_WAIT_MS = 8_000L
    private const val FRESH_FRAME_LIMIT_MS = 3_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    val player = IosLiveVideoPlayer()

    /** The network of the running session decides which interface its connection uses. */
    private val network = MutableStateFlow<LiveVideoNetwork?>(null)
    private val mobileData = MutableStateFlow(true)

    private val sink = object : LiveVideoSink by player {
        override fun onOpened(endpoint: LiveVideoEndpoint) {
            player.onOpened(endpoint)
            network.value = endpoint.network
        }

        override fun onClosed() {
            player.onClosed()
            network.value = null
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val controller = GlassesLiveVideoController(
        scope = scope,
        glassesDispatcher = Dispatchers.Main,
        worker = Dispatchers.Default.limitedParallelism(1),
        openSocket = { IosRtspSocket(wifiOnly = network.value != LiveVideoNetwork.SHARED_NETWORK) },
        sink = sink,
    )
    val state: StateFlow<LiveVideoState> = controller.state

    private val _preview = MutableStateFlow(LivePreviewUiState())

    /** The dashboard section of glasses that have live video. */
    val preview: StateFlow<LivePreviewUiState> = _preview.asStateFlow()

    private var installed = false
    private var selected: IosGlassesDevice? = null
    private var source: GlassesLiveVideoSource? = null
    private var linkLost: Job? = null

    /** The selected glasses can show live video. */
    val available: Boolean get() = selected?.liveVideo != null

    /** The dashboard's Start and Stop of a device with [GlassesLiveVideoSource]. */
    fun previewTransport(glasses: GlassesLiveVideoSource): LivePreviewTransport = object : LivePreviewTransport {
        override fun startPreview() = start(LiveVideoUser.PREVIEW, glasses)
        override fun stopPreview() = stop(LiveVideoUser.PREVIEW)
    }

    fun start(user: LiveVideoUser, glasses: GlassesLiveVideoSource) {
        PlatformLogger.i(TAG, "Live video start for $user (${IosBackgroundExecution.describe()})")
        source = glasses
        controller.start(user, glasses)
        scope.launch { mobileData.value = IosMobileData.isAvailable() }
    }

    fun stop(user: LiveVideoUser) {
        PlatformLogger.i(TAG, "Live video stop for $user")
        controller.stop(user)
    }

    /** Closes only the stream while Gemini speaks ([GlassesLiveVideoController.setQuiet]). */
    fun setQuiet(on: Boolean) = controller.setQuiet(on)

    /** Frames from before the last quiet time do not show what the glasses see now. */
    private fun freshAge(maxAgeMs: Long): Long =
        if (controller.closedForVoice.value) 0L
        else controller.quietEndedAtMs?.let { (platformElapsedRealtimeMillis() - it).coerceIn(0L, maxAgeMs) } ?: maxAgeMs

    /** After a quiet time: waits for the first new frame, for a moment at most. */
    suspend fun awaitFreshFrame() {
        if (!controller.closedForVoice.value && controller.quietEndedAtMs == null) return
        withTimeoutOrNull(FRESH_FRAME_LIMIT_MS) {
            // The user's first word asks for the picture and for the stream at the same time.
            controller.closedForVoice.first { !it }
            while (!player.hasFrame(freshAge(FRESH_FRAME_LIMIT_MS))) delay(50)
            true
        } ?: PlatformLogger.w(TAG, "No new frame within $FRESH_FRAME_LIMIT_MS ms after a quiet time")
    }

    /** Pictures run, or cannot (false). */
    suspend fun awaitPlaying(timeoutMs: Long): Boolean = controller.awaitPlaying(timeoutMs)

    val onGlassesHotspot: Boolean get() = network.value == LiveVideoNetwork.GLASSES_HOTSPOT

    /** Before the glasses are disconnected on purpose: live mode can only be ended while they still listen. */
    suspend fun stopBeforeDisconnect() {
        if (!state.value.holdsGlasses) return
        controller.stopAll("the user disconnects the glasses")
        withTimeoutOrNull(STOP_WAIT_MS) { state.first { !it.holdsGlasses } }
    }

    /** The newest frame in 8x8 grey ([LiveSceneSignature]), or null without one younger than [maxAgeMs]. */
    suspend fun sceneSignature(maxAgeMs: Long): IntArray? = withContext(Dispatchers.Default) {
        player.newestPixels(freshAge(maxAgeMs), maxEdge = 64)?.let { frame ->
            LiveSceneSignature.of(PixelImage(frame.argb, frame.width, frame.height).resized(LiveSceneSignature.EDGE, LiveSceneSignature.EDGE))
        }
    }

    /** The newest upright frame as JPEG, or null without one younger than [maxAgeMs]. Any thread. */
    fun newestJpeg(maxAgeMs: Long): ByteArray? = player.newestJpeg(freshAge(maxAgeMs))

    /**
     * The selected glasses or their link changed. Video of other glasses ends at once, and of lost ones after a short
     * gap; a later reconnect does not start it again.
     */
    fun onGlassesChanged(device: IosGlassesDevice) {
        selected = device
        if (source != null && source !== device.liveVideo) {
            source = null
            controller.stopAll("other glasses were selected")
        }
        if (device.isLinked) {
            linkLost?.cancel()
            linkLost = null
        } else if (source != null && linkLost?.isActive != true) {
            linkLost = scope.launch {
                delay(LINK_GAP_MS)
                source = null
                controller.stopAll("the glasses are disconnected")
            }
        }
    }

    /** Once, at app start. [showPreview] puts the section on the dashboard. */
    fun install(showPreview: (LivePreviewUiState) -> Unit) {
        if (installed) return
        installed = true
        scope.launch {
            combine(controller.state, controller.users, mobileData, network) { state, users, hasMobileData, network ->
                val offline = !hasMobileData && network == LiveVideoNetwork.GLASSES_HOTSPOT
                LiveVideoPresentation.uiState(state, users, offline, (state as? LiveVideoState.Playing)?.let(::Picture))
            }.collect { ui ->
                _preview.value = ui
                if (available) showPreview(ui)
            }
        }
        scope.launch {
            // The phone must not lock itself while someone watches or Gemini looks: iOS stops the video then.
            controller.state.map { it.holdsGlasses }.distinctUntilChanged().collect { running ->
                UIApplication.sharedApplication.idleTimerDisabled = running
            }
        }
        val center = NSNotificationCenter.defaultCenter
        center.addObserverForName(UIApplicationDidEnterBackgroundNotification, null, NSOperationQueue.mainQueue) { _ ->
            if (state.value.holdsGlasses) {
                val task = IosBackgroundExecution.begin("Live video off")
                scope.launch {
                    controller.pause()
                    IosBackgroundExecution.end(task, "live mode ended")
                }
            } else {
                scope.launch { controller.pause() }
            }
        }
        center.addObserverForName(UIApplicationWillEnterForegroundNotification, null, NSOperationQueue.mainQueue) { _ ->
            // Behind a pause that iOS froze before it ran.
            scope.launch { controller.resume() }
        }
    }

    private data class Picture(val playing: LiveVideoState.Playing) : InlineLiveVideo {
        @Composable
        override fun Content() = IosLiveVideo(
            player = player,
            rotationDegrees = playing.profile.rotationDegrees,
            aspectRatio = LiveVideoPresentation.aspectRatio(playing),
            description = stringResource(Res.string.i18n_ios_live_video_picture),
        )
    }
}
