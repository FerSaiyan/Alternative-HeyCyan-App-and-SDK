package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanQuestionTiming
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * HeyCyan's own sound when its button or "Hey Cyan" starts a question (Android: GlassesAudioStop.awaitQuiet). The beep and
 * "Ask." wait until it is over and the glasses left their voice mode, where that was asked for. Main thread only.
 */
internal object IosGlassesWakeSound {
    private const val TAG = "IosGlassesAssistant"
    private const val RELEASE_TIMEOUT_MS = 1_500L

    private var wokenAt: Long? = null
    private var released: suspend () -> Unit = {}

    /** The glasses started a question at [at]; [released] returns once they left their voice mode, or at once. */
    fun onWake(at: Long, released: suspend () -> Unit) {
        wokenAt = at
        this.released = released
    }

    /** At once for a question from the app, and for every question after the first one of a wake. */
    suspend fun awaitQuiet() {
        val at = wokenAt ?: return
        wokenAt = null
        withTimeoutOrNull(RELEASE_TIMEOUT_MS) { released() }
        delay((at + HeyCyanQuestionTiming.OWN_SOUND_MS - platformElapsedRealtimeMillis()).coerceAtLeast(0L))
        PlatformLogger.i(TAG, "The glasses are quiet ${platformElapsedRealtimeMillis() - at} ms after their button or wake word")
    }
}
