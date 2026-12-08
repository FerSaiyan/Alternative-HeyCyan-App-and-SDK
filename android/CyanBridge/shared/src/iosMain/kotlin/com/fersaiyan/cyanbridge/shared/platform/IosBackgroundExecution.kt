package com.fersaiyan.cyanbridge.shared.platform

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSThread
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.UIKit.UIApplicationState
import platform.UIKit.UIApplicationWillEnterForegroundNotification
import platform.UIKit.UIApplicationWillResignActiveNotification
import platform.UIKit.UIBackgroundTaskInvalid

/**
 * Glasses turns while the iPhone is locked or another app is in front (see "Background / locked
 * screen" in ios/CYANBRIDGE_KMP_IOS.md).
 *
 * With `bluetooth-central` iOS wakes the suspended app for a glasses notification (the "Hey Cyan" /
 * AI-button event) and gives it about 10 s. [holdTurn] asks for the rest of the turn with
 * `beginBackgroundTask` (about 30 s in total since iOS 13; playing audio keeps the app running
 * beyond that through the `audio` mode, which is only ever used for real speech). The task always
 * ends: when the turn finished, after [MAX_HOLD_MS], or in the expiration handler, so iOS never
 * terminates the app for an overdue task.
 *
 * Every decision is logged under [TAG] with the application state, so a device log shows what
 * happened on the locked phone.
 */
@OptIn(ExperimentalForeignApi::class)
object IosBackgroundExecution {
    const val TAG = "IosBackground"
    private const val POLL_MS = 250L
    /** The turn starts after a BLE round trip (glasses AI mode release) and 300 ms. */
    private const val TURN_START_TIMEOUT_MS = 15_000L
    /** Safety cap; in the background the expiration handler ends the task long before. */
    private const val MAX_HOLD_MS = 180_000L

    private var lastKnownState: UIApplicationState = UIApplicationState.UIApplicationStateActive
    private var observersInstalled = false
    private var nextTurn = 0

    /** UIApplication must be read on the main thread; other threads get the last state seen there. */
    val state: UIApplicationState
        get() = if (NSThread.isMainThread) {
            UIApplication.sharedApplication.applicationState.also { lastKnownState = it }
        } else {
            lastKnownState
        }

    /** Locked screen or another app in front (not the short "inactive" state of Control Center or a call banner). */
    val isInBackground: Boolean get() = state == UIApplicationState.UIApplicationStateBackground

    val stateName: String
        get() = when (state) {
            UIApplicationState.UIApplicationStateActive -> "active"
            UIApplicationState.UIApplicationStateInactive -> "inactive"
            UIApplicationState.UIApplicationStateBackground -> "background"
        }

    /** "state=background, background time left=27.9 s" for log lines. */
    fun describe(): String {
        val remaining = if (NSThread.isMainThread) UIApplication.sharedApplication.backgroundTimeRemaining else -1.0
        val left = when {
            remaining < 0 -> "?"
            remaining > 1.0e6 -> "unlimited" // DBL_MAX while the app is in front
            else -> "${(remaining * 10).toLong() / 10.0} s"
        }
        return "state=$stateName, background time left=$left"
    }

    /** Logs every app state change, so the moment the phone was locked shows in the device log. */
    fun installStateLogging() {
        if (observersInstalled) return
        observersInstalled = true
        val center = NSNotificationCenter.defaultCenter
        listOf(
            UIApplicationDidEnterBackgroundNotification to "entered background",
            UIApplicationWillEnterForegroundNotification to "entering foreground",
            UIApplicationDidBecomeActiveNotification to "became active",
            UIApplicationWillResignActiveNotification to "resigning active",
        ).forEach { (name, label) ->
            center.addObserverForName(name, `object` = null, queue = NSOperationQueue.mainQueue) { _ ->
                PlatformLogger.i(TAG, "App $label (${describe()})")
            }
        }
        PlatformLogger.i(TAG, "State logging on (${describe()})")
    }

    /** One `beginBackgroundTask`; end it with [end] (idempotent). */
    class Task internal constructor(val name: String) {
        internal var id: ULong = UIBackgroundTaskInvalid
        internal var ended = false
        internal val startedAt = platformElapsedRealtimeMillis()
    }

    fun begin(name: String): Task {
        val task = Task(name)
        task.id = UIApplication.sharedApplication.beginBackgroundTaskWithName(name) {
            // Called on the main thread shortly before the time runs out: end now or iOS kills the app.
            PlatformLogger.w(TAG, "$name: background time expired after ${elapsed(task)} ms (${describe()}); ending the task")
            end(task, "expired")
        }
        if (task.id == UIBackgroundTaskInvalid) {
            PlatformLogger.w(TAG, "$name: iOS refused a background task (${describe()}); the turn runs on the ~10 s wake-up time only")
        } else {
            PlatformLogger.i(TAG, "$name: background task ${task.id} started (${describe()})")
        }
        return task
    }

    fun end(task: Task, reason: String) {
        if (task.ended) return
        task.ended = true
        if (task.id != UIBackgroundTaskInvalid) UIApplication.sharedApplication.endBackgroundTask(task.id)
        PlatformLogger.i(TAG, "${task.name}: background task ${task.id} ended ($reason) after ${elapsed(task)} ms (${describe()})")
    }

    private fun elapsed(task: Task) = platformElapsedRealtimeMillis() - task.startedAt

    /**
     * Background time for one glasses turn: a task begins now and ends once the assistant turn
     * that [isBusy] reports has started and then stayed idle for [lingerMs]. GlassesAssistant runs
     * each question in its own coroutine, so polling its busy flag covers the whole turn (listening,
     * answer, speech, the 500 ms tail and the glasses AI-mode release) without changing it. A longer
     * [lingerMs] covers the gap between an AI-photo request and the photo's arrival over BLE.
     */
    fun holdTurn(name: String, scope: CoroutineScope, lingerMs: Long = 2_000L, isBusy: () -> Boolean) {
        installStateLogging()
        val label = "$name #${++nextTurn}"
        val task = begin(label)
        scope.launch {
            var outcome = "cancelled"
            try {
                outcome = awaitTurnFinished(isBusy, TURN_START_TIMEOUT_MS, lingerMs, MAX_HOLD_MS, POLL_MS).label
            } finally {
                end(task, outcome)
            }
        }
    }

    enum class TurnOutcome(val label: String) {
        FINISHED("turn finished"),
        NOT_STARTED("no assistant turn started (walking aid, busy glasses or a rejected request)"),
        TIMED_OUT("safety cap reached"),
    }

    /** Waits until [isBusy] turned true and then stayed false for [lingerMs]. */
    internal suspend fun awaitTurnFinished(
        isBusy: () -> Boolean,
        startTimeoutMs: Long,
        lingerMs: Long,
        maxMs: Long,
        pollMs: Long,
    ): TurnOutcome {
        val started = isBusy() || withTimeoutOrNull(startTimeoutMs) {
            while (!isBusy()) delay(pollMs)
            true
        } == true
        if (!started) return TurnOutcome.NOT_STARTED
        val finished = withTimeoutOrNull(maxMs) {
            var idleMs = 0L
            while (idleMs < lingerMs) {
                delay(pollMs)
                idleMs = if (isBusy()) 0L else idleMs + pollMs
            }
            true
        }
        return if (finished == true) TurnOutcome.FINISHED else TurnOutcome.TIMED_OUT
    }
}
