package com.fersaiyan.cyanbridge.plugins.walkingaid

import com.fersaiyan.cyanbridge.media.rtsp.QuietVideo
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Glasses that stop sending pictures are noticed; pictures nobody asked for are not missed. */
@OptIn(ExperimentalCoroutinesApi::class)
class VideoStallTest {
    /**
     * Seconds until the video counts as stopped, or null within five minutes. Pictures come every 100 ms outside
     * [quiet] (seconds) and until [lastPicture].
     */
    private fun stoppedAfter(quiet: List<IntRange> = emptyList(), lastPicture: Int = 300, quietVideo: Boolean = true): Long? {
        var stopped: Long? = null
        runTest {
            val pause = QuietVideo("heycyan", clockMs = { currentTime }, log = {}).takeIf { quietVideo }
            var lastFrame = 0L
            val glasses = launch {
                while (currentTime < 300_000) {
                    val now = currentTime / 1_000
                    pause?.set(quiet.any { now >= it.first && now < it.last })
                    if (pause?.isQuiet != true && now < lastPicture) lastFrame = currentTime
                    delay(100)
                }
            }
            val watchdog = async {
                runCatching { failWhenVideoStops("Gemini Live", { currentTime }, { lastFrame }) { pause?.sinceQuietMs } }
                    .also { if (it.exceptionOrNull() is IOException) stopped = currentTime / 1_000 }
            }
            glasses.join()
            watchdog.cancel()
        }
        return stopped
    }

    @Test
    fun `a long answer is not a stall, wherever it falls`() {
        assertNull("over the first check", stoppedAfter(listOf(40..80)))
        assertNull("ends just before it", stoppedAfter(listOf(44..60)))
        assertNull(stoppedAfter(listOf(44..59, 61..90, 100..160)))
        assertNull(stoppedAfter())
    }

    @Test
    fun `no pictures after a reopen are a stall, counted from the reopen`() {
        assertEquals(76L, stoppedAfter(listOf(40..60), lastPicture = 40))
        assertEquals(116L, stoppedAfter(listOf(70..100), lastPicture = 70))
    }

    @Test
    fun `a stall without quiet video is noticed as before`() {
        assertEquals(60L, stoppedAfter(lastPicture = 20, quietVideo = false))
        assertEquals(115L, stoppedAfter(lastPicture = 100, quietVideo = false))
        assertEquals("not used yet in this session", 115L, stoppedAfter(lastPicture = 100))
    }
}
