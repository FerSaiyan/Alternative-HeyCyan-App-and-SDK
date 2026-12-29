package com.fersaiyan.cyanbridge.ai.questions

import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Glasses photo transfers in flight for a question. The headset (SCO) call link takes radio time
 * the transfer needs (it stalled or broke photos in field tests), so a question's headset route
 * comes up only once every transfer is in. Gemini Live has its own audio path and does not wait.
 */
internal object QuestionPhotoTransfers {
    private const val TAG = "ImageQuestionAudio"
    private const val WAIT_CAP_MS = 15_000L

    private val active = MutableStateFlow(0)

    /** Marks a transfer as started; call the returned function when the image is in (or failed). Idempotent. */
    fun begin(): () -> Unit {
        active.update { it + 1 }
        val ended = AtomicBoolean(false)
        return { if (ended.compareAndSet(false, true)) active.update { (it - 1).coerceAtLeast(0) } }
    }

    /** Waits until no photo is transferring; false when one still is after [capMs]. */
    suspend fun awaitIdle(capMs: Long): Boolean = withTimeoutOrNull(capMs) { active.first { it == 0 } } != null

    /** Waits (capped) until no photo is transferring. */
    suspend fun awaitIdleBeforeHeadsetRoute() {
        if (active.value == 0 || !enabled()) return
        val begin = SystemClock.elapsedRealtime()
        val done = awaitIdle(WAIT_CAP_MS)
        Log.i(TAG, "Headset route held ${SystemClock.elapsedRealtime() - begin} ms for the photo transfer (finished=$done)")
    }

    /** Debug builds: `debug.cyanbridge.sco_wait_photo` = 0 lets the headset route start during a transfer. */
    private fun enabled(): Boolean {
        if (!BuildConfig.DEBUG) return true
        return runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.sco_wait_photo"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("") != "0"
    }
}
