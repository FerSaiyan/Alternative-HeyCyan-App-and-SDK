package com.fersaiyan.cyanbridge.shared.plugins.walkingaid

import com.fersaiyan.cyanbridge.plugins.walkingaid.CameraMotionEstimate
import com.fersaiyan.cyanbridge.plugins.walkingaid.ExploreAnnouncement
import com.fersaiyan.cyanbridge.plugins.walkingaid.ExploreObjectGroup
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidDirections
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidExploreEngine
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidHazardTracker
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidPacing
import com.fersaiyan.cyanbridge.plugins.walkingaid.WalkingAidWarningEngine
import com.fersaiyan.cyanbridge.plugins.walkingaid.WarningDecision
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectedObject
import com.fersaiyan.cyanbridge.plugins.walkingaid.vision.DetectionResult
import com.fersaiyan.cyanbridge.shared.glasses.GlassesVideoRefusal
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How a sentence ended. [REFUSED]: the system did not play it, so nobody heard it. */
enum class WalkingAidSpeech { SPOKEN, CUT_OFF, REFUSED }

interface WalkingAidVoice {
    /** Says [text], cutting off the running sentence with [flush]; returns when it ended. */
    suspend fun say(text: String, flush: Boolean): WalkingAidSpeech

    /** Cuts the running sentence off. */
    fun stop()
}

/** What Walking Aid says about itself. */
enum class WalkingAidNotice { SAFETY, STARTING, SEEING, CAMERA_LOST, CAMERA_BACK, PHOTOS_INSTEAD, PHOTOS_LOW_BATTERY, PHOTOS_CAMERA_STUCK, PAUSED }

/** The sentences, in the app language. */
interface WalkingAidWords {
    suspend fun notice(notice: WalkingAidNotice): String
    suspend fun warning(decision: WarningDecision, clockHour: Int?): String

    /** Lower case at the start; [WalkingAidSession] joins several. */
    suspend fun scene(group: ExploreObjectGroup, clockHour: Int?): String
}

data class WalkingAidSessionSettings(
    val mode: WalkingAidMode = WalkingAidMode.WALKING,
    /** "Speak descriptions aloud". Off: warnings only vibrate; what Walking Aid says about itself is always spoken. */
    val speak: Boolean = true,
    val safetyNotice: Boolean = true,
    val speechRate: Float = 1f,
    val fastNarration: Boolean = false,
    val announcementPauseMs: Long = 1_000L,
    val focus: String = "",
    val clockDirections: Boolean = false,
    val fovDegrees: Float = WalkingAidDirections.DEFAULT_HORIZONTAL_FOV_DEGREES,
    val photoIntervalMs: Long = 5_000L,
)

/**
 * A Walking Aid session between the camera and the voice (the logic of Android's WalkingAidService, without its
 * Android parts): tracks the detected objects, says hazard warnings at once, describes the scene in the gaps, and tells
 * the wearer whenever it cannot see. A picture only counts when it was analysed while still fresh, so a frozen video, a
 * failing detector and a lost link all end in the same spoken "I can't see".
 *
 * Everything runs on [scope]'s one thread.
 */
