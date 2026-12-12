package com.fersaiyan.cyanbridge.localmodels.readiness

import android.os.Process
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class BackgroundThreadPriorityTest {
    @Test fun thePreparationRunsAtBackgroundPriorityAlsoOnIoAndTheThreadGetsItsPriorityBack() = runBlocking {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
        val inside = withContext(BackgroundThreadPriority()) {
            val here = Process.getThreadPriority(Process.myTid())
            val onIo = withContext(Dispatchers.IO) { Process.getThreadPriority(Process.myTid()) }
            here to onIo
        }
        assertEquals(Process.THREAD_PRIORITY_BACKGROUND to Process.THREAD_PRIORITY_BACKGROUND, inside)
        assertEquals(Process.THREAD_PRIORITY_DEFAULT, Process.getThreadPriority(Process.myTid()))
    }
}
