package com.fersaiyan.cyanbridge.shared.live

/**
 * Chooses how a photo question goes out: as one ordered `clientContent` turn (image, then text) or
 * as the realtime frame + [LiveSessionPolicy.IMAGE_INGEST_WAIT_MS] wait + text turn. Port of
 * Android 2.6.0's `GeminiLiveImageTurns` (app/.../ai/live/GeminiLiveImageTurns.kt).
 *
 * The single turn is used on direct Google sessions (every mode with a direct token; measured to
 * answer from the image with no wait) for an image up to [DIRECT_MAX_IMAGE_BYTES], and on an old
 * proxy connection whose server announced [LiveServerEvent.ProxyCapabilities] (asked with
 * `client_turns=image`) for an image within the announced size. If a connection closes as refused
 * (1008 "Unsupported Live message", or 1007 invalid argument from Google) while a single turn is
 * unanswered, single turns are switched off for the rest of the process ([Rejection.PROCESS]).
 */
class LiveImageTurns(private val rejection: Rejection = Rejection.PROCESS) {
    /** Process-wide memory of a refused single turn; tests pass their own instance. */
    class Rejection {
        var rejected: Boolean = false
            internal set

        companion object {
            val PROCESS = Rejection()
        }
    }

    private var maxImageBytes: Int = 0
    private var awaitingAnswer = false

    /** Whether the next connection should ask the proxy for its capabilities. */
    val requestCapabilities: Boolean get() = !rejection.rejected

    /**
     * A new socket. A [direct] Google session accepts single turns at once; a proxy is unknown
     * until it announces its capabilities.
     */
    fun onConnecting(direct: Boolean = false) {
        maxImageBytes = if (direct) DIRECT_MAX_IMAGE_BYTES else 0
        awaitingAnswer = false
    }

    /**
     * Whether this connection takes an image inside `clientContent` (a single turn, or a labelled
     * per-turn still): direct sessions, or a proxy that announced it, for an image within the size.
     */
    fun acceptsClientImage(imageBytes: Int): Boolean = !rejection.rejected && imageBytes in 1..maxImageBytes

    fun onCapabilities(event: LiveServerEvent.ProxyCapabilities) {
        maxImageBytes = if (event.clientImageTurns && event.maxImagesPerTurn >= 1) event.maxImageBytes.coerceAtLeast(0) else 0
    }

    /** True when [imageBytes] and its non-blank prompt can go as one ordered client turn. */
    fun useSingleTurn(imageBytes: Int, hasPrompt: Boolean): Boolean =
        hasPrompt && !rejection.rejected && imageBytes in 1..maxImageBytes

    fun onSingleTurnSent() {
        awaitingAnswer = true
    }

    /** Any model output after a single turn shows the server accepted it. */
    fun onModelResponse() {
        awaitingAnswer = false
    }

    /** Returns true when this close means the server refused the single turn. */
    fun onSocketClosed(code: Int?, reason: String?): Boolean {
        val refused = awaitingAnswer && (
            (code == 1008 && reason.orEmpty().contains("Unsupported Live message", ignoreCase = true)) || code == 1007
            )
        awaitingAnswer = false
        maxImageBytes = 0
        if (refused) rejection.rejected = true
        return refused
    }

    companion object {
        /** Larger photos on a direct session keep the frame + wait + text path. */
        const val DIRECT_MAX_IMAGE_BYTES = 2_000_000
    }
}

/**
 * Keeps a turn's trailing silence away from Gemini's server VAD while a fresh photo for that turn
 * is pending, so the turn is not finalized without its image. Nothing is ever delayed while the
 * user speaks: while a hold is armed ([defer]) every voiced chunk streams at once, and only quiet
 * chunks are held. A voiced chunk first sends the quiet chunks held before it (a pause inside the
 * sentence arrives as a short burst). Once the photo is queued ([onFrameQueued]) the hold still
 * lasts [ingestMarginMs], because Gemini needs that long to take in a frame before the turn may
 * end. Without a hold, audio streams as captured. Port of Android 2.6.0's
 * `GeminiLiveVisualAudioHold` (app/.../ai/live/GeminiLiveVisualAudioHold.kt).
 *
 * Not thread-safe: [LiveSessionEngine] calls it only from its confined scope (Android serialized it
 * with a lock because AudioRecord ran on its own thread).
 */
class LiveVisualAudioHold(private val ingestMarginMs: Long = IMAGE_INGEST_MARGIN_MS) {
    private val heldQuiet = ArrayDeque<ByteArray>()
    private var armed = false
    private var frameQueuedAtMs = NO_FRAME
    private var releaseRequested = false

    val isHolding: Boolean get() = armed
    val queuedChunks: Int get() = heldQuiet.size

    /** Arms the hold while [isLive]; [onArmed] runs only when a new hold starts. */
    fun defer(isLive: () -> Boolean, onArmed: () -> Unit) {
        if (!isLive() || armed) return
        armed = true
        frameQueuedAtMs = NO_FRAME
        releaseRequested = false
        onArmed()
    }

