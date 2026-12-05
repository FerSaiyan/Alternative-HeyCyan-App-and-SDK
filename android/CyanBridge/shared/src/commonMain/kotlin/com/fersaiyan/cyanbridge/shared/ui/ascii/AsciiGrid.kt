package com.fersaiyan.cyanbridge.shared.ui.ascii

import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * A character grid that ASCII scenes draw into, one glyph per cell. Each cell has an [Ink]
 * (a theme role or a literal colour) and an optional background ink, so half blocks can sit
 * on a coloured area. Coordinates are rounded like JavaScript's Math.round (ties up), which
 * keeps the scenes identical to the HTML preview they were designed in.
 */
class AsciiGrid(val cols: Int, val rows: Int) {
    val ch = CharArray(cols * rows) { ' ' }
    val ink = LongArray(cols * rows)
    val bg = LongArray(cols * rows)

    fun clear() {
        ch.fill(' ')
        ink.fill(0L)
        bg.fill(0L)
    }

    fun set(x: Double, y: Double, c: Char, color: Long) = set(x.roundToInt(), y.roundToInt(), c, color)
    fun set(x: Int, y: Int, c: Char, color: Long) {
        if (x < 0 || y < 0 || x >= cols || y >= rows) return
        val i = y * cols + x
        ch[i] = c
        ink[i] = color
    }

    fun setBg(x: Double, y: Double, color: Long) = setBg(x.roundToInt(), y.roundToInt(), color)
    fun setBg(x: Int, y: Int, color: Long) {
        if (x < 0 || y < 0 || x >= cols || y >= rows) return
        bg[y * cols + x] = color
    }

    fun get(x: Double, y: Double): Char = get(x.roundToInt(), y.roundToInt())
    fun get(x: Int, y: Int): Char = if (x < 0 || y < 0 || x >= cols || y >= rows) ' ' else ch[y * cols + x]

    fun text(x: Int, y: Int, s: String, color: Long) {
        for (i in s.indices) if (s[i] != ' ') set(x + i, y, s[i], color)
    }
    fun text(x: Double, y: Double, s: String, color: Long) = text(x.roundToInt(), y.roundToInt(), s, color)

    /** Centred on [cx]. */
    fun textC(cx: Double, y: Double, s: String, color: Long) = text((cx - s.length / 2.0).roundToInt(), y.roundToInt(), s, color)

    fun box(x0: Int, y0: Int, x1: Int, y1: Int, color: Long, round: Boolean = false) {
        val tl = if (round) '╭' else '┌'
        val tr = if (round) '╮' else '┐'
        val bl = if (round) '╰' else '└'
        val br = if (round) '╯' else '┘'
        for (x in x0 + 1 until x1) { set(x, y0, '─', color); set(x, y1, '─', color) }
        for (y in y0 + 1 until y1) { set(x0, y, '│', color); set(x1, y, '│', color) }
        set(x0, y0, tl, color); set(x1, y0, tr, color); set(x0, y1, bl, color); set(x1, y1, br, color)
    }
}

/**
 * What colours a cell. Roles follow the Material colour scheme (and the accent profile); faded roles
 * blend toward the surface the scene sits on (its ground). Literal colours are for brand art (the parrot).
 */
object Ink {
    const val NONE = 0L
    const val P = 1L          // primary
    const val P2 = 2L         // primary, faded
    const val P3 = 3L         // primary, more faded
    const val PC = 4L         // primaryContainer
    const val ONPC = 5L       // onPrimaryContainer
    const val T = 6L          // tertiary
    const val T2 = 7L         // tertiary, faded
    const val V = 8L          // onSurfaceVariant (or the ground's content colour, softened)
    const val O = 9L          // onSurface
    const val DIM = 10L       // content colour, faded
    const val FAINT = 11L     // content colour, more faded
    const val ERR = 12L       // error
    const val ERRC = 13L      // errorContainer
    const val ONERRC = 14L    // onErrorContainer
    const val BG = 15L        // the ground itself (cut-outs)
    const val ONP = 16L       // onPrimary
    const val ONTC = 17L      // onTertiaryContainer

    private const val LITERAL = 1L shl 40

    /** A literal colour, 0xRRGGBB. */
    fun rgb(rgb: Long): Long = LITERAL or (rgb and 0xFFFFFF)
    fun rgb(hex: String): Long = rgb(hex.removePrefix("#").toLong(16))
    fun isLiteral(ink: Long) = ink and LITERAL != 0L
    fun literalRgb(ink: Long) = ink and 0xFFFFFF
}

