package com.fersaiyan.cyanbridge.ai.questions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.ai.image.GlassesQuestionTestHooks
import com.fersaiyan.cyanbridge.ai.image.ImageQuestionSource
import com.fersaiyan.cyanbridge.ai.image.ImageQuestionSourcePolicy
import com.fersaiyan.cyanbridge.ai.image.ImageThumbnailQuality
import com.fersaiyan.cyanbridge.glasses.BackgroundGlassesCommandPermit
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.glasses.HeyCyanThumbnailReceiver
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.ui.main.GlassesSessionGuard
import com.hjq.permissions.OnPermissionCallback
import com.hjq.permissions.Permission as HjqPermission
import com.hjq.permissions.XXPermissions
import com.fersaiyan.cyanbridge.devices.heycyan.HeyCyanLinkTuning
import com.fersaiyan.cyanbridge.shared.assistant.QuestionProblem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Takes the photo of an image question: the glasses' AI-photo button (or the dashboard test, a
 * wake word, a decide-once camera route) through the selected family's [QuestionPhotoSource], or the
 * HeyCyan SDK path (vision mode + shutter, then the 0x02 photo-ready notification and the BLE
 * thumbnail or the Wi-Fi high-quality image). The photo goes to [ImageQuestionFlow].
 */
internal class ImageQuestionCapture(
    private val env: QuestionEnvironment,
    private val guard: GlassesSessionGuard,
    private val flow: () -> QuestionPhotoReceiver,
    private val foreground: QuestionForegroundWork,
    /** Returns once the glasses answered a "leave your AI voice mode" command still in flight ([GlassesAudioStop]). */
    private val awaitAudioStop: suspend () -> Unit = {},
    private val camera: HeyCyanQuestionCamera = HeyCyanSdkQuestionCamera,
) : QuestionPhotoRequests {
    /** A requested HeyCyan capture is waiting for the glasses' command slot (exactly one capture may start). */
    val captureStarting = AtomicBoolean(false)
    val imageCaptureAwaitingNotification = AtomicBoolean(false)
    val thumbnailRequestInProgress = AtomicBoolean(false)
    private val pendingCapturePermit = AtomicReference<BackgroundGlassesCommandPermit?>(null)

    @Volatile var pendingCaptureSourceTag: String? = null
    var pendingImageQuestionSource: ImageQuestionSource = ImageQuestionSourcePolicy.defaultSource()

    /** The dashboard's thumbnail quality; a button press may override it for one capture. */
    var pendingThumbnailQuality: ImageThumbnailQuality = ImageQuestionSourcePolicy.defaultThumbnailQuality()
    var pendingCaptureStartedAtMs: Long = 0L

    /** The button offered a spoken question with the photo; the photo-ready step opens the window. */
    var pendingOfferSpokenQuestion = false

    override val context: Context get() = env.context
    override val scope: CoroutineScope get() = env.scope
    override val thumbnailQuality: ImageThumbnailQuality get() = pendingThumbnailQuality
    override val captureStartedAtMs: Long get() = pendingCaptureStartedAtMs

    override fun prepareForLockScreen() = foreground.prepareForLockScreen()

    override fun beginForegroundWork(status: String) = foreground.begin(status)

    override fun finishForegroundWork() = foreground.finish()

    override fun startAskWindow(offerSpokenQuestion: Boolean, settleMs: Long) {
        pendingOfferSpokenQuestion = false
        flow().startParallelAudioQuestionIfEligible(offerSpokenQuestion, settleMs)
    }

    override fun clearPendingQuestion(sourceTag: String) {
        flow().clearPendingVoiceImageQuestion(sourceTag)
        // The voice question that asked for this photo handed its notification and plugin pause over.
        if (sourceTag == ImageQuestionFlow.VOICE_REQUEST_TAG) foreground.finish()
    }

    /**
     * The photo cannot be taken: the question ends completely (pending question, ask window, notification, plugin
     * pause) and the user hears why. A decide-once question ([ImageQuestionFlow.DECIDE_ONCE_PHOTO_TAG]) goes on
     * without its photo: its own conversation explains it and ends the foreground work.
     */
    private fun endWithoutPhoto(sourceTag: String, why: QuestionProblem?) {
        flow().clearPendingVoiceImageQuestion(sourceTag)
        if (sourceTag == ImageQuestionFlow.DECIDE_ONCE_PHOTO_TAG) return
        if (why == null) foreground.finish() else env.tellUser(why) { foreground.finish() }
    }

    override fun onPhotoReady(imagePath: String, source: ImageQuestionSource, transferDurationMs: Long) =
        flow().onImageReadyForQuestion(imagePath, source, transferDurationMs)

    /**
     * Starts an image question. [triggerCapture] takes a new photo (dashboard, wake word); false
     * means the glasses already took it (HeyCyan's hardware AI-photo button). [photo] is the
     * selected family's transport, null for the HeyCyan SDK.
     */
    fun handleGlassesImageButtonPressed(
        triggerCapture: Boolean,
        sourceTag: String,
        source: ImageQuestionSource = ImageQuestionSourcePolicy.defaultSource(),
        thumbnailQuality: ImageThumbnailQuality = ImageQuestionSourcePolicy.defaultThumbnailQuality(),
        offerSpokenQuestion: Boolean = true,
        photo: QuestionPhotoSource? = env.host?.questionPhoto(),
    ) {
        env.warmRelayForQuestion()
        // Hybrid vision (test flag): the GPU vision encoder loads while the glasses take and send the photo. Not while
        // free cloud chosen (weak-phone screen or Settings) answers it (FreeCloudLoadDeferral); the residency grace still starts.
        if (com.fersaiyan.cyanbridge.ai.router.FreeCloudRoute.loadDeferred(env.context)) {
            com.fersaiyan.cyanbridge.localmodels.session.LocalChatSessionManager.noteQuestionActivity()
        } else {
            com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.photoLikely(env.context, com.fersaiyan.cyanbridge.localmodels.engine.LocalVision.PHOTO_BUTTON)
        }
        Log.i(
            "ImageQuestionTransfer",
            "[$sourceTag] Image request triggerCapture=$triggerCapture source=${source.wireName} " +
                "thumbnailQuality=${thumbnailQuality.label}/${thumbnailQuality.sdkValue} " +
                "offerSpokenQuestion=$offerSpokenQuestion connected=${camera.isConnected} " +
                "activeSession=${GlassesSessionCoordinator.currentSession()}",
        )
        val context = env.context
        if (
            offerSpokenQuestion &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            val retry = { offer: Boolean ->
                handleGlassesImageButtonPressed(triggerCapture, sourceTag, source, thumbnailQuality, offer, photo)
            }
            val activity = env.host?.activity
            if (activity == null) {
                // No screen to ask for the microphone: answer the photo's default question.
                microphoneNeededToast(context)
                retry(false)
                return
            }
            XXPermissions.with(activity)
                .permission(HjqPermission.RECORD_AUDIO)
                .request(object : OnPermissionCallback {
                    override fun onGranted(permissions: MutableList<String>, all: Boolean) {
                        retry(all)
                    }

                    override fun onDenied(permissions: MutableList<String>, never: Boolean) {
                        microphoneNeededToast(activity)
                        retry(false)
                    }
                })
            return
        }
        if (triggerCapture && photo == null && !GlassesQuestionTestHooks.photoActive && isHeyCyanCaptureRunning()) {
            // The running photo question keeps its notification, pause and ask window.
            Log.i("AIHijack", "[$sourceTag] Image capture already in progress")
            if (sourceTag == ImageQuestionFlow.DECIDE_ONCE_PHOTO_TAG) flow().clearPendingVoiceImageQuestion(sourceTag)
            return
        }
        if (sourceTag == ImageQuestionFlow.VOICE_REQUEST_TAG) {
            UsageAnalytics.recorder?.questionTakesPhoto()
        } else if (sourceTag != ImageQuestionFlow.DECIDE_ONCE_PHOTO_TAG) {
            UsageAnalytics.recorder?.started(UsageFeature.IMAGE_QUESTION)
        }
        pendingImageQuestionSource = source
        pendingThumbnailQuality = thumbnailQuality
        pendingCaptureStartedAtMs = System.currentTimeMillis()
        pendingOfferSpokenQuestion = offerSpokenQuestion
        if (GlassesQuestionTestHooks.photoActive) {
            captureTestPhoto(sourceTag, offerSpokenQuestion)
            return
        }
        if (triggerCapture) {
            com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidService.freshFrameForQuestion()?.let { frame ->
                useWalkingAidFrame(sourceTag, offerSpokenQuestion, frame)
                return
            }
        }
        if (photo != null) {
            photo.capture(this, sourceTag, offerSpokenQuestion)
            return
        }

        if (guard.isGlassesCommandBlocked("AI image capture")) {
            endWithoutPhoto(sourceTag, QuestionProblem.GLASSES_BUSY)
            return
        }
        if (!camera.isConnected) {
            endWithoutPhoto(sourceTag, QuestionProblem.GLASSES_NOT_CONNECTED)
            return
        }
        foreground.prepareForLockScreen()
        foreground.begin("Capturing image from glasses")

        if (triggerCapture) {
            if (!captureStarting.compareAndSet(false, true)) return
            // Not in the screen's scope: a screen closed meanwhile must not leave the question half started.
            CoroutineScope(Dispatchers.Main.immediate).launch {
                try {
                    awaitAudioStop()
                    startHeyCyanCapture(sourceTag)
                } finally {
                    captureStarting.set(false)
                }
            }
        } else {
            requestSelectedImageSource(sourceTag)
        }
    }

    private fun isHeyCyanCaptureRunning(): Boolean =
        captureStarting.get() || imageCaptureAwaitingNotification.get() || thumbnailRequestInProgress.get()

    /** Vision mode + shutter, holding the glasses' command permit until the photo is in (or given up). */
    private fun startHeyCyanCapture(sourceTag: String) {
        val permit = guard.acquireBackgroundGlassesCommand("AI image capture")
        if (permit == null) {
            // Taken by a hardware AI photo pressed meanwhile: that question goes on.
            if (!thumbnailRequestInProgress.get()) endWithoutPhoto(sourceTag, QuestionProblem.GLASSES_BUSY)
            return
        }
        imageCaptureAwaitingNotification.set(true)
        pendingCaptureSourceTag = sourceTag
        pendingCapturePermit.set(permit)
        Toast.makeText(env.context, "Triggering glasses camera…", Toast.LENGTH_SHORT).show()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val thumbnailSize = pendingThumbnailQuality.sdkValue.toByte()
                Log.i(
                    "AIHijack",
                    "[$sourceTag] Requesting BLE AI capture at ${pendingThumbnailQuality.label} " +
                        "(${pendingThumbnailQuality.sdkValue})",
                )
                camera.beforePhoto(env.context)
                // Match the official AI-chat sequence: configure the quality-aware vision
                // mode first, then use the normal shutter command to take the fresh photo.
                camera.control(byteArrayOf(0x02, 0x01, 0x06, thumbnailSize, thumbnailSize)) { dataType, error ->
                    Log.i("ImageQuestionTransfer", "[$sourceTag] AI vision command response dataType=$dataType error=$error")
                }
                delay(250)
                check(GlassesSessionCoordinator.isBackgroundCommandActive(permit)) {
                    "Image capture ownership expired"
                }
                camera.control(byteArrayOf(0x02, 0x01, 0x01)) { dataType, error ->
                    Log.i("ImageQuestionTransfer", "[$sourceTag] AI shutter command response dataType=$dataType error=$error")
                }

                // The device's 0x02 notification is the authoritative signal that its
                // image is ready. Never request a thumbnail without it: that could return
                // an earlier capture and cause the AI to analyze the wrong image.
                delay(4_000)
                if (imageCaptureAwaitingNotification.compareAndSet(true, false)) {
                    pendingCaptureSourceTag = null
                    Log.w("AIHijack", "[$sourceTag] No AI photo-ready signal; refusing stale thumbnail fallback")
                    endWithoutPhoto(sourceTag, QuestionProblem.NO_PHOTO)
                }
            } catch (error: Exception) {
                imageCaptureAwaitingNotification.set(false)
                pendingCaptureSourceTag = null
                endWithoutPhoto(sourceTag, QuestionProblem.NO_PHOTO)
                Log.e("AIHijack", "[$sourceTag] Failed to trigger glasses camera: ${error.message}", error)
            } finally {
                if (pendingCapturePermit.compareAndSet(permit, null)) {
                    GlassesSessionCoordinator.releaseBackgroundCommand(permit)
                }
            }
        }
    }

    private fun microphoneNeededToast(context: Context) {
        Toast.makeText(
            context,
            "Microphone access is needed to ask about the image before its description.",
            Toast.LENGTH_LONG,
        ).show()
    }

    /** HeyCyan's photo is ready on the glasses: open the ask window and fetch it. */
    fun requestSelectedImageSource(sourceTag: String) {
        val offerSpokenQuestion = pendingOfferSpokenQuestion
        pendingOfferSpokenQuestion = false
        Log.i(
            "ImageQuestionAudio",
            "[$sourceTag] Photo ready; starting parallel question window after the 500 ms settling delay " +
                "offerSpokenQuestion=$offerSpokenQuestion",
        )
        val photoFirst = pendingImageQuestionSource == ImageQuestionSource.FAST_PREVIEW && HeyCyanLinkTuning.photoFirst()
        if (photoFirst) {
            // The thumbnail downloads one packet per request; the headset (SCO) microphone slows
            // every request, so the ask window opens once the photo is in.
            Log.i("ImageQuestionAudio", "[$sourceTag] Photo first: question window opens after the thumbnail")
            photoFirstOffer = offerSpokenQuestion
        } else {
            flow().startParallelAudioQuestionIfEligible(offerSpokenQuestion)
        }
        when (pendingImageQuestionSource) {
            ImageQuestionSource.HIGH_QUALITY -> env.host?.requestHighQualityImageForQuestion(sourceTag)
                ?: endWithoutPhoto(sourceTag, QuestionProblem.NO_PHOTO)
            ImageQuestionSource.FAST_PREVIEW -> requestImageThumbnailForQuestion(sourceTag)
        }
    }

    /** Debug-build stand-in for a glasses photo: same Ask window and handoff as EyeVue's AI photo. */
    /**
     * Walking Aid is running and holds the camera (its live stream or its periodic photos): its newest analyzed frame,
     * at most a few seconds old, is the question's photo. A second capture would compete with Walking Aid's camera
     * session (and fail while its stream holds the glasses' video), and would add seconds to the answer.
     */
    private fun useWalkingAidFrame(sourceTag: String, offerSpokenQuestion: Boolean, frame: java.io.File) {
        Log.i("ImageQuestionTransfer", "[$sourceTag] Using Walking Aid's newest frame instead of a new capture")
        val copy = java.io.File(env.appContext.cacheDir, "WalkingAid_AI_${System.currentTimeMillis()}.jpg")
        if (runCatching { frame.copyTo(copy, overwrite = true) }.isFailure) {
            endWithoutPhoto(sourceTag, QuestionProblem.NO_PHOTO)
            return
        }
        foreground.begin("Walking Aid frame for a question")
        pendingOfferSpokenQuestion = false
        flow().startParallelAudioQuestionIfEligible(offerSpokenQuestion)
        flow().onImageReadyForQuestion(copy.absolutePath, ImageQuestionSource.HIGH_QUALITY, 0L)
    }

    private fun captureTestPhoto(sourceTag: String, offerSpokenQuestion: Boolean) {
        foreground.begin("Capturing test photo")
        pendingOfferSpokenQuestion = false
        flow().startParallelAudioQuestionIfEligible(offerSpokenQuestion)
        val startedAt = System.currentTimeMillis()
        env.scope.launch(Dispatchers.IO) {
            delay(TEST_PHOTO_TRANSFER_MS)
            val imageFile = GlassesQuestionTestHooks.takePhoto(env.appContext.cacheDir)
            withContext(Dispatchers.Main) {
                if (imageFile == null) {
                    flow().clearPendingVoiceImageQuestion(sourceTag)
                    foreground.finish()
                } else {
                    flow().onImageReadyForQuestion(imageFile.absolutePath, ImageQuestionSource.HIGH_QUALITY, System.currentTimeMillis() - startedAt)
                }
            }
        }
    }

    /** Photo-first: the spoken-question offer to open once the thumbnail is in (null = parallel order). */
    @Volatile private var photoFirstOffer: Boolean? = null

    fun requestImageThumbnailForQuestion(sourceTag: String) {
        if (guard.isGlassesCommandBlocked("AI thumbnail request")) {
            endWithoutPhoto(sourceTag, QuestionProblem.GLASSES_BUSY)
            return
        }
        val permit = pendingCapturePermit.getAndSet(null)
            ?: guard.acquireBackgroundGlassesCommand("AI thumbnail request")
        if (permit == null) {
            // The question whose thumbnail is being fetched holds the permit: a second press leaves it alone.
            if (!thumbnailRequestInProgress.get()) endWithoutPhoto(sourceTag, QuestionProblem.GLASSES_BUSY)
            return
        }
        if (!thumbnailRequestInProgress.compareAndSet(false, true)) {
            GlassesSessionCoordinator.releaseBackgroundCommand(permit)
            Log.i("AIHijack", "[$sourceTag] Thumbnail request already in progress")
            return
        }

        val context = env.context
        val outDir = context.getExternalFilesDir("DCIM") ?: context.filesDir
        val file = File(outDir, "AI_Thumb_${sourceTag}_${System.currentTimeMillis()}.jpg")
        runCatching {
            file.parentFile?.mkdirs()
            if (file.exists()) file.delete()
        }

        val startedAtMs = System.currentTimeMillis()
        Log.i(
            "ImageQuestionTransfer",
            "[$sourceTag] Starting thumbnail transfer file=${file.absolutePath} " +
                "quality=${pendingThumbnailQuality.label}/${pendingThumbnailQuality.sdkValue}",
        )
        CoroutineScope(Dispatchers.IO).launch {
            try {
                runCatching {
                    FileOutputStream(file, false).use { }
                }.onFailure { error ->
                    Log.e("AIHijack", "[$sourceTag] Failed to prepare thumbnail file: ${error.message}", error)
                }

                if (receivePictureThumbnail(file, sourceTag, permit)) {
                    Log.i(
                        "AIHijack",
                        "[$sourceTag] Thumbnail transfer complete: ${file.absolutePath} (${file.length()} bytes)",
                    )
                    withContext(Dispatchers.Main) {
                        flow().onImageReadyForQuestion(
                            imagePath = file.absolutePath,
                            source = ImageQuestionSource.FAST_PREVIEW,
                            transferDurationMs = System.currentTimeMillis() - startedAtMs,
                        )
                    }
                    return@launch
                }

                Log.w("AIHijack", "[$sourceTag] BLE preview did not complete")
                endWithoutPhoto(sourceTag, QuestionProblem.PHOTO_TRANSFER)
            } catch (error: Exception) {
                file.delete()
                Log.w("ImageQuestionTransfer", "[$sourceTag] Thumbnail transfer failed", error)
                endWithoutPhoto(sourceTag, QuestionProblem.PHOTO_TRANSFER)
            } finally {
                thumbnailRequestInProgress.set(false)
                GlassesSessionCoordinator.releaseBackgroundCommand(permit)
            }
        }
    }

    private suspend fun receivePictureThumbnail(
        file: File,
        sourceTag: String,
        permit: BackgroundGlassesCommandPermit,
    ): Boolean {
        check(GlassesSessionCoordinator.isBackgroundCommandActive(permit))
        val offer = photoFirstOffer
        photoFirstOffer = null
        val askStarted = java.util.concurrent.atomic.AtomicBoolean(false)
        fun openAsk(spoken: Boolean, why: String) {
            if (!askStarted.compareAndSet(false, true)) return
            Log.i("ImageQuestionAudio", "[$sourceTag] $why; opening the question window")
            env.runOnUiThread { flow().startParallelAudioQuestionIfEligible(spoken, settleMs = 0L) }
        }
        // Headset (SCO) mic, debug only: start it just before the photo's predicted end (sco_lead_ms).
        val leadMs = if (offer != null && !HeyCyanLinkTuning.bleMicrophone()) HeyCyanLinkTuning.scoLeadMs() else 0L
        // A headset route waits for the thumbnail (QuestionPhotoTransfers) unless the predictive lead opens it.
        val transferDone = if (leadMs > 0) ({}) else QuestionPhotoTransfers.begin()
        val image = try {
            HeyCyanThumbnailReceiver(
                valid = { GlassesSessionCoordinator.isBackgroundCommandActive(permit) },
                resume = HeyCyanLinkTuning.resumeFetch(),
                ahead = HeyCyanLinkTuning.packetsAhead(),
                onImage = { transferDone(); offer?.let { spoken -> openAsk(spoken, "Photo in") } },
                onProgress = if (offer != null && leadMs > 0) { received, total, msPerPacket ->
                    val remainingMs = (total - received) * msPerPacket
                    // Not before the count and pace are known; never with more than 15 packets left.
                    if (received >= 2 && total - received <= 15 && remainingMs <= leadMs) {
                        openAsk(offer, "Photo $received/$total, ~$remainingMs ms left (lead $leadMs ms)")
                    }
                } else null,
            ).receive()
        } finally {
            transferDone()
        }
        file.writeBytes(image)
        Log.i("ImageQuestionTransfer", "[$sourceTag] Ordered thumbnail fully decoded bytes=${image.size}")
        return true
    }

    /**
     * HeyCyan's 0x02 notification: the AI photo is ready on the glasses, after a capture the app
     * requested or a hardware AI-photo press. [payload] is the notification, for the log.
     */
    fun onHeyCyanPhotoReady(payload: ByteArray, isAiHijackEnabled: Boolean, showImageRequirementsWarning: () -> Boolean) {
        val appRequestedCapture = imageCaptureAwaitingNotification.get()
        // Live's dedicated listener delivers manual events even when this Activity
        // is stopped. A requested MainActivity capture retains precedence.
        if (!appRequestedCapture &&
            com.fersaiyan.cyanbridge.ai.live.GeminiLiveImageButtonRouter.isRegistered()
        ) return
        val sourceTag = pendingCaptureSourceTag ?: "hardware_image_button"
        Log.i(
            "ImageQuestionTransfer",
            "AI photo-ready notify source=$sourceTag awaiting=${imageCaptureAwaitingNotification.get()} " +
                "thumbnailInProgress=${thumbnailRequestInProgress.get()} " +
                "captureAgeMs=${System.currentTimeMillis() - pendingCaptureStartedAtMs} " +
                "payload=${payload.joinToString { (it.toInt() and 0xFF).toString() }}",
        )
        if (isAiHijackEnabled) {
            env.runOnUiThread {
                if (showImageRequirementsWarning()) {
                    imageCaptureAwaitingNotification.set(false)
                    pendingCaptureSourceTag = null
                    // The warning already said why; a capture the app requested must not leave its notification.
                    if (appRequestedCapture) endWithoutPhoto(sourceTag, why = null)
                    return@runOnUiThread
                }
                imageCaptureAwaitingNotification.set(false)
                pendingCaptureSourceTag = null
                if (appRequestedCapture) {
                    requestSelectedImageSource(sourceTag)
                } else {
                    // A hardware AI-photo press starts a complete image-question
                    // turn. It must not fall through to the 0x03 voice route.
                    handleGlassesImageButtonPressed(
                        triggerCapture = false,
                        sourceTag = sourceTag,
                        source = ImageQuestionSourcePolicy.defaultSource(),
                        thumbnailQuality = ImageQuestionSourcePolicy.defaultThumbnailQuality(),
                        offerSpokenQuestion = true,
                    )
                }
            }
        }
    }

    private companion object {
        const val TEST_PHOTO_TRANSFER_MS = 1_500L
    }
}
