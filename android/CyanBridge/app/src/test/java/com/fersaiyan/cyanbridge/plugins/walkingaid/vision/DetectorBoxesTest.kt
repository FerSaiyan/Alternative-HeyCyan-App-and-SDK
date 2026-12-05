package com.fersaiyan.cyanbridge.plugins.walkingaid.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DetectorBoxesTest {
    /** Two boxes, channel-major [4 x 2]: a close object touching the left/top edge (0.8 px, 1.2 px) and a far one. */
    private val pixelBoxes = floatArrayOf(
        0.8f, 300f, // left
        1.2f, 280f, // top
        250f, 340f, // right
        600f, 330f, // bottom
    )

    @Test
    fun edgeTouchingPixelBoxStaysAtTheEdge() {
        val inPixels = DetectorBoxes.inPixels(pixelBoxes, boxCount = 2)
        assertTrue(inPixels)
        // The old per-value rule read 0.8 px and 1.2 px as already normalised: 0.8 / 1.0 of the frame.
        assertEquals(0.8f / 640f, DetectorBoxes.normalize(pixelBoxes[0], 640, inPixels), 1e-6f)
        assertEquals(1.2f / 640f, DetectorBoxes.normalize(pixelBoxes[2], 640, inPixels), 1e-6f)
        assertEquals(250f / 640f, DetectorBoxes.normalize(pixelBoxes[4], 640, inPixels), 1e-6f)
    }

    @Test
    fun normalisedOutputsPassThrough() {
        val normalised = floatArrayOf(0.001f, 0.4f, 0.002f, 0.5f, 0.3f, 0.6f, 0.9f, 0.7f)
        val inPixels = DetectorBoxes.inPixels(normalised, boxCount = 2)
        assertFalse(inPixels)
        assertEquals(0.001f, DetectorBoxes.normalize(normalised[0], 640, inPixels), 1e-7f)
        assertEquals(1f, DetectorBoxes.normalize(1.2f, 640, inPixels), 0f)
    }
}
