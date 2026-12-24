package com.fersaiyan.cyanbridge.ai.live

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Reports when Gemini's voice starts and really stops playing: its turn completes seconds before the queued audio
 * has played out.
 */
internal class LiveReplyPlayback(
    private val scope: CoroutineScope,
    /** Queued audio left to play; negative once it has run out. */
    private val remainingMs: () -> Long,
    /** Gemini's turn is not complete, so more audio may follow a gap. */
    private val turnOpen: () -> Boolean,
    private val onChange: (playing: Boolean) -> Unit,
) {
    @Volatile private var job: Job? = null

    /** Reply audio was queued. */
    fun onAudio() {
        if (job?.isActive == true) return
        onChange(true)
        job = scope.launch {
            while (remainingMs() > -(if (turnOpen()) TURN_GAP_MS else LINK_DELAY_MS)) delay(POLL_MS)
            onChange(false)
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private companion object {
        const val POLL_MS = 50L
        /** The Bluetooth link plays this much after the phone. */
        const val LINK_DELAY_MS = 250L
        /** Longest pause inside one turn; also ends a turn whose connection dropped. */
        const val TURN_GAP_MS = 2_000L
    }
}
