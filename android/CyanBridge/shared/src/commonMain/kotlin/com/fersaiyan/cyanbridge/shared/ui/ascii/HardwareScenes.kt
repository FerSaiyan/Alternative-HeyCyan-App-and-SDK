package com.fersaiyan.cyanbridge.shared.ui.ascii

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Smartglasses, solid: raymarched wayfarer rims (thicker brow), battery-pod temples, camera lens and LED,
 * lit and shaded per cell. The pair turns far enough to show the temples and, while it faces the viewer,
 * the right lens shows a small HUD.
 */
object GlassesScene : AsciiScene {
    override val cols = 92
    override val rows = 19
    override val fps = 15
    override val still = 6.28

    private const val LC = -1.17
    private const val RC = 1.17
    private const val HX = 0.93
    private const val HY = 0.6
    private const val CR = 0.34
    private const val CAM_X = -2.02
    private const val CAM_Y = 0.44
    private const val CAM_Z = 0.11
    private const val LED_X = 2.02
    private const val LED_Y = 0.44
    private const val LED_Z = 0.1
    private const val RAMP = ".,-~:;=!*#\$@"

    private val WHITE = Ink.rgb("#ffffff")

    /** Capsules: ax, ay, az, bx, by, bz, radius. */
    private val CAPS: Array<DoubleArray> = run {
        val list = ArrayList<DoubleArray>()
        for (s in doubleArrayOf(-1.0, 1.0)) {
            list.add(doubleArrayOf(s * 2.06, 0.44, 0.0, s * 2.22, 0.44, -0.2, 0.11))        // end piece
            list.add(doubleArrayOf(s * 2.22, 0.44, -0.2, s * 2.3, 0.42, -1.7, 0.15))        // battery pod
            list.add(doubleArrayOf(s * 2.3, 0.42, -1.7, s * 2.36, 0.36, -3.0, 0.075))       // temple
            list.add(doubleArrayOf(s * 2.36, 0.36, -3.0, s * 2.33, -0.26, -3.55, 0.075))    // ear hook
        }
        list.add(doubleArrayOf(-0.25, 0.4, 0.02, 0.0, 0.5, 0.04, 0.07))                     // bridge
        list.add(doubleArrayOf(0.0, 0.5, 0.04, 0.25, 0.4, 0.02, 0.07))
        list.toTypedArray()
    }

    private val EXT: Array<DoubleArray> = arrayOf(
        doubleArrayOf(-2.36, 0.36, -3.0), doubleArrayOf(2.36, 0.36, -3.0),
        doubleArrayOf(-2.15, 0.0, 0.0), doubleArrayOf(2.15, 0.0, 0.0),
    )
    private val BLO = doubleArrayOf(-2.62, -0.82, -3.8)
    private val BHI = doubleArrayOf(2.62, 0.82, 0.3)
    private val HUD: Array<Array<String>> = arrayOf(
        arrayOf("12:04", "↑ 200 m"), arrayOf("Bus 42", "3 min"), arrayOf("● REC", "00:12"),
    )

    private fun rim(px: Double, py: Double, pz: Double, cx: Double): Double {
        val x = px - cx
        val y = py
        val d2 = sdRoundRect2(x * (1 - 0.08 * max(0.0, -y) / HY), y, HX, HY, CR)
        val r = 0.075 + 0.075 * clamp((y + 0.1) / 0.6) // thicker brow
        return hypot(d2, pz) - r
    }

    private fun capsule(px: Double, py: Double, pz: Double, c: DoubleArray): Double {
        val pax = px - c[0]; val pay = py - c[1]; val paz = pz - c[2]
        val bax = c[3] - c[0]; val bay = c[4] - c[1]; val baz = c[5] - c[2]
        val h = clamp((pax * bax + pay * bay + paz * baz) / (bax * bax + bay * bay + baz * baz))
        val qx = pax - bax * h; val qy = pay - bay * h; val qz = paz - baz * h
        return sqrt(qx * qx + qy * qy + qz * qz) - c[6]
    }

