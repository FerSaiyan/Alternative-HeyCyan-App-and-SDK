package com.fersaiyan.cyanbridge.plugins.walkingaid

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WalkingAidMotionEstimatorTest {
    @Test
    fun detectsGlobalHorizontalShift() {
        val estimator = WalkingAidMotionEstimator()
        assertEquals(CameraMotionEstimate.NONE, estimator.motionForFrame(pattern(shiftX = 0), 1_000L))
        val motion = estimator.motionForFrame(pattern(shiftX = 3), 2_000L)

        assertTrue(motion.deltaXNormalized > 0.03f)
        assertTrue(motion.confidence > 0f)
    }

    private fun pattern(shiftX: Int): IntArray {
        val width = WalkingAidMotionEstimator.SAMPLE_WIDTH
        return IntArray(width * WalkingAidMotionEstimator.SAMPLE_HEIGHT) { i ->
            val x = i % width - shiftX
            val y = i / width
            val value = if (x in 0 until width) (x * 37 + y * 61 + x * y * 3) and 0xFF else 0
            (value shl 16) or (value shl 8) or value
        }
    }
}
