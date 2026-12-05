package com.fersaiyan.cyanbridge.shared.ui.ascii

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/** Halftone scenes are evaluated on a 2x grid (design units = cell / 2), so the dots are fine. */
private const val STATUS_K = 2.0

/** Calls [fn] for every cell with its design coordinates (x / 2, y / 2). Return from the lambda to skip to the next cell. */
private inline fun statusField(g: AsciiGrid, fn: (x: Int, y: Int, X: Double, Y: Double) -> Unit) {
    for (y in 0 until g.rows) for (x in 0 until g.cols) fn(x, y, x / STATUS_K, y / STATUS_K)
}

/** Disconnected glasses: halftone glasses and phone, the link between them broken; signal bars try to climb. */
object OfflineScene : AsciiScene {
    // One row: glasses, unanswered Bluetooth arcs, the broken link, the phone with its signal bars
    // (design space 48 x 9 on a 2x grid, so the dots stay fine). 18 rows instead of 28.
    override val cols = 96
    override val rows = 18
    override val fps = 20
    override val still = 1.6

    private val lensCentres = doubleArrayOf(-2.6, 2.6)
    private const val CY = 4.5

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val period = 3.2
        val tt = t % period
        val failing = tt > 2.3
        val blink = floor(t * 8).toInt() % 2 == 1
        val bars = if (failing) 4 else floor(tt / 0.5).toInt()
        statusField(g) { x, y, X, Y ->
            val gx = (X - 11.5) * ASPECT
            val gy = Y - CY
            for (c in lensCentres) {
                // flat brow, rounder bottom; top (Y 3.0) and bottom (Y 7.0) rims sit on grid rows (0.5 apart),
                // so the lower rim is never skipped between rows
                val d = sdRoundRect2(gx - c, gy - 0.25, 2.1, 1.75, if (gy < 0) 0.55 else 1.35)
                if (abs(d) < 0.3) g.dot(x, y, 0.95 - abs(d) * 1.2, INK_O)
                else if (d < 0) g.dot(x, y, 0.16 + 0.32 * clamp(0.6 - (gx - c + gy) * 0.22), INK_P)
            }
            if (segDist(gx, gy, -0.55, -0.95, 0.55, -0.95) < 0.25) g.dot(x, y, 0.85, INK_O)
            // hinge stubs where the arms would fold back
            if (segDist(abs(gx), gy, 4.7, -1.3, 5.4, -1.5) < 0.22) g.dot(x, y, 0.8, INK_O)
            // bluetooth arcs, fading unanswered
            for (k in 0 until 2) {
                val r = 1 + ((tt * 1.4 + k * 0.5) % 1) * 2.6
                val d = hypot((X - 22.5) * ASPECT, Y - CY)
                if (X > 22.5 && abs(d - r) < 0.18 && abs(Y - CY) < 2.3) g.dot(x, y, 0.62 - r * 0.12, INK_O)
            }
            // broken link toward the phone
            if (abs(Y - CY) < 0.3 && X > 30 && X < 39.5 && abs(X - 34.5) > 1.4 && x % 3 == 0) g.set(x, y, '·', Ink.FAINT)
            // phone
            val pd = sdRoundRect2((X - 43.5) * ASPECT, Y - CY, 1.6, 3.9, 0.7)
            if (abs(pd) < 0.22) g.dot(x, y, 0.9, INK_O)
            // signal bars inside the phone
            for (b in 0 until 4) {
                val bx = 41.6 + b * 1.3
                val top = 6.9 - (b + 1) * 0.85
                if (abs(X - bx) < 0.42 && Y > top && Y < 7.1) {
                    if (b < bars) g.set(x, y, '●', if (failing) (if (blink) Ink.ERR else Ink.DIM) else Ink.P)
                    else g.dot(x, y, 0.2, INK_O)
                }
            }
        }
        g.text((34.5 * STATUS_K).roundToInt() - 1, (CY * STATUS_K).roundToInt(), "×", if (failing && blink) Ink.ERR else Ink.DIM)
    }
}

