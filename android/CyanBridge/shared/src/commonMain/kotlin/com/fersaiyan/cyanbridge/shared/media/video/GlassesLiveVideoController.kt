package com.fersaiyan.cyanbridge.shared.media.video

import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionLease
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264AccessUnit
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspClient
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspClientOptions
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspException
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspSocket
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Who needs the glasses' video. It runs while at least one of them does. */
enum class LiveVideoUser { PREVIEW, GEMINI_LIVE, WALKING_AID }

sealed interface LiveVideoState {
    data object Idle : LiveVideoState
    data class Starting(val step: LiveVideoStep) : LiveVideoState

    /** The stream is open; [width] x [height] is the camera's picture before the profile's rotation. */
    data class Playing(val width: Int, val height: Int, val profile: LiveVideoStreamProfile) : LiveVideoState
    data object Reconnecting : LiveVideoState
    data object Stopping : LiveVideoState

    /** Closed because the app left the screen; starts again when it comes back. */
    data object Paused : LiveVideoState
    data class Failed(val problem: LiveVideoProblem, val message: String? = null) : LiveVideoState

    /** The glasses' camera and Wi-Fi are taken by the video, so a photo cannot be requested. */
    val holdsGlasses: Boolean get() = this is Starting || this is Playing || this == Reconnecting || this == Stopping
}

enum class LiveVideoProblem {
    /** The family's own message ([LiveVideoException]). */
    GLASSES,

    /** Media sync, an update or another feature has the glasses. */
    BUSY,

    /** The glasses never finished starting live mode. */
    START_TIMEOUT,

    /** The glasses disconnected or something else took them while the video ran. */
    INTERRUPTED,

    /** The network is there but no video came, or it stopped and did not come back. */
    NO_VIDEO,
}

/** Decodes and shows the pictures. Called on the controller's worker, one call at a time. */
interface LiveVideoSink {
    fun onOpened(endpoint: LiveVideoEndpoint)
    fun onPicture(picture: H264AccessUnit)

    /** No more pictures of this session; drop the decoder and the last frame. */
    fun onClosed()
}

/**
 * The one live video session of the selected glasses, shared by the preview, Gemini Live and Walking Aid. Takes the
 * exclusive glasses session, asks the family for its stream ([GlassesLiveVideoSource]), plays it, reopens it after a
 * hiccup, and always takes the glasses out of live mode at the end. [scope] is the caller's thread (main); the family's
 * calls run on [glassesDispatcher] (main), the stream on [worker], which must not run two tasks at once.
 */
