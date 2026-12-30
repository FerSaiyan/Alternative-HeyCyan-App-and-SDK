package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.plugins.walkingaid.CameraMotionEstimate
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidDirections
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidMotionEstimator
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.PixelImage
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.RideDetails
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.WalkingAidYolox
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.litert.LiteRtSession
import com.fersaiyan.cyanbridge.shared.live.video.IosGlassesLiveVideo
import com.fersaiyan.cyanbridge.shared.media.video.GlassesLiveVideoSource
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoState
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginSupport
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSession
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSessionSettings
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettings
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSpeech
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidVideoMode
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidVoice
import com.fersaiyan.cyanbridge.shared.prefs.PluginPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.compose.resources.StringResource
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AudioToolbox.AudioServicesPlaySystemSound
import platform.AudioToolbox.kSystemSoundID_Vibrate
import platform.CoreGraphics.CGBitmapContextCreate
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGContextDrawImage
import platform.CoreGraphics.CGContextRelease
import platform.CoreGraphics.CGImageAlphaInfo
import platform.CoreGraphics.CGImageGetHeight
import platform.CoreGraphics.CGImageGetWidth
import platform.CoreGraphics.CGRectMake
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIImage

/**
 * Walking Aid on the iPhone: the camera, the detector and the phone's own events around the shared [WalkingAidSession].
 * Pictures are the glasses' live video where they have one, else (or when it fails) one photo every few seconds.
 *
 * iOS stops the video, the GPU and an idle app when CyanBridge leaves the screen, so Walking Aid pauses then, says so,
 * and goes on when the app is back. The iPhone does not lock itself while it runs. Main thread.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosWalkingAidController(
    private val scope: CoroutineScope,
    private val selectedClass: () -> DeviceClass,
    private val liveVideo: () -> GlassesLiveVideoSource?,
    private val isLinked: () -> Boolean,
    /** Asks the glasses for a photo, which arrives through [onPhoto]; false when they do not take one. */
    private val requestPhoto: suspend () -> Boolean,
    /** A question, Gemini Live or a plugin notice is heard or spoken. */
    private val assistantBusy: () -> Boolean,
    private val isMeetingRecording: () -> Boolean,
    /** Says why it does not run, outside a session. */
    private val say: (StringResource) -> Unit,
    /** It stopped by itself. */
    private val onStopped: () -> Unit,
) {
    private val speaker = IosPluginSpeaker()
    private val voice = object : WalkingAidVoice {
        override suspend fun say(text: String, flush: Boolean): WalkingAidSpeech {
            if (flush) speaker.stop()
            return when (speaker.speak(text, rate = PluginPrefs.WalkingAid.speechRate.get())) {
                IosSpeechResult.SPOKEN -> WalkingAidSpeech.SPOKEN
                IosSpeechResult.CUT_OFF -> WalkingAidSpeech.CUT_OFF
                IosSpeechResult.REFUSED -> WalkingAidSpeech.REFUSED
            }
        }

        override fun stop() = speaker.stop()
    }
    private val session = WalkingAidSession(
        scope = scope,
        voice = voice,
        words = IosWalkingAidWords,
        settings = ::settings,
        assistantBusy = assistantBusy,
        vibrate = { if (PluginPrefs.WalkingAid.phoneVibration.get()) AudioServicesPlaySystemSound(kSystemSoundID_Vibrate) },
        log = { PlatformLogger.i(TAG, "Walking Aid $it") },
    )
    private var job: Job? = null
    private var reader: IosWalkingAidReader? = null
    private var photo: CompletableDeferred<ByteArray>? = null
    private var observers = emptyList<Any>()

    val isRunning: Boolean get() = session.isRunning

    /** The glasses' camera sends video to Walking Aid, so a question uses its newest picture. */
    val hasVideo: Boolean get() = isRunning && LiveVideoUser.WALKING_AID in videoUsers && IosGlassesLiveVideo.state.value is LiveVideoState.Playing
    private var videoUsers = emptySet<LiveVideoUser>()

    private fun settings(): WalkingAidSessionSettings {
        val prefs = PluginPrefs.WalkingAid
        val store = prefs.store()
        return WalkingAidSessionSettings(
            mode = WalkingAidSettings.mode(store),
            speak = prefs.ttsEnabled.get(),
            safetyNotice = prefs.safetyDisclaimerEnabled.get(),
            speechRate = prefs.speechRate.get(),
            fastNarration = prefs.fastNarration.get(),
            announcementPauseMs = prefs.announcementPauseMs.get(),
            focus = WalkingAidSettings.modelFocusDescription(store),
            clockDirections = prefs.clockDirections.get(),
            fovDegrees = WalkingAidDirections.horizontalFovDegrees(selectedClass()),
            photoIntervalMs = prefs.captureIntervalSeconds.get() * 1_000L,
        )
    }

    /** The camera source in use: the user's choice where these glasses have live video on iPhone, else photos. */
    fun videoMode(): WalkingAidVideoMode = if (liveVideo() == null) {
        WalkingAidVideoMode.PERIODIC_PHOTOS
    } else {
        WalkingAidSettings.videoMode(PluginPrefs.WalkingAid.store(), selectedClass(), sdk = Int.MAX_VALUE)
    }

    /** Starts, or says aloud why not. */
    fun start(): Boolean {
        if (isRunning) return true
        val problem = when {
            !NativePluginSupport.hasPluginCamera(selectedClass()) -> Res.string.walk_said_no_camera
            !IosWalkingAidModels.supported -> Res.string.walk_said_not_ready
            isMeetingRecording() -> Res.string.walk_said_meeting
            !isLinked() -> Res.string.walk_said_not_connected
            !IosWalkingAidModels.isDetectorInstalled -> Res.string.walk_said_downloading.also { download() }
            IosBackgroundExecution.isInBackground -> Res.string.walk_open_app
            else -> null
        }
        if (problem != null) {
            PlatformLogger.w(TAG, "Walking Aid does not start: ${problem.key}")
            UsageAnalytics.pluginFailed(NativePluginIds.WALKING_AID, problem.key.removePrefix("walk_said_"))
            say(problem)
            return false
        }
        val video = liveVideo().takeIf { videoMode() != WalkingAidVideoMode.PERIODIC_PHOTOS }
        PlatformLogger.i(TAG, "Walking Aid starts: ${selectedClass()} ${if (video != null) "live video" else "photos"} ${settings().mode}")
        DiagnosticEvents.info(DiagnosticSubsystem.UI, "walking aid started", mapOf("source" to if (video != null) "video" else "photos"))
        session.start(photos = video == null)
        if (PluginPrefs.WalkingAid.signReaderEnabled.get()) {
            val rides = IosWalkingAidRide.store
            reader = IosWalkingAidReader(scope, rides::current, session::news).also { it.photos = video == null }
            fun announce(ride: RideDetails) = session.news { IosWalkingAidRide.found(ride) }
            rides.listener = ::announce
            rides.current()?.let(::announce)
        }
        observePhone()
        job = scope.launch { run(video) }
        return true
    }

    fun stop() {
        if (!isRunning) return
        PlatformLogger.i(TAG, "Walking Aid stops")
        session.stop()
        job?.cancel()
        job = null
        photo = null
        reader?.close()
        reader = null
        IosWalkingAidRide.store.listener = null
        observers.forEach { NSNotificationCenter.defaultCenter.removeObserver(it) }
        observers = emptyList()
        stopVideo()
        UIApplication.sharedApplication.idleTimerDisabled = IosGlassesLiveVideo.state.value.holdsGlasses
    }

    /** Downloads the detector and says when it can be started, or that the download failed. */
    fun download() {
        if (IosWalkingAidModels.isDownloading) return
        scope.launch {
            val installed = runCatching { IosWalkingAidModels.install() }.isSuccess
            say(if (installed) Res.string.walk_downloaded else Res.string.walk_download_failed)
        }
    }

    /** A photo from the glasses while Walking Aid runs. */
    fun onPhoto(jpeg: ByteArray) {
        photo?.complete(jpeg)
    }

    // ── Camera ──

    private suspend fun run(video: GlassesLiveVideoSource?) {
        val detector = Detector()
        try {
            detector.open()
            if (reader != null && !IosWalkingAidModels.isReaderInstalled) {
                // With video the iPhone may lose the internet for a while; photos leave it alone.
                val files = scope.launch { IosWalkingAidModels.installReader() }
                if (video != null) withTimeoutOrNull(READER_FILES_WAIT_MS) { files.join() }
            }
            if (video != null) {
                runVideo(video, detector)
                PlatformLogger.w(TAG, "Live video does not work; Walking Aid goes on with photos")
                DiagnosticEvents.warn(DiagnosticSubsystem.UI, "walking aid fell back to photos", mapOf("state" to IosGlassesLiveVideo.state.value.toString()))
                val refusal = (IosGlassesLiveVideo.state.value as? LiveVideoState.Failed)?.refusal
                stopVideo()
                reader?.photos = true
                session.photosInstead(refusal)
            }
            runPhotos(detector)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            PlatformLogger.e(TAG, "Walking Aid failed: ${error.message}")
            DiagnosticEvents.warn(DiagnosticSubsystem.UI, "walking aid failed", mapOf("reason" to error.message.orEmpty()))
            // Not from this job, which stop() cancels.
            scope.launch {
                stop()
                say(Res.string.walk_said_failed)
                onStopped()
            }
        } finally {
            withContext(NonCancellable) { detector.close() }
        }
    }

    /**
     * Live video until it cannot be had (Android WalkingAidService.captureVideo): one that broke off is opened again, up
     * to [MAX_VIDEO_FAILURES] times in a row; one that never gave a picture is not.
     */
    private suspend fun runVideo(source: GlassesLiveVideoSource, detector: Detector) {
        var failures = 0
        while (true) {
            awaitOnScreen()
            while (!isLinked()) delay(1_000)
            val startedAt = platformElapsedRealtimeMillis()
            videoUsers = setOf(LiveVideoUser.WALKING_AID)
            IosGlassesLiveVideo.start(LiveVideoUser.WALKING_AID, source)
            val pictures = analyseVideo(detector)
            PlatformLogger.w(TAG, "Live video ended after $pictures pictures: ${IosGlassesLiveVideo.state.value}")
            // Leaving the screen ends the video without a fault of its own.
            if (IosBackgroundExecution.isInBackground) continue
            if (pictures == 0) return
            if (platformElapsedRealtimeMillis() - startedAt >= VIDEO_WORKED_MS) failures = 0
            if (++failures >= MAX_VIDEO_FAILURES) return
            delay(VIDEO_RETRY_MS)
        }
    }

    /** Analyses the newest picture again and again, until the video session is over; returns how many there were. */
    private suspend fun analyseVideo(detector: Detector): Int {
        var pictures = 0
        var lastPictureAt = platformElapsedRealtimeMillis()
        while (true) {
            when (val state = IosGlassesLiveVideo.state.value) {
                is LiveVideoState.Failed, LiveVideoState.Idle -> return pictures
                is LiveVideoState.Playing -> {
                    val now = platformElapsedRealtimeMillis()
                    val edge = if (reader?.wantsDetail == true) SIGN_EDGE else DETECTOR_EDGE
                    // Only a picture newer than the last one: a frozen video must not look like a working one.
                    val frame = withContext(Dispatchers.Default) { IosGlassesLiveVideo.player.newestPixels(now - lastPictureAt - 1, edge) }
                    if (frame == null || frame.receivedAtMs <= lastPictureAt) {
                        delay(FRAME_POLL_MS)
                        continue
                    }
                    lastPictureAt = frame.receivedAtMs
                    if (pictures++ == 0) PlatformLogger.i(TAG, "First video picture ${frame.width}x${frame.height} ($state)")
                    analyse(detector, PixelImage(frame.argb, frame.width, frame.height), frame.receivedAtMs)
                    delay((MIN_FRAME_MS - (platformElapsedRealtimeMillis() - now)).coerceAtLeast(1L))
                }
                else -> delay(STATE_POLL_MS)
            }
        }
    }

    /** One photo after the other, start to start (Android WalkingAidService): a request during another is dropped. */
    private suspend fun runPhotos(detector: Detector) {
        while (true) {
            awaitOnScreen()
            if (!isLinked()) {
                delay(1_000)
                continue
            }
            // A question owns the camera and the glasses' AI voice mode.
            if (assistantBusy()) {
                while (assistantBusy()) delay(STATE_POLL_MS)
                delay(AFTER_QUESTION_MS)
            }
            val startedAt = platformElapsedRealtimeMillis()
            val arrival = CompletableDeferred<ByteArray>().also { photo = it }
            if (requestPhoto()) {
                val acceptedAt = platformElapsedRealtimeMillis()
                val jpeg = withTimeoutOrNull(PHOTO_TIMEOUT_MS) { arrival.await() }
                if (jpeg == null) {
                    PlatformLogger.w(TAG, "No photo within $PHOTO_TIMEOUT_MS ms; asking again")
                } else {
                    val image = withContext(Dispatchers.Default) { decode(jpeg) }
                    if (image == null) PlatformLogger.w(TAG, "The photo (${jpeg.size} bytes) did not decode") else analyse(detector, image, acceptedAt)
                }
            } else {
                PlatformLogger.w(TAG, "The glasses did not take a photo")
            }
            photo = null
            val rest = settings().photoIntervalMs - (platformElapsedRealtimeMillis() - startedAt)
            delay(rest.coerceAtLeast(MIN_FRAME_MS))
        }
    }

    private suspend fun awaitOnScreen() {
        while (IosBackgroundExecution.isInBackground) delay(STATE_POLL_MS)
    }

    private suspend fun analyse(detector: Detector, image: PixelImage, capturedAtMs: Long) {
        val (objects, motion) = detector.detect(image, capturedAtMs) ?: return
        val tracked = session.onFrame(objects, motion, capturedAtMs)
        reader?.onFrame(image, tracked)
    }

    private fun stopVideo() {
        if (videoUsers.isEmpty()) return
        videoUsers = emptySet()
        IosGlassesLiveVideo.stop(LiveVideoUser.WALKING_AID)
    }

    /** The detector with its fallback: a GPU that starts failing is replaced by the CPU, a failing CPU ends the session. */
    private inner class Detector {
        private var model: LiteRtSession? = null
        private val motion = WalkingAidMotionEstimator()
        private var gpuAllowed = true
        private var failures = 0
        private var analysed = 0L

        suspend fun open() {
            // Metal refuses an app that is not on the screen, which would look like a broken GPU.
            awaitOnScreen()
            withContext(NonCancellable + Dispatchers.Default) { model = IosWalkingAidModels.openDetector(gpuAllowed) }
        }

        /** Null when the picture could not be analysed. */
        suspend fun detect(image: PixelImage, capturedAtMs: Long): Pair<List<DetectedObject>, CameraMotionEstimate>? {
            val session = model ?: error("the detector is not open")
            val startedAt = platformElapsedRealtimeMillis()
            val result = withContext(NonCancellable + Dispatchers.Default) {
                runCatching {
                    val (input, box) = WalkingAidYolox.input(image.argb, image.width, image.height)
                    val objects = WalkingAidYolox.objects(session.run(input), box)
                    val small = image.resized(WalkingAidMotionEstimator.SAMPLE_WIDTH, WalkingAidMotionEstimator.SAMPLE_HEIGHT)
                    objects to motion.motionForFrame(small, capturedAtMs)
                }
            }
            result.onSuccess { (objects, _) ->
                failures = 0
                if (analysed++ % LOG_EVERY == 0L) {
                    PlatformLogger.i(TAG, "Walking Aid picture #$analysed ${image.width}x${image.height}: ${objects.size} object(s) in ${platformElapsedRealtimeMillis() - startedAt} ms on ${session.accelerator}")
                }
                return objects to result.getOrThrow().second
            }
            PlatformLogger.w(TAG, "Detector failed (${++failures}): ${result.exceptionOrNull()?.message}")
            if (IosBackgroundExecution.isInBackground || failures < MAX_DETECTOR_FAILURES) return null
            check(gpuAllowed) { "the detector does not work: ${result.exceptionOrNull()?.message}" }
            gpuAllowed = false
            failures = 0
            close()
            open()
            return null
        }

        fun close() {
            model?.close()
            model = null
        }
    }

    // ── Phone ──

    private fun observePhone() {
        val center = NSNotificationCenter.defaultCenter
        fun observe(name: String?, block: () -> Unit) =
            center.addObserverForName(name, `object` = null, queue = NSOperationQueue.mainQueue) { _ -> block() }
        observers = listOf(
            observe(UIApplicationDidEnterBackgroundNotification) {
                val task = IosBackgroundExecution.begin("Walking Aid pause")
                scope.launch {
                    session.pause()
                    IosBackgroundExecution.end(task, "said that Walking Aid is paused")
                }
            },
            observe(UIApplicationWillEnterForegroundNotification) { session.resume() },
            // A phone call or Siri: warnings could not be heard.
            observe(AVAudioSessionInterruptionNotification) { session.unheard() },
        )
        scope.launch {
            // The iPhone must not lock itself: iOS would stop the camera. The video's own end switches this off again.
            while (isRunning) {
                if (!UIApplication.sharedApplication.idleTimerDisabled) UIApplication.sharedApplication.idleTimerDisabled = true
                delay(1_000)
            }
        }
    }

    /** A JPEG as pixels (UIImage → CGImage drawn into an RGBA bitmap). */
    private fun decode(jpeg: ByteArray): PixelImage? = autoreleasepool {
        // The constructor throws for a photo that arrived damaged.
        val image = UIImage.imageWithData(jpeg.toNSData())?.CGImage ?: return@autoreleasepool null
        val width = CGImageGetWidth(image).toInt()
        val height = CGImageGetHeight(image).toInt()
        if (width <= 0 || height <= 0) return@autoreleasepool null
        val rgba = ByteArray(width * height * 4)
        val space = CGColorSpaceCreateDeviceRGB()
        try {
            rgba.usePinned { pinned ->
                val context = CGBitmapContextCreate(
                    pinned.addressOf(0), width.toULong(), height.toULong(), 8u, (width * 4).toULong(), space,
                    CGImageAlphaInfo.kCGImageAlphaNoneSkipLast.value,
                ) ?: return@autoreleasepool null
                CGContextDrawImage(context, CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), image)
                CGContextRelease(context)
            }
        } finally {
            CGColorSpaceRelease(space)
        }
        PixelImage(
            IntArray(width * height) { i ->
                val o = i * 4
                (0xFF shl 24) or ((rgba[o].toInt() and 0xFF) shl 16) or ((rgba[o + 1].toInt() and 0xFF) shl 8) or (rgba[o + 2].toInt() and 0xFF)
            },
            width, height,
        )
    }

    private companion object {
        const val TAG = "IosWalkingAid"
        const val VIDEO_WORKED_MS = 60_000L
        const val VIDEO_RETRY_MS = 2_000L
        const val MAX_VIDEO_FAILURES = 3
        const val MAX_DETECTOR_FAILURES = 3
        /** At most ten pictures a second: more only drains the batteries. */
        const val MIN_FRAME_MS = 100L
        const val FRAME_POLL_MS = 15L
        const val STATE_POLL_MS = 100L
        /** Long side of a picture for the detector (416 px input), and while a bus sign is to be read. */
        const val DETECTOR_EDGE = 640
        const val SIGN_EDGE = 1280
        /** A photo normally arrives 4-6 s after the request (shutter, then the Bluetooth transfer). */
        const val PHOTO_TIMEOUT_MS = 15_000L
        /** After a question: the glasses leave their AI voice mode before they take a photo again. */
        const val AFTER_QUESTION_MS = 700L
        const val READER_FILES_WAIT_MS = 20_000L
        const val LOG_EVERY = 100L
    }
}
