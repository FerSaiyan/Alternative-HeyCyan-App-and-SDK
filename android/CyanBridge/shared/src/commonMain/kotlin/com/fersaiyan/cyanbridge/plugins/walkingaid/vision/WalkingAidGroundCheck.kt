package com.fersaiyan.cyanbridge.plugins.walkingaid.vision

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Curb / step / drop check on a relative-disparity map (Depth Anything V2: bigger = closer, known only up to scale and
 * shift). For flat ground, disparity is linear in the image row (1/Z of a plane is affine in image coordinates), so in
 * each of three column bands the lower frame reduces to a row profile that is one straight line. A curb or step makes
 * the profile two segments: the far segment sits above the near segment's line (step up: a raised, closer surface) or
 * below it (drop). Measured relative to the near line's disparity span, so the model's unknown scale and shift cancel.
 *
 * Cells covered by detected objects are left out (people and cars are vertical surfaces, YOLO reports them already),
 * except [GROUND_SURFACE_LABELS]: markings on the ground and stairs are the surface this check measures.
 * Thresholds: synthetic pinhole scenes (10-20 cm steps at 2-4 m, recall 0.81 up / 0.83 down) and public flat-ground
 * sequences at 3 Hz (Argoverse 2 + MOT16, 8.6 min: 0 confirmed centre-band warnings, 0.47 per minute in any band);
 * research/walking-aid-vision/scripts/ground_eval_real.py. Not yet validated on real curb clips from the glasses.
 * Python mirror: research/walking-aid-vision/scripts/ground_check.py (keep in sync).
 */
object WalkingAidGroundCheck {
    /** Detector labels that lie on (or are) the walking surface: never masked out of the check. */
    val GROUND_SURFACE_LABELS = setOf("crosswalk", "tactile paving", "manhole", "stairs")

    const val ROI_TOP = 0.55f
    const val ROI_BOTTOM = 0.98f
    private const val COL_LEFT = 0.08f
    private const val COL_RIGHT = 0.92f
    const val ROWS = 28
    private const val MIN_SEG_ROWS = 5
    private const val MIN_VALID_ROWS = 16
    private const val MAX_SSE_RATIO = 0.15
    const val MIN_JUMP = 0.06
    private const val MAX_NEAR_RMS = 0.06
    private const val MIN_FAR_SLOPE_RATIO = 0.4
    private const val MAX_FAR_SLOPE_RATIO = 2.5

    enum class Kind { STEP_UP, DROP }

