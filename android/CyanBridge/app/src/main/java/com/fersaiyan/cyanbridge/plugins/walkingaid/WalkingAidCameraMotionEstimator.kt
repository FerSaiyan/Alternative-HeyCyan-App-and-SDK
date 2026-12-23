package com.fersaiyan.cyanbridge.plugins.walkingaid

import android.content.Context
import android.graphics.Bitmap

/** [WalkingAidMotionEstimator] on the camera's bitmaps. */
class WalkingAidCameraMotionEstimator(@Suppress("UNUSED_PARAMETER") context: Context) {
    private val estimator = WalkingAidMotionEstimator()

    fun start(): Boolean {
        synchronized(estimator) { estimator.reset() }
        return true
    }

    fun stop() {
        synchronized(estimator) { estimator.reset() }
    }

    fun motionForFrame(bitmap: Bitmap, capturedAtMs: Long): CameraMotionEstimate {
        val pixels = downsample(bitmap)
        return synchronized(estimator) { estimator.motionForFrame(pixels, capturedAtMs) }
    }

    private fun downsample(bitmap: Bitmap): IntArray {
        val scaled = Bitmap.createScaledBitmap(bitmap, SAMPLE_WIDTH, SAMPLE_HEIGHT, true)
        val colors = IntArray(SAMPLE_WIDTH * SAMPLE_HEIGHT)
        scaled.getPixels(colors, 0, SAMPLE_WIDTH, 0, 0, SAMPLE_WIDTH, SAMPLE_HEIGHT)
        if (scaled !== bitmap) scaled.recycle()
        return colors
    }

    private companion object {
        const val SAMPLE_WIDTH = WalkingAidMotionEstimator.SAMPLE_WIDTH
        const val SAMPLE_HEIGHT = WalkingAidMotionEstimator.SAMPLE_HEIGHT
    }
}