    /** Distance to the frame; writes the part id (0 frame, 1 camera, 2 LED) into [idOut]. */
    private fun map(px: Double, py: Double, pz: Double, idOut: IntArray?): Double {
        var d = min(rim(px, py, pz, LC), rim(px, py, pz, RC))
        var id = 0
        for (c in CAPS) {
            val e = capsule(px, py, pz, c)
            if (e < d) { d = e; id = 0 }
        }
        val cx = px - CAM_X; val cy = py - CAM_Y; val cz = pz - CAM_Z
        val cd = sqrt(cx * cx + cy * cy + cz * cz) - 0.1
        if (cd < d) { d = cd; id = 1 }
        val lx = px - LED_X; val ly = py - LED_Y; val lz = pz - LED_Z
        val ld = sqrt(lx * lx + ly * ly + lz * lz) - 0.065
        if (ld < d) { d = ld; id = 2 }
        if (idOut != null) idOut[0] = id
        return d
    }

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val light = !env.dark
        // turn far enough to show the temples, pausing a moment facing the viewer
        val sw = sin(t * 0.45)
        val yaw = if (t < 1.5) 1.45 + (1.0 * sin(0.675) - 1.45) * easeOut(t / 1.5)
        else 1.0 * sign(sw) * abs(sw).pow(0.8)
        val pitch = 0.22
        val cy = cos(yaw); val sy = sin(yaw); val cp = cos(pitch); val sp = sin(pitch)
        // view -> object: undo pitch (about x), then yaw (about y)
        fun toObj(x: Double, y: Double, z: Double, out: DoubleArray) {
            val y1 = y * cp + z * sp
            val z1 = -y * sp + z * cp
            out[0] = x * cy - z1 * sy
            out[1] = y1
            out[2] = x * sy + z1 * cy
        }
        val lw = DoubleArray(3)
        run {
            val l = sqrt(0.45 * 0.45 + 0.75 * 0.75 + 0.55 * 0.55)
            toObj(-0.45 / l, 0.75 / l, 0.55 / l, lw)
        }
        val dist = 9.0
        val sc = 6.0
        val cyRow = rows / 2.0 - 1.6
        // keep the whole pair centred as it turns: the near temple swings out to one side
        var exMax = Double.NEGATIVE_INFINITY
        var exMin = Double.POSITIVE_INFINITY
        for (e in EXT) {
            val x1 = e[0] * cy + e[2] * sy
            val z1 = -e[0] * sy + e[2] * cy
            val z2 = e[1] * sp + z1 * cp
            val pr = x1 * dist / (dist - z2)
            if (pr > exMax) exMax = pr
            if (pr < exMin) exMin = pr
        }
        val cxCol = cols / 2.0 - ((exMax + exMin) / 2) * sc / ASPECT
        val ledOn = floor(t * 1.6).toInt() % 2 == 0
        val ro = DoubleArray(3)
        toObj(0.0, 0.0, dist, ro)
        val rd = DoubleArray(3)
        val idBuf = IntArray(1)
        val hitEps = 0.42 / sc