class WalkingAidSession(
    private val scope: CoroutineScope,
    private val voice: WalkingAidVoice,
    private val words: WalkingAidWords,
    private val settings: () -> WalkingAidSessionSettings,
    /** The assistant listens or answers: descriptions and news wait, hazard warnings do not. */
    private val assistantBusy: () -> Boolean,
    private val vibrate: () -> Unit,
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
    private val log: (String) -> Unit = {},
) {
    private class Held(val text: suspend () -> String, val kind: String, val queuedAtMs: Long, val expires: Boolean)

    private val tracker = WalkingAidHazardTracker()
    private val explore = WalkingAidExploreEngine()
    private val held = ArrayDeque<Held>()
    private var jobs = emptyList<Job>()
    private var warningJob: Job? = null

    private var walking = true
    private var photos = false
    private var paused = false

    /** Since when no usable picture has come. */
    private var quietSinceMs = 0L
    private var hasSeen = false

    /** The wearer was told that it cannot see (or could not be told) and not yet that it can again. */
    private var lost = false
    private var toldLostAtMs = 0L
    private var lastWarningAtMs = NEVER
    private var lastAssistantBusyAtMs = NEVER
    private var nextDescriptionAtMs = 0L

    var isRunning = false
        private set

    /** Pictures are being analysed now, as far as the wearer was told. */
    val isSeeing: Boolean get() = isRunning && hasSeen && !lost && !paused

    fun start(photos: Boolean) {
        if (isRunning) return
        val now = clock()
        isRunning = true
        this.photos = photos
        walking = settings().mode == WalkingAidMode.WALKING
        tracker.reset()
        explore.reset()
        explore.repeatAfterMs = WalkingAidExploreEngine.WALKING_REPEAT_MS.takeIf { walking }
        WalkingAidWarningEngine.reset()
        held.clear()
        paused = false
        hasSeen = false
        lost = false
        quietSinceMs = now
        lastWarningAtMs = NEVER
        lastAssistantBusyAtMs = NEVER
        nextDescriptionAtMs = 0L
        if (walking && settings().safetyNotice) hold(WalkingAidNotice.SAFETY)
        hold(WalkingAidNotice.STARTING)
        jobs = listOf(scope.launch { talk() }, scope.launch { watchCamera() })
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false
        jobs.forEach(Job::cancel)
        jobs = emptyList()
        warningJob?.cancel()
        warningJob = null
        held.clear()
        voice.stop()
        tracker.reset()
        explore.reset()
    }

    /** The video does not work, or not until the wearer does something ([refusal]): photos from now on. */
    fun photosInstead(refusal: GlassesVideoRefusal? = null) {
        if (!isRunning || photos) return
        photos = true
        quietSinceMs = clock()
        // A photo frames the scene differently: measured against the video, everything would seem to come closer.
        tracker.reset()
        val notice = when (refusal) {
            GlassesVideoRefusal.LOW_BATTERY -> WalkingAidNotice.PHOTOS_LOW_BATTERY
            GlassesVideoRefusal.CAMERA_STUCK -> WalkingAidNotice.PHOTOS_CAMERA_STUCK
            null -> WalkingAidNotice.PHOTOS_INSTEAD
        }
        hold(notice, kind = "photos")
    }

    /**
     * Nothing can be seen from now on (the app left the screen). Says so at once, also over the assistant, and returns
     * when it was said: the app may be frozen right after.
     */
    suspend fun pause() {
        if (!isRunning || paused) return
        paused = true
        lost = true
        held.clear()
        log("paused")
        if (speak(words.notice(WalkingAidNotice.PAUSED), flush = true) != WalkingAidSpeech.SPOKEN) vibrate()
    }

    /** The camera starts again; the first picture that is analysed says "I can see again". */
    fun resume() {
        if (!isRunning || !paused) return
        paused = false
        quietSinceMs = clock()
        toldLostAtMs = clock()
        tracker.reset()
        log("resumed")
        hold(WalkingAidNotice.STARTING)
    }

    /** Warnings may have gone unheard (a phone call took the speaker): the next picture says that it sees again. */
    fun unheard() {
        if (isRunning && hasSeen) lost = true
    }

    /** News that waits for a quiet moment and is dropped when it gets old (a bus sign). */
    fun news(text: suspend () -> String) {
        if (isRunning && !paused) enqueue(Held(text, "news", clock(), expires = true))
    }

    /**
     * An analysed picture: [detected] in it, how the camera turned since the last one, and when it was taken
     * ([clock]). Returns the objects with their tracks, for the sign reader.
     */
    fun onFrame(detected: List<DetectedObject>, motion: CameraMotionEstimate, capturedAtMs: Long): List<DetectedObject> {
        if (!isRunning || paused) return emptyList()
        val now = clock()
        val current = settings()
        val tracking = tracker.update(detected, capturedAtMs, motion)
        val result = DetectionResult(tracking.objects, tracking.clearedTrackIds)
        explore.update(result, capturedAtMs, now, motion)
        if (now - capturedAtMs > WalkingAidWarningEngine.MAX_WARNING_FRAME_AGE_MS) {
            log("picture ignored: ${now - capturedAtMs} ms old")
            return tracking.objects
        }
        seen(now)
        if (walking) {
            val decision = WalkingAidWarningEngine.evaluate(
                detection = result,
                depth = null,
                focusDescription = current.focus,
                frameTimestampMs = capturedAtMs,
                nowMs = now,
                sceneDescribed = current.speak,
            )
            if (decision.shouldWarn) warn(decision, current, now)
        }
        return tracking.objects
    }

    private fun seen(now: Long) {
        quietSinceMs = now
        if (hasSeen && !lost) return
        hold(if (hasSeen) WalkingAidNotice.CAMERA_BACK else WalkingAidNotice.SEEING)
        hasSeen = true
        lost = false
        log("sees")
    }

    private fun warn(decision: WarningDecision, current: WalkingAidSessionSettings, now: Long) {
        // Warnings come first: they cut the description off, which waits a moment and does not repeat them.
        lastWarningAtMs = now
        decision.label?.let { explore.heardInWarning(it, decision.position) }
        val urgent = decision.kind == "approaching" || decision.kind == "ground"
        if (urgent) vibrate()
        if (!current.speak) return
        warningJob = scope.launch {
            val text = words.warning(decision, clockHour(decision.position, decision.centerX, current))
            if (isRunning && speak(text, flush = true) == WalkingAidSpeech.REFUSED) {
                if (!urgent) vibrate()
                unheard()
            }
        }
    }

    /** Tells the wearer when no usable picture came for a while, and again every [REMIND_LOST_MS] while it lasts. */
    private suspend fun watchCamera() {
        while (true) {
            delay(WATCH_MS)
            val now = clock()
            // A question takes the photos meanwhile; paused, the wearer was told already.
            if (paused || photos && isAssistantBusy(now)) {
                quietSinceMs = now
                continue
            }
            val limit = when {
                !hasSeen -> CAMERA_START_MS
                photos -> 3 * settings().photoIntervalMs + PHOTO_LOST_EXTRA_MS
                else -> VIDEO_LOST_MS
            }
            if (now - quietSinceMs <= limit) continue
            if (lost && now - toldLostAtMs < REMIND_LOST_MS) continue
            lost = true
            toldLostAtMs = now
            log("sees nothing since ${now - quietSinceMs} ms")
            hold(WalkingAidNotice.CAMERA_LOST)
        }
    }

    // ── Speech: one sentence at a time; only warnings and the pause notice cut in ──

    private fun hold(notice: WalkingAidNotice, kind: String = if (notice == WalkingAidNotice.SAFETY) "safety" else "camera") =
        enqueue(Held({ words.notice(notice) }, kind, clock(), expires = false))

    /** The newest message of a kind replaces one still waiting: "I can't see" is over once it can see again. */
    private fun enqueue(message: Held) {
        held.removeAll { it.kind == message.kind }
        held.addLast(message)
    }

    /** A sentence the system never ends (its audio was taken away) must not silence everything after it. */
    private suspend fun speak(text: String, flush: Boolean): WalkingAidSpeech {
        val limitMs = SPEECH_BASE_MS + (text.length * SPEECH_MS_PER_CHAR / settings().speechRate.coerceIn(0.5f, 2f)).toLong()
        return withTimeoutOrNull(limitMs) { voice.say(text, flush) } ?: WalkingAidSpeech.REFUSED.also {
            log("a sentence did not end within $limitMs ms")
            voice.stop()
        }
    }

    private suspend fun talk() {
        while (true) {
            val now = clock()
            if (paused || isAssistantBusy(now) || now - lastWarningAtMs < WARNING_QUIET_MS) {
                delay(POLL_MS)
                continue
            }
            val message = held.removeFirstOrNull()
            when {
                message != null -> sayHeld(message, now)
                lost || !hasSeen || !settings().speak || now < nextDescriptionAtMs || !describe() -> delay(POLL_MS)
            }
        }
    }

    private suspend fun sayHeld(message: Held, now: Long) {
        if (message.expires && now - message.queuedAtMs > NEWS_MAX_AGE_MS) return
        if (speak(message.text(), flush = false) == WalkingAidSpeech.SPOKEN) return
        // Cut off by a warning, or not played: said again, unless there is newer news of its kind.
        if (!paused && held.none { it.kind == message.kind }) held.addFirst(message)
        delay(RETRY_MS)
    }

    /** Says the most important thing in view that was not said yet; false when there is nothing new. */
    private suspend fun describe(): Boolean {
        val current = settings()
        val groups = WalkingAidPacing.groupsPerUtterance(current.fastNarration, current.speechRate)
        val announcements = explore.nextAnnouncements(clock(), max = groups)
        if (announcements.isEmpty()) return false
        val sentences = announcements.map { words.scene(it.group, clockHour(it.group.position, it.centerX, current)) }
        val heard = sayScene(announcements, sentences, current)
        heard.forEach(explore::complete)
        val pause = if (heard.size == announcements.size) {
            WalkingAidPacing.pauseAfterSpeechMs(current.announcementPauseMs, current.fastNarration)
        } else {
            WalkingAidPacing.retryDelayMs(current.fastNarration)
        }
        nextDescriptionAtMs = clock() + pause
        return true
    }

    /** Speaks [sentences] as one; returns the groups the listener heard when it was cut off. */
    private suspend fun sayScene(
        announcements: List<ExploreAnnouncement>,
        sentences: List<String>,
        current: WalkingAidSessionSettings,
    ): List<ExploreAnnouncement> {
        val startedAt = clock()
        announcements.forEach(explore::markSaid)
        val text = sentences.joinToString(" ") { sentence -> sentence.replaceFirstChar { it.uppercase() } }
        // Started here: the voice must hold this sentence before anything below may stop it.
        val speech = scope.async(start = CoroutineStart.UNDISPATCHED) { speak(text, flush = false) }
        try {
            while (!speech.isCompleted) {
                withTimeoutOrNull(POLL_MS) { speech.join() }
                if (speech.isCompleted || lastWarningAtMs >= startedAt) continue
                // Do not finish describing what has left the view, or while someone asks a question.
                val outdated = lost || paused || !settings().speak || isAssistantBusy(clock()) || announcements.any { !explore.isCurrent(it, clock()) }
                if (outdated) voice.stop()
            }
        } finally {
            speech.cancel()
        }
        return when (speech.await()) {
            WalkingAidSpeech.SPOKEN -> announcements
            WalkingAidSpeech.REFUSED -> emptyList()
            WalkingAidSpeech.CUT_OFF -> announcements.take(WalkingAidPacing.sentencesHeard(sentences, clock() - startedAt, current.speechRate))
        }
    }

    private fun isAssistantBusy(now: Long): Boolean {
        if (assistantBusy()) lastAssistantBusyAtMs = now
        return now - lastAssistantBusyAtMs < ASSISTANT_HOLD_OFF_MS
    }

    private fun clockHour(position: String?, centerX: Float?, current: WalkingAidSessionSettings): Int? =
        centerX?.takeIf { current.clockDirections && position != "around" }?.let { WalkingAidDirections.clockHour(it, current.fovDegrees) }

    companion object {
        private const val NEVER = Long.MIN_VALUE / 2
        private const val POLL_MS = 100L
        private const val WATCH_MS = 500L
        private const val RETRY_MS = 500L
        private const val SPEECH_BASE_MS = 6_000L
        private const val SPEECH_MS_PER_CHAR = 150

        /** The first picture takes long: the glasses' Wi-Fi has to start and iOS may ask to join it. */
        const val CAMERA_START_MS = 25_000L
        const val VIDEO_LOST_MS = 5_000L
        const val PHOTO_LOST_EXTRA_MS = 5_000L
        const val REMIND_LOST_MS = 60_000L
        private const val NEWS_MAX_AGE_MS = 15_000L
        private const val ASSISTANT_HOLD_OFF_MS = 1_200L

        /** Quiet after a hazard warning before the scene description goes on. */
        private const val WARNING_QUIET_MS = 3_000L

    }
}
