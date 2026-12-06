package com.fersaiyan.cyanbridge.shared.live

/**
 * Chooses how a photo question goes out: as one ordered `clientContent` turn (image, then text) or
 * as the realtime frame + [LiveSessionPolicy.IMAGE_INGEST_WAIT_MS] wait + text turn. Port of
 * Android's `GeminiLiveImageTurns` (app/.../ai/live/GeminiLiveImageTurns.kt).
 *
 * The single turn is used only on a connection whose server announced
 * [LiveServerEvent.ProxyCapabilities] (CyanBridge's Free/Economy proxy, asked with
 * `client_turns=image`) and only for an image within the announced size. If a connection closes as
 * refused (1008 "Unsupported Live message", or 1007) while a single turn is unanswered, single turns
 * are switched off for the rest of the process ([Rejection.PROCESS]).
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

    /** A new socket: nothing is known about the server yet. */
    fun onConnecting() {
        maxImageBytes = 0
        awaitingAnswer = false
    }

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
}

/**
 * Short outgoing-audio delay line that can hold a turn's trailing silence back from Gemini's server
 * VAD until a fresh visual context has been sent, so the turn is not finalized without its image.
 * Port of Android's `GeminiLiveVisualAudioHold` (app/.../ai/live/GeminiLiveVisualAudioHold.kt).
 *
 * Not thread-safe: [LiveSessionEngine] calls it only from its confined scope (Android serialized it
 * with a lock because AudioRecord ran on its own thread).
 */
class LiveVisualAudioHold {
    private val delayedAudio = ArrayDeque<ByteArray>()
    private var audioDeferredForVisualContext = false
    private var visualAudioHoldStarted = false
    private var heldVisualSilenceChunks = 0

    val isHolding: Boolean get() = audioDeferredForVisualContext
    val queuedChunks: Int get() = delayedAudio.size

    /** Arms the hold while [isLive]; [onArmed] runs only when a new hold starts. */
    fun defer(isLive: () -> Boolean, onArmed: () -> Unit) {
        if (!isLive()) return
        if (!audioDeferredForVisualContext) {
            audioDeferredForVisualContext = true
            visualAudioHoldStarted = false
            heldVisualSilenceChunks = 0
            onArmed()
        }
    }

    /** Releases a held tail through [send]; [onReleased] receives the released chunk count. */
    fun release(isLive: () -> Boolean, send: (ByteArray) -> Unit, onReleased: (Int) -> Unit) {
        if (!audioDeferredForVisualContext) return
        audioDeferredForVisualContext = false
        visualAudioHoldStarted = false
        heldVisualSilenceChunks = 0
        if (!isLive()) {
            delayedAudio.clear()
            return
        }
        val chunks = delayedAudio.size
        while (delayedAudio.isNotEmpty()) send(delayedAudio.removeFirst())
        onReleased(chunks)
    }

    /** Queues one captured packet and streams the oldest one once the delay line is full. */
    fun offer(bytes: ByteArray, isSpeaking: () -> Boolean, send: (ByteArray) -> Unit) {
        val speaking = isSpeaking()
        if (audioDeferredForVisualContext && visualAudioHoldStarted && speaking) {
            repeat(heldVisualSilenceChunks.coerceAtMost(delayedAudio.size)) { delayedAudio.removeLast() }
            heldVisualSilenceChunks = 0
            visualAudioHoldStarted = false
        }
        if (!audioDeferredForVisualContext || !visualAudioHoldStarted || speaking) {
            delayedAudio.addLast(bytes.copyOf())
        }
        if (audioDeferredForVisualContext && !speaking && !visualAudioHoldStarted) {
            visualAudioHoldStarted = true
            // The detector changes state on the fifteenth silent chunk. Those chunks are already
            // inside the delayed tail, so retain exactly that tail and no more.
            heldVisualSilenceChunks = VISUAL_TRAILING_SILENCE_CHUNKS.coerceAtMost(delayedAudio.size)
        }
        val canStream = !audioDeferredForVisualContext || (!visualAudioHoldStarted && speaking)
        if (canStream && delayedAudio.size > AUDIO_DELAY_CHUNKS) send(delayedAudio.removeFirst())
    }

    /** Drops any hold and sends everything queued while [isLive]; otherwise discards it. */
    fun flush(isLive: () -> Boolean, send: (ByteArray) -> Unit) {
        audioDeferredForVisualContext = false
        visualAudioHoldStarted = false
        heldVisualSilenceChunks = 0
        if (isLive()) {
            while (delayedAudio.isNotEmpty()) send(delayedAudio.removeFirst())
        } else {
            delayedAudio.clear()
        }
    }

    /** Drops any hold and discards everything queued. */
    fun clear() {
        audioDeferredForVisualContext = false
        visualAudioHoldStarted = false
        heldVisualSilenceChunks = 0
        delayedAudio.clear()
    }

    companion object {
        // More than the detector's 600 ms trailing-silence window. During a still transfer, speech
        // streams normally while this tail is held back from Gemini's 500 ms server VAD.
        const val AUDIO_DELAY_CHUNKS = 16
        const val VISUAL_TRAILING_SILENCE_CHUNKS = 15
    }
}

/**
 * When Live takes glasses photos on its own. HeyCyan photos are AI photos over BLE: each one makes
 * the glasses' shutter sound and takes about 4 s, so there is no continuous video on iOS.
 *
 * Android equivalents (GeminiLiveVisionPreferences.imageDelaySeconds): 0 = only the initial image
 * ([OPENING]), 2 = a fresh still on every significant speech turn ([EVERY_TURN]), 3 = live video
 * (the glasses' Wi-Fi Direct stream; the newest frame on each speech start). iOS has no glasses
 * video stream, so live video becomes [INTERVAL]: one photo every [LiveVisionSettings.intervalMs]
 * (at least [LiveVisionSettings.MIN_INTERVAL_MS]) while the session listens.
 */
enum class LiveVisionMode {
    /** No photo is taken by Live; photos the user takes with the glasses' button still go in. */
    OFF,

    /** One photo when the session starts (the default), plus button photos. */
    OPENING,

    /**
     * A fresh still whenever the wearer starts speaking (Android mode 2), the turn's end held until
     * it is in (up to 6 s). No separate opening photo: the first utterance takes one.
     */
    EVERY_TURN,

    /** Opening photo plus one photo every interval while listening (opt-in; replaces Android's live video). */
    INTERVAL,
}

data class LiveVisionSettings(
    val mode: LiveVisionMode = LiveVisionMode.OPENING,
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
    fun speechRefreshIntervalMs(mode: LiveVisionMode): Long? = if (mode == LiveVisionMode.EVERY_TURN) 0L else null
}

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