        for (row in 0 until rows) for (col in 0 until cols) {
            val u = (col + 0.5 - cxCol) * ASPECT / sc
            val v = -(row + 0.5 - cyRow) / sc
            val vl = sqrt(u * u + v * v + dist * dist)
            toObj(u / vl, v / vl, -dist / vl, rd)
            // ray vs the object's bounding box; most cells miss and skip the march
            var tmin = 0.0
            var tmax = 1e9
            for (k in 0..2) {
                if (abs(rd[k]) < 1e-6) {
                    if (ro[k] < BLO[k] || ro[k] > BHI[k]) { tmin = 1.0; tmax = 0.0 }
                    continue
                }
                var a = (BLO[k] - ro[k]) / rd[k]
                var b = (BHI[k] - ro[k]) / rd[k]
                if (a > b) { val s = a; a = b; b = s }
                tmin = max(tmin, a)
                tmax = min(tmax, b)
            }
            var tt = tmin
            var hit = -1
            var px = 0.0; var py = 0.0; var pz = 0.0
            var i = 0
            while (i < 36 && tt < tmax) {
                px = ro[0] + rd[0] * tt; py = ro[1] + rd[1] * tt; pz = ro[2] + rd[2] * tt
                val d = map(px, py, pz, idBuf)
                if (d < hitEps) { hit = idBuf[0]; break } // cone test: thin rims still cover the cell they cross
                tt += d * 0.9
                i++
            }
            // lens: the z = 0 plane inside either rim, if it is in front of any frame hit
            var lensOn = false
            var lensC = 0.0; var lensX = 0.0; var lensY = 0.0
            if (abs(rd[2]) > 1e-4) {
                val tl = -ro[2] / rd[2]
                if (tl > 0 && (hit < 0 || tl < tt)) {
                    val lx = ro[0] + rd[0] * tl
                    val ly = ro[1] + rd[1] * tl
                    if (sdRoundRect2(lx - LC, ly, HX - 0.08, HY - 0.08, CR - 0.05) < 0) { lensOn = true; lensC = LC; lensX = lx; lensY = ly }
                    if (sdRoundRect2(lx - RC, ly, HX - 0.08, HY - 0.08, CR - 0.05) < 0) { lensOn = true; lensC = RC; lensX = lx; lensY = ly }
                }
            }
            if (hit >= 0) {
                val e = 0.01
                var nx = map(px + e, py, pz, null) - map(px - e, py, pz, null)
                var ny = map(px, py + e, pz, null) - map(px, py - e, pz, null)
                var nz = map(px, py, pz + e, null) - map(px, py, pz - e, null)
                var nl = sqrt(nx * nx + ny * ny + nz * nz)
                if (nl == 0.0) nl = 1.0
                nx /= nl; ny /= nl; nz /= nl
                val vx = -rd[0]; val vy = -rd[1]; val vz = -rd[2]
                val nL = nx * lw[0] + ny * lw[1] + nz * lw[2]
                val diff = max(0.0, nL)
                val nv = max(0.0, nx * vx + ny * vy + nz * vz)
                val rx = 2 * nL * nx - lw[0]; val ry = 2 * nL * ny - lw[1]; val rz = 2 * nL * nz - lw[2]
                val spec = max(0.0, rx * vx + ry * vy + rz * vz).pow(22)
                // a fill light from the viewer's side keeps the temples readable when they face sideways
                val inten = clamp(0.2 + 0.55 * diff + 0.25 * nv + 0.3 * (1 - nv).pow(2))
                if (hit == 1) {
                    g.set(col, row, if (spec > 0.3) '•' else '◉', if (spec > 0.3) Ink.O else Ink.P)
                    continue
                }
                if (hit == 2) {
                    g.set(col, row, '●', if (ledOn) Ink.ERR else Ink.DIM)
                    continue
                }
                if (spec > 0.45) {
                    g.set(col, row, '@', if (light) Ink.P else WHITE)
                    continue
                }
                val ii = if (light) 0.35 + 0.65 * inten else inten // denser glyphs on light surfaces
                val ch = RAMP[min(RAMP.length - 1, floor(ii * RAMP.length).toInt())]
                val role = if (light) (if (inten > 0.38) Ink.O else Ink.V)
                else if (inten > 0.68) Ink.O else if (inten > 0.38) Ink.V else Ink.DIM
                g.set(col, row, ch, role)
            } else if (lensOn) {
                val band = (lensX - lensC) * 1.4 + lensY * 1.1 + sin(t * 0.4) * 0.3
                if (abs(band - 0.35) < 0.09 || abs(band + 0.45) < 0.05) g.set(col, row, '/', Ink.P3)
                else if ((col + row * 2) % 7 == 0) g.set(col, row, '·', Ink.FAINT)
            }
        }
        // display in the right lens while facing the viewer (drawn on top, clipped to the lens)
        if (cos(yaw) > 0.8) {
            val msg = HUD[floor(t / 5).toInt() % HUD.size]
            val shown = floor(((t % 5) - 0.2) * 14).toInt()
            val hx = cxCol + (RC * cy) * sc / ASPECT
            val hy = cyRow - 0.4
            var k = 0
            for (r in msg.indices) {
                val line = msg[r]
                for (i in line.indices) {
                    if (k < shown && line[i] != ' ') {
                        g.set(hx - line.length / 2.0 + i, hy + r, line[i], if (line[i] == '●') Ink.ERR else Ink.P)
                    }
                    k++
                }
            }
        }
    }
}