    /** The turn's photo was queued at [nowMs]: the hold ends no sooner than [ingestMarginMs] later. */
    fun onFrameQueued(nowMs: Long) {
        if (armed) frameQueuedAtMs = nowMs
    }

    /**
     * Ends the hold: at once when no frame was queued, else at the frame's ingest deadline. Returns
     * 0 when the hold ended (held chunks went to [send] while [isLive], else were dropped, and
     * [onReleased] got their count) or the milliseconds until the deadline; call again then (a
     * chunk captured past the deadline also ends it).
     */
    fun release(isLive: () -> Boolean, nowMs: Long, send: (ByteArray) -> Unit, onReleased: (Int) -> Unit = {}): Long {
        if (!armed) return 0L
        releaseRequested = true
        val waitMs = releaseDueMs() - nowMs
        if (waitMs > 0) return waitMs
        onReleased(endHold(isLive, send))
        return 0L
    }

    /**
     * One captured packet: streamed at once without a hold, or when [voiced] (after the quiet
     * chunks held before it); held while a hold is armed and it is quiet.
     */
    fun offer(bytes: ByteArray, voiced: Boolean, nowMs: Long, send: (ByteArray) -> Unit) {
        if (armed && releaseRequested && nowMs >= releaseDueMs()) endHold({ true }, send)
        if (armed && !voiced) {
            heldQuiet.addLast(bytes.copyOf())
            return
        }
        while (heldQuiet.isNotEmpty()) send(heldQuiet.removeFirst())
        send(bytes)
    }

    /** Drops any hold and sends everything held while [isLive]; otherwise discards it. */
    fun flush(isLive: () -> Boolean, send: (ByteArray) -> Unit) {
        endHold(isLive, send)
    }

    /** Drops any hold and discards everything held. */
    fun clear() {
        endHold({ false }) {}
    }

    private fun releaseDueMs(): Long = if (frameQueuedAtMs == NO_FRAME) 0L else frameQueuedAtMs + ingestMarginMs

    private fun endHold(isLive: () -> Boolean, send: (ByteArray) -> Unit): Int {
        armed = false
        frameQueuedAtMs = NO_FRAME
        releaseRequested = false
        val count = heldQuiet.size
        if (isLive()) {
            while (heldQuiet.isNotEmpty()) send(heldQuiet.removeFirst())
        } else {
            heldQuiet.clear()
        }
        return count
    }

    companion object {
        /**
         * Measured 2026-12-01 on production (Android): a realtime frame followed by the end of the
         * turn 300 ms later was not seen, 600 ms later it was; 800 ms leaves a margin.
         */
        const val IMAGE_INGEST_MARGIN_MS = 800L
        private const val NO_FRAME = -1L
    }
}

/**
 * When Live takes glasses photos on its own. HeyCyan photos are AI photos over BLE: each one makes
 * the glasses' shutter sound and takes about 4 s, so there is no continuous video on iOS.
 *
 * Android 2.6.0 equivalents (GeminiLiveVisionPreferences.imageDelaySeconds, see [LiveVisionChoice]):
 * 2 = a fresh still on every significant speech turn ([EVERY_TURN], HeyCyan's default), 3 = live
 * video (the glasses' Wi-Fi Direct stream; everyone else's default). "Only the first image" (0) is
 * no longer offered. iOS has no glasses video stream, so live video becomes [INTERVAL]: one photo
 * every [LiveVisionSettings.intervalMs] (at least [LiveVisionSettings.MIN_INTERVAL_MS]) while the
 * session listens. [OFF] and [OPENING] remain for the engine's own use and tests.
 */
enum class LiveVisionMode {
    /** No photo is taken by Live; photos the user takes with the glasses' button still go in. */
    OFF,

    /** One photo when the session starts, plus button photos (no longer chosen by [LiveVisionChoice]). */
    OPENING,

    /**
     * A fresh still whenever the wearer starts speaking (Android mode 2), sent as a labelled
     * in-order note, the turn's quiet tail held until it is in (3 s after speech stops, 6.5 s on
     * HeyCyan, 20 s at most). No separate opening photo: the first utterance takes one.
     */
    EVERY_TURN,

    /** Opening photo plus one photo every interval while listening (replaces Android's live video). */
    INTERVAL,

    /**
     * HeyCyan on its own Bluetooth microphone (iOS with the screen off), as Android's GeminiLiveVisionController
     * (photoAtSpeechEnd): the glasses cannot stream the microphone and send a photo at once, so the turn's photo is
     * taken once the user stops speaking ([LiveVisionPolicy.SPEECH_END_PHOTO_DEBOUNCE_MS] later; speech that resumes
     * first cancels it). The turn is held from the end of speech until the photo is in, so Gemini answers with it.
     * The session's opening image is the wake word's photo when there is one.
     */
    AFTER_SPEECH,
}

