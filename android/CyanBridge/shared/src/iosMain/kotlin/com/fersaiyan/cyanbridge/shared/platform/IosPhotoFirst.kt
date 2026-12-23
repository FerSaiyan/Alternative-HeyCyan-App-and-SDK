package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.coroutines.delay

/**
 * "Photo first" for glasses that send the photo of a question over the Bluetooth radio the call microphone uses, and
 * have no microphone of their own (Android: TuneBudsQuestionPhoto's photoFirst): the question about the photo is heard
 * once the photo is in. Glasses with their own microphone stream (EyeVue) wait in [IosGlassesVoiceStream]. Main thread
 * only.
 */
internal object IosPhotoFirst {
    /** Set by such glasses while they are connected: the requested photo has not ended yet. */
    var isPending: (() -> Boolean)? = null

    /** False when the photo failed: there is nothing to ask about. */
    suspend fun await(): Boolean {
        val pending = isPending ?: return true
        val startedAt = platformElapsedRealtimeMillis()
        while (pending() && !IosPhotoQuestionWait.hasFailed && platformElapsedRealtimeMillis() - startedAt < CAP_MS) delay(50L)
        val failed = IosPhotoQuestionWait.hasFailed
        val waited = platformElapsedRealtimeMillis() - startedAt
        IosQuestionLatency.step(if (failed) "photo failed after $waited ms: not listening" else "photo first: listening after $waited ms")
        return !failed
    }

    /** Longer than the glasses' own photo time limits. */
    private const val CAP_MS = 40_000L
}
