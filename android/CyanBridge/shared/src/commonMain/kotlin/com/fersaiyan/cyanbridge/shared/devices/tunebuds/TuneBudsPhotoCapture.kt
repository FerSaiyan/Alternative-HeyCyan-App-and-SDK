package com.fersaiyan.cyanbridge.shared.devices.tunebuds

import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

enum class TuneBudsPhotoProblem { NOT_CONNECTED, BUSY, STORAGE_FULL, REFUSED, NO_ANSWER, INCOMPLETE }

/** [jpeg], or why there is none. */
class TuneBudsAiPhoto(val jpeg: ByteArray?, val problem: TuneBudsPhotoProblem?, val detail: String = "")

/**
 * AI photos for hosts without Android's NativeGlassesPhotoCapture: a requested photo always ends, at the latest at
 * [TOTAL_TIMEOUT_MS], and at once when the glasses report a failure. Photos the glasses send on their own (their AI
 * button) go to [onPushedPhoto]. Everything runs on one thread.
 */
class TuneBudsPhotoCapture(
    private val session: TuneBudsSession,
    private val isConnected: () -> Boolean,
    private val onPushedPhoto: (ByteArray) -> Unit,
    private val onPushedPhotoFailed: () -> Unit,
    private val clock: () -> Long = ::platformElapsedRealtimeMillis,
) {
    private class Attempt {
        /** The photo, or null when the glasses reported a failure. */
        val done = CompletableDeferred<ByteArray?>()
        var lastChunkAt: Long? = null
        var failure = ""
    }

    private var attempt: Attempt? = null

    /** The rest of a photo that was given up must not count as one the glasses sent on their own. */
    private var ignorePushedUntil = 0L

    /** A requested photo is on its way. */
    var isRunning = false
        private set

    init {
        session.aiPhotoListener = object : TuneBudsAiPhotoListener {
            override fun onChunk(startsPhoto: Boolean) {
                attempt?.lastChunkAt = clock()
            }

            override fun onPhoto(image: ByteArray) {
                attempt?.let { it.done.complete(image); return }
                if (isPushed()) onPushedPhoto(image)
            }

            override fun onFailure(message: String) {
                attempt?.let {
                    it.failure = message
                    it.done.complete(null)
                    return
                }
                if (isPushed()) onPushedPhotoFailed()
            }
        }
    }

    private fun isPushed(): Boolean =
        (!isRunning && clock() >= ignorePushedUntil).also { if (!it) PlatformLogger.i(TAG, "Late AI photo ignored") }

    /**
     * Takes one photo. As on Android, a transfer that failed quickly in a way a new photo may fix is asked for again,
     * up to [attempts] in all. [onAccepted] runs when the glasses accepted the first request.
     */
    suspend fun capture(attempts: Int = 2, onAccepted: () -> Unit = {}): TuneBudsAiPhoto {
        if (isRunning) return TuneBudsAiPhoto(null, TuneBudsPhotoProblem.BUSY, "another photo is on its way")
        isRunning = true
        val startedAt = clock()
        try {
            var number = 1
            while (true) {
                val photo = once(onAccepted)
                val elapsed = clock() - startedAt
                if (photo.jpeg != null) return photo
                PlatformLogger.w(TAG, "AI photo $number failed after $elapsed ms: ${photo.problem} ${photo.detail}")
                val again = photo.problem == TuneBudsPhotoProblem.INCOMPLETE || photo.problem == TuneBudsPhotoProblem.BUSY
                if (!again || number >= attempts || elapsed >= RETRY_WINDOW_MS) return photo
                number++
                delay(RETRY_PAUSE_MS)
            }
        } finally {
            isRunning = false
        }
    }

    private suspend fun once(onAccepted: () -> Unit): TuneBudsAiPhoto {
        if (!isConnected()) return TuneBudsAiPhoto(null, TuneBudsPhotoProblem.NOT_CONNECTED)
        session.resetAiPhoto()
        val current = Attempt()
        attempt = current
        var finished = false
        try {
            val refusal = request()
            if (refusal != null) {
                // Refused: no photo follows.
                finished = true
                return refusal
            }
            onAccepted()
            val acceptedAt = clock()
            while (true) {
                if (withTimeoutOrNull(POLL_MS) { current.done.join() } != null) {
                    finished = true
                    val jpeg = current.done.await()
                    return if (jpeg != null) {
                        TuneBudsAiPhoto(jpeg, null)
                    } else {
                        val again = session.lastPhotoFailureRetryable
                        TuneBudsAiPhoto(null, if (again) TuneBudsPhotoProblem.INCOMPLETE else TuneBudsPhotoProblem.REFUSED, current.failure)
                    }
                }
                val now = clock()
                val lastChunkAt = current.lastChunkAt
                when {
                    !isConnected() -> return TuneBudsAiPhoto(null, TuneBudsPhotoProblem.NOT_CONNECTED, "the link ended")
                    lastChunkAt == null && now - acceptedAt >= START_TIMEOUT_MS ->
                        return TuneBudsAiPhoto(null, TuneBudsPhotoProblem.NO_ANSWER, "no photo data")
                    lastChunkAt != null && now - lastChunkAt >= STALL_TIMEOUT_MS ->
                        return TuneBudsAiPhoto(null, TuneBudsPhotoProblem.INCOMPLETE, "the photo data stopped")
                    now - acceptedAt >= TOTAL_TIMEOUT_MS ->
                        return TuneBudsAiPhoto(null, TuneBudsPhotoProblem.NO_ANSWER, "not complete in time")
                }
            }
        } finally {
            attempt = null
            if (!finished) ignorePushedUntil = clock() + LATE_PHOTO_MS
            session.resetAiPhoto()
        }
    }

    /** Null when the glasses accepted. */
    private suspend fun request(): TuneBudsAiPhoto? = try {
        session.requestAiPhoto()
        null
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        TuneBudsAiPhoto(null, TuneBudsPhotoProblem.NO_ANSWER, "no reply to the photo command")
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (refused: TuneBudsRefusedException) {
        val problem = when (refused.status) {
            1 -> TuneBudsPhotoProblem.BUSY
            3 -> TuneBudsPhotoProblem.STORAGE_FULL
            else -> TuneBudsPhotoProblem.REFUSED
        }
        TuneBudsAiPhoto(null, problem, refused.message.orEmpty())
    } catch (error: Exception) {
        TuneBudsAiPhoto(null, if (isConnected()) TuneBudsPhotoProblem.REFUSED else TuneBudsPhotoProblem.NOT_CONNECTED, error.message.orEmpty())
    }

    companion object {
        private const val TAG = "TuneBudsPhoto"
        const val START_TIMEOUT_MS = 10_000L
        const val STALL_TIMEOUT_MS = 4_000L
        const val TOTAL_TIMEOUT_MS = 20_000L

        /** Android's window for taking a failed photo again. */
        const val RETRY_WINDOW_MS = 6_000L
        const val RETRY_PAUSE_MS = 1_000L
        const val LATE_PHOTO_MS = 10_000L
        private const val POLL_MS = 250L
    }
}