    /** Normalised box (0..1) of a detected object; its cells are left out of the check. */
    data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float)

    data class BandResult(
        val band: Int,
        /** Null when the band shows one clean ground line (or too little evidence). */
        val kind: Kind?,
        /** Far-segment offset at the break, as a fraction of the near line's disparity span over the ROI. */
        val jump: Double,
        /** Two-segment fit error / one-line fit error (small = a clear break). */
        val sseRatio: Double,
        /** Break position within the ROI (0 = ROI top, 1 = ROI bottom; bigger = closer). */
        val breakRow: Double,
    )

    /** One result per band (left, centre, right); null where the band has too few ground rows. */
    fun check(disparity: FloatArray, height: Int, width: Int, boxes: List<Box> = emptyList()): List<BandResult?> {
        require(disparity.size == height * width) { "disparity has ${disparity.size} values, expected ${height * width}" }
        val profiles = profiles(disparity, height, width, boxes)
        return (0 until 3).map { band -> checkBand(band, profiles[band]) }
    }

    /** Per band, the median over the band's columns of each row cell's mean (NaN where most columns are masked). */
    internal fun profiles(disparity: FloatArray, height: Int, width: Int, boxes: List<Box>): Array<DoubleArray> {
        val r0 = (ROI_TOP * height).toInt()
        val r1 = (ROI_BOTTOM * height).toInt()
        val c0 = (COL_LEFT * width).toInt()
        val c1 = (COL_RIGHT * width).toInt()
        val masked = BooleanArray(height * width)
        for (b in boxes) {
            val y0 = max(0, (b.top * height).toInt())
            val y1 = min(height, ceil(b.bottom * height).toInt())
            val x0 = max(0, (b.left * width).toInt())
            val x1 = min(width, ceil(b.right * width).toInt())
            for (y in y0 until y1) for (x in x0 until x1) masked[y * width + x] = true
        }
        val edges = IntArray(ROWS + 1) { (r0 + (r1 - r0) * it.toDouble() / ROWS).roundToInt() }
        val bands = IntArray(4) { (c0 + (c1 - c0) * it.toDouble() / 3).roundToInt() }
        return Array(3) { band ->
            DoubleArray(ROWS) { row ->
                val ys = edges[row]
                val ye = max(edges[row + 1], ys + 1)
                val columnMeans = ArrayList<Double>(bands[band + 1] - bands[band])
                for (x in bands[band] until bands[band + 1]) {
                    var sum = 0.0
                    var n = 0
                    for (y in ys until ye) {
                        val i = y * width + x
                        if (!masked[i]) { sum += disparity[i]; n++ }
                    }
                    if (n > 0) columnMeans += sum / n
                }
                val columns = bands[band + 1] - bands[band]
                if (columnMeans.size * 2 < columns) Double.NaN else median(columnMeans)
            }
        }
    }

    private class Line(val a: Double, val b: Double, val sse: Double)

    private fun fitLine(y: DoubleArray, p: DoubleArray, from: Int, to: Int): Line? {
        val n = to - from
        if (n < 2) return null
        var my = 0.0; var mp = 0.0
        for (i in from until to) { my += y[i]; mp += p[i] }
        my /= n; mp /= n
        var vy = 0.0; var cov = 0.0
        for (i in from until to) { vy += (y[i] - my) * (y[i] - my); cov += (y[i] - my) * (p[i] - mp) }
        if (vy <= 0.0) return null
        val b = cov / vy
        val a = mp - b * my
        var sse = 0.0
        for (i in from until to) { val r = p[i] - (a + b * y[i]); sse += r * r }
        return Line(a, b, sse)
    }

    internal fun checkBand(band: Int, profile: DoubleArray): BandResult? {
        val ys = ArrayList<Double>(ROWS)
        val ps = ArrayList<Double>(ROWS)
        for (r in profile.indices) if (!profile[r].isNaN()) { ys += (r + 0.5) / ROWS; ps += profile[r] }
        if (ys.size < MIN_VALID_ROWS) return null
        val y = ys.toDoubleArray()
        val p = ps.toDoubleArray()
        val one = fitLine(y, p, 0, y.size) ?: return null
        if (one.b <= 0.0) return null
        var bestSse = Double.MAX_VALUE
        var bestK = -1
        var bestFar: Line? = null
        var bestNear: Line? = null
        for (k in MIN_SEG_ROWS..(y.size - MIN_SEG_ROWS)) {
            val far = fitLine(y, p, 0, k) ?: continue
            val near = fitLine(y, p, k, y.size) ?: continue
            val sse = far.sse + near.sse
            if (sse < bestSse) { bestSse = sse; bestK = k; bestFar = far; bestNear = near }
        }
        val far = bestFar ?: return null
        val near = bestNear ?: return null
        if (near.b <= 0.0) return null
        val span = near.b
        val breakRow = 0.5 * (y[bestK - 1] + y[bestK])
        val jump = ((far.a + far.b * breakRow) - (near.a + near.b * breakRow)) / span
        val ratio = bestSse / max(one.sse, 1e-12)
        val nearRms = sqrt(near.sse / (y.size - bestK)) / span
        val slopeRatio = far.b / near.b
        val hazard = ratio <= MAX_SSE_RATIO && abs(jump) >= MIN_JUMP && nearRms <= MAX_NEAR_RMS &&
            slopeRatio in MIN_FAR_SLOPE_RATIO..MAX_FAR_SLOPE_RATIO
        return BandResult(
            band = band,
            kind = if (!hazard) null else if (jump > 0) Kind.STEP_UP else Kind.DROP,
            jump = jump,
            sseRatio = ratio,
            breakRow = breakRow,
        )
    }

    private fun median(values: List<Double>): Double {
        val s = values.sorted()
        val m = s.size / 2
        return if (s.size % 2 == 1) s[m] else 0.5 * (s[m - 1] + s[m])
    }

    fun bandPosition(band: Int): String = when (band) {
        0 -> "left"
        2 -> "right"
        else -> "center"
    }
}

/**
 * Speaks a ground hazard only once it is confirmed: the same kind in the same band in two consecutive depth results at
 * most [maxGapMs] apart (single-frame hits on public flat-ground footage were ~0.5 % of frames; two in a row almost
 * never). Not thread-safe: one depth worker feeds it.
 */
class WalkingAidGroundConfirmer(private val maxGapMs: Long = 1_200L) {
    private var previous: List<WalkingAidGroundCheck.Kind?> = emptyList()
    private var previousAtMs = Long.MIN_VALUE

    /** The confirmed hazard (closest band first: centre, then left, right), or null. */
    fun update(results: List<WalkingAidGroundCheck.BandResult?>, frameTimestampMs: Long): WalkingAidGroundCheck.BandResult? {
        val kinds = results.map { it?.kind }
        val confirmed = if (frameTimestampMs - previousAtMs in 0..maxGapMs) {
            listOf(1, 0, 2).firstNotNullOfOrNull { band ->
                val kind = kinds.getOrNull(band)
                results.getOrNull(band)?.takeIf { kind != null && previous.getOrNull(band) == kind }
            }
        } else {
            null
        }
        previous = kinds
        previousAtMs = frameTimestampMs
        return confirmed
    }

    fun reset() {
        previous = emptyList()
        previousAtMs = Long.MIN_VALUE
    }
}