/**
 * On-device AI: a 3D graphics card seen from above at three quarters, 2 x 2 samples a cell, depth tested,
 * one glyph family per material. CPU / NPU / GPU orbit it and hide behind it; when the GPU is the one in use
 * the fans spin up and heat shimmers above the card.
 */
object GpuScene : AsciiScene {
    override val cols = 60
    override val rows = 20
    override val fps = 20
    override val still = 7.4

    private const val SS = 2
    private const val M_CARD = 0
    private const val M_BRACKET = 1
    private const val M_GOLD = 2
    private const val M_RIM = 3
    private const val M_HUB = 4
    private const val M_BLADE = 5
    private const val M_CAVITY = 6
    private const val M_SHROUD = 7
    private const val M_ACCENT = 8
    private const val M_STRIP = 9
    private const val M_TOP = 10
    private const val M_FINS = 11
    private const val FR = 1.02

    /** Boxes in card space (x right, y up, z toward the viewer): x0, x1, y0, y1, z0, z1. */
    private val BOXES: Array<DoubleArray> = arrayOf(
        doubleArrayOf(-3.0, 3.0, -1.2, 1.2, -0.9, 0.0),
        doubleArrayOf(-3.18, -3.04, -1.55, 1.45, -0.92, -0.05),
        doubleArrayOf(-2.2, 0.9, -1.48, -1.2, -0.72, -0.64),
    )
    private val BOX_MAT = intArrayOf(M_CARD, M_BRACKET, M_GOLD)
    private val FANS = doubleArrayOf(-1.5, 1.5)
    private val NAMES = arrayOf("CPU", "NPU", "GPU")

    /** Glyph family per material, indexed by M_*. */
    private val FAM: Array<String> = arrayOf(
        ".:-=",  // card
        ":#",    // bracket
        "===",   // gold
        "oO@",   // rim
        "(@@",   // hub
        "+*#",   // blade
        " ..",   // cavity
        ".:-=",  // shroud
        "==#",   // accent
        "~≈≈",   // strip
        ".-=",   // top
        "|||",   // fins
    )

    /** Ray vs box: returns the entry t (NaN on a miss) and writes the entry face normal into [n]. */
    private fun hitBox(o: DoubleArray, d: DoubleArray, b: DoubleArray, n: DoubleArray): Double {
        var t0 = -1e9
        var t1 = 1e9
        var nAxis = -1
        for (k in 0..2) {
            val lo = b[k * 2]
            val hi = b[k * 2 + 1]
            if (abs(d[k]) < 1e-9) {
                if (o[k] < lo || o[k] > hi) return Double.NaN
                continue
            }
            var a = (lo - o[k]) / d[k]
            var bb = (hi - o[k]) / d[k]
            if (a > bb) { val s = a; a = bb; bb = s }
            if (a > t0) { t0 = a; nAxis = k }
            t1 = min(t1, bb)
        }
        if (t0 > t1 || t1 < 0) return Double.NaN
        n[0] = 0.0; n[1] = 0.0; n[2] = 0.0
        if (nAxis >= 0) n[nAxis] = -sign(d[nAxis])
        return t0
    }

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val light = !env.dark
        val active = floor(t / 3).toInt() % 3
        val gpuOn = active == 2
        val yaw = -0.3 + 0.08 * sin(t * 0.5)
        val pitch = 0.3
        val cy = cos(yaw); val sy = sin(yaw); val cp = cos(pitch); val sp = sin(pitch)
        // card -> view: yaw about y, then pitch about x (tilting the top toward the viewer)
        fun toView(x: Double, y: Double, z: Double, out: DoubleArray) {
            val x1 = x * cy + z * sy
            val z1 = -x * sy + z * cy
            out[0] = x1
            out[1] = y * cp - z1 * sp
            out[2] = y * sp + z1 * cp
        }
        fun viewZ(x: Double, y: Double, z: Double): Double = y * sp + (-x * sy + z * cy) * cp
        fun toCard(x: Double, y: Double, z: Double, out: DoubleArray) {
            val y1 = y * cp + z * sp
            val z1 = -y * sp + z * cp
            out[0] = x * cy - z1 * sy
            out[1] = y1
            out[2] = x * sy + z1 * cy
        }
        val lv = DoubleArray(3)
        run {
            val l = sqrt(0.4 * 0.4 + 0.9 * 0.9 + 0.7 * 0.7)
            toCard(-0.4 / l, 0.9 / l, 0.7 / l, lv)
        }
        val dir = DoubleArray(3)
        toCard(0.0, 0.0, -1.0, dir)
        val sc = 3.9
        val cxCol = cols / 2.0 + 2
        val cyRow = rows / 2.0 + 0.6
        val spin = t * (if (gpuOn) 7.0 else 3.2)
        val depth = FloatArray(cols * rows) { -1e9f }
        val o = DoubleArray(3)
        val nTmp = DoubleArray(3)
        val nBest = DoubleArray(3)

