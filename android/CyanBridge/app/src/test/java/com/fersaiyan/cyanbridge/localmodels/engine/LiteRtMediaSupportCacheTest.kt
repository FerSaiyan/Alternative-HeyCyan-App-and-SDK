package com.fersaiyan.cyanbridge.localmodels.engine

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** 2.6.0 ANRs: ModelInfo.from ran on the main thread when the AI button or wake word routed a question. */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = android.app.Application::class)
class LiteRtMediaSupportCacheTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val probeThreads = CopyOnWriteArrayList<Boolean>()
    private lateinit var model: File

    @Before fun setUp() {
        LiteRtMediaSupportCache.clearForTest()
        model = File(context.filesDir, "gemma.litertlm").apply { writeText("bundle") }
        LiteRtMediaSupportCache.probe = {
            probeThreads += Looper.getMainLooper().isCurrentThread
            LiteRtMediaSupport(audio = true, vision = true)
        }
    }

    @After fun tearDown() {
        LiteRtMediaSupportCache.probe = { LiteRtModelProbe.mediaSupport(it) }
        LiteRtMediaSupportCache.clearForTest()
    }

    @Test fun mainThreadMissNeverProbesAndIsUnknown() {
        assertNull(LiteRtMediaSupportCache.cachedHearsAudio(context, model.path))
        assertNull(LiteRtMediaSupportCache.mediaSupport(context, model.path))
        waitForFill()
        assertTrue("probe ran on the main thread", probeThreads.none { it })
        // Filled on IO: the next main-thread read hits without probing.
        val probes = probeThreads.size
        assertEquals(true, LiteRtMediaSupportCache.cachedHearsAudio(context, model.path))
        assertEquals(probes, probeThreads.size)
    }

    @Test fun storedResultSurvivesTheProcessAndAChangedFileProbesAgain() {
        background { LiteRtMediaSupportCache.lookup(context, model.path) }
        LiteRtMediaSupportCache.clearForTest() // a new process: memory empty, the preference stays
        LiteRtMediaSupportCache.probe = { error("probed again") }
        assertEquals(true, LiteRtMediaSupportCache.cachedHearsAudio(context, model.path))

        model.writeText("a different, longer bundle")
        var offMain: Boolean? = true
        background { offMain = LiteRtMediaSupportCache.cachedHearsAudio(context, model.path) }
        assertNull("the cached read never probes, off the main thread either", offMain)
    }

    private fun waitForFill() {
        val deadline = System.currentTimeMillis() + 5_000
        while (probeThreads.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        Thread.sleep(50) // the preference write after the probe
    }

    private fun background(block: () -> Unit) = Thread(block).apply { start(); join() }
}
