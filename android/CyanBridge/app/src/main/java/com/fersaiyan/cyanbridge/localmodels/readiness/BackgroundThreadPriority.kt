package com.fersaiyan.cyanbridge.localmodels.readiness

import android.os.Process
import kotlinx.coroutines.ThreadContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Runs a coroutine at [Process.THREAD_PRIORITY_BACKGROUND] on whatever thread resumes it (also inside its
 * withContext(Dispatchers.IO) blocks) and gives each thread its own priority back when the coroutine leaves it. Threads
 * the code starts meanwhile (the runtime's compile and inference threads) inherit the lower priority. Used for the
 * preparation's engine compile, so the UI keeps the CPU on slow phones (2.6.0 ANRs on a Blu VIEW PRO 5G).
 */
class BackgroundThreadPriority : ThreadContextElement<Int> {
    companion object Key : CoroutineContext.Key<BackgroundThreadPriority>

    override val key: CoroutineContext.Key<BackgroundThreadPriority> get() = Key

    override fun updateThreadContext(context: CoroutineContext): Int {
        val previous = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrDefault(Process.THREAD_PRIORITY_DEFAULT)
        // A larger value is a lower priority: never raise a thread that is already lower.
        if (previous < Process.THREAD_PRIORITY_BACKGROUND) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
        }
        return previous
    }

    override fun restoreThreadContext(context: CoroutineContext, oldState: Int) {
        runCatching { Process.setThreadPriority(oldState) }
    }
}
