package com.fersaiyan.cyanbridge.shared.live

import kotlin.math.abs

/** An 8x8 grey picture of what Gemini Live saw last: the same view is not sent again. */
object LiveSceneSignature {
    const val EDGE = 8

    /** Mean grey difference (0-255) from which a view counts as another one. */
    private const val CHANGE_THRESHOLD = 6

    /** [pixels]: the picture scaled to [EDGE] x [EDGE], ARGB. */
    fun of(pixels: IntArray): IntArray = IntArray(pixels.size) { i ->
        val p = pixels[i]
        (((p shr 16) and 0xff) * 3 + ((p shr 8) and 0xff) * 6 + (p and 0xff)) / 10
    }

    fun changed(previous: IntArray?, now: IntArray): Boolean {
        if (previous == null) return true
        return now.indices.sumOf { abs(now[it] - previous[it]) } / now.size >= CHANGE_THRESHOLD
    }
}