data class LiveVisionSettings(
    val mode: LiveVisionMode = LiveVisionMode.EVERY_TURN,
    /** Only for [LiveVisionMode.INTERVAL]; raised to [MIN_INTERVAL_MS]. */
    val intervalMs: Long = DEFAULT_INTERVAL_MS,
    /**
     * How long the opening turn waits for its photo (Android SpokenQuestionSettings.livePhotoWaitMs is 7 s). A photo
     * that comes later is still sent, as visual context for the next question.
     */
    val openingPhotoWaitMs: Long = 6_000L,
) {
    val effectiveIntervalMs: Long get() = intervalMs.coerceAtLeast(MIN_INTERVAL_MS)

    val takesOpeningPhoto: Boolean get() = mode == LiveVisionMode.OPENING || mode == LiveVisionMode.INTERVAL

    companion object {
        /** Each AI photo costs a shutter sound and ~4 s of the glasses' BLE link: never more often than this. */
        const val MIN_INTERVAL_MS = 20_000L
        const val DEFAULT_INTERVAL_MS = 30_000L
    }
}

/** Automatic-image rules. Port of the still/budget parts of Android's `GeminiLiveVisionPolicy` and `GeminiLiveVisionController`. */
object LiveVisionPolicy {
    /** Free/Economy sessions allow ten images; keep this many for the glasses' photo button. */
    const val RESERVED_FOR_MANUAL = 2

    /** Automatic images skip this long after a button photo. */
    const val MANUAL_IMAGE_DEDUPE_MS = 4_000L

    /** GeminiLiveVisionPolicy.shouldCaptureAutomaticStill for OPPORTUNISTIC_STILL glasses (HeyCyan). */
    fun shouldCaptureAutomaticStill(
        nowMs: Long,
        lastAutomaticStillMs: Long,
        captureInProgress: Boolean,
        refreshIntervalMs: Long?,
    ): Boolean {
        if (refreshIntervalMs == null) return false
        if (captureInProgress) return false
        if (lastAutomaticStillMs <= 0L) return true
        return nowMs - lastAutomaticStillMs >= refreshIntervalMs
    }

    /** GeminiLiveVisionController.automaticImageAllowed without the one-time status notice. */
    fun automaticImageAllowed(nowMs: Long, lastManualImageMs: Long, remainingVisualInputs: Int): Boolean {
        if (lastManualImageMs > 0L && nowMs - lastManualImageMs < MANUAL_IMAGE_DEDUPE_MS) return false
        return remainingVisualInputs > RESERVED_FOR_MANUAL
    }

    /** The refresh interval for a speech-start still: 0 (every turn) or none. */
    fun speechRefreshIntervalMs(mode: LiveVisionMode): Long? =
        if (mode == LiveVisionMode.EVERY_TURN || mode == LiveVisionMode.AFTER_SPEECH) 0L else null

    /** [LiveVisionMode.AFTER_SPEECH]: silence after speech before the turn's photo (Android END_PHOTO_DEBOUNCE_MS). */
    const val SPEECH_END_PHOTO_DEBOUNCE_MS = 400L
}

/**
 * A photo a Live start waits for: a photo question chose `[live]` before its photo was in (Android
 * GeminiLiveOpeningImage.Pending, from the shared `LivePhoto`). Live starts at once; the photo opens
 * the session with [promptWithPhoto] when it comes within [waitMs] of the start, else
 * [promptWithoutPhoto] goes alone. [photo] returns the JPEG, or null when the photo failed.
 */
class LiveOpeningPhoto(
    val waitMs: Long,
    val promptWithPhoto: String?,
    val promptWithoutPhoto: String?,
    val photo: suspend () -> ByteArray?,
)

/** One question handed to Live: an optional still image, then an optional text turn (Android LiveQuestionTurn). */
class LiveQuestionTurn(val image: ByteArray?, val prompt: String?) {
    val hasImage: Boolean get() = image != null && image.isNotEmpty()
    val isEmpty: Boolean get() = !hasImage && prompt.isNullOrBlank()
}

/**
 * The questions of one Live session, in arrival order; the first is the session's opening turn.
 * Turns wait for setup to complete, then go out in order. Port of Android's `LiveQuestionTurnQueue`
 * (app/.../ai/live/GeminiLiveQuestionTurns.kt).
 */
class LiveQuestionTurnQueue {
    private val pending = ArrayDeque<LiveQuestionTurn>()
    private var setupComplete = false

    fun reset() {
        pending.clear()
        setupComplete = false
    }

    /** Returns [turn] when it can be sent now; null when it waits for setup or is empty. */
    fun offer(turn: LiveQuestionTurn): LiveQuestionTurn? {
        if (turn.isEmpty) return null
        if (setupComplete) return turn
        pending.addLast(turn)
        return null
    }

    /** The first setup of the session: every turn queued so far. A resumed socket gets none. */
    fun onSetupComplete(): List<LiveQuestionTurn> {
        if (setupComplete) return emptyList()
        setupComplete = true
        return pending.toList().also { pending.clear() }
    }
}