        for (r in 0 until rows) for (c in 0 until cols) {
            var shadeSum = 0.0
            var hits = 0
            var mat = -1
            var zNear = -1e9
            for (sy2 in 0 until SS) for (sx2 in 0 until SS) {
                val vx = (c + (sx2 + 0.5) / SS - cxCol) * ASPECT / sc
                val vy = -(r + (sy2 + 0.5) / SS - cyRow) / sc
                toCard(vx, vy, 20.0, o)
                var bestT = 0.0
                var bm = -1
                for (bi in BOXES.indices) {
                    val h = hitBox(o, dir, BOXES[bi], nTmp)
                    if (!h.isNaN() && (bm < 0 || h < bestT)) {
                        bestT = h; bm = BOX_MAT[bi]
                        nBest[0] = nTmp[0]; nBest[1] = nTmp[1]; nBest[2] = nTmp[2]
                    }
                }
                if (bm < 0) continue
                val p0 = o[0] + dir[0] * bestT
                val p1 = o[1] + dir[1] * bestT
                val p2 = o[2] + dir[2] * bestT
                val lam = max(0.0, nBest[0] * lv[0] + nBest[1] * lv[1] + nBest[2] * lv[2])
                var inten = 0.18 + 0.7 * lam
                var m = bm
                if (bm == M_CARD) {
                    if (nBest[2] > 0.5) { // front: shroud and fans
                        var inFan = false
                        for (fx in FANS) {
                            val dx = p0 - fx
                            val dy = p1
                            val d = hypot(dx, dy) / FR
                            if (d > 1.06) continue
                            inFan = true
                            if (d > 0.93) { inten = 0.95; m = M_RIM }
                            else if (d < 0.2) { inten = if (d < 0.09) 1.0 else 0.75; m = M_HUB }
                            else {
                                val s = sin(9 * (atan2(dy, dx) - spin) + d * 3.2)
                                if (s > 0.2) { inten = 0.45 + 0.4 * s * (1 - d * 0.3); m = M_BLADE } else { inten = 0.08; m = M_CAVITY }
                            }
                        }
                        if (!inFan) {
                            m = M_SHROUD
                            inten *= 0.62
                            if (abs(p0) < 0.12 || abs(abs(p1) - 1.08) < 0.05) { inten = 0.85; m = M_ACCENT }
                        }
                    } else if (nBest[1] > 0.5) { // top edge: light strip with a travelling wave
                        m = if (abs(p2 + 0.45) < 0.16) M_STRIP else M_TOP
                        if (m == M_STRIP) inten = 0.55 + 0.45 * (0.5 + 0.5 * sin(p0 * 1.6 - t * 3))
                    } else if (nBest[0] > 0.5) { // side: heatsink fins
                        m = M_FINS
                        inten *= if (floor((p2 + 1) * 12).toInt() % 2 != 0) 1.0 else 0.45
                    }
                }
                shadeSum += clamp(inten)
                hits++
                if (mat < 0 || m == M_RIM || m == M_HUB || m == M_STRIP || m == M_ACCENT || m == M_BLADE) mat = m
                zNear = max(zNear, viewZ(p0, p1, p2))
            }
            if (hits == 0) continue
            val inten = shadeSum / (SS * SS) * (if (hits < SS * SS) 0.85 else 1.0)
            // one glyph family per material, the light picks within it
            val fam = FAM[mat]
            val ch = fam[min(fam.length - 1, floor(inten * fam.length).toInt())]
            val idx = r * cols + c
            if (ch == ' ') { depth[idx] = zNear.toFloat(); continue }
            var role = when (mat) {
                M_BLADE -> if (gpuOn) Ink.P else Ink.P2
                M_RIM -> Ink.O
                M_HUB -> Ink.O
                M_STRIP -> if (gpuOn) Ink.P else Ink.T
                M_ACCENT -> Ink.P
                M_GOLD -> Ink.T
                M_CAVITY -> Ink.FAINT
                M_SHROUD -> if (inten > 0.45) Ink.V else Ink.DIM
                M_TOP -> Ink.V
                M_FINS -> Ink.DIM
                M_BRACKET -> Ink.V
                else -> Ink.V
            }
            if (light) role = when (role) {
                Ink.V -> Ink.O
                Ink.DIM -> Ink.V
                Ink.FAINT -> Ink.DIM
                Ink.P2 -> Ink.P
                else -> role
            }
            g.set(c, r, ch, role)
            depth[idx] = zNear.toFloat()
        }
        // orbiting backends, hidden where the card is nearer
        val pv = DoubleArray(3)
        for (i in 0 until 3) {
            val a = t * 0.45 + i * TAU / 3
            toView(cos(a) * 3.5, -0.9, sin(a) * 3.6 - 0.45, pv)
            val x = cxCol + pv[0] * sc / ASPECT
            val y = cyRow - pv[1] * sc
            val on = i == active
            val s = if (on) "[${NAMES[i]}]" else NAMES[i]
            val x0 = (x - s.length / 2.0).roundToInt()
            val yy = y.roundToInt()
            var hidden = false
            for (k in s.indices) {
                val xk = x0 + k
                if (yy >= 0 && yy < rows && xk >= 0 && xk < cols && depth[yy * cols + xk].toDouble() > pv[2]) hidden = true
            }
            if (!hidden) g.text(x0, yy, s, if (on) Ink.P else if (pv[2] > 0) Ink.V else Ink.DIM)
        }
        if (gpuOn) for (i in 0 until 8) {
            val ph = (t * 1.2 + hash(i, 8)) % 1.0
            val x = 14 + floor(hash(i, 4) * 32).toInt() + sin(t * 3 + i).roundToInt()
            val y = 2 - floor(ph * 3).toInt()
            if (g.get(x, y) == ' ') g.set(x, y, if (ph < 0.5) '~' else '˜', if (ph < 0.5) Ink.P3 else Ink.FAINT)
        }
    }
}

