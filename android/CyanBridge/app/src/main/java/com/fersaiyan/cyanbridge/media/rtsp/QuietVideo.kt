package com.fersaiyan.cyanbridge.media.rtsp

import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Quiet video of one Gemini Live session: around Gemini's answers the glasses' video session is closed, so it does not
 * compete with the voice for the radio. Only the RTSP session ends; the Wi-Fi link and the glasses' live mode stay.
 * Glasses that send nothing after a reopen get their family's usual restart; after [MAX_FAILURES] of those in a row
 * the video stays open for the rest of the session. A late first picture on a slow link is no failure.
 */
internal class QuietVideo(
    /** `heycyan`, `eyevue` or `tunebuds`, in the log and in the debug switch. */
    private val family: String,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
    private val log: (String) -> Unit = { Log.i("QuietVideo", it) },
) {
    private val wanted = MutableStateFlow(false)
    private var endedAtMs: Long? = null
    private var failures = 0
    /** The relay was told to close the video. */
    private var closing = false
    private var pausedBefore = false
    /** When the video was asked to reopen, once its first new picture is on its way to the player; else null. */
    private var pictureDueSinceMs: Long? = null
    private var olderPictureShown = false

    /** True once closing the video was more trouble than help; for the rest of the session. */
    @Volatile var gaveUp = false
        private set

    /**
     * From the close until the first new picture after the reopen. The player still shows older pictures then, which
     * must not pass for what the glasses see now.
     */
    @Volatile var isPaused = false
        private set

    /** The stream broke because of the last close, and no picture came since. */
    @Volatile var isBroken = false
        private set

    /** The video is to be closed now; no frames are expected. */
    val isQuiet: Boolean get() = wanted.value

    /** Milliseconds since the last quiet time ended: 0 during one, null before the first. */
    val sinceQuietMs: Long? @Synchronized get() = if (isQuiet) 0L else endedAtMs?.let { clockMs() - it }

    @Synchronized
    fun set(quiet: Boolean) {
        if (quiet == wanted.value || (quiet && gaveUp)) return
        if (quiet) {
            pausedBefore = isPaused
            isPaused = true
        } else {
            endedAtMs = clockMs()
            if (!closing) isPaused = pausedBefore // Undone before the relay heard of it.
        }
        wanted.value = quiet
    }

    /** The glasses did not stream again, or their stream ended, because the video was closed. */
    @Synchronized
    fun onFailure(reason: String) {
        if (gaveUp) return
        isBroken = true
        failures++
        log("quiet video: failure $failures of $MAX_FAILURES, $reason ($family)")
        if (failures < MAX_FAILURES) return
        gaveUp = true
        set(false)
        log("quiet video: off for this session ($family)")
    }

    /** A decoded picture arrived; false when it is from before the close. */
    @Synchronized
    fun onPicture(): Boolean {
        if (isPaused) {
            val since = pictureDueSinceMs?.takeUnless { isQuiet } ?: return false
            // The player keeps its last picture back until the next one arrives.
            if (!olderPictureShown) {
                olderPictureShown = true
                return false
            }
            log("quiet video: first picture after ${clockMs() - since} ms ($family)")
            pictureDueSinceMs = null
            isPaused = false
        }
        isBroken = false
        return true
    }

    /** Closes and reopens the video behind [relay] until cancelled. Throws when the glasses do not stream again. */
    suspend fun follow(relay: GlassesRtspRelay): Unit = try {
        wanted.collect { quiet ->
            val started = clockMs()
            if (quiet) {
                if (!beginClose()) return@collect
                if (withContext(Dispatchers.IO) { relay.closeVideo() }) log("quiet video: closed in ${clockMs() - started} ms ($family)")
                else endClose()
            } else if (relay.videoClosed) {
                forgetPicture()
                withContext(Dispatchers.IO) {
                    try {
                        relay.reopenVideo { onPictureStart(started) }
                    } catch (error: IOException) {
                        if (relay.isRunning) onFailure("not reopened after ${clockMs() - started} ms: ${error.message}")
                        throw IOException("The glasses did not reopen the video", error)
                    }
                }
                onReopened()
                log("quiet video: glasses stream again after ${clockMs() - started} ms ($family)")
            }
        }
    } finally {
        // The next player must open the stream itself; it shows new pictures only.
        if (relay.videoClosed) withContext(NonCancellable + Dispatchers.IO) { relay.resetVideo() }
        endClose()
    }

    @Synchronized
    private fun beginClose(): Boolean {
        if (wanted.value) closing = true
        if (closing) pictureDueSinceMs = null
        return closing
    }

    @Synchronized
    private fun forgetPicture() {
        pictureDueSinceMs = null
    }

    @Synchronized
    private fun endClose() {
        closing = false
        isPaused = false
        pictureDueSinceMs = null
    }

    @Synchronized
    private fun onReopened() {
        closing = false
        failures = 0
    }

    @Synchronized
    private fun onPictureStart(reopenedAtMs: Long) {
        pictureDueSinceMs = reopenedAtMs
        olderPictureShown = false
    }

    companion object {
        /** Failures in a row before the video stays open. */
        const val MAX_FAILURES = 3

        /**
         * For a player behind quiet video: decoder threads each keep one picture back, which would show up as the
         * first one after a reopen.
         */
        const val PLAYER_OPTION = ":avcodec-threads=1"

        /** Debug switch: empty or `1` all families, `0` none, or a list such as `heycyan,eyevue`. */
        fun enabledFor(family: String, switch: String): Boolean = when (val value = switch.trim().lowercase()) {
            "", "1", "on" -> true
            "0", "off" -> false
            else -> family in value.split(',').map(String::trim)
        }
    }
}