/** Daily quota: a halftone hourglass; the sand runs out, then it flips over. */
object HourglassScene : AsciiScene {
    override val cols = 60
    override val rows = 30
    override val fps = 20
    override val still = 3.5

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val period = 6.0
        val tt = t % period
        val flip = if (tt > 5.4) (tt - 5.4) / 0.6 else 0.0
        val a = clamp(1 - tt / 5.2)
        val cx = 14.5
        val cy = 7.2
        val sq = if (flip != 0.0) cos(flip * PI) else 1.0
        val div = if (abs(sq) < 0.15) 0.15 else sq
        statusField(g) { x, y, X, Y0 ->
            val Y = cy + (Y0 - cy) / div
            val sx = (X - cx) * ASPECT
            if ((abs(Y - 1.2) < 0.35 || abs(Y - 13.2) < 0.35) && abs(sx) < 4.4) { g.dot(x, y, 0.8, INK_T); return@statusField }
            if (Y < 1.6 || Y > 12.8) return@statusField
            val yy = (Y - cy) / 5.6
            val w = 0.32 + 3.0 * abs(yy).pow(1.15)
            val d = abs(sx) - w
            if (abs(d) < 0.16) { g.dot(x, y, 0.8, INK_O); return@statusField }
            if (d > 0) return@statusField
            val top = yy < 0
            val sand = if (top) yy > -a * 0.92 else yy > 1 - (0.06 + (1 - a) * 0.86) + abs(sx) * 0.16
            if (sand) g.dot(x, y, 0.5 + 0.4 * (1 - abs(sx) / 3.2), INK_P)
            else if ((x + y) % 5 == 0) g.set(x, y, '·', Ink.FAINT)
        }
        if (a > 0 && flip == 0.0) for (k in 0 until 6) {
            val yv = (cy + ((t * 6 + k * 0.9) % 5.4)) * STATUS_K
            g.set(cx * STATUS_K + (if (k % 2 == 1) 0.5 else -0.5), yv, '•', Ink.P)
        }
    }
}

/** Missing permission: a halftone padlock with the Bluetooth mark cut out; the shackle tugs, then a short shake. */
object PadlockScene : AsciiScene {
    override val cols = 56
    override val rows = 30
    override val fps = 20
    override val still = 0.4

    private val shakes = doubleArrayOf(0.6, -0.6, 0.6, -0.6, 0.0)

    /** Bluetooth rune segments (x1, y1, x2, y2) around the body centre. */
    private val rune = arrayOf(
        doubleArrayOf(0.0, -1.9, 0.0, 1.9),
        doubleArrayOf(0.0, -1.9, 1.05, -0.95),
        doubleArrayOf(1.05, -0.95, -1.05, 0.95),
        doubleArrayOf(0.0, 1.9, 1.05, 0.95),
        doubleArrayOf(1.05, 0.95, -1.05, -0.95),
    )

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val ph = t % 2.6
        val shake = if (ph > 1.6 && ph < 1.95) shakes[min(4, floor((ph - 1.6) / 0.35 * 5).toInt())] else 0.0
        val tug = if (ph > 0.9 && ph < 1.5) sin((ph - 0.9) / 0.6 * PI) * 0.8 else 0.0
        val cx = 13.5 + shake
        statusField(g) { x, y, X, Y ->
            val lx = (X - cx) * ASPECT
            // shackle: a U from the top of the body, lifted by the tug
            val sy = Y + tug
            val ux = abs(lx)
            val legs = ux > 2.45 && ux < 3.25 && sy > 4.6 && sy < 7.4
            val arcD = abs(hypot(lx, 4.6 - sy) - 2.85)
            val arc = sy <= 4.6 && arcD < 0.4
            if (legs || arc) g.dot(x, y, 0.85 - (if (legs) 0.0 else arcD), INK_O)
            // body
            val d = sdRoundRect2(lx, Y - 10.3, 5.0, 3.6, 1.0)
            if (d < 0) {
                val bx = lx
                val by = Y - 10.3 // Bluetooth rune, cut out
                val cut = rune.any { s -> segDist(bx, by, s[0], s[1], s[2], s[3]) < 0.2 }
                if (cut) return@statusField
                g.dot(x, y, 0.62 + 0.3 * clamp(0.5 - (bx * 0.06 + by * 0.12)), INK_P)
            }
        }
        if (ph > 1.6 && ph < 2.2) {
            g.set((cx + 7.5) * STATUS_K, 5.0, '×', Ink.ERR)
            g.set((cx - 8) * STATUS_K, 7.0, '×', Ink.ERR)
        }
    }
}

/** Media sync done: photos drop into a tray one by one, then a check mark pops. */
object SyncTrayScene : AsciiScene {
    override val cols = 80
    override val rows = 30
    override val fps = 24
    override val still = 5.4