class GlassesLiveVideoController(
    private val scope: CoroutineScope,
    private val glassesDispatcher: CoroutineDispatcher,
    private val worker: CoroutineDispatcher,
    private val openSocket: () -> RtspSocket,
    private val sink: LiveVideoSink,
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
) {
    private val _state = MutableStateFlow<LiveVideoState>(LiveVideoState.Idle)
    val state: StateFlow<LiveVideoState> = _state.asStateFlow()

    private val _users = MutableStateFlow<Set<LiveVideoUser>>(emptySet())
    val users: StateFlow<Set<LiveVideoUser>> = _users.asStateFlow()

    private var source: GlassesLiveVideoSource? = null
    private var paused = false
    private var job: Job? = null

    /** [user] wants the video of [glasses]. Joins a running session of the same glasses. */
    fun start(user: LiveVideoUser, glasses: GlassesLiveVideoSource) {
        if (source != null && source !== glasses) stopAll("other glasses")
        source = glasses
        _users.value += user
        when {
            paused -> _state.value = LiveVideoState.Paused
            job?.isActive != true -> launchSession(glasses)
        }
    }

    fun stop(user: LiveVideoUser) {
        if (user !in _users.value) return
        _users.value -= user
        if (_users.value.isEmpty()) stopAll("no user left")
    }

    /** The glasses disconnected or were changed: the video ends for everyone and does not come back by itself. */
    fun stopAll(reason: String) {
        _users.value = emptySet()
        source = null
        val running = job
        if (running == null || running.isCompleted) {
            _state.value = LiveVideoState.Idle
            return
        }
        PlatformLogger.i(TAG, "Live video stopping: $reason")
        running.cancel()
    }

    /** The app left the screen: iOS takes the decoder away and may freeze the app, so the glasses are released. */
    suspend fun pause() {
        if (paused) return
        paused = true
        val running = job?.takeIf { it.isActive } ?: return
        PlatformLogger.i(TAG, "Live video pausing: the app left the screen")
        running.cancel()
        running.join()
    }

    fun resume() {
        if (!paused) return
        paused = false
        val glasses = source ?: return
        if (_users.value.isNotEmpty() && job?.isActive != true) launchSession(glasses)
    }

    /** True once pictures run; false when it failed, ended or [timeoutMs] passed. */
    suspend fun awaitPlaying(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) {
        // The state of an earlier session is still there until the new one starts.
        state.first { it is LiveVideoState.Playing || (_users.value.isEmpty() && !it.holdsGlasses) }
    } is LiveVideoState.Playing

    private fun launchSession(glasses: GlassesLiveVideoSource) {
        val previous = job
        _state.value = LiveVideoState.Starting(LiveVideoStep.STARTING_GLASSES)
        // ATOMIC: a stop in the same turn must still run the ending below.
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        job = scope.launch(start = CoroutineStart.ATOMIC) {
            val self = currentCoroutineContext()[Job]
            var end: LiveVideoState = LiveVideoState.Idle
            try {
                withContext(NonCancellable) { previous?.join() }
                end = withContext(worker) { runSession(glasses) }
            } finally {
                // A newer session is waiting for this one: the state is its own.
                if (job === self) onSessionEnded(end)
            }
        }
    }

    private fun onSessionEnded(end: LiveVideoState) {
        if (paused && end !is LiveVideoState.Failed && _users.value.isNotEmpty()) {
            _state.value = LiveVideoState.Paused
            return
        }
        _users.value = emptySet()
        source = null
        _state.value = end
    }

    private suspend fun runSession(glasses: GlassesLiveVideoSource): LiveVideoState {
        val lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.LIVE_PREVIEW)
            ?: return LiveVideoState.Failed(LiveVideoProblem.BUSY)
        _state.value = LiveVideoState.Starting(LiveVideoStep.STARTING_GLASSES)
        var failure: LiveVideoState.Failed? = null
        try {
            playUntilStopped(glasses, lease)
        } catch (error: Throwable) {
            // A time limit inside the family's code is a failure, not a stop.
            if (error is CancellationException) currentCoroutineContext().ensureActive()
            failure = when (error) {
                is LiveVideoFailure -> LiveVideoState.Failed(error.problem)
                is LiveVideoException -> LiveVideoState.Failed(LiveVideoProblem.GLASSES, error.message)
                else -> LiveVideoState.Failed(LiveVideoProblem.NO_VIDEO)
            }
            DiagnosticEvents.warn(
                DiagnosticSubsystem.LIVE, "Glasses live video failed",
                mapOf("problem" to failure.problem.name, "reason" to ((error as? LiveVideoException)?.detail ?: error.message).orEmpty()),
            )
            PlatformLogger.w(TAG, "Live video failed (${failure.problem}): ${error.message} ${(error as? LiveVideoException)?.detail.orEmpty()}")
        } finally {
            withContext(NonCancellable) {
                _state.value = LiveVideoState.Stopping
                sink.onClosed()
                val closed = withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
                    runCatching { withContext(glassesDispatcher) { glasses.close() } }.onFailure { PlatformLogger.w(TAG, "Ending live mode failed: ${it.message}") }
                    true
                }
                if (closed == null) PlatformLogger.w(TAG, "The glasses did not leave live mode within $CLOSE_TIMEOUT_MS ms")
                GlassesSessionCoordinator.release(lease)
            }
        }
        return failure ?: LiveVideoState.Idle
    }

    private suspend fun playUntilStopped(glasses: GlassesLiveVideoSource, lease: GlassesSessionLease): Nothing = coroutineScope {
        launch {
            // A disconnect clears every lease; whoever takes the next one must find the glasses free.
            while (GlassesSessionCoordinator.isActive(lease)) delay(LEASE_CHECK_MS)
            throw LiveVideoFailure(LiveVideoProblem.INTERRUPTED, "the exclusive glasses session was taken away")
        }
        val startedAt = clock()
        val endpoint = withTimeoutOrNull(START_TIMEOUT_MS) {
            withContext(glassesDispatcher) { glasses.open { step -> _state.value = LiveVideoState.Starting(step) } }
        } ?: throw LiveVideoFailure(LiveVideoProblem.START_TIMEOUT, "no stream address within $START_TIMEOUT_MS ms")
        PlatformLogger.i(TAG, "Live mode on after ${clock() - startedAt} ms: ${endpoint.urls.first()} (${endpoint.urls.size} address(es)), ${endpoint.network}, Wi-Fi ${endpoint.ssid ?: "-"}")
        launch(glassesDispatcher) { throw glasses.awaitFailure() }
        endpoint.heartbeatIntervalMs?.let { interval ->
            launch(glassesDispatcher) {
                while (true) {
                    delay(interval)
                    try {
                        glasses.heartbeat()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        PlatformLogger.w(TAG, "Live heartbeat failed: ${error.message}")
                    }
                }
            }
        }
        sink.onOpened(endpoint)
        playStream(endpoint)
    }

    /** Opens the stream, and again after a hiccup; gives up after [MAX_FAILURES] failures in a row. */
    private suspend fun playStream(endpoint: LiveVideoEndpoint): Nothing {
        _state.value = LiveVideoState.Starting(LiveVideoStep.OPENING_STREAM)
        endpoint.incoming?.let { incoming ->
            // The glasses reconnect to the same receiver by themselves; when it gives up there is nothing to open again.
            val attempt = Attempt()
            val startedAt = clock()
            try {
                incoming.play { picture -> onPicture(picture, endpoint.profile, attempt, startedAt) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                throw LiveVideoFailure(LiveVideoProblem.NO_VIDEO, "${error.message} (${attempt.pictures} pictures)")
            }
        }
        var urls = endpoint.urls
        var failures = 0
        while (true) {
            var reason: Throwable? = null
            for (url in urls) {
                val attempt = Attempt()
                try {
                    playOnce(url, endpoint.profile, attempt)
                    reason = RtspException("The glasses ended the stream")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    reason = error
                }
                PlatformLogger.w(TAG, "$url: ${reason.message} (${attempt.pictures} pictures)")
                val playingAt = attempt.firstPictureAt ?: continue
                urls = listOf(url)
                if (clock() - playingAt >= STABLE_MS) failures = 0
                break
            }
            if (++failures >= MAX_FAILURES) throw LiveVideoFailure(LiveVideoProblem.NO_VIDEO, "gave up: ${reason?.message}")
            if (_state.value is LiveVideoState.Playing) _state.value = LiveVideoState.Reconnecting
            delay(RETRY_MS)
        }
    }

    private class Attempt {
        var firstPictureAt: Long? = null
        var pictures = 0L
    }

    private suspend fun playOnce(url: String, profile: LiveVideoStreamProfile, attempt: Attempt) {
        val socket = openSocket()
        val client = RtspClient(
            socket = socket,
            url = url,
            options = RtspClientOptions(
                playRange = profile.playRange,
                appendTrackControl = profile.appendTrackControl,
                stallTimeoutMs = profile.stallTimeoutMs,
            ),
            log = { PlatformLogger.i(TAG, it) },
            clock = clock,
        )
        try {
            val openedAt = clock()
            client.open()
            client.play { picture -> onPicture(picture, profile, attempt, openedAt) }
        } finally {
            withContext(NonCancellable) {
                client.teardown()
                client.close()
            }
        }
    }

    private fun onPicture(picture: H264AccessUnit, profile: LiveVideoStreamProfile, attempt: Attempt, openedAt: Long) {
        if (attempt.firstPictureAt == null) {
            attempt.firstPictureAt = clock()
            DiagnosticEvents.info(DiagnosticSubsystem.LIVE, "Glasses live video playing", mapOf("size" to picture.parameterSets.size.toString()))
            PlatformLogger.i(TAG, "First keyframe after ${clock() - openedAt} ms: ${picture.parameterSets.size}")
        }
        attempt.pictures++
        val size = picture.parameterSets.size
        val playing = LiveVideoState.Playing(size?.width ?: 0, size?.height ?: 0, profile)
        if (_state.value != playing) _state.value = playing
        sink.onPicture(picture)
    }

    private class LiveVideoFailure(val problem: LiveVideoProblem, message: String) : Exception(message)

    private companion object {
        const val TAG = "GlassesLiveVideo"
        /** Includes the user answering iOS's questions about the network. */
        const val START_TIMEOUT_MS = 200_000L
        const val CLOSE_TIMEOUT_MS = 20_000L
        const val MAX_FAILURES = 4
        const val RETRY_MS = 1_000L
        /** Video that ran this long starts a new count of failures. */
        const val STABLE_MS = 30_000L
        const val LEASE_CHECK_MS = 1_000L
    }
}
