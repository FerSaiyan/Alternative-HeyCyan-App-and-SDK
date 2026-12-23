package com.fersaiyan.cyanbridge.plugins.walkingaid

import kotlin.math.abs

/**
 * Estimates global image translation so head turns do not become object motion, from the brightness of frames scaled
 * down to [SAMPLE_WIDTH] x [SAMPLE_HEIGHT]. Not thread-safe.
 */
class WalkingAidMotionEstimator {
    private class MotionFrame(val timestampMs: Long, val luminance: IntArray)

    private var previousFrame: MotionFrame? = null

    fun reset() {
        previousFrame = null
    }

    /** The shift from the previous frame to this one; [pixels]: the scaled-down frame (packed RGB, row-major). */
    fun motionForFrame(pixels: IntArray, capturedAtMs: Long): CameraMotionEstimate {
        val current = MotionFrame(capturedAtMs, luminance(pixels))
        val previous = previousFrame
        previousFrame = current
        if (previous == null || current.timestampMs <= previous.timestampMs) {
            return CameraMotionEstimate.NONE
        }

        var bestDx = 0
        var bestDy = 0
        var bestError = Float.MAX_VALUE
        var zeroShiftError = Float.MAX_VALUE
        for (dy in -MAX_SHIFT_PIXELS..MAX_SHIFT_PIXELS) {
            for (dx in -MAX_SHIFT_PIXELS..MAX_SHIFT_PIXELS) {
                val error = translationError(previous.luminance, current.luminance, dx, dy)
                if (dx == 0 && dy == 0) zeroShiftError = error
                if (error < bestError) {
                    bestError = error
                    bestDx = dx
                    bestDy = dy
                }
            }
        }

        if (bestError == Float.MAX_VALUE || zeroShiftError <= 0f) {
            return CameraMotionEstimate.NONE
        }
        val improvement = ((zeroShiftError - bestError) / zeroShiftError).coerceIn(0f, 1f)
        if (improvement < MIN_CONFIDENCE) return CameraMotionEstimate.NONE
        return CameraMotionEstimate(
            deltaXNormalized = bestDx.toFloat() / SAMPLE_WIDTH,
            deltaYNormalized = bestDy.toFloat() / SAMPLE_HEIGHT,
            confidence = improvement,
        )
    }

    private fun luminance(pixels: IntArray): IntArray = IntArray(pixels.size) { index ->
        val color = pixels[index]
        val red = color shr 16 and 0xFF
        val green = color shr 8 and 0xFF
        val blue = color and 0xFF
        (red * 30 + green * 59 + blue * 11) / 100
    }

    private fun translationError(previous: IntArray, current: IntArray, dx: Int, dy: Int): Float {
        val startX = maxOf(MARGIN, MARGIN - dx)
        val endX = minOf(SAMPLE_WIDTH - MARGIN, SAMPLE_WIDTH - MARGIN - dx)
        val startY = maxOf(MARGIN, MARGIN - dy)
        val endY = minOf(SAMPLE_HEIGHT - MARGIN, SAMPLE_HEIGHT - MARGIN - dy)
        if (startX >= endX || startY >= endY) return Float.MAX_VALUE

        var totalError = 0L
        var samples = 0
        var y = startY
        while (y < endY) {
            var x = startX
            while (x < endX) {
                val previousValue = previous[y * SAMPLE_WIDTH + x]
                val currentValue = current[(y + dy) * SAMPLE_WIDTH + (x + dx)]
                totalError += abs(previousValue - currentValue)
                samples++
                x += SAMPLE_STEP
            }
            y += SAMPLE_STEP
        }
        return if (samples == 0) Float.MAX_VALUE else totalError.toFloat() / samples
    }

    companion object {
        const val SAMPLE_WIDTH = 48
        const val SAMPLE_HEIGHT = 36
        private const val SAMPLE_STEP = 2
        private const val MARGIN = 4
        // 14 of 48 columns: a head turn moves the image ~20 % of its width between frames when detection runs at
        // 1-2 frames per second (CPU fallback, emulator); 8 (17 %) missed those turns entirely.
        private const val MAX_SHIFT_PIXELS = 14
        private const val MIN_CONFIDENCE = 0.08f
    }
}
