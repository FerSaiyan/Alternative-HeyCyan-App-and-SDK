package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.plugins.PluginSpeech
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.plugins.PluginSessions
import com.fersaiyan.cyanbridge.ui.findFragmentActivity
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.core.app.ServiceCompat
import androidx.fragment.app.FragmentActivity
import com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences
import com.fersaiyan.cyanbridge.audio.TtsSpeaker
import com.fersaiyan.cyanbridge.audio.TtsUtteranceOutcome
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager
import com.fersaiyan.cyanbridge.media.autocapture.AutoAudioCapturePrefs
import com.fersaiyan.cyanbridge.media.autocapture.AutoAudioCaptureService
import com.fersaiyan.cyanbridge.audio.MeetingCapturePrefs
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DepthAccelerator
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DepthResult
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.WalkingAidGroundConfirmer
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectionResult
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.LiteRtVisionBackend
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.VisionBackend
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.VisionFrame
import com.fersaiyan.cyanbridge.ui.ensureNotificationPermission
import com.fersaiyan.cyanbridge.ui.hasNotificationPermission
import com.oudmon.ble.base.bluetooth.BleOperateManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

import com.fersaiyan.cyanbridge.devices.DeviceCapabilityHelper
import com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.AcceleratorType
import com.fersaiyan.cyanbridge.bridge.notifications.NotificationForwarderService
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.OcrModelStore
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.OcrText
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.RideDetails
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.RideNotificationPlate
import com.fersaiyan.cyanbridge.plugins.walkingaid.ocr.WalkingAidReader

