package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoState
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoStreamProfile
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LiveVideoStillsTest {
    @Test
    fun theSameViewIsNotSentTwice() = runTest {
        var state: LiveVideoState = LiveVideoState.Playing(640, 360, LiveVideoStreamProfile())
        var grey = 100
        val stills = LiveVideoStills({ state }, { byteArrayOf(1) }, { byteArrayOf(2) }) { IntArray(64) { grey } }
        assertNotNull(stills.capture("turn"))
        grey = 104
        assertNull(stills.capture("turn"))
        grey = 107
        assertNotNull(stills.capture("turn"))
        // Without the video a photo is always taken, and the next frame counts as new.
        state = LiveVideoState.Idle
        assertEquals(2, stills.capture("turn")!!.single())
        state = LiveVideoState.Playing(640, 360, LiveVideoStreamProfile())
        assertNotNull(stills.capture("turn"))
    }
}
