package com.fersaiyan.cyanbridge.ai.questions

import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.glasses.BackgroundGlassesCommandPermit
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanQuestionTiming.OWN_SOUND_MS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference

/**
 * HeyCyan's "leave your AI voice mode" command, which holds the single glasses-command permit until the glasses
 * answer. A photo asked for by the same wake waits for that answer ([awaitAnswered]) instead of finding the permit
 * taken and being skipped; the glasses also refuse the camera while they are in that mode. A question's beep and cue
 * wait too ([awaitQuiet]): the glasses play a sound of their own when their button or wake word starts that mode.
 */
internal class GlassesAudioStop(
    private val acquire: (source: String) -> BackgroundGlassesCommandPermit?,
    /** Sends the command; the callback runs with the glasses' answer. */
    private val command: (onAnswer: () -> Unit) -> Unit,
    private val watch: (BackgroundGlassesCommandPermit) -> Unit = {},
    private val answerTimeoutMs: Long = ANSWER_TIMEOUT_MS,
    private val settleMs: Long = SETTLE_MS,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) {
    private class Pending(val permit: BackgroundGlassesCommandPermit, val sentAtMs: Long) {
        val answered = CompletableDeferred<Unit>()
    }

    private val pending = AtomicReference<Pending?>(null)

    /** When the glasses started their AI voice mode by themselves; its sound is over [OWN_SOUND_MS] later. */
    @Volatile private var wokenAtMs: Long? = null

    /** The glasses' button or wake word was used just now. */
    fun onGlassesWoke() {
        wokenAtMs = now()
    }

    /** Returns once the glasses left their AI voice mode and their own sound ended; at once for a question from the app. */
    suspend fun awaitQuiet() {
        val wokenAt = wokenAtMs ?: return
        wokenAtMs = null
        awaitAnswered()
        val waitMs = wokenAt + OWN_SOUND_MS - now()
        if (waitMs > 0) delay(waitMs)
        Log.i(TAG, "The glasses are quiet ${now() - wokenAt} ms after their button or wake word")
    }

    fun send(source: String) {
        if (pending.get()?.let { GlassesSessionCoordinator.isBackgroundCommandActive(it.permit) } == true) {
            Log.i(TAG, "Glasses AI-audio stop already on its way ($source)")
            return
        }
        val permit = acquire(source) ?: return
        val stop = Pending(permit, now())
        pending.set(stop)
        try {
            command { finish(stop) }
            watch(permit)
        } catch (e: Exception) {
            finish(stop)
            Log.e(TAG, "Failed to stop glasses AI audio for $source", e)
        }
    }

    /**
     * Returns once the stop command in flight was answered, or right away when there is none. Without an answer it
     * gives up [answerTimeoutMs] after the command was sent and frees the permit: a late answer then changes nothing.
     */
    suspend fun awaitAnswered() {
        val stop = pending.get() ?: return
        // A reconnect discards the permit; no answer will come for it.
        if (!GlassesSessionCoordinator.isBackgroundCommandActive(stop.permit)) return
        val remainingMs = stop.sentAtMs + answerTimeoutMs - now()
        val answered = remainingMs > 0 && withTimeoutOrNull(remainingMs) { stop.answered.await() } != null
        if (!answered) {
            Log.w(TAG, "The glasses did not answer the AI-audio stop within $answerTimeoutMs ms; continuing")
            finish(stop)
        }
        delay(settleMs)
    }

    private fun finish(stop: Pending) {
        pending.compareAndSet(stop, null)
        GlassesSessionCoordinator.releaseBackgroundCommand(stop.permit)
        stop.answered.complete(Unit)
    }

    private companion object {
        const val TAG = "AIHijack"
        const val ANSWER_TIMEOUT_MS = 1_500L

        /** The glasses are still leaving the mode when they answer (same pause as the iPhone app). */
        const val SETTLE_MS = 300L
    }
}