    private val checkPts = arrayOf(doubleArrayOf(17.5, 3.2), doubleArrayOf(19.5, 5.2), doubleArrayOf(24.0, 0.8))

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val period = 7.0
        val tt = t % period
        val count = 4
        val px0 = DoubleArray(count)
        val py0 = DoubleArray(count)
        var n = 0
        for (i in 0 until count) {
            val t0 = 0.3 + i * 0.9
            if (tt < t0) continue
            val k = easeOutBack(clamp((tt - t0) / 0.7))
            px0[n] = 15 + (i % 2) * 2.5 - i * 0.3
            py0[n] = -4 + (8.6 - i * 0.55 + 4) * k
            n++
        }
        statusField(g) { x, y, X, Y ->
            // tray: open trapezoid
            val ty = Y - 10
            if (ty > 0 && ty < 3.4 && (abs(X - (6 + max(0.0, 3.2 - ty) * 0.9)) < 0.35 ||
                    abs(X - (33 - max(0.0, 3.2 - ty) * 0.9)) < 0.35 ||
                    (abs(ty - 3.2) < 0.25 && X > 6 && X < 33))
            ) g.dot(x, y, 0.8, INK_O)
            for (pi in n - 1 downTo 0) {
                val px = X - px0[pi]
                val py = Y - py0[pi]
                if (px < 0 || px > 9 || py < 0 || py > 3.6) continue
                val edge = px < 0.5 || px > 8.5 || py < 0.45 || py > 3.15
                if (edge) { g.dot(x, y, 0.88, INK_O); return@statusField }
                val sun = hypot((px - 6.6) * ASPECT, py - 1.2) < 0.5
                val mount = py > 3.0 - max(0.0, 1.6 - abs(px - 3.4) * 0.55)
                g.dot(x, y, if (sun) 0.85 else if (mount) 0.7 else 0.25, if (sun) INK_T else if (mount) INK_P else INK_O)
                return@statusField
            }
        }
        if (tt > 4.2 && tt < 6.6) {
            val k = clamp((tt - 4.2) / 0.5)
            for (si in 0 until 2) {
                val a = checkPts[si]
                val b = checkPts[si + 1]
                val f = clamp(k * 2 - si)
                var s2 = 0
                while (s2 <= 24 * f) {
                    val u = s2 / 24.0
                    g.set((a[0] + (b[0] - a[0]) * u) * STATUS_K, (a[1] + (b[1] - a[1]) * u) * STATUS_K, '●', Ink.P)
                    s2++
                }
            }
            if (k >= 1) for (i in 0 until 14) {
                val a = i / 14.0 * TAU
                val r = 3 + (tt - 4.7) * 6
                if (r < 9) g.set((20.5 + cos(a) * r / ASPECT * 0.55) * STATUS_K, (3 + sin(a) * r * 0.5) * STATUS_K, '·', Ink.P2)
            }
        }
    }
}

/** Media transfer: photos hop from the glasses to the phone, with a block progress bar under them. */
object TransferScene : AsciiScene {
    override val cols = 46
    override val rows = 6
    override val fps = 24
    override val still = 3.2

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        g.text(1, 3, "■-■", Ink.O)
        g.text(41, 1, "┌─┐", Ink.O); g.text(41, 2, "│ │", Ink.O); g.text(41, 3, "│▪│", Ink.O); g.text(41, 4, "└─┘", Ink.O)
        for (k in 0 until 3) {
            val p = (t * 0.55 + k / 3.0) % 1
            val x = 5 + p * 34
            val y = 3 - (sin(PI * p) * 2.2).roundToInt()
            g.set(x, y.toDouble(), '■', if (p > 0.85) Ink.P2 else Ink.P)
        }
        val f = (t % 9) / 9
        val w = 34
        for (x in 0 until w) {
            val on = x < f * w
            g.set(5 + x, 5, if (on) '■' else '□', if (on) Ink.P else Ink.FAINT)
        }
    }
}

/** Danger: a solid warning triangle (the "!" is cut out of it), a ripple, a shake, and scrolling hazard tape. */
object DangerScene : AsciiScene {
    override val cols = 28
    override val rows = 11
    override val fps = 20
    override val still = 0.5

    private val shakes = intArrayOf(1, -1, 1, -1, 0)

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val ph = t % 2.8
        val shake = if (ph < 0.32) shakes[min(4, floor(ph / 0.32 * 5).toInt())] else 0
        val cx = 14 + shake
        val tr = 8
        val rr = ((t % 1.4) / 1.4) * 8 + 3
        for (y in 0 until tr) for (x in 0 until g.cols) {
            val d = hypot((x - cx + 0.5) * ASPECT, (y - 4.2) * 1.05)
            if (abs(d - rr) < 0.32) g.set(x, y, '·', if (rr > 8.5) Ink.FAINT else if (rr > 6) Ink.DIM else Ink.ERR)
        }
        for (r in 0 until tr) {
            val left = cx - r - 1
            val right = cx + r
            for (x in left..right) g.set(x, r, if (x == left) '▟' else if (x == right) '▙' else '█', Ink.ERR)
        }
        for (r in 2..4) { g.set(cx - 1, r, '█', Ink.BG); g.set(cx, r, '█', Ink.BG) }
        g.set(cx - 1, 6, '█', Ink.BG); g.set(cx, 6, '█', Ink.BG)
        for (x in 0 until g.cols) for (y in 9..10) {
            val k = floor((x + (if (y == 10) 1 else 0)) / 2.0 + t * 3).toInt() % 2
            g.set(x, y, '▞', if (k == 1) Ink.ERR else Ink.DIM)
        }
    }
}
