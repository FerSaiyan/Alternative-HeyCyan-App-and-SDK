package com.fersaiyan.cyanbridge.plugins.walkingaid.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

/**
 * Synthetic disparity of a pinhole camera at eye height (1.6 m, 55 degree vertical field of view, pitched down 15 degrees)
 * over flat ground, a 15 cm step up or a 15 cm drop 3 m ahead; same geometry as
 * research/walking-aid-vision/scripts/ground_check.py synth().
 */
class WalkingAidGroundCheckTest {
    private val h = 252
    private val w = 336

    private fun scene(kind: String, dist: Double = 3.0, step: Double = 0.15, pitchDeg: Double = 15.0): FloatArray {
        val f = (h / 2.0) / tan(Math.toRadians(55.0) / 2)
        val th = Math.toRadians(pitchDeg)
        val camH = 1.6
        return FloatArray(h * w) { i ->
            val v = i / w + 0.5 - h / 2.0
            val yn = v / f
            val dy = -yn * cos(th) - sin(th)
            val dz = -yn * sin(th) + cos(th)
            if (dy >= 0) return@FloatArray 0f
            val tg = camH / -dy
            val zg = tg * dz
            val t = when {
                kind == "flat" || zg <= dist -> tg
                kind == "up" -> {
                    val tf = dist / dz
                    val yf = camH + tf * dy
                    if (yf in 0.0..step) tf else (camH - step) / -dy
                }
                else -> (camH + step) / -dy
            }
            (1.0 / t).toFloat()
        }
    }

    /** A relative-depth model's output: unknown scale and shift, small noise (deterministic). */
    private fun relative(d: FloatArray, scale: Float = 3f, shift: Float = 0.2f): FloatArray {
        val rnd = java.util.Random(7)
        return FloatArray(d.size) { scale * d[it] + shift + (rnd.nextGaussian() * 0.004).toFloat() }
    }

    @Test
    fun flatGroundIsOneLine() {
        val bands = WalkingAidGroundCheck.check(relative(scene("flat")), h, w)
        bands.forEach { assertNotNull(it); assertNull(it!!.kind) }
    }

    @Test
    fun stepUpAndDropAheadAreFoundWithTheirSign() {
        val up = WalkingAidGroundCheck.check(relative(scene("up")), h, w)[1]
        assertEquals(WalkingAidGroundCheck.Kind.STEP_UP, up?.kind)
        val drop = WalkingAidGroundCheck.check(relative(scene("down")), h, w)[1]
        assertEquals(WalkingAidGroundCheck.Kind.DROP, drop?.kind)
    }

    @Test
    fun resultDoesNotDependOnTheModelsScaleAndShift() {
        val a = WalkingAidGroundCheck.check(relative(scene("up"), scale = 1f, shift = 0f), h, w)[1]!!
        val b = WalkingAidGroundCheck.check(relative(scene("up"), scale = 20f, shift = 5f), h, w)[1]!!
        assertEquals(a.kind, b.kind)
        assertEquals(a.breakRow, b.breakRow, 1e-9)
    }

    @Test
    fun cellsUnderDetectedObjectsAreLeftOut() {
        // An object covering the lower centre leaves too few ground rows there: no verdict instead of a guess.
        val box = WalkingAidGroundCheck.Box(0.36f, 0.3f, 0.64f, 1f)
        val bands = WalkingAidGroundCheck.check(relative(scene("up")), h, w, listOf(box))
        assertNull(bands[1])
    }

    @Test
    fun confirmerNeedsTheSameHazardTwiceInARowInTheSameBand() {
        val confirmer = WalkingAidGroundConfirmer(maxGapMs = 1_200L)
        val hit = WalkingAidGroundCheck.BandResult(1, WalkingAidGroundCheck.Kind.DROP, -0.1, 0.05, 0.5)
        val flat = WalkingAidGroundCheck.BandResult(1, null, 0.0, 0.9, 0.5)
        assertNull(confirmer.update(listOf(null, hit, null), 0L))
        assertNull(confirmer.update(listOf(null, flat, null), 330L))
        assertNull(confirmer.update(listOf(null, hit, null), 660L))
        assertEquals(hit, confirmer.update(listOf(null, hit, null), 990L))
        // Too far apart in time: not a confirmation.
        assertNull(confirmer.update(listOf(null, hit, null), 3_000L))
    }
}