// ---- small maths shared by the scenes (same names as the HTML preview)
const val TAU = 2 * PI

/** Cell width / height: scenes use it to draw round shapes. */
const val ASPECT = 0.5

fun clamp(x: Double, a: Double = 0.0, b: Double = 1.0) = max(a, min(b, x))
fun easeOut(t: Double): Double { val c = clamp(t); return 1 - (1 - c) * (1 - c) * (1 - c) }
fun easeOutBack(t: Double): Double {
    val c = clamp(t); val c1 = 1.70158; val c3 = c1 + 1
    return 1 + c3 * (c - 1) * (c - 1) * (c - 1) + c1 * (c - 1) * (c - 1)
}
fun hash(x: Double, y: Double): Double { val h = sin(x * 127.1 + y * 311.7) * 43758.5453; return h - floor(h) }
fun hash(x: Int, y: Int) = hash(x.toDouble(), y.toDouble())
const val GLITCH = "!<>-_/[]{}=+*^?#%$&01"

/** Outline glyph for a curve whose normal is (nx, ny) in visual space (y down). */
fun slopeChar(nx: Double, ny: Double): Char {
    var a = kotlin.math.atan2(nx, -ny) * 180 / PI
    a = ((a + 180) % 180 + 180) % 180
    return when {
        a < 22.5 || a >= 157.5 -> '-'
        a < 67.5 -> '\\'
        a < 112.5 -> '|'
        else -> '/'
    }
}

/** Line glyph for a segment direction (dx, dy) in cells. */
fun lineChar(dx: Double, dy: Double): Char {
    var a = kotlin.math.atan2(dy, dx * ASPECT) * 180 / PI
    a = ((a % 180) + 180) % 180
    return when {
        a < 22.5 || a >= 157.5 -> '-'
        a < 67.5 -> '\\'
        a < 112.5 -> '|'
        else -> '/'
    }
}

fun sdRoundRect2(x: Double, y: Double, hx: Double, hy: Double, r: Double): Double {
    val qx = kotlin.math.abs(x) - hx + r
    val qy = kotlin.math.abs(y) - hy + r
    return kotlin.math.hypot(max(qx, 0.0), max(qy, 0.0)) + min(max(qx, qy), 0.0) - r
}

fun segDist(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
    val dx = bx - ax; val dy = by - ay
    val h = clamp(((px - ax) * dx + (py - ay) * dy) / (dx * dx + dy * dy))
    return kotlin.math.hypot(px - ax - dx * h, py - ay - dy * h)
}

fun inPoly(x: Double, y: Double, p: List<DoubleArray>): Boolean {
    var c = false
    var j = p.size - 1
    for (i in p.indices) {
        if ((p[i][1] > y) != (p[j][1] > y) && x < (p[j][0] - p[i][0]) * (y - p[i][1]) / (p[j][1] - p[i][1]) + p[i][0]) c = !c
        j = i
    }
    return c
}

/** Halftone dot for an intensity 0..1 (ascii-magic's dot look): null below the threshold. */
fun dotChar(v: Double): Char? = when {
    v < 0.14 -> null
    v < 0.34 -> '·'
    v < 0.6 -> '•'
    else -> '●'
}

/** Sets a halftone dot, picking the ink from a bright/mid/low ladder. */
fun AsciiGrid.dot(x: Int, y: Int, v: Double, ladder: LongArray) {
    val c = dotChar(v) ?: return
    set(x, y, c, ladder[if (v > 0.72) 0 else if (v > 0.45) 1 else 2])
}

val INK_P = longArrayOf(Ink.P, Ink.P2, Ink.P3)
val INK_O = longArrayOf(Ink.O, Ink.V, Ink.DIM)
val INK_T = longArrayOf(Ink.T, Ink.T, Ink.T2)

/** Frame inputs a scene may need besides time. */
class AsciiEnv(
    /** True on a dark surface. Light surfaces get denser, darker drawing. */
    val dark: Boolean,
    /** A live level 0..1 for scenes that follow a signal (the microphone); negative when there is none. */
    val level: Double = -1.0,
)

/**
 * One animation. [frame] draws time [t] (seconds since it appeared) into a cleared grid. [still] is
 * the time drawn once when the platform asks for reduced motion. [darkTile] keeps brand art in its
 * true colours on a dark rounded tile when the theme is light (the parrot, like the app icon).
 */
interface AsciiScene {
    val cols: Int
    val rows: Int
    val fps: Int
    val still: Double
    val darkTile: Boolean get() = false
    fun frame(t: Double, g: AsciiGrid, env: AsciiEnv)
}
