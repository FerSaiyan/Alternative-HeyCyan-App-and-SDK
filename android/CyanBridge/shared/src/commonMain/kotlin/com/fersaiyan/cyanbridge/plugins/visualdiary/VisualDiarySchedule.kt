package com.fersaiyan.cyanbridge.plugins.visualdiary

/** What the glasses and the phone are doing when a picture could be due. */
data class VisualDiaryConditions(
    val connected: Boolean,
    /** Null when the glasses did not report it. */
    val batteryPercent: Int?,
    /** A question, Gemini Live, a recording, captions, live video, a sync or an update: the diary never competes. */
    val busy: Boolean,
)

sealed interface VisualDiaryStep {
    data object Take : VisualDiaryStep
    data class Wait(val leftMs: Long) : VisualDiaryStep
    data class Paused(val reason: VisualDiaryPause) : VisualDiaryStep
}

enum class VisualDiaryPause { NOT_CONNECTED, LOW_BATTERY, BUSY }

/**
 * When the diary takes a picture on a phone without exact timers (iPhone; on Android Tasker owns the period). Ask often
 * with [next]. After a long sleep one picture is due, never the ones that were missed.
 */
class VisualDiarySchedule(intervalMinutes: Int, startMs: Long) {
    private val intervalMs = intervalMinutes.coerceIn(1, 240) * 60_000L
    private var dueAtMs = startMs + intervalMs

    fun next(nowMs: Long, conditions: VisualDiaryConditions): VisualDiaryStep = when {
        !conditions.connected -> VisualDiaryStep.Paused(VisualDiaryPause.NOT_CONNECTED)
        (conditions.batteryPercent ?: 100) <= LOW_BATTERY_PERCENT -> VisualDiaryStep.Paused(VisualDiaryPause.LOW_BATTERY)
        nowMs < dueAtMs -> VisualDiaryStep.Wait(dueAtMs - nowMs)
        conditions.busy -> VisualDiaryStep.Paused(VisualDiaryPause.BUSY)
        else -> {
            dueAtMs = nowMs + intervalMs
            VisualDiaryStep.Take
        }
    }

    companion object {
        const val LOW_BATTERY_PERCENT = 20
    }
}
