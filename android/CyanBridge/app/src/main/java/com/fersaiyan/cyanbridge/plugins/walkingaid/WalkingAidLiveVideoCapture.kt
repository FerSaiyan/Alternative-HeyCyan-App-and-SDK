package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import android.graphics.Bitmap
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueLivePreviewManager
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager
import com.fersaiyan.cyanbridge.devices.mentra.MentraLivePreviewManager
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager
import com.fersaiyan.cyanbridge.devices.moyoung.moyoungLivePreview
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsLivePreviewManager
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager
import com.fersaiyan.cyanbridge.media.rtsp.GlassesLiveConnection
import com.fersaiyan.cyanbridge.media.rtsp.LibVlcLivePreviewManager
import com.fersaiyan.cyanbridge.media.rtsp.QuietVideo
import com.fersaiyan.cyanbridge.devices.metarayban.MetaRaybanManager
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.ota.HeyCyanLive
import com.fersaiyan.cyanbridge.ota.LivePreviewManager
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.VisionFrame
import com.fersaiyan.cyanbridge.shared.glasses.GlassesVideoRefusal
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

private const val VIDEO_START_MS = 60_000L
private const val VIDEO_STALL_MS = 15_000L

/** The glasses give no video until the user acts on [reason]; [message] says so in the app's language. */
internal class GlassesVideoRefusedException(val reason: GlassesVideoRefusal, message: String) : IOException(message)

/**
 * Throws once the glasses send no pictures for [VIDEO_STALL_MS]; the first check comes after [VIDEO_START_MS], which
 * includes the transport's start. Time without pictures counts from the end of quiet video at the earliest
 * ([sinceQuietMs]: 0 during it, null without any).
 */
internal suspend fun failWhenVideoStops(
    featureName: String,
    clockMs: () -> Long,
    lastFrameAtMs: () -> Long,
    sinceQuietMs: () -> Long?,
): Nothing {
    delay(VIDEO_START_MS)
    while (true) {
        val missingMs = minOf(clockMs() - lastFrameAtMs(), sinceQuietMs() ?: Long.MAX_VALUE)
        if (missingMs > VIDEO_STALL_MS) {
            throw IOException("Glasses video stopped delivering frames. Reconnect and restart $featureName.")
        }
        delay(1_000)
    }
}

