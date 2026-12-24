package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoState
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger

/**
 * Gemini Live's images while the user chose live video: the newest frame of the glasses' stream, or a photo once the
 * video is not there (Android GeminiLiveVisionController.sendLatestStreamFrame and its fallback).
 */
class LiveVideoStills(
    private val videoState: () -> LiveVideoState,
    /** The newest upright frame as JPEG, or null when there is none younger than [MAX_FRAME_AGE_MS]. */
    private val newestFrame: suspend (maxAgeMs: Long) -> ByteArray?,
    private val photo: suspend (reason: String) -> ByteArray?,
    /** Waits for a new frame when the stream was closed during Gemini's answer ([LiveVideoPause]). */
    private val awaitFrame: suspend () -> Unit = {},
    /** True when an image is about to be taken, false when that is over: the stream must not close in between. */
    private val onTaking: (Boolean) -> Unit = {},
    /** The newest frame's [LiveSceneSignature], or null when there is none younger than the limit. */
    private val signature: suspend (maxAgeMs: Long) -> IntArray? = { null },
) : LiveImageSource {
    /** What Gemini got last: the same view again would only use up the session's images. */
    private var lastSent: IntArray? = null

    override suspend fun capture(reason: String): ByteArray? {
        val state = videoState()
        // The video holds the glasses, so a photo request now would fail or break the stream.
        if (!state.holdsGlasses) {
            lastSent = null
            return photo(reason)
        }
        onTaking(true)
        try {
            awaitFrame()
            return newFrame(reason, state)
        } finally {
            onTaking(false)
        }
    }

    private suspend fun newFrame(reason: String, state: LiveVideoState): ByteArray? {
        val now = signature(MAX_FRAME_AGE_MS)
        if (now != null && !LiveSceneSignature.changed(lastSent, now)) {
            PlatformLogger.i("GeminiLive", "Same view as the last image; not sent again for the $reason image")
            return null
        }
        return newestFrame(MAX_FRAME_AGE_MS).also {
            if (it != null) lastSent = now
            if (it == null) PlatformLogger.i("GeminiLive", "No fresh video frame for the $reason image ($state)")
        }
    }

    companion object {
        /** Android STREAM_FRAME_MAX_AGE_MS. */
        const val MAX_FRAME_AGE_MS = 3_000L
    }
}
