package com.fersaiyan.cyanbridge.shared.platform

/**
 * For the Swift host (QCSDKGlassesBridge): adds a stage to the running question's timeline
 * (IosQuestionLatency, "Step #N +X ms") and writes host warnings to the app's debug log, which
 * NSLog does not reach. Main thread only, like the tracker.
 */
object CyanBridgeTimeline {
    fun step(name: String) = IosQuestionLatency.step(name)

    fun warn(message: String) = PlatformLogger.w("QCSDKGlassesBridge", message)

    fun info(message: String) = PlatformLogger.i("QCSDKGlassesBridge", message)

    /** When the last block of an AI photo reached QCSDK ([platformElapsedRealtimeMillis]; 0 before any). */
    var lastPhotoBlockAtMs: Long = 0L
        private set

    /** Every AI-photo block (0xFD) handed to QCSDK: a photo still arriving is not asked for again. */
    fun photoBlock() {
        lastPhotoBlockAtMs = platformElapsedRealtimeMillis()
    }
}
