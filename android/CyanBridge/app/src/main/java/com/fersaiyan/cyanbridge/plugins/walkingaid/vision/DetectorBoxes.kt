package com.fersaiyan.cyanbridge.plugins.walkingaid.vision

import kotlin.math.abs

/**
 * Box coordinate scale for a detector output, decided once per output tensor, never per value. Deciding per value (the
 * old `|v| > 1.5 -> pixels` rule) turned pixel coordinates 0-1.5 px from the left or top edge into 0-1.0 of the frame:
 * exactly the edge-touching boxes of close objects on the float GPU/NPU paths, which output corners in pixels.
 */
internal object DetectorBoxes {
    /** True when the first four channels ([4 x boxCount], channel-major) hold pixel coordinates: any |value| > 1.5. */
    fun inPixels(values: FloatArray, boxCount: Int): Boolean {
        val n = minOf(values.size, 4 * boxCount)
        for (i in 0 until n) if (abs(values[i]) > 1.5f) return true
        return false
    }

    fun normalize(value: Float, dimension: Int, inPixels: Boolean): Float =
        (if (inPixels) value / dimension.toFloat() else value).coerceIn(0f, 1f)
}