class WalkingAidService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var captureLoopJob: Job? = null
    private var visionWorkerJob: Job? = null
    private var enrichmentJob: Job? = null
    private var cleanupJob: Job? = null

    /** Started again while the last session still ended (the glasses' camera can take seconds). */
    private var startAfterCleanup = false
    private var exploreNarrationJob: Job? = null
    private var readerJob: Job? = null
    private var cameraWatchJob: Job? = null
    /** When the newest picture arrived (elapsed realtime), 0 before the first. */
    @Volatile private var lastFrameAtMs = 0L
    @Volatile private var usingPhotos = false
    private var reader: WalkingAidReader? = null
    private val exploreEngine = WalkingAidExploreEngine()
    private var activeMode = WalkingAidMode.WALKING
    private val utteranceSequence = AtomicLong(0L)

    private var visionBackend: VisionBackend? = null
    private val imageCapture by lazy { WalkingAidImageCapture(this) }
    private val motionEstimator by lazy { WalkingAidCameraMotionEstimator(this) }
    private val hazardTracker = WalkingAidHazardTracker()

    /** A frame YOLO finished, handed to the depth worker (it owns [frame]'s bitmap copy). */
    private class DepthRequest(val frame: VisionFrame, val objects: List<DetectedObject>, val liveVideo: Boolean)
    private var depthWorkerJob: Job? = null
    private var depthRequests = Channel<DepthRequest>(Channel.CONFLATED) { it.frame.bitmap.recycle() }
    private val depthBusy = AtomicBoolean(false)
    @Volatile private var depthAccelerator: DepthAccelerator? = null
    @Volatile private var lastDepthStartAtMs = 0L
    @Volatile private var depthIntervalMs = WalkingAidDepthSchedule.MIN_INTERVAL_MS
    private val groundConfirmer = WalkingAidGroundConfirmer()
    private val latestFrameSequence = AtomicLong(0L)
    private val lastCaptureStartAtMs = AtomicLong(0L)
    private val lastMeasuredCaptureMs = AtomicLong(0L)
    private val lastMeasuredAnalysisMs = AtomicLong(0L)

    // "Latest frame wins" decoupled communication channel
    private val frameQueue = WalkingAidFrameQueue()
    private val frameChannel get() = frameQueue.frames

    private var tts: TtsSpeaker? = null
    private var runtimeInitialized = false
    @Volatile private var lastHistorySavedAtMs = 0L
    @Volatile private var lastNotificationAtMs = 0L
    @Volatile private var lastAssistantBusyAtMs = 0L
    /** When the last hazard warning was spoken (elapsed realtime): the scene description keeps quiet for a moment after. */
    @Volatile private var lastWarningAtMs = 0L
    private val pendingSpeech = java.util.concurrent.atomic.AtomicReference<HeldSpeech?>(null)
    private var pendingSpeechJob: Job? = null
    private var safetyDisclaimerSpoken = false
    private var wasAutoAudioEnabled = false

    override fun onCreate() {
        super.onCreate()
        WalkingAidNotificationHelper.ensureChannel(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopLoop(reason = "user")
            return START_NOT_STICKY
        }

        val shouldStart = action == ACTION_START ||
            (action == null && WalkingAidPreferences.isEnabled(this))
        if (!shouldStart) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // A service launched with startForegroundService() must promote itself before
        // any model, history, TTS, device, or readiness initialization can block.
        if (!startForegroundSafely("Walking Aid is starting...")) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (!DeviceCapabilityHelper.hasCamera(this)) {
            Log.w(TAG, "Stopping WalkingAidService: selected device profile has no camera")
            sayAfterStop(R.string.walking_aid_said_no_camera)
            return rejectStart(startId)
        }
        val readiness = WalkingAidReadinessChecker.checkReadiness(this)
        if (!readiness.isReady) {
            Log.w(TAG, "Stopping WalkingAidService: model readiness check failed: ${readiness.missingDetails}")
            // Started (voice, glasses shortcut) before the object detector was downloaded: fetch it now.
            val downloading = WalkingAidDetectorDownload.startIfMissing(this)
            sayAfterStop(if (downloading) R.string.walking_aid_said_downloading else R.string.walking_aid_said_not_ready)
            return rejectStart(startId)
        }
        initializeRuntimeIfNeeded()
        startLoop()
        return START_STICKY
    }

    /**
     * Android 15+ limits dataSync foreground services to 6 h per 24 h. When the limit is
     * reached the service must stop within seconds, or the app crashes with
     * ForegroundServiceDidNotStopInTimeException (Play vitals, 2.3.0).
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "Foreground-service time limit reached (type=$fgsType); stopping")
        if (RUNNING.get()) sayAfterStop(R.string.walking_aid_said_failed)
        stopLoop(reason = "fgs_time_limit")
        // stopLoop() finishes its cleanup asynchronously; the deadline is only a few seconds.
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        stopLoop(reason = "destroy")
        tts?.shutdown()
        tts = null
        super.onDestroy()
    }

    private fun initTts() {
        tts = TtsSpeaker(this, TAG)
    }

    private fun initializeRuntimeIfNeeded() {
        if (runtimeInitialized) return
        WalkingAidImageStore.load(this)
        WalkingAidWarningEngine.reset()
        initTts()
        runtimeInitialized = true
    }

    private fun rejectStart(startId: Int): Int {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun canPostNotifications(): Boolean {
        return hasNotificationPermission(this)
    }

    private fun startForegroundSafely(content: String): Boolean {
        return runCatching {
            val notif = WalkingAidNotificationHelper.buildNotification(
                this, content, WalkingAidPreferences.getCaptureIntervalSeconds(this)
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    WalkingAidNotificationHelper.NOTIFICATION_ID,
                    notif,
                    if (WalkingAidPreferences.getVideoMode(this) == WalkingAidVideoMode.PERIODIC_PHOTOS)
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                    else ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
                )
            } else {
                startForeground(WalkingAidNotificationHelper.NOTIFICATION_ID, notif)
            }
        }.onFailure {
            Log.e(TAG, "startForeground failed: ${it.message}")
        }.isSuccess
    }

    private fun startLoop() {
        if (cleanupJob?.isActive == true) {
            Log.i(TAG, "Walking Aid is still shutting down; starting after that")
            startAfterCleanup = true
            return
        }
        if (RUNNING.getAndSet(true)) {
            Log.i(TAG, "Already running")
            return
        }
        PluginSessions.begin(this, NativePluginIds.WALKING_AID, R.string.plugin_voice_name_walk) { WalkingAidService.stop(it) }
        val isMetaRayban = isMetaRaybanSelected()
        val videoMode = WalkingAidPreferences.getVideoMode(this)
        activeMode = WalkingAidPreferences.getMode(this)
        _lastFailure.value = null
        WalkingAidNotificationHelper.updateNotification(
            this,
            "Walking Aid active — starting LiteRT Vision Engine...",
            WalkingAidPreferences.getCaptureIntervalSeconds(this),
        )

        if (!isMetaRayban && !WalkingAidTestHooks.videoActive && !areGlassesConnected()) {
            Log.w(TAG, "Glasses not connected")
            reportFailure(getString(R.string.walking_aid_not_connected), R.string.walking_aid_said_not_connected)
            RUNNING.set(false)
            PluginSessions.end(NativePluginIds.WALKING_AID)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        if (isMetaRayban) {
            val metaManager = MetaRaybanManager.getInstance(this)
            if (!metaManager.isInitialized.value) metaManager.initialize()
        }

        if (MeetingCapturePrefs.getState(this).isRecording) {
            Log.w(TAG, "Meeting capture is active")
            showToast(this, getString(R.string.walking_aid_meeting_active))
            sayAfterStop(R.string.walking_aid_said_meeting)
            RUNNING.set(false)
            PluginSessions.end(NativePluginIds.WALKING_AID)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }

        wasAutoAudioEnabled = AutoAudioCapturePrefs.isEnabled(this)
        if (wasAutoAudioEnabled) {
            AutoAudioCapturePrefs.setEnabled(this, false)
            val pauseIntent = Intent(this, AutoAudioCaptureService::class.java)
                .setAction(AutoAudioCaptureService.ACTION_STOP)
            startService(pauseIntent)
        }

        safetyDisclaimerSpoken = false
        hazardTracker.reset()
        exploreEngine.reset()
        exploreEngine.repeatAfterMs = WalkingAidExploreEngine.WALKING_REPEAT_MS.takeIf { activeMode == WalkingAidMode.WALKING }
        lastWarningAtMs = 0L
        latestFrameSequence.set(0L)
        lastCaptureStartAtMs.set(0L)
        lastMeasuredCaptureMs.set(0L)
        lastMeasuredAnalysisMs.set(0L)
        if (!motionEstimator.start()) {
            Log.w(TAG, "Rotation-vector sensor unavailable; temporal tracking will run without camera-motion compensation")
        }
        // The scene description starts after the safety notice.
        val safetyNotice = CompletableDeferred<Boolean>()
        val notice = localizedString(R.string.walking_aid_safety_notice).takeIf {
            activeMode == WalkingAidMode.WALKING && WalkingAidPreferences.isSafetyDisclaimerEnabled(this)
        }
        safetyDisclaimerSpoken = notice != null
        // The glasses' video needs about ten seconds to its first picture: say so instead of leaving silence.
        val connecting = localizedString(R.string.walking_aid_said_connecting).takeIf { videoMode != WalkingAidVideoMode.PERIODIC_PHOTOS }
        scope.launch(Dispatchers.Main) {
            // The speech engine was created just now; speaking before it is ready drops the notice.
            tts?.awaitReady(5_000L)
            connecting?.let { speakTts(it, kind = "system") }
            if (notice == null) safetyNotice.complete(true)
            else if (speakTts(notice, safetyNotice, kind = "system") == null) safetyNotice.complete(false)
        }
        lastHistorySavedAtMs = 0L
        lastNotificationAtMs = 0L
        latestQuestionFrame = null

        // Initialize LiteRT Vision Backend (NPU -> GPU -> CPU hierarchy)
        // Depth only feeds the step/curb warning: with it off, no depth model is created, loaded or run.
        visionBackend = LiteRtVisionBackend(
            this,
            loadDepth = activeMode == WalkingAidMode.WALKING && WalkingAidPreferences.isDepthEnabled(this),
            detectorBackend = WalkingAidPreferences.getDetectorProcessor(this),
        )
        // Detectors installed before their NPU builds existed get them now (used from the next start).
        scope.launch(Dispatchers.IO) { WalkingAidModelInstaller.ensureNpuCompanions(this@WalkingAidService) }
        val accelInfo = visionBackend?.acceleratorInfo()
        Log.i(TAG, "Vision engine active: ${accelInfo?.details}")
        WalkingAidFieldLog.start("mode=$activeMode video=$videoMode pause=${WalkingAidPreferences.getAnnouncementPauseMs(this)} ms")
        startDepthWorker(videoMode != WalkingAidVideoMode.PERIODIC_PHOTOS)
        val detectorOnNpu = accelInfo?.type == AcceleratorType.NPU_ON_DEVICE

        // Bus signs and the wearer's ride, without asking anything (owner, 2026-12-22: the opening question confused
        // people): a ride app notification with a plate makes the reader look for that car; otherwise it reads the
        // sign of every bus that comes into view.
        if (WalkingAidPreferences.isSignReaderEnabled(this)) {
            reader = WalkingAidReader(this, scope, photos = videoMode == WalkingAidVideoMode.PERIODIC_PHOTOS) {
                speakWhenAssistantIdle(it, kind = "reader")
            }
            readerJob = scope.launch(Dispatchers.IO) { watchRidesAndReader(safetyNotice) }
        }

        // The scene is described in both modes: Explore at its own pace, Walking next to the hazard warnings.
        exploreNarrationJob = scope.launch {
            withTimeoutOrNull(15_000L) { safetyNotice.await() }
            WalkingAidTestHooks.emit("narration", "mode=$activeMode")
            while (isActive) {
                if (!WalkingAidPreferences.isTtsEnabled(this@WalkingAidService) || assistantBusy() ||
                    warningJustSpoken()) {
                    delay(100)
                    continue
                }
                val fast = WalkingAidPreferences.isFastNarration(this@WalkingAidService)
                val groups = WalkingAidPacing.groupsPerUtterance(fast, WalkingAidPreferences.getSpeechRate(this@WalkingAidService))
                val announcements = exploreEngine.nextAnnouncements(max = groups)
                if (announcements.isEmpty()) {
                    delay(100)
                    continue
                }
                // A group is heard once its words were spoken (all of them when the sentence completes).
                val heard = speakExplore(announcements)
                heard.forEach(exploreEngine::complete)
                val spoken = heard.size == announcements.size
                delay(
                    if (spoken) {
                        WalkingAidPacing.pauseAfterSpeechMs(WalkingAidPreferences.getAnnouncementPauseMs(this@WalkingAidService), fast)
                    } else {
                        WalkingAidPacing.retryDelayMs(fast)
                    },
                )
            }
        }

        // 1. Launch dedicated Vision Worker (decoupled from camera acquisition rate)
        visionWorkerJob = scope.launch {
            var previousFrame: VisionFrame? = null
            var frameEnrichment: Job? = null
            try {
            for (incomingFrame in frameChannel) {
                if (!isActive) break
                val backend = visionBackend
                if (backend == null) {
                    incomingFrame.bitmap.recycle()
                    continue
                }
                frameEnrichment?.cancel()
                previousFrame?.bitmap?.recycle()
                var frame = incomingFrame
                previousFrame = frame
                val frameSequence = latestFrameSequence.incrementAndGet()

                val depthSource = WalkingAidPreferences.getDepthSource(this@WalkingAidService)
                val focusDescription = WalkingAidPreferences.getModelFocusDescription(this@WalkingAidService)

                // While Gemma answers on the GPU, YOLO there would slow both down: skip frames until it is done.
                // NPU detectors interleave with Gemma's steps and keep running.
                if (!detectorOnNpu && LocalChatSessionManager.isGenerating()) continue

                // Local detections feed either the alert rules or the paced Explore scene memory.
                val rawDetection = backend.detect(frame)
                val cameraMotion = motionEstimator.motionForFrame(frame.bitmap, frame.estimatedExposureAtMs)
                val tracking = if (rawDetection.isError) {
                    HazardTrackingResult(emptyList(), emptyList())
                } else {
                    hazardTracker.update(rawDetection.objects, frame.estimatedExposureAtMs, cameraMotion)
                }
                val detectionResult = rawDetection.copy(
                    objects = tracking.objects,
                    clearedTrackIds = tracking.clearedTrackIds,
                )
                val warningDecision = if (activeMode == WalkingAidMode.WALKING) WalkingAidWarningEngine.evaluate(
                    detection = detectionResult,
                    depth = null,
                    focusDescription = focusDescription,
                    frameTimestampMs = frame.timestampMs,
                    // The scene description names what is ahead; warnings keep to what comes at the wearer.
                    sceneDescribed = WalkingAidPreferences.isTtsEnabled(this@WalkingAidService),
                ) else null
                // Scene memory for the narration (Explore, and Walking's scene description; cheap when unused).
                exploreEngine.update(detectionResult, frame.timestampMs, cameraMotion = cameraMotion)
                WalkingAidFieldLog.analysed(frame, rawDetection, detectionResult)
                if (WalkingAidTestHooks.events != null) {
                    // raw= is the detector's own output (box left,top,right,bottom) with the exposure time and camera
                    // motion the tracker got: enough to replay tracking, warnings and narration off the device.
                    WalkingAidTestHooks.emit(
                        "frame",
                        "t=${frame.timestampMs} exp=${frame.estimatedExposureAtMs} ms=${rawDetection.totalTimeMs} " +
                            "dx=${"%.3f".format(Locale.ROOT, cameraMotion.deltaXNormalized)} " +
                            "dy=${"%.3f".format(Locale.ROOT, cameraMotion.deltaYNormalized)} " +
                            "mc=${"%.2f".format(Locale.ROOT, cameraMotion.confidence)} raw=" +
                            rawDetection.objects.joinToString(";") { o ->
                                val b = o.boundingBox
                                "${o.label}|${"%.2f".format(Locale.ROOT, o.confidence)}|${o.position}|" +
                                    listOf(b.left, b.top, b.right, b.bottom).joinToString(",") { "%.4f".format(Locale.ROOT, it) }
                            } + " objs=" +
                            detectionResult.objects.joinToString(",") { "${it.label}@${it.position}#${it.trackId}" },
                    )
                }
                if (!rawDetection.isError) reader?.onFrame(frame.bitmap, detectionResult.objects)
                if (warningDecision?.shouldWarn == true && isFrameCurrent(frameSequence, frame)) {
                    warn(warningDecision)
                }

                // Saving history is outside the immediate local-warning critical path. Video frames arrive several
                // times a second: keep one per second (plus every warning or error) in the history, which also limits
                // cloud enrichment to those frames and the prefs/JPEG writes to about one per second.
                val isVideoFrame = frame.sourcePath == null
                val keepInHistory = !isVideoFrame || detectionResult.isError || warningDecision?.shouldWarn == true ||
                    frame.timestampMs - lastHistorySavedAtMs >= VIDEO_HISTORY_INTERVAL_MS
                if (keepInHistory) {
                    lastHistorySavedAtMs = frame.timestampMs
                    if (isVideoFrame) frame = frame.copy(sourcePath = saveVideoFrame(frame))
                    frame.sourcePath?.let { latestQuestionFrame = it to frame.timestampMs }

                    // Store historical entry for GUI thumbnail playback and Q&A
                    val descText = if (detectionResult.isError) {
                        "System Error: ${detectionResult.errorMessage ?: "Vision backend error"}"
                    } else if (activeMode == WalkingAidMode.EXPLORE && detectionResult.objects.isNotEmpty()) {
                        detectionResult.objects.groupingBy { it.label to it.position }.eachCount()
                            .map { (key, count) ->
                                WalkingAidSceneFormatter.format(
                                    this@WalkingAidService,
                                    ExploreObjectGroup(key.first, key.second, count),
                                )
                            }.joinToString(" ")
                    } else if (detectionResult.objects.isNotEmpty()) {
                        "Detected: " + detectionResult.objects.joinToString(", ") { "${it.label} (${it.position})" }
                    } else {
                        "No supported hazards detected"
                    }

                    if (detectionResult.isError) {
                        val errDetail = detectionResult.errorMessage ?: "Vision model error"
                        Log.e(TAG, "WalkingAid detection error: $errDetail")
                        val intervalSec = WalkingAidPreferences.getCaptureIntervalSeconds(this@WalkingAidService)
                        WalkingAidNotificationHelper.updateNotification(
                            this@WalkingAidService,
                            "Vision Error: $errDetail",
                            intervalSec,
                        )
                    }

                    val record = SceneRecord(
                        timestampMs = frame.timestampMs,
                        imagePath = frame.sourcePath ?: "",
                        description = descText,
                        depthDescription = null,
                        stateDecision = if (detectionResult.isError || warningDecision?.shouldWarn == true) StateDecision.WARN else StateDecision.SKIP,
                    )
                    val maxHistory = WalkingAidPreferences.getImageHistoryMaxCount(this@WalkingAidService)
                    WalkingAidImageStore.addRecord(record, maxHistory)
                    WalkingAidImageStore.persist(this@WalkingAidService, maxHistory)
                }

                // Update real-time telemetry notification
                val accel = backend.acceleratorInfo()
                val analysisMs = detectionResult.totalTimeMs
                lastMeasuredAnalysisMs.set(analysisMs)
                val measuredCaptureMs = lastMeasuredCaptureMs.get()
                val captureToDecisionMs = measuredCaptureMs + analysisMs
                val measuredCadenceMs = lastCaptureStartAtMs.get().let { startMs ->
                    if (startMs > 0) System.currentTimeMillis() - startMs else measuredCaptureMs
                }
                val measuredFps = if (measuredCadenceMs > 0) 1000f / measuredCadenceMs else 0f
                val statusMsg = "LiteRT (${accel.type.name.take(3)}): ${detectionResult.objects.size} obj, " +
                    "${analysisMs}ms analyze, ${captureToDecisionMs}ms total, " +
                    String.format("%.2f fps cadence", measuredFps)
                // Android drops notification updates faster than a few per second; once a second is plenty.
                if (System.currentTimeMillis() - lastNotificationAtMs >= 1_000L) {
                    lastNotificationAtMs = System.currentTimeMillis()
                    WalkingAidNotificationHelper.updateNotification(this@WalkingAidService, statusMsg, (measuredCadenceMs / 1000).toInt().coerceAtLeast(1))
                }

                if (activeMode == WalkingAidMode.EXPLORE) continue

                // Local depth: its own worker and cadence (WalkingAidDepthSchedule), handed this frame right after YOLO.
                val depthEnabled = WalkingAidPreferences.isDepthEnabled(this@WalkingAidService)
                if (depthEnabled && depthSource == "local" && !rawDetection.isError) {
                    offerDepth(frame, detectionResult.objects, videoMode != WalkingAidVideoMode.PERIODIC_PHOTOS)
                }
                // Owner, 2026-12-03: Walking Aid's vision (detection, depth) stays on the phone; only questions the
                // wearer asks may use the cloud. Cloud depth and cloud scene descriptions were removed.
                frameEnrichment = null
                frameEnrichment?.let { enrichmentJob = it }
            }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e(TAG, "Walking Aid vision worker failed", error)
                reportFailure("Walking Aid processing stopped: ${error.message}", R.string.walking_aid_said_failed)
                stopLoop(reason = "vision_failed")
            } finally {
                withContext(NonCancellable) { frameEnrichment?.cancelAndJoin() }
                previousFrame?.bitmap?.recycle()
            }
        }

        // 2. Launch Camera Capture Loop
        lastFrameAtMs = 0L
        usingPhotos = videoMode == WalkingAidVideoMode.PERIODIC_PHOTOS
        cameraWatchJob = scope.launch { watchCamera() }
        captureLoopJob = scope.launch {
            if (videoMode != WalkingAidVideoMode.PERIODIC_PHOTOS) {
                val advice = captureVideo(videoMode)
                if (!isActive) return@launch
                // Photos see less, but a walker without any warnings is worse off.
                Log.w(TAG, "Live video does not work; continuing with photos")
                reader?.photos = true
                usingPhotos = true
                speakWhenAssistantIdle(
                    listOfNotNull(advice, localizedString(R.string.walking_aid_said_photos_instead)).joinToString(" "), kind = "system",
                )
            }
            var captureIndex = 0
            if (isMetaRayban) {
                val metaManager = MetaRaybanManager.getInstance(this@WalkingAidService)
                if (!awaitMetaGlasses(metaManager)) {
                    val detail = metaManager.lastError.value ?: "Register and connect a Meta camera before using Walking Aid"
                    Log.e(TAG, "Meta Walking Aid cannot start: $detail\n${metaManager.diagnosticsSnapshot()}")
                    WalkingAidNotificationHelper.updateNotification(this@WalkingAidService, "Meta camera unavailable: ${detail.take(120)}", 0)
                    sayAfterStop(R.string.walking_aid_said_not_connected)
                    stopLoop(reason = "meta_camera_unavailable")
                    return@launch
                }
            }

            while (isActive && WalkingAidPreferences.isEnabled(this@WalkingAidService)) {
                val intervalMs = WalkingAidPreferences.getCaptureIntervalSeconds(this@WalkingAidService) * 1000L
                val captureStartMs = System.currentTimeMillis()

                if (!isMetaRayban && !areGlassesConnected()) {
                    Log.w(TAG, "Glasses disconnected during loop; waiting...")
                    WalkingAidNotificationHelper.updateNotification(
                        this@WalkingAidService,
                        "Waiting for glasses connection...",
                        (intervalMs / 1000).toInt(),
                    )
                    delay(5_000)
                    continue
                }
                if (isMetaRayban) {
                    val metaManager = MetaRaybanManager.getInstance(this@WalkingAidService)
                    if (!metaManager.isCameraReady() && !awaitMetaGlasses(metaManager)) {
                        Log.w(TAG, "Meta registration ended during the loop")
                        sayAfterStop(R.string.walking_aid_said_not_connected)
                        stopLoop(reason = "meta_not_registered")
                        return@launch
                    }
                }

                lastCaptureStartAtMs.set(captureStartMs)
                val capturedThumbnail = captureThumbnail(captureIndex)
                val captureElapsedMs = System.currentTimeMillis() - captureStartMs
                lastMeasuredCaptureMs.set(captureElapsedMs)
                if (capturedThumbnail != null && capturedThumbnail.file.exists()) {
                    val imageFile = capturedThumbnail.file
                    val bitmap = BitmapFactory.decodeFile(imageFile.absolutePath)
                    if (bitmap != null) {
                        val frame = VisionFrame(
                            bitmap = bitmap,
                            timestampMs = capturedThumbnail.captureCommandAtMs,
                            captureCommandAtMs = capturedThumbnail.captureCommandAtMs,
                            estimatedExposureAtMs = capturedThumbnail.estimatedExposureAtMs,
                            receivedAtMs = capturedThumbnail.receivedAtMs,
                            captureIndex = captureIndex,
                            sourcePath = imageFile.absolutePath,
                        )
                        lastFrameAtMs = android.os.SystemClock.elapsedRealtime()
                        frameQueue.offer(frame)
                    }
                } else {
                    Log.w(TAG, "No thumbnail captured, retrying after interval")
                }

                captureIndex++
                // Start-to-start cadence: wait only the remainder of the configured interval
                // after capture time. If capture exceeded the interval, start next immediately.
                val remainingMs = intervalMs - captureElapsedMs
                if (remainingMs > 0) delay(remainingMs)
            }
            stopLoop(reason = "loop_end")
        }
    }

    /**
     * Live video until it cannot be had: a stream that worked and broke off is opened again (after the glasses are back,
     * if they disconnected), up to [MAX_VIDEO_FAILURES] times in a row; one that never gave a picture is not retried.
     * Returns what to tell the wearer when they can do something about it (GlassesVideoRefusal).
     */
    private suspend fun captureVideo(mode: WalkingAidVideoMode): String? {
        var failures = 0
        while (true) {
            // Not registered: collect() says so.
            if (isMetaRaybanSelected() && !WalkingAidTestHooks.videoActive) awaitMetaGlasses(MetaRaybanManager.getInstance(this))
            val startedAt = android.os.SystemClock.elapsedRealtime()
            var frames = 0
            try {
                WalkingAidLiveVideoCapture(this, LiveVideoUser.WALKING_AID).collect(mode) { frame ->
                    if (WalkingAidTestHooks.dropFrames) {
                        frame.bitmap.recycle()
                        return@collect
                    }
                    frames++
                    WalkingAidFieldLog.received(frame)
                    lastFrameAtMs = android.os.SystemClock.elapsedRealtime()
                    lastCaptureStartAtMs.set(frame.timestampMs)
                    lastMeasuredCaptureMs.set(frame.receivedAtMs - frame.estimatedExposureAtMs)
                    frameQueue.offer(frame)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (refused: GlassesVideoRefusedException) {
                Log.w(TAG, "No video from the glasses: ${refused.reason}")
                return refused.message
            } catch (error: Exception) {
                Log.e(TAG, "Walking Aid live video failed after $frames frames", error)
            }
            if (frames == 0) return null
            if (android.os.SystemClock.elapsedRealtime() - startedAt >= VIDEO_WORKED_MS) failures = 0
            if (++failures >= MAX_VIDEO_FAILURES) return null
            while (!isMetaRaybanSelected() && !WalkingAidTestHooks.videoActive && !areGlassesConnected()) delay(1_000)
            delay(VIDEO_RETRY_MS)
        }
    }

    /**
     * Tells the wearer when no picture has come for a while (glasses disconnected, video frozen, photos failing), as
     * then nothing is warned about, and when the pictures are back.
     */
    private suspend fun watchCamera() {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        var lost = false
        while (RUNNING.get()) {
            delay(500)
            val last = lastFrameAtMs
            val quietMs = android.os.SystemClock.elapsedRealtime() - maxOf(last, startedAt)
            val limitMs = when {
                last == 0L -> CAMERA_START_MS
                usingPhotos -> 3 * WalkingAidPreferences.getCaptureIntervalSeconds(this) * 1_000L + PHOTO_LOST_EXTRA_MS
                else -> VIDEO_LOST_MS
            }
            val nowLost = quietMs > limitMs
            if (nowLost == lost) continue
            lost = nowLost
            WalkingAidTestHooks.emit("camera", if (lost) "lost" else "back")
            speakWhenAssistantIdle(
                localizedString(if (lost) R.string.walking_aid_said_camera_lost else R.string.walking_aid_said_camera_back),
                kind = "system",
            )
        }
    }

    /**
     * The local depth worker: opens the depth model off the frame path (NPU -> GPU -> CPU), then runs it on the frames
     * [offerDepth] hands over. Depth is never cancelled by newer frames: a result counts while its frame is younger
     * than WalkingAidDepthSchedule.maxFrameAgeMs.
     */
    private fun startDepthWorker(liveVideo: Boolean) {
        depthAccelerator = null
        depthBusy.set(false)
        lastDepthStartAtMs = 0L
        depthIntervalMs = WalkingAidDepthSchedule.MIN_INTERVAL_MS
        groundConfirmer.reset()
        if (activeMode != WalkingAidMode.WALKING || !WalkingAidPreferences.isDepthEnabled(this) ||
            WalkingAidPreferences.getDepthSource(this) != "local"
        ) {
            return
        }
        depthRequests = Channel(Channel.CONFLATED) { it.frame.bitmap.recycle() }
        val requests = depthRequests
        depthWorkerJob = scope.launch {
            val accelerator = runCatching { visionBackend?.depthAccelerator() }
                .onFailure { Log.w(TAG, "Depth model did not open", it) }
                .getOrNull()
            Log.i(TAG, "Local depth: ${accelerator ?: "off (no depth model)"}" +
                if (accelerator == DepthAccelerator.CPU && liveVideo) " - CPU depth is photo-mode only" else "")
            WalkingAidTestHooks.emit("depth_ready", "accel=${accelerator ?: "none"}")
            depthAccelerator = accelerator
            try {
                for (request in requests) {
                    try {
                        runLocalDepth(request)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Log.w(TAG, "Local depth failed on a frame", error)
                    } finally {
                        request.frame.bitmap.recycle()
                        depthBusy.set(false)
                    }
                }
            } finally {
                requests.close()
            }
        }
    }

    /** Hands [frame] (just analysed by YOLO) to the depth worker when the schedule allows; copies its bitmap then. */
    private fun offerDepth(frame: VisionFrame, objects: List<DetectedObject>, liveVideo: Boolean) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!WalkingAidDepthSchedule.shouldStart(
                nowMs = now,
                lastStartMs = lastDepthStartAtMs,
                intervalMs = depthIntervalMs,
                accelerator = depthAccelerator,
                liveVideo = liveVideo,
                generatingOn = LocalChatSessionManager.generatingBackend(),
                busy = depthBusy.get(),
            )
        ) {
            return
        }
        val copy = frame.bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return
        depthBusy.set(true)
        lastDepthStartAtMs = now
        if (depthRequests.trySend(DepthRequest(frame.copy(bitmap = copy), objects, liveVideo)).isFailure) {
            copy.recycle()
            depthBusy.set(false)
        }
    }

    private suspend fun runLocalDepth(request: DepthRequest) {
        val backend = visionBackend ?: return
        val frame = request.frame
        val result = backend.estimateDepth(frame, request.objects) ?: return
        depthIntervalMs = WalkingAidDepthSchedule.intervalMs(result.modelTimeMs)
        // Spoken only once confirmed in two consecutive results, and only for the band ahead (the warning says "ahead").
        val confirmed = groundConfirmer.update(result.groundBands, frame.timestampMs)?.takeIf { it.band == 1 }
        val ageMs = (System.currentTimeMillis() - frame.timestampMs).coerceAtLeast(0L)
        WalkingAidTestHooks.emit(
            "depth",
            "t=${frame.timestampMs} accel=${result.accelerator} ms=${result.inferenceTimeMs} model_ms=${result.modelTimeMs} " +
                "age=$ageMs bands=" + result.groundBands.joinToString(",") { it?.kind?.name ?: "-" } +
                " confirmed=${confirmed?.kind ?: "-"}",
        )
        if (ageMs > WalkingAidDepthSchedule.maxFrameAgeMs(request.liveVideo)) return
        reportDepth(frame, result.copy(groundDiscontinuityDetected = confirmed != null),
            WalkingAidPreferences.getModelFocusDescription(this))
    }

    /** History note for the frame, plus the spoken warning when [depth] reports a ground hazard. */
    private fun reportDepth(frame: VisionFrame, depth: DepthResult, focusDescription: String) {
        val depthDecision = WalkingAidWarningEngine.evaluate(
            detection = DetectionResult(objects = emptyList()),
            depth = depth,
            focusDescription = focusDescription,
            frameTimestampMs = frame.timestampMs,
        )
        val maxHistory = WalkingAidPreferences.getImageHistoryMaxCount(this)
        WalkingAidImageStore.enrichRecord(
            context = this,
            timestampMs = frame.timestampMs,
            depthDescription = depth.relativeDepthSummary,
            stateDecision = if (depthDecision.shouldWarn) StateDecision.WARN else null,
            maxHistory = maxHistory,
        )
        if (depthDecision.shouldWarn) warn(depthDecision)
    }

    private fun isFrameCurrent(frameSequence: Long, frame: VisionFrame): Boolean {
        val ageMs = (System.currentTimeMillis() - frame.timestampMs).coerceAtLeast(0L)
        return latestFrameSequence.get() == frameSequence &&
            ageMs <= WalkingAidWarningEngine.MAX_WARNING_FRAME_AGE_MS
    }

    /** Says a Walking warning; urgent ones (approaching, step or curb) also vibrate the phone. */
    private fun warn(decision: WarningDecision) {
        if (activeMode != WalkingAidMode.WALKING) return
        // Warnings come first: the scene description stops (the warning flushes it) and waits a moment, and does not
        // say again what the warning just named.
        lastWarningAtMs = android.os.SystemClock.elapsedRealtime()
        WalkingAidTestHooks.emit("warn", "kind=${decision.kind} label=${decision.label} position=${decision.position}")
        decision.label?.let { exploreEngine.heardInWarning(it, decision.position) }
        speakWarning(WalkingAidSceneFormatter.warning(this, decision, clockHour(decision.position, decision.centerX)))
        if (WalkingAidHaptics.vibratesFor(decision.kind)) {
            WalkingAidTestHooks.emit("vibrate", "kind=${decision.kind}")
            WalkingAidHaptics.vibrateWarning(this)
        }
    }

    /** Clock hour for a direction when the wearer chose clock directions; null keeps left / ahead / right. */
    private fun clockHour(position: String?, centerX: Float?): Int? {
        if (centerX == null || position == "around" || !WalkingAidPreferences.isClockDirections(this)) return null
        return WalkingAidDirections.clockHour(centerX, WalkingAidDirections.horizontalFovDegrees(DeviceProfileStore.selectedClass(this)))
    }

    @Synchronized
    private fun speakWarning(message: String) {
        if (activeMode != WalkingAidMode.WALKING || message.isBlank() || !WalkingAidPreferences.isTtsEnabled(this)) return
        scope.launch(Dispatchers.Main) { if (RUNNING.get()) speakTts(message, kind = "warning", flush = true) }
    }

    /** A hazard warning was spoken in the last [WARNING_QUIET_MS]. */
    private fun warningJustSpoken(): Boolean =
        android.os.SystemClock.elapsedRealtime() - lastWarningAtMs < WARNING_QUIET_MS

    /**
     * The assistant is listening to or answering a question (glasses button, wake word): Walking
     * Aid holds its narration and reader messages until it has been quiet for [ASSISTANT_HOLD_OFF_MS], so neither
     * talks over the other and the question recording does not hear Walking Aid. Hazard warnings are not held.
     */
    private fun assistantBusy(): Boolean {
        val busy = com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator.isSpeechBusy() ||
            com.fersaiyan.cyanbridge.ai.questions.GlassesQuestions.get(this).isQuestionActive()
        val now = System.currentTimeMillis()
        if (busy) lastAssistantBusyAtMs = now
        return busy || now - lastAssistantBusyAtMs < ASSISTANT_HOLD_OFF_MS
    }

    /** Reader news waiting to be said: [queuedAtMs] is when it was read (elapsed realtime). */
    private class HeldSpeech(val text: String, val kind: String, val queuedAtMs: Long)

    /**
     * Speaks [message] once the assistant is quiet and no hazard warning is being said; a newer message replaces one
     * still waiting. A message a warning cut off is said again after it. Older than [HELD_SPEECH_MAX_AGE_MS]: dropped.
     */
    private fun speakWhenAssistantIdle(message: String, kind: String) {
        if (assistantBusy() || warningJustSpoken()) WalkingAidTestHooks.emit("hold", "kind=$kind text=$message")
        pendingSpeech.set(HeldSpeech(message, kind, android.os.SystemClock.elapsedRealtime()))
        synchronized(pendingSpeech) {
            if (pendingSpeechJob?.isActive == true) return
            pendingSpeechJob = scope.launch { sayHeldSpeech() }
        }
    }

    private suspend fun sayHeldSpeech() {
        while (RUNNING.get()) {
            if (pendingSpeech.get() == null) {
                // Stay a moment for the next message, then end; a message set while ending starts a new job.
                synchronized(pendingSpeech) {
                    if (pendingSpeech.get() == null) {
                        pendingSpeechJob = null
                        return
                    }
                }
            }
            if (assistantBusy() || warningJustSpoken()) {
                delay(200)
                continue
            }
            val held = pendingSpeech.getAndSet(null) ?: continue
            if (android.os.SystemClock.elapsedRealtime() - held.queuedAtMs > HELD_SPEECH_MAX_AGE_MS) continue
            val warningsBefore = lastWarningAtMs
            val done = CompletableDeferred<Boolean>()
            val queued = withContext(Dispatchers.Main) {
                // Checked again on the main thread, where warnings are spoken: a warning is never cut off here.
                if (!RUNNING.get() || lastWarningAtMs != warningsBefore) null
                else speakTts(held.text, done, kind = held.kind, flush = true)
            }
            val completed = queued != null && withTimeoutOrNull(15_000L) { done.await() } == true
            if (!completed && lastWarningAtMs != warningsBefore) pendingSpeech.compareAndSet(null, held)
        }
    }

    /** Says [announcements] as one sentence; true only if all of it was spoken to the end. */
    /**
     * Speaks [announcements] as one sentence and returns those the listener heard: all when it completes; when it is
     * cut off (an object left the view, TTS muted, the assistant took over), the groups already spoken by then.
     */
    private suspend fun speakExplore(announcements: List<ExploreAnnouncement>): List<ExploreAnnouncement> {
        val completion = CompletableDeferred<Boolean>()
        val sentences = announcements.map { WalkingAidSceneFormatter.format(this, it.group, clockHour(it.group.position, it.centerX)) }
        val text = WalkingAidSceneFormatter.utterance(this, sentences)
        val warningsBefore = lastWarningAtMs
        val utteranceId = withContext(Dispatchers.Main) {
            if (!RUNNING.get() || !WalkingAidPreferences.isTtsEnabled(this@WalkingAidService)) return@withContext null
            speakTts(text, completion, kind = "explore")
        } ?: return emptyList()
        val startedAt = android.os.SystemClock.elapsedRealtime()
        announcements.forEach(exploreEngine::markSaid)
        val completed = try {
            withTimeoutOrNull(30_000) {
                while (!completion.isCompleted) {
                    // Do not finish describing an object after it leaves the newest scene or TTS is muted.
                    val current = announcements.all { exploreEngine.isCurrent(it) }
                    // A hazard warning flushes this sentence itself; stopping the speech here could cut the warning.
                    if (lastWarningAtMs != warningsBefore) return@withTimeoutOrNull false
                    if (!WalkingAidPreferences.isTtsEnabled(this@WalkingAidService) || !current || assistantBusy()) {
                        // Checked again on the main thread, where a warning starts speaking: it is never stopped here.
                        withContext(Dispatchers.Main) { if (lastWarningAtMs == warningsBefore) tts?.stop() }
                        return@withTimeoutOrNull false
                    }
                    // Wakes as soon as the sentence ends, so the pause after it is not lengthened by polling.
                    withTimeoutOrNull(100) { completion.await() }
                }
                completion.await()
            } ?: false
        } finally {
            tts?.forget(utteranceId)
            if (!completion.isCompleted) {
                withContext(NonCancellable + Dispatchers.Main) { if (lastWarningAtMs == warningsBefore) tts?.stop() }
            }
        }
        if (completed) return announcements
        val heard = WalkingAidPacing.sentencesHeard(
            sentences, android.os.SystemClock.elapsedRealtime() - startedAt, WalkingAidPreferences.getSpeechRate(this),
        )
        if (heard > 0) WalkingAidTestHooks.emit("explore_partly_heard", "heard=$heard of=${sentences.size}")
        return announcements.take(heard)
    }

    private suspend fun captureThumbnail(index: Int): WalkingAidImageCapture.CapturedThumbnail? {
        return runCatching {
            imageCapture.captureFreshThumbnail("WALKING_AID_THUMB_$index")
        }.onFailure { error ->
            Log.e(TAG, "Fresh thumbnail capture failed: ${error.message}", error)
            WalkingAidNotificationHelper.updateNotification(
                this,
                "Thumbnail capture failed — retrying...",
                WalkingAidPreferences.getCaptureIntervalSeconds(this),
            )
        }.getOrNull()
    }

    /**
     * Waits for registered Meta glasses that are folded away or out of reach, as the loop does for other glasses;
     * [watchCamera] tells the wearer that nothing is seen meanwhile. False: CyanBridge is not registered in Meta AI.
     */
    private suspend fun awaitMetaGlasses(manager: MetaRaybanManager): Boolean {
        // DAT needs a moment after a start to report the registration and the glasses.
        if (manager.awaitCameraReady(report = false)) return true
        if (!manager.isRegistered()) return manager.awaitCameraReady(timeoutMs = 1L)
        Log.w(TAG, "Meta glasses are registered but not connected; waiting\n${manager.diagnosticsSnapshot()}")
        WalkingAidNotificationHelper.updateNotification(
            this, "Waiting for glasses connection...", WalkingAidPreferences.getCaptureIntervalSeconds(this),
        )
        return manager.awaitGlassesWhileRegistered()
    }

    private fun isMetaRaybanSelected(): Boolean = DeviceProfileStore.isMetaSelected(this)

    private fun areGlassesConnected(): Boolean = if (DeviceProfileStore.isEyevueSelected(this)) {
        com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager.getInstance(this).isConnected()
    } else if (DeviceProfileStore.isTuneBudsSelected(this)) {
        com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager.getInstance(this).isConnected()
    } else if (DeviceProfileStore.selectedClass(this) == com.fersaiyan.cyanbridge.shared.devices.DeviceClass.MENTRA_LIVE) {
        com.fersaiyan.cyanbridge.devices.mentra.MentraLiveManager.instanceOrNull()?.ready == true
    } else BleOperateManager.getInstance().isConnected

    /** Save only analyzed frames, keeping video history and cloud/Q&A attachments bounded. */
    private fun saveVideoFrame(frame: VisionFrame): String {
        val directory = File(filesDir, "walking_aid_video").apply { mkdirs() }
        val file = File(directory, "${frame.timestampMs}_${frame.captureIndex}.jpg")
        file.outputStream().use { check(frame.bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it)) }
        val keep = WalkingAidPreferences.getImageHistoryMaxCount(this)
        directory.listFiles()?.sortedByDescending { it.lastModified() }?.drop(keep)?.forEach { it.delete() }
        return file.absolutePath
    }

    /**
     * Speaks [text]. [flush] interrupts what Walking Aid is saying (warnings, ride and bus news); otherwise it is
     * queued after it, so a confirmation is not cut off by the next sentence. [kind] labels test events.
     */
    private fun speakTts(
        text: String,
        completion: CompletableDeferred<Boolean>? = null,
        kind: String = "system",
        flush: Boolean = false,
    ): String? {
        val speaker = tts
        if (speaker == null || !speaker.isReady) {
            Log.w(TAG, "TTS not ready")
            completion?.complete(false)
            return null
        }
        val locale = Locale.forLanguageTag(ImageQuestionPreferences.get(this).appLanguageTag)
        speaker.setLanguage(locale)
        speaker.setSpeechRate(WalkingAidPreferences.getSpeechRate(this))

        val utteranceId = "walking_aid_${utteranceSequence.incrementAndGet()}"
        WalkingAidTestHooks.emit("speak", "id=$utteranceId kind=$kind text=$text")
        val queued = speaker.speak(
            text, utteranceId,
            queueMode = if (flush) android.speech.tts.TextToSpeech.QUEUE_FLUSH else android.speech.tts.TextToSpeech.QUEUE_ADD,
        ) { outcome ->
            WalkingAidTestHooks.emit("speak_done", "id=$utteranceId outcome=$outcome")
            completion?.complete(outcome == TtsUtteranceOutcome.DONE)
        }
        if (!queued) return null
        return utteranceId
    }

    private fun stopLoop(reason: String) {
        startAfterCleanup = false
        if (!RUNNING.getAndSet(false)) {
            if (cleanupJob?.isActive != true) stopSelf()
            return
        }
        PluginSessions.end(NativePluginIds.WALKING_AID)
        Log.i(TAG, "Stopping: $reason")
        val jobs = listOfNotNull(captureLoopJob, visionWorkerJob, enrichmentJob, depthWorkerJob, exploreNarrationJob, readerJob, cameraWatchJob, pendingSpeechJob)
        pendingSpeech.set(null)
        pendingSpeechJob = null
        latestQuestionFrame = null
        RideNotificationPlate.listener = null
        jobs.forEach(Job::cancel)
        readerJob = null
        cameraWatchJob = null
        captureLoopJob = null
        visionWorkerJob = null
        enrichmentJob = null
        depthWorkerJob = null
        depthRequests.close()
        exploreNarrationJob = null
        tts?.stop()

        motionEstimator.stop()
        hazardTracker.reset()
        exploreEngine.reset()
        latestFrameSequence.set(0L)

        cleanupJob = scope.launch {
            jobs.joinAll()
            frameQueue.clear()
            visionBackend?.close()
            visionBackend = null
            reader?.close()
            reader = null

            if (wasAutoAudioEnabled) {
                AutoAudioCapturePrefs.setEnabled(this@WalkingAidService, true)
                val resumeIntent = Intent(this@WalkingAidService, AutoAudioCaptureService::class.java)
                    .setAction(AutoAudioCaptureService.ACTION_START)
                // Blocked when the app is no longer foreground (e.g. after onTimeout); the
                // pref is restored, so the next app start resumes Auto Audio.
                runCatching { startService(resumeIntent) }
                    .onFailure { Log.w(TAG, "Auto Audio resume deferred: ${it.message}") }
            }

            cleanupJob = null
            if (startAfterCleanup) {
                startAfterCleanup = false
                initializeRuntimeIfNeeded()
                startLoop()
                return@launch
            }
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
        }
    }

    /**
     * The reader's background work: gets its models on installs that do not have them yet, then checks the ride apps'
     * notifications every [RIDE_CHECK_MS] while the session runs. New notifications also arrive on their own
     * (NotificationForwarderService); the check finds rides booked before the start and keeps a ride that is still
     * showing current, so it ends [RideNotificationPlate.MAX_AGE_MS] after its notification is gone.
     */
    private suspend fun watchRidesAndReader(safetyNotice: CompletableDeferred<Boolean>) {
        withTimeoutOrNull(15_000L) { safetyNotice.await() }
        RideNotificationPlate.listener = { ride ->
            if (RUNNING.get()) speakWhenAssistantIdle(rideAnnouncement(ride), kind = "reader")
        }
        val known = RideNotificationPlate.current()
        NotificationForwarderService.scanActiveRideNotifications()
        // A ride already known before this session is not news to the listener: say it once.
        RideNotificationPlate.current()?.takeIf { it == known }?.let { speakWhenAssistantIdle(rideAnnouncement(it), kind = "reader") }
        if (!OcrModelStore.isInstalled(this)) {
            runCatching { OcrModelStore.install(this) }
                .onFailure { Log.w(TAG, "Reader models not installed: ${it.message}") }
        }
        while (true) {
            delay(RIDE_CHECK_MS)
            NotificationForwarderService.scanActiveRideNotifications()
        }
    }

    private fun rideAnnouncement(ride: RideDetails): String {
        val plate = WalkingAidReader.spell(OcrText.plateFormatFix(ride.plate))
        return ride.description?.let { localizedString(R.string.walking_aid_ride_found_described, it, plate) }
            ?: localizedString(R.string.walking_aid_ride_found, plate)
    }

    private fun localizedString(id: Int, vararg args: Any): String {
        val tag = com.fersaiyan.cyanbridge.ai.vision.ImageQuestionPreferences.get(this).appLanguageTag
        val localized = createConfigurationContext(android.content.res.Configuration(resources.configuration).apply {
            setLocale(java.util.Locale.forLanguageTag(tag))
        })
        return localized.getString(id, *args)
    }

    private fun showToast(context: Context, message: String) {
        scope.launch(Dispatchers.Main) {
            Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun reportFailure(message: String, @androidx.annotation.StringRes said: Int) {
        WalkingAidPreferences.setEnabled(this, false)
        _lastFailure.value = message
        showToast(this, message)
        sayAfterStop(said)
    }

    /** Says why Walking Aid is not running, on a speech engine that outlives this service. */
    private fun sayAfterStop(@androidx.annotation.StringRes id: Int) = PluginSpeech.speak(this, localizedString(id))

    companion object {
        private const val TAG = "WalkingAidService"
        const val ACTION_START = "com.fersaiyan.cyanbridge.action.WALKING_AID_START"
        const val ACTION_STOP = "com.fersaiyan.cyanbridge.action.WALKING_AID_STOP"

        private val RUNNING = AtomicBoolean(false)
        private const val VIDEO_HISTORY_INTERVAL_MS = 1_000L
        private const val ASSISTANT_HOLD_OFF_MS = 1_200L
        private const val HELD_SPEECH_MAX_AGE_MS = 15_000L
        /** No picture for this long: the wearer is told. Starting a stream (hotspot, first key frame) takes longer. */
        private const val VIDEO_LOST_MS = 5_000L
        private const val PHOTO_LOST_EXTRA_MS = 5_000L
        private const val CAMERA_START_MS = 25_000L
        private const val VIDEO_RETRY_MS = 2_000L
        private const val VIDEO_WORKED_MS = 60_000L
        private const val MAX_VIDEO_FAILURES = 3
        /** How often the ride apps' notifications are checked for the wearer's car. */
        private const val RIDE_CHECK_MS = 15_000L
        /** Quiet after a hazard warning before the scene description goes on. */
        private const val WARNING_QUIET_MS = 3_000L

        /**
         * Context for a question asked while Walking Aid runs, in English like the other model instructions. A ride
         * comes only from the ride app's notification, which Walking Aid promises stays on the phone: with [cloud] it is
         * not mentioned at all.
         */
        fun sessionContextNote(cloud: Boolean): String? {
            if (!RUNNING.get()) return null
            val ride = RideNotificationPlate.current()?.takeIf { !cloud }
            val activity = if (ride != null) {
                "waiting for a ride car: ${ride.description ?: "car"}, plate ${ride.plate}"
            } else {
                "exploring the surroundings"
            }
            return "Context: the user is blind and is walking with CyanBridge Walking Aid running on their smart glasses, " +
                "$activity. A photo, if any, is Walking Aid's newest camera frame. Answer briefly and practically for " +
                "someone on the move; give directions as left, ahead or right."
        }

        /** The newest analyzed frame on disk (path, frame time), for questions asked during the session. */
        @Volatile private var latestQuestionFrame: Pair<String, Long>? = null

        /**
         * While Walking Aid runs, its newest analyzed frame (at most [maxAgeMs] old) answers "what is in front of me?"
         * at once, instead of a second camera capture that would compete with Walking Aid's own stream or photos.
         */
        fun freshFrameForQuestion(maxAgeMs: Long = 3_000L): File? {
            if (!RUNNING.get()) return null
            val (path, at) = latestQuestionFrame ?: return null
            return File(path).takeIf { it.isFile && System.currentTimeMillis() - at <= maxAgeMs }
        }
        private val _lastFailure = MutableStateFlow<String?>(null)
        val lastFailure = _lastFailure.asStateFlow()
        fun dismissFailure() { _lastFailure.value = null }

        fun start(context: Context) {
            val activity = context.findFragmentActivity()
            if (!hasNotificationPermission(context) && activity != null) {
                ensureNotificationPermission(activity, "Walking Aid") { }
            }
            WalkingAidPreferences.setEnabled(context, true)
            val intent = Intent(context, WalkingAidService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            WalkingAidPreferences.setEnabled(context, false)
            val intent = Intent(context, WalkingAidService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun isRunning(): Boolean = RUNNING.get()
    }
}
