package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.BuildConfig

/**
 * Debug-build seams for the Walking Aid end-to-end emulator test (WalkingAidSessionE2eTest): a recorded clip in
 * place of the glasses' live stream, extra "ride app" packages for notifications posted from the shell, and an event
 * stream of what the session saw, read and said. Every hook is ignored in release builds.
 */
object WalkingAidTestHooks {
    /**
     * A local video file played through the production LibVLC headless decoder instead of the glasses' stream (only
     * the transport is replaced: frame output, latest-frame queue, models, reader and speech are the real ones).
     * While set, the glasses-connected check is skipped.
     */
    @Volatile var videoPath: String? = null

    val videoActive: Boolean get() = BuildConfig.DEBUG && videoPath != null

    /** Frames of the live video are thrown away, as when it freezes. */
    @Volatile var dropFrames: Boolean = false
        get() = BuildConfig.DEBUG && field

    /** Packages treated as ride apps, e.g. "com.android.shell" for `cmd notification post`. */
    @Volatile var extraRidePackages: Set<String> = emptySet()
        get() = if (BuildConfig.DEBUG) field else emptySet()

    /**
     * Observes "frame" (analyzed detections), "speak" / "speak_done" (every Walking Aid utterance with its kind),
     * "reader_read", "ride", "camera" ("lost" / "back") and "hold" (speech held while the assistant answers).
     */
    @Volatile var events: ((event: String, detail: String) -> Unit)? = null

    fun emit(event: String, detail: String) {
        if (!BuildConfig.DEBUG) return
        events?.invoke(event, detail)
        if (event != "frame") WalkingAidFieldLog.event(event, detail)
    }

    fun reset() {
        videoPath = null
        dropFrames = false
        extraRidePackages = emptySet()
        events = null
    }
}
