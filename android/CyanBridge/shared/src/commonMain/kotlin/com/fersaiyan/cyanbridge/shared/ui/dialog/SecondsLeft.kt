package com.fersaiyan.cyanbridge.shared.ui.dialog

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlinx.coroutines.delay

/** Whole seconds until [windowMs] after [startedAt] are over; the last one is shown until it ends. */
fun secondsLeft(startedAt: Long, windowMs: Long, now: Long): Int =
    ((startedAt + windowMs - now + 999L) / 1_000L).coerceIn(0L, windowMs / 1_000L).toInt()

/**
 * A countdown by the clock ([platformElapsedRealtimeMillis]). Counting one down per second runs late on a busy phone
 * and shows time that the glasses no longer give.
 */
@Composable
fun rememberSecondsLeft(startedAt: Long, windowMs: Long): Int {
    val left by produceState(secondsLeft(startedAt, windowMs, platformElapsedRealtimeMillis()), startedAt, windowMs) {
        while (value > 0) {
            delay(200)
            value = secondsLeft(startedAt, windowMs, platformElapsedRealtimeMillis())
        }
    }
    return left
}