/**
 * Vision assistance (halftone): an almond eye with a fibred iris, limbal ring, pupil and catchlight; it glances
 * around, blinks with lashes, and each blink sends sound waves out both sides (seeing becomes hearing).
 */
object EyeSoundScene : AsciiScene {
    override val cols = 84
    override val rows = 24
    override val fps = 24
    override val still = 2.2

    private val WHITE = Ink.rgb("#ffffff")

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val kk = 2.0
        val cx = 21.0
        val cy = 6.0
        val w = 6.6
        val amp = 3.2
        val period = 3.6
        val bt = t % period
        val open = if (bt < 0.24) abs(bt - 0.12) / 0.12 else 1.0 // 1 open, 0 shut
        val gx = 1.1 * sin(t * 0.55) + 0.35 * sin(t * 1.7)
        val gy = 0.35 * sin(t * 0.9)
        // sound waves launched at each blink, left and right of the eye
        val age = bt + (if (bt < 0.12) period else 0.0) - 0.12
        for (y in 0 until g.rows) for (x in 0 until g.cols) {
            val bx = (x / kk - cx) * ASPECT
            val by = y / kk - cy
            val u = abs(bx) / w
            for (k in 0 until 3) {
                val r = w + 0.6 + (age - k * 0.22) * 3.6
                val dd = hypot(bx, by * 1.25)
                if (age - k * 0.22 > 0 && r < w + 3.8 && abs(dd - r) < 0.2 && abs(by) < 3.0 && abs(bx) > w + 0.3)
                    g.dot(x, y, 0.9 - (r - w) / 5, INK_T)
            }
            if (u > 1.08) continue
            val shape = max(0.0, 1 - u * u).pow(0.75)
            val top = -amp * shape * open
            val bot = amp * 0.78 * shape * open
            // lids: bright upper line (with lashes), softer lower line
            val dTop = abs(by - top)
            val dBot = abs(by - bot)
            if (u <= 1 && dTop < 0.28) { g.dot(x, y, 0.95, INK_O); continue }
            if (u <= 1 && dBot < 0.22 && open > 0.2) { g.dot(x, y, 0.5, INK_O); continue }
            if (open > 0.5 && u < 0.85 && by < top && by > top - 1.1) {
                val lash = abs(((bx + 20) * 1.6) % 1.6 - 0.8) < 0.22 && (top - by) < 0.6 + 0.5 * (1 - u)
                if (lash) { g.dot(x, y, 0.7, INK_O); continue }
            }
            if (by <= top || by >= bot) continue
            // inside the eye
            val ix = bx - gx
            val iy = by - gy
            val ir = hypot(ix, iy * 1.05)
            val iR = 2.15
            if (ir < iR) {
                if (ir < 0.78) { // pupil (dark) with a catchlight
                    if (hypot(ix + 0.32, iy + 0.38) < 0.26) g.set(x, y, '●', WHITE)
                    continue
                }
                val fib = 0.5 + 0.5 * sin(atan2(iy, ix) * 26 + ir * 3)
                val limbal = if (ir > iR - 0.35) 0.35 else 0.0
                g.dot(x, y, clamp(0.55 + 0.35 * fib * (1 - ir / iR) - limbal + 0.15), INK_P)
                continue
            }
            // sclera: soft, darker toward the lids and corners
            val occl = min(by - top, bot - by) / (amp * shape + 0.01)
            g.dot(x, y, 0.16 + 0.32 * clamp(occl * 1.6) * (1 - u * 0.6), INK_O)
        }
    }
}

