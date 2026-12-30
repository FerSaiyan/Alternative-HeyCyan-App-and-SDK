package com.fersaiyan.cyanbridge.shared.media.video

import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionLease
import com.fersaiyan.cyanbridge.shared.glasses.GlassesVideoRefusal
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264AccessUnit
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoAnswer
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoNegotiator
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoProfile
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoRule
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
    data class Failed(val problem: LiveVideoProblem, val message: String? = null) : LiveVideoState {
        /** What the user has to do before the glasses give video again. */
        val refusal: GlassesVideoRefusal?
            get() = when (problem) {
                LiveVideoProblem.BATTERY_LOW -> GlassesVideoRefusal.LOW_BATTERY
                LiveVideoProblem.CAMERA_STUCK -> GlassesVideoRefusal.CAMERA_STUCK
                else -> null
            }
    }

    /** The glasses' camera and Wi-Fi are taken by the video, so a photo cannot be requested. */
    val holdsGlasses: Boolean get() = this is Starting || this is Playing || this == Reconnecting || this == Stopping
}

enum class LiveVideoProblem {
    /** The family's own message ([LiveVideoException]). */
    GLASSES,

    /** The glasses refuse video because of their battery; the message says so. */
    BATTERY_LOW,

    /** The glasses do not start live mode, also not at the second try; the message says what to do. */
    CAMERA_STUCK,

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

    /** Gemini Live wants the radio for its voice ([setQuiet]). */
    private val quiet = MutableStateFlow(false)

    /** Closing the stream was more trouble than help; for the rest of the session. */
    private val quietOff = MutableStateFlow(false)

    /** The stream is closed now for Gemini's voice. Nobody else may be watching. */
    private val isQuiet = combine(quiet, quietOff, _users) { wanted, off, users -> wanted && !off && users == setOf(LiveVideoUser.GEMINI_LIVE) }

    /** When the stream was last asked to come back after a quiet time; frames from before it are old. */
    var quietEndedAtMs: Long? = null
        private set

    private val _closedForVoice = MutableStateFlow(false)

    /** The stream is closed for Gemini's voice: no frame shows what the glasses see now. False once [quietEndedAtMs] is set. */
    val closedForVoice: StateFlow<Boolean> = _closedForVoice.asStateFlow()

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

    /**
     * While [on], only the stream is closed; live mode and the Wi-Fi stay, so it is back within a moment. [state] stays
     * [LiveVideoState.Playing]. Without effect while someone else uses the video.
     */
    fun setQuiet(on: Boolean) {
        quiet.value = on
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
        // At once: the end can wait for the glasses' reply to a changed video (LiveVideoNegotiator).
        _state.value = LiveVideoState.Stopping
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
        UsageAnalytics.recorder?.started(UsageFeature.LIVESTREAM)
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
        if (end is LiveVideoState.Failed) UsageAnalytics.recorder?.failed(UsageFeature.LIVESTREAM, end.problem.name)
        else UsageAnalytics.recorder?.ended(UsageFeature.LIVESTREAM)
        if (paused && end !is LiveVideoState.Failed && _users.value.isNotEmpty()) {
            _state.value = LiveVideoState.Paused
            return
        }
        _users.value = emptySet()
        source = null
        _state.value = end
    }

    private suspend fun runSession(glasses: GlassesLiveVideoSource): LiveVideoState {
        quiet.value = false
        quietOff.value = false
        quietEndedAtMs = null
        _closedForVoice.value = false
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
                is LiveVideoException -> LiveVideoState.Failed(error.problem, error.message)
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
        playStream(endpoint, VideoChoice(glasses))
    }

    /** Opens the stream, and again after a hiccup; gives up after [MAX_FAILURES] failures in a row. */
    private suspend fun playStream(endpoint: LiveVideoEndpoint, choice: VideoChoice): Nothing {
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
        var quietFailures = 0
        while (true) {
            val afterQuiet = isQuiet.first()
            if (afterQuiet) {
                _closedForVoice.value = true
                isQuiet.first { !it }
                quietEndedAtMs = clock()
                _closedForVoice.value = false
            }
            var reason: Throwable? = null
            var pictures = false
            for (url in urls) {
                val attempt = Attempt()
                try {
                    playOnce(url, endpoint.profile, attempt, choice)
                    reason = RtspException("The glasses ended the stream")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: QuietWanted) {
                    urls = listOf(url)
                    reason = null
                    pictures = attempt.pictures > 0
                    break
                } catch (other: OtherVideoWanted) {
                    PlatformLogger.i(TAG, "$url: ${other.message}; opening the stream again")
                    urls = listOf(url)
                    reason = null
                    break
                } catch (error: Exception) {
                    reason = error
                }
                PlatformLogger.w(TAG, "$url: ${reason.message} (${attempt.pictures} pictures)")
                val playingAt = attempt.firstPictureAt ?: continue
                pictures = true
                urls = listOf(url)
                if (clock() - playingAt >= STABLE_MS) failures = 0
                break
            }
            if (pictures) quietFailures = 0
            if (reason == null) continue
            choice.forget()
            if (afterQuiet && !pictures && ++quietFailures >= MAX_QUIET_FAILURES) {
                PlatformLogger.w(TAG, "The glasses do not stream again after quiet times; the video stays open")
                quietOff.value = true
            }
            // No picture with the video that was asked for: once more with the glasses' own, in the same start.
            if (!pictures && choice.giveUp()) continue
            if (++failures >= MAX_FAILURES) throw LiveVideoFailure(LiveVideoProblem.NO_VIDEO, "gave up: ${reason?.message}")
            if (_state.value is LiveVideoState.Playing) _state.value = LiveVideoState.Reconnecting
            delay(RETRY_MS)
        }
    }

