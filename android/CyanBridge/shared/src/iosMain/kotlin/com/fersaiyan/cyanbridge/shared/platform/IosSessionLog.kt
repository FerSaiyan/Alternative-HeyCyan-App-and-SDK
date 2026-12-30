package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEventLog
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticLastExit
import com.fersaiyan.cyanbridge.shared.diagnostics.StoredLogRedactor
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSFileHandle
import platform.Foundation.NSFileManager
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.closeFile
import platform.Foundation.create
import platform.Foundation.dataUsingEncoding
import platform.Foundation.fileHandleForWritingAtPath
import platform.Foundation.seekToEndOfFile
import platform.Foundation.writeData
import platform.UIKit.UIApplicationDidBecomeActiveNotification
import platform.UIKit.UIApplicationDidEnterBackgroundNotification
import platform.darwin.dispatch_async
import platform.darwin.dispatch_queue_create

/**
 * This run's log and the previous run's, on the phone, for support reports: iOS lets an app read no system log, so
 * without it a report sent after a crash says nothing. Only redacted lines are stored ([StoredLogRedactor]), in Caches
 * (no backup), and they leave the phone only in a report the user sends.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class, kotlin.experimental.ExperimentalNativeApi::class)
internal object IosSessionLog {
    private const val MAX_BYTES = 512 * 1024
    private const val KEEP_CHARS = 64 * 1024
    private const val STATE_PREFS = "ios_session_log"
    private const val STATE_KEY = "state"
    private const val TIME_KEY = "time_ms"
    private const val STATE_FRONT = "front"
    private const val STATE_BACK = "back"

    /** Redacting and writing stay off the main thread; one queue keeps the order. */
    private val queue = dispatch_queue_create("cyanbridge.session-log", null)
    private val directory: String? by lazy {
        NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).firstOrNull() as? String
    }
    private val currentPath get() = directory?.let { "$it/cyanbridge-session.log" }
    private val previousPath get() = directory?.let { "$it/cyanbridge-session.previous.log" }
    private val crashPath get() = directory?.let { "$it/cyanbridge-crash.txt" }

    // Only touched on [queue].
    private var file: NSFileHandle? = null
    private var written = 0
    private var opened = false

    /** How the previous run ended, read once at the start of this one. */
    private var previousState: String? = null
    private var previousTimeMs = 0L
    private var started = false

    /** Main thread, once, when the app's controller is made. */
    fun start() {
        if (started) return
        started = true
        val prefs = createPlatformPreferences(STATE_PREFS)
        previousState = prefs.getString(STATE_KEY, "").ifEmpty { null }
        previousTimeMs = prefs.getLong(TIME_KEY, 0L)
        fun remember(state: String) {
            prefs.putString(STATE_KEY, state)
            prefs.putLong(TIME_KEY, platformCurrentTimeMillis())
        }
        remember(STATE_BACK)
        val center = NSNotificationCenter.defaultCenter
        center.addObserverForName(UIApplicationDidBecomeActiveNotification, `object` = null, queue = NSOperationQueue.mainQueue) { _ ->
            remember(STATE_FRONT)
            PlatformLogger.i("IosSessionLog", "App in front")
        }
        center.addObserverForName(UIApplicationDidEnterBackgroundNotification, `object` = null, queue = NSOperationQueue.mainQueue) { _ ->
            remember(STATE_BACK)
            PlatformLogger.i("IosSessionLog", "App in the background")
            // Someone who closes the app in the middle of setup may never open it again.
            UsageAnalytics.recorder?.flush()
        }
        installCrashHook()
    }

    /** A Kotlin crash leaves its stack for the next report; the app then ends as it would have. */
    private fun installCrashHook() {
        var next: ReportUnhandledExceptionHook? = null
        next = setUnhandledExceptionHook { error ->
            crashPath?.let { path ->
                runCatching { IosMediaPlatform.writeFile(path, DiagnosticEventLog.stackOf(error).encodeToByteArray()) }
            }
            next?.invoke(error) ?: terminateWithUnhandledException(error)
        }
    }

    fun append(line: String) {
        dispatch_async(queue) {
            runCatching {
                open()
                val data = NSString.create(string = StoredLogRedactor.redact(line) + "\n").dataUsingEncoding(NSUTF8StringEncoding)
                if (data != null) {
                    file?.writeData(data)
                    written += data.length.toInt()
                }
                if (written > MAX_BYTES) shrink()
            }
        }
    }

    private fun open() {
        if (opened) return
        opened = true
        val path = currentPath ?: return
        val previous = previousPath ?: return
        val files = NSFileManager.defaultManager
        if (files.fileExistsAtPath(path)) {
            files.removeItemAtPath(previous, null)
            files.moveItemAtPath(path, previous, null)
        }
        reopen(path)
    }

    private fun reopen(path: String) {
        val files = NSFileManager.defaultManager
        if (!files.fileExistsAtPath(path)) files.createFileAtPath(path, null, null)
        file = NSFileHandle.fileHandleForWritingAtPath(path)?.also { it.seekToEndOfFile() }
        written = 0
    }

    private fun shrink() {
        val path = currentPath ?: return
        val tail = IosMediaPlatform.readFile(path)?.decodeToString()?.takeLast(KEEP_CHARS).orEmpty()
        file?.closeFile()
        IosMediaPlatform.writeFile(path, "(earlier lines dropped)\n$tail".encodeToByteArray())
        reopen(path)
        written = tail.length
    }

    /** The previous run for a support report; null on the first run. */
    fun previousRun(): DiagnosticLastExit? {
        val stack = crashPath?.let(IosMediaPlatform::readFile)?.decodeToString()?.takeIf { it.isNotBlank() }
        val state = previousState ?: return null
        return DiagnosticLastExit(
            pid = null,
            reason = when {
                stack != null -> "CRASH"
                state == STATE_FRONT -> "ENDED_IN_FRONT"
                else -> "ENDED_IN_BACKGROUND"
            },
            timeMs = previousTimeMs,
            description = when {
                stack != null -> "Kotlin crash saved by the app; it may be older than the previous run"
                state == STATE_FRONT -> "The previous run ended while the app was in front: a crash, or closed by the user"
                else -> "The previous run ended in the background: usual on iOS, or closed by the user"
            },
            stack = stack,
            logcatTail = previousPath?.let(IosMediaPlatform::readFile)?.decodeToString()?.takeLast(PREVIOUS_TAIL_CHARS),
        )
    }

    /** A sent report carries the crash; the next one should not repeat it. */
    fun forgetCrash() {
        crashPath?.let(IosMediaPlatform::deleteFile)
    }

    private const val PREVIOUS_TAIL_CHARS = 12_000
}
