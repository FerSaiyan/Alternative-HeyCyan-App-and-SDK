package com.fersaiyan.cyanbridge.shared.ui.ascii

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/** JavaScript's Math.round (ties toward +infinity). */
private fun roundJs(x: Double): Int = floor(x + 0.5).toInt()

/**
 * Battery guide: liquid charge with bubbles. When full, a pair of wayfarer sunglasses (with a smirk)
 * drops onto the battery, a glint crosses the lenses, then they lift off as the charge drains.
 */
object BatteryScene : AsciiScene {
    override val cols = 40
    override val rows = 14
    override val fps = 24
    override val still = 5.8

    private val SHADES = arrayOf(
        "▄▄▄▄▄▄▄▄▄▄▄▄▄▄▄▄▄▄",
        "███████▀▀▀▀███████",
        "▝██████▘  ▝██████▘",
        "  ▀▀▀▀      ▀▀▀▀  ",
        "                  ",
        "       ╰──╯       ",
    )
    private val GLINT = Ink.rgb(0xF2FDFFL)
    private val SHADE = Ink.rgb(0x0B0F12L)

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val period = 8.4
        val tt = t % period
        val level = if (tt < 4.2) 0.5 - 0.5 * cos(PI * tt / 4.2) else if (tt < 7.6) 1.0 else 1 - (tt - 7.6) / 0.8
        val x0 = 5
        val x1 = 32
        val y0 = 1
        val y1 = 10
        val h = y1 - y0 - 1
        val cx = (x0 + x1) / 2.0
        val full = level >= 1
        val showShades = full && tt > 4.4
        g.box(x0, y0, x1, y1, if (full) Ink.P else Ink.V, round = true)
        for (y in y0 + 3..y1 - 3) g.set(x1 + 1, y, '▐', if (full) Ink.P else Ink.V)
        for (x in x0 + 1 until x1) {
            val slosh = 0.28 * sin(x * 0.35 - t * 2.6) * (if (full) 0.4 else 1.0) + 0.18 * sin(t * 1.1) * (x - cx) / 12
            val surf = y1 - level * h + slosh
            for (y in y0 + 1 until y1) {
                val d = y - surf
                if (d > 0.5) {
                    g.setBg(x, y, Ink.P)
                    g.set(x, y, if (d > 3.5) '▒' else '░', Ink.P2)
                } else if (d > -0.5) {
                    g.set(x, y, if ((x + floor(t * 6).toInt()) % 2 != 0) '≈' else '~', Ink.P)
                }
            }
        }
        // bubbles rising through the liquid
        for (i in 0 until 5) {
            val depth = level * h
            if (depth < 2) break
            val bx = x0 + 2 + floor(hash(i, 5) * (x1 - x0 - 3)).toInt()
            val sp = 1.1 + hash(i, 9) * 1.4
            val by = roundJs(y1 - 1 - ((t * sp + hash(i, 2) * 10) % max(1.0, depth - 1)))
            val c = g.get(bx, by)
            if (c == '░' || c == '▒') g.set(bx, by, 'o', Ink.PC)
        }
        if (showShades) {
            val land = easeOutBack((tt - 4.4) / 0.6)
            val lift = if (tt > 7.3) (tt - 7.3) / 0.3 else 0.0
            val sy = (-7 + (y0 + 2 + 7) * land - lift * 11).roundToInt()
            val sx0 = cx.roundToInt() - 9
            val gl = (tt - 5.2) * 22
            for (r in SHADES.indices) {
                val row = SHADES[r]
                for (k in row.indices) {
                    if (row[k] == ' ') continue
                    val y = sy + r
                    if (y < 0) continue
                    val lens = r == 2 || (r == 1 && (k < 7 || k > 10))
                    val band = k + r * 2 - gl
                    val glint = lens && band > -1 && band < 1.2
                    if (y > y0 && y < y1 && sx0 + k > x0 && sx0 + k < x1) g.setBg(sx0 + k, y, Ink.P)
                    g.set(sx0 + k, y, if (glint) '░' else row[k], if (glint) GLINT else SHADE)
                }
            }
            if (floor(t * 2.4).toInt() % 2 != 0) g.set(x1 + 3, y0 + 1, '✶', Ink.T) else g.set(x1 + 4, y0 + 2, '+', Ink.T)
        }
        val label = "${roundJs(level * 100)}%"
        g.textC(cx + 1.5, 12.0, label, if (full) Ink.P else Ink.O)
        if (!full) g.set(roundJs(cx + 1.5 - label.length / 2.0) - 2, 12, '⚡', if (floor(t * 2.5).toInt() % 2 != 0) Ink.T else Ink.T2)
    }
}

/** Optional features: a switchboard. Each plugin's switch flips on and sends pulses down its wire into the bridge hub. */
object FeaturesScene : AsciiScene {
    override val cols = 46
    override val rows = 12
    override val fps = 24
    override val still = 5.8

