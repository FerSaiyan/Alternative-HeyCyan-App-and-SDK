package com.fersaiyan.cyanbridge.ai.live

/**
 * Keeps a turn's trailing silence away from Gemini's server VAD while a fresh photo for that turn
 * is pending, so the turn is not finalized without its image. Nothing is ever delayed while the
 * user speaks: while a hold is armed ([defer]) every voiced chunk streams at once, and only quiet
 * chunks are held. A voiced chunk first sends the quiet chunks held before it (a pause inside the
 * sentence arrives as a short burst). Once the photo frame is queued ([onFrameQueued]) the hold
 * still lasts [ingestMarginMs], because Gemini needs that long to take in a realtime frame before
 * the turn may end. Without a hold, audio streams as captured.
 *
 * Every operation is serialized on one lock and forwards packets in socket order.
 */
internal class GeminiLiveVisualAudioHold(private val ingestMarginMs: Long = IMAGE_INGEST_MARGIN_MS) {
    private val lock = Any()
    private val heldQuiet = ArrayDeque<ByteArray>()
    private var armed = false
    private var frameQueuedAtMs = NO_FRAME
    private var releaseRequested = false

    /** Arms the hold while [isLive]; [onArmed] runs only when a new hold starts. */
    fun defer(isLive: () -> Boolean, onArmed: () -> Unit) {
        synchronized(lock) {
            if (!isLive() || armed) return
            armed = true
            frameQueuedAtMs = NO_FRAME
            releaseRequested = false
            onArmed()
        }
    }

    /** The turn's photo was queued at [nowMs]: the hold ends no sooner than [ingestMarginMs] later. */
    fun onFrameQueued(nowMs: Long) {
        synchronized(lock) {
            if (armed) frameQueuedAtMs = nowMs
        }
    }

    /**
     * Ends the hold: at once when no frame was queued, else at the frame's ingest deadline. Returns
     * 0 when the hold ended (held chunks went to [send] while [isLive], else were dropped, and
     * [onReleased] got their count) or the milliseconds until the deadline; call again then (a
     * chunk captured past the deadline also ends it).
     */
    fun release(isLive: () -> Boolean, nowMs: Long, send: (ByteArray) -> Unit, onReleased: (Int) -> Unit = {}): Long {
        synchronized(lock) {
            if (!armed) return 0L
            releaseRequested = true
            val waitMs = releaseDueMs() - nowMs
            if (waitMs > 0) return waitMs
            onReleased(endHold(isLive, send))
            return 0L
        }
    }

    /**
     * One captured packet: streamed at once without a hold, or when [voiced] (after the quiet
     * chunks held before it); held while a hold is armed and it is quiet.
     */
    fun offer(bytes: ByteArray, voiced: Boolean, nowMs: Long, send: (ByteArray) -> Unit) {
        synchronized(lock) {
            if (armed && releaseRequested && nowMs >= releaseDueMs()) endHold({ true }, send)
            if (armed && !voiced) {
                heldQuiet.addLast(bytes.copyOf())
                return
            }
            while (heldQuiet.isNotEmpty()) send(heldQuiet.removeFirst())
            send(bytes)
        }
    }

    /** Drops any hold and sends everything held while [isLive]; otherwise discards it. */
    fun flush(isLive: () -> Boolean, send: (ByteArray) -> Unit) {
        synchronized(lock) { endHold(isLive, send) }
    }

    /** Drops any hold and discards everything held. */
    fun clear() {
        synchronized(lock) { endHold({ false }) {} }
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
         * Measured 2026-12-01 on production: a realtime frame followed by the end of the turn 300 ms
         * later was not seen, 600 ms later it was; 800 ms leaves a margin.
         */
        const val IMAGE_INGEST_MARGIN_MS = 800L
        private const val NO_FRAME = -1L
    }
}