    private class Attempt {
        var firstPictureAt: Long? = null
        var pictures = 0L
    }

    /** Which video the glasses are asked for during one session. */
    private inner class VideoChoice(private val glasses: GlassesLiveVideoSource) {
        /** What the glasses streamed before the first request; null: never changed. */
        private var own: LiveVideoProfile? = null
        private var asking = true
        private var gaveUp = false

        /** What the stream was changed to; a stream reopened after a quiet time still has it. */
        private var applied: LiveVideoProfile? = null

        fun forget() {
            applied = null
        }

        /** The profile for the present users; null: the glasses' own video. */
        fun wanted(users: Set<LiveVideoUser>): LiveVideoProfile? {
            if (!asking || gaveUp) return null
            val user = LiveVideoRule.leadingUser(users) ?: return null
            return LiveVideoRule.profileFor(user)?.takeIf { glasses.asksVideoFor(user) }
        }

        /** Asks for it; returns what the stream was changed to, or null for the glasses' own video. */
        suspend fun apply(url: String, profile: LiveVideoProfile?): LiveVideoProfile? {
            val negotiator = LiveVideoNegotiator(openSocket) { PlatformLogger.i(TAG, it) }
            if (gaveUp) {
                own?.let { negotiator.ask(url, it) }
                own = null
                return null
            }
            if (profile == null) return null
            if (profile == applied) return profile
            val answer = negotiator.ask(url, profile)
            DiagnosticEvents.info(
                DiagnosticSubsystem.LIVE, "Glasses live video control",
                mapOf("wanted" to profile.encode(), "answer" to if (answer is LiveVideoAnswer.Streaming) answer.now.encode() else answer.toString()),
            )
            if (answer !is LiveVideoAnswer.Streaming) {
                asking = false
                return null
            }
            if (own == null) own = answer.before
            return profile.takeIf { it.sameStreamAs(answer.now) }.also { applied = it }
        }

        /** True once, when the stream was changed: from now on the glasses' own video. */
        fun giveUp(): Boolean {
            if (gaveUp || own == null) return false
            PlatformLogger.w(TAG, "No picture with the video that was asked for; back to the glasses' own")
            gaveUp = true
            return true
        }
    }

    private class QuietWanted : Exception("the stream closes for Gemini's voice")

    /** Someone who needs another video joined while the stream ran. */
    private class OtherVideoWanted(profile: LiveVideoProfile) : Exception("${profile.encode()} is wanted now")

    private suspend fun playOnce(url: String, profile: LiveVideoStreamProfile, attempt: Attempt, choice: VideoChoice) {
        // Read before the stream opens: someone may join while it does.
        val before = _users.value
        val asked = choice.wanted(before)
        val changed = choice.apply(url, asked)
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
            coroutineScope {
                val watch = launch {
                    launch {
                        isQuiet.first { it }
                        throw QuietWanted()
                    }
                    launch {
                        // Only a user who joined: when one leaves, the stream stays as it is for the others.
                        val other = _users.map { users -> choice.wanted(users)?.takeIf { it != asked && (users - before).isNotEmpty() } }.first { it != null }
                        throw OtherVideoWanted(other!!)
                    }
                    if (changed != null) {
                        delay(FIRST_PICTURE_LIMIT_MS)
                        if (attempt.firstPictureAt == null) throw RtspException("No picture within ${FIRST_PICTURE_LIMIT_MS / 1000} s at ${changed.encode()}")
                    }
                }
                client.play { picture -> onPicture(picture, profile, attempt, openedAt) }
                watch.cancel()
            }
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
        if (_state.value != playing) {
            _state.value = playing
            UsageAnalytics.recorder?.succeeded(UsageFeature.LIVESTREAM, stays = true)
        }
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
        /** Times in a row that the stream did not come back after a quiet time. */
        const val MAX_QUIET_FAILURES = 3
        /** Video that ran this long starts a new count of failures. */
        const val STABLE_MS = 30_000L
        const val LEASE_CHECK_MS = 1_000L
        /** With a video that was asked for; the glasses' own video keeps the longer stall limit. */
        const val FIRST_PICTURE_LIMIT_MS = 6_000L
    }
}