/** Owns a continuous camera session until cancellation; never takes an existing preview. */
internal class WalkingAidLiveVideoCapture(
    private val context: Context,
    /** Who the video is for; decides what HeyCyan glasses stream. */
    private val user: LiveVideoUser,
    private val heyCyanFactory: () -> LivePreviewManager = { LivePreviewManager(context) },
    private val eyevueFactory: () -> EyevueLivePreviewManager = {
        EyevueLivePreviewManager(context, EyevueManager.getInstance(context))
    },
    private val mentraFactory: () -> LibVlcLivePreviewManager = { MentraLivePreviewManager(context) },
    private val tuneBudsFactory: () -> LibVlcLivePreviewManager = {
        TuneBudsLivePreviewManager(context, TuneBudsManager.getInstance(context))
    },
    private val moyoungFactory: () -> LibVlcLivePreviewManager = {
        moyoungLivePreview(context, MoyoungW620Manager.getInstance(context))
    },
    /** Gemini Live: closes the glasses' video while Gemini speaks; no frames are expected then. */
    private val quietVideo: QuietVideo? = null,
) {
    /** Names the feature in user-facing errors. */
    private val featureName = if (user == LiveVideoUser.GEMINI_LIVE) "Gemini Live" else "Walking Aid"

    suspend fun collect(mode: WalkingAidVideoMode, onFrame: (VisionFrame) -> Unit) = coroutineScope {
        val lastFrameAt = AtomicLong(System.currentTimeMillis())
        var index = 0
        val deliver: (Bitmap) -> Unit = deliver@{ bitmap ->
            if (quietVideo?.onPicture() == false) {
                bitmap.recycle()
                return@deliver
            }
            val now = System.currentTimeMillis()
            lastFrameAt.set(now)
            if (index == 0 || index % 100 == 0) {
                android.util.Log.i("GlassesLiveVideo", "$featureName ${mode.name} frame #$index ${bitmap.width}x${bitmap.height}")
            }
            if (isActive) onFrame(VisionFrame(bitmap, timestampMs = now, captureIndex = index++))
            else bitmap.recycle()
        }
        val watchdog = launch {
            failWhenVideoStops(featureName, System::currentTimeMillis, lastFrameAt::get) { quietVideo?.sinceQuietMs }
        }
        try {
            val testClip = WalkingAidTestHooks.videoPath?.takeIf { WalkingAidTestHooks.videoActive }
            if (testClip != null) collectTestClip(testClip, deliver) else when (mode) {
                WalkingAidVideoMode.HEYCYAN_VIDEO -> collectHeyCyan(deliver)
                WalkingAidVideoMode.EYEVUE_VIDEO -> collectEyevue(deliver)
                WalkingAidVideoMode.META_VIDEO -> collectMeta(deliver)
                WalkingAidVideoMode.MENTRA_VIDEO -> collectVlc(mentraFactory, "Mentra Live", deliver)
                WalkingAidVideoMode.TUNEBUDS_VIDEO -> collectVlc(tuneBudsFactory, "TuneBuds", deliver)
                WalkingAidVideoMode.MOYOUNG_VIDEO -> collectVlc(moyoungFactory, "MoYoung", deliver)
                WalkingAidVideoMode.PERIODIC_PHOTOS -> error("Select a live video source")
            }
        } catch (timeout: TimeoutCancellationException) {
            throw IOException("Timed out starting or stopping glasses video. Reconnect and try again.", timeout)
        } finally { watchdog.cancel() }
    }

    /** Debug builds only ([WalkingAidTestHooks.videoPath]): a recorded clip through the same headless LibVLC output. */
    private suspend fun collectTestClip(path: String, onFrame: (Bitmap) -> Unit): Unit = withContext(Dispatchers.Main.immediate) {
        val lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.LIVE_PREVIEW)
            ?: throw IOException("Stop the current glasses transport before starting $featureName video.")
        val connection = object : GlassesLiveConnection {
            override suspend fun open(onStatus: (String, String) -> Unit): String = android.net.Uri.fromFile(java.io.File(path)).toString()
            override suspend fun close() = Unit
        }
        var manager: LibVlcLivePreviewManager? = null
        val finished = CompletableDeferred<Unit>()
        try {
            val activeManager = LibVlcLivePreviewManager(
                context, connection, deviceName = "Test clip", tag = "WalkingAidTestClip", frameRotationDegrees = 0f,
            ).also { manager = it }
            activeManager.startFrames(onFrame) { finished.complete(Unit) }
            finished.await()
            throw IOException(activeManager.uiState.value.detail.ifBlank { "Test clip ended" })
        } finally {
            withContext(NonCancellable) {
                try {
                    manager?.stopAndJoin()
                } finally {
                    manager?.release()
                    GlassesSessionCoordinator.release(lease)
                }
            }
        }
    }

    private suspend fun collectHeyCyan(onFrame: (Bitmap) -> Unit): Unit = withContext(Dispatchers.Main.immediate) {
        val lease = HeyCyanLive.acquireGlasses()
            ?: throw IOException("Stop the current glasses transport before starting $featureName video.")
        var manager: LivePreviewManager? = null
        val finished = CompletableDeferred<Unit>()
        try {
            val activeManager = heyCyanFactory().also { manager = it }
            activeManager.startFrames(onFrame, user, quietVideo) { finished.complete(Unit) }
            finished.await()
            val detail = activeManager.uiState.value.detail
            activeManager.refusal?.let { throw GlassesVideoRefusedException(it, detail) }
            throw IOException(detail.ifBlank { "HeyCyan video stopped" })
        } finally {
            withContext(NonCancellable) {
                try {
                    manager?.stopAndJoin()
                } finally {
                    manager?.release()
                    GlassesSessionCoordinator.release(lease)
                }
            }
        }
    }

    private suspend fun collectEyevue(onFrame: (Bitmap) -> Unit): Unit = withContext(Dispatchers.Main.immediate) {
        val lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.LIVE_PREVIEW)
            ?: throw IOException("Stop the current glasses transport before starting $featureName video.")
        var manager: EyevueLivePreviewManager? = null
        val finished = CompletableDeferred<Unit>()
        try {
            val activeManager = eyevueFactory().also { manager = it }
            activeManager.startFrames(onFrame, quietVideo) { finished.complete(Unit) }
            finished.await()
            throw IOException(activeManager.uiState.value.detail.ifBlank { "Eyevue video stopped" })
        } finally {
            withContext(NonCancellable) {
                try {
                    manager?.stopAndJoin()
                } finally {
                    manager?.release()
                    GlassesSessionCoordinator.release(lease)
                }
            }
        }
    }

    /** Glasses whose video plays through the shared LibVLC preview (Mentra Live, TuneBuds, MoYoung). */
    private suspend fun collectVlc(
        factory: () -> LibVlcLivePreviewManager,
        deviceName: String,
        onFrame: (Bitmap) -> Unit,
    ): Unit = withContext(Dispatchers.Main.immediate) {
        val lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.LIVE_PREVIEW)
            ?: throw IOException("Stop the current glasses transport before starting $featureName video.")
        var manager: LibVlcLivePreviewManager? = null
        val finished = CompletableDeferred<Unit>()
        try {
            val activeManager = factory().also { manager = it }
            activeManager.startFrames(onFrame, quietVideo) { finished.complete(Unit) }
            finished.await()
            throw IOException(activeManager.uiState.value.detail.ifBlank { "$deviceName video stopped" })
        } finally {
            withContext(NonCancellable) {
                try {
                    manager?.stopAndJoin()
                } finally {
                    manager?.release()
                    GlassesSessionCoordinator.release(lease)
                }
            }
        }
    }

    private suspend fun collectMeta(onFrame: (Bitmap) -> Unit): Unit = withContext(Dispatchers.Main.immediate) {
        val manager = MetaRaybanManager.getInstance(context)
        if (!manager.isInitialized.value) manager.initialize()
        if (!manager.awaitCameraReady()) throw IOException("Connect and register the glasses in Meta AI first.")
        val authorized = CompletableDeferred<Unit>()
        manager.checkCameraPermission(
            { authorized.complete(Unit) },
            { authorized.completeExceptionally(IOException("Authorize the glasses camera in Meta setup first.")) },
            { authorized.completeExceptionally(IOException(it)) },
        )
        withTimeout(20_000) { authorized.await() }
        check(GlassesSessionCoordinator.currentSession() == null &&
            manager.deviceSessionState.value == MetaRaybanManager.DeviceSessionState.IDLE) {
            "Stop the current Meta preview or glasses transport before starting Walking Aid video."
        }
        val started = CompletableDeferred<Unit>()
        val failure = CompletableDeferred<Unit>()
        try {
            manager.startSession(
                onSuccess = {
                    manager.startStreaming(
                        onFrame, { started.complete(Unit) },
                        { failure.completeExceptionally(IOException(it)); started.completeExceptionally(IOException(it)) },
                    )
                },
                onError = { failure.completeExceptionally(IOException(it)); started.completeExceptionally(IOException(it)) },
            )
            withTimeout(30_000) { started.await() }
            coroutineScope {
                launch {
                    manager.isStreaming.first { !it }
                    failure.completeExceptionally(IOException("Meta camera stream stopped. Reconnect in Meta AI."))
                }
                failure.await()
            }
        } finally {
            withContext(NonCancellable) {
                manager.stopSession()
                withTimeout(10_000) {
                    manager.deviceSessionState.first { it == MetaRaybanManager.DeviceSessionState.IDLE }
                }
            }
        }
    }
}