    private val RY = intArrayOf(1, 4, 7, 10)
    private val NAMES = arrayOf("AutoDiary", "Auto Audio", "Local Agent", "Pro")
    private const val BUS = 31
    private const val HY = 5

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val tt = t % 9.0
        val tOn = DoubleArray(4) { 0.5 + it * 0.8 }
        val k = DoubleArray(4) { i ->
            val tOff = 7.4 + (3 - i) * 0.15
            clamp((tt - tOn[i]) / 0.25) * (1 - clamp((tt - tOff) / 0.25))
        }
        val on = k.count { it > 0.5 }
        val any = on > 0
        for (y in RY[0]..RY[3]) g.set(BUS, y, '│', if (any) Ink.P3 else Ink.FAINT)
        for (x in BUS + 1 until 35) g.set(x, HY, '─', if (any) Ink.P2 else Ink.FAINT)
        g.set(BUS, HY, '├', if (any) Ink.P3 else Ink.FAINT)
        for (i in 0 until 4) {
            val isOn = k[i] > 0.5
            val ry = RY[i]
            g.set(1, ry, '[', if (isOn) Ink.P else Ink.DIM)
            g.set(6, ry, ']', if (isOn) Ink.P else Ink.DIM)
            val thumb = 2 + roundJs(k[i] * 3)
            for (x in 2..5) {
                if (x == thumb) g.set(x, ry, if (isOn) '●' else '○', if (isOn) Ink.P else Ink.V)
                else g.set(x, ry, if (isOn && x < thumb) '━' else '·', if (isOn) Ink.P2 else Ink.FAINT)
            }
            g.text(8, ry, NAMES[i], if (isOn) Ink.O else Ink.V)
            for (x in 20 until BUS) g.set(x, ry, '─', if (isOn) Ink.P3 else Ink.FAINT)
            g.set(BUS, ry, if (i == 0) '╮' else if (i == 3) '╯' else '┤', if (any) Ink.P3 else Ink.FAINT)
            if (isOn) {
                val px = doubleArrayOf(20.0, BUS.toDouble(), BUS.toDouble(), 35.0)
                val py = doubleArrayOf(ry.toDouble(), ry.toDouble(), HY.toDouble(), HY.toDouble())
                val segs = DoubleArray(3) { j -> kotlin.math.abs(px[j + 1] - px[j]) + kotlin.math.abs(py[j + 1] - py[j]) }
                val len = segs.sum()
                for (ph in doubleArrayOf(0.0, 0.5)) {
                    var d = ((tt - tOn[i]) * 11 / len + ph) % 1 * len
                    for (j in 0 until 3) {
                        if (d <= segs[j]) {
                            val u = if (segs[j] != 0.0) d / segs[j] else 0.0
                            g.set(px[j] + (px[j + 1] - px[j]) * u, py[j] + (py[j + 1] - py[j]) * u, '•', Ink.P)
                            break
                        }
                        d -= segs[j]
                    }
                }
            }
        }
        g.box(35, 2, 44, 8, if (any) Ink.P else Ink.DIM, round = true)
        val pulse = on == 4 && floor(t * 3).toInt() % 2 != 0
        g.textC(40.0, 4.0, "◆", if (any) (if (pulse) Ink.T else Ink.P) else Ink.DIM)
        g.textC(40.0, 6.0, k.joinToString("") { if (it > 0.5) "●" else "○" }, if (any) Ink.P else Ink.DIM)
    }
}

/** Finish: a check mark draws itself, confetti bursts, then sparkles twinkle around the check. */
object DoneScene : AsciiScene {
    override val cols = 44
    override val rows = 15
    override val fps = 30
    override val still = 4.0

    private val PX = doubleArrayOf(13.0, 18.0, 31.0)
    private val PY = doubleArrayOf(8.0, 12.0, 3.0)
    private val SEG = doubleArrayOf(hypot(5.0, 4.0), hypot(13.0, 9.0))
    private const val CONFETTI = "*+·◆•x"
    private val ROLES = longArrayOf(Ink.P, Ink.T, Ink.O, Ink.P2, Ink.ERR)

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val total = SEG[0] + SEG[1]
        val drawn = easeOut(t / 0.9) * total
        var acc = 0.0
        for (s in 0 until 2) {
            val ax = PX[s]
            val ay = PY[s]
            val bx = PX[s + 1]
            val by = PY[s + 1]
            val segLen = SEG[s]
            var k = 0
            while (k <= segLen * 3) {
                val u = k / (segLen * 3)
                if (acc + u * segLen > drawn) break
                val x = ax + (bx - ax) * u
                val y = ay + (by - ay) * u
                g.set(x, y, '█', Ink.P)
                g.set(x + 1, y, '█', Ink.P)
                k++
            }
            acc += segLen
        }
        // confetti burst
        val tb = t - 0.85
        if (tb > 0 && tb < 3.2) for (i in 0 until 70) {
            val ang = hash(i, 1) * TAU
            val sp = 6 + hash(i, 2) * 12
            val vx = cos(ang) * sp / ASPECT * 0.55
            val vy = sin(ang) * sp * 0.55 - 6
            val x = 22 + vx * tb
            val y = 7 + vy * tb + 9 * tb * tb
            if (y > g.rows) continue
            g.set(x, y, CONFETTI[i % 6], ROLES[i % 5])
        }
        // idle twinkle
        if (t > 2.6) for (i in 0 until 6) {
            val k = floor(t * 1.5 + i * 0.37).toInt()
            val x = 8 + floor(hash(i, k) * 28).toInt()
            val y = 1 + floor(hash(k, i) * 12).toInt()
            val ph = (t * 1.5 + i * 0.37) % 1
            val ch = if (ph < 0.25) '·' else if (ph < 0.5) '+' else if (ph < 0.75) '*' else '·'
            if (g.get(x, y) == ' ') g.set(x, y, ch, if (i % 2 != 0) Ink.T else Ink.P2)
        }
    }
}