/** Glasses connection / device scan: radar sweep around the phone; nearby glasses light up as the beam passes. */
object RadarScene : AsciiScene {
    override val cols = 46
    override val rows = 17
    override val fps = 24
    override val still = 9.5

    private class Blip(val a: Double, val d: Double, val at: Double, val name: String)

    private val BLIPS = arrayOf(
        Blip(5.4, 5.2, 1.6, "Mentra"),
        Blip(2.3, 6.6, 4.2, "HeyCyan"),
        Blip(0.6, 4.0, 7.0, "G2"),
    )

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val cx = 23
        val cy = 8
        val sweep = (t * 2.0) % TAU
        for (y in 0 until g.rows) for (x in 0 until g.cols) {
            val dx = (x - cx) * ASPECT
            val dy = (y - cy).toDouble()
            val d = hypot(dx, dy)
            if (d > 8.3) continue
            val a = (atan2(dy, dx) + TAU) % TAU
            val behind = (sweep - a + TAU) % TAU // how far behind the beam
            if (behind < 0.07 && d > 1.2) { g.set(x, y, if (d > 6) '·' else if (d > 3) ':' else '|', Ink.P); continue }
            if (behind < 0.9 && d > 1.2) {
                g.set(x, y, if (behind < 0.35) ':' else '.', if (behind < 0.35) Ink.P2 else Ink.P3)
                continue
            }
            val ring = abs(d - 3.0) < 0.28 || abs(d - 5.8) < 0.28 || abs(d - 8.0) < 0.28
            if (ring && (x + y) % 2 == 0) g.set(x, y, '·', Ink.FAINT)
        }
        // phone in the middle
        g.text(cx - 1, cy - 1, "┌─┐", Ink.O)
        g.text(cx - 1, cy, "│▪│", Ink.O)
        g.text(cx - 1, cy + 1, "└─┘", Ink.O)
        for (b in BLIPS) {
            if (t < b.at) continue
            val bx = cx + cos(b.a) * b.d / ASPECT
            val by = cy + sin(b.a) * b.d
            val since = ((sweep - b.a + TAU) % TAU) / TAU // 0 right after the beam passes
            val fresh = t - b.at < 0.6
            val role = if (fresh) Ink.T else if (since < 0.35) Ink.P else Ink.P2
            val rx = bx.roundToInt()
            val ry = by.roundToInt()
            g.text(rx - 1, ry, "■-■", role)
            g.textC(bx, (ry + 1).toDouble(), b.name, if (since < 0.5 || fresh) Ink.V else Ink.DIM)
        }
    }
}
