package com.fersaiyan.cyanbridge.shared.ui.ascii

import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// ---- colour helpers on literal 0xRRGGBB values (the parrot keeps the icon's own colours)

/** JavaScript's Math.round (ties toward +infinity). */
private fun jsRound(x: Double): Int = floor(x + 0.5).toInt()

private fun lumRgb(n: Int): Double =
    (0.2126 * ((n shr 16) and 255) + 0.7152 * ((n shr 8) and 255) + 0.0722 * (n and 255)) / 255

/** Channel-wise blend of [a] toward [b] by [k]. */
private fun mixRgb(a: Int, b: Int, k: Double): Int {
    var out = 0
    for (sh in intArrayOf(16, 8, 0)) {
        val x = (a shr sh) and 255
        val y = (b shr sh) and 255
        out = out or (jsRound(x + (y - x) * k) shl sh)
    }
    return out
}

private fun rgbToHsl(n: Int): DoubleArray {
    val r = ((n shr 16) and 255) / 255.0
    val g = ((n shr 8) and 255) / 255.0
    val b = (n and 255) / 255.0
    val mx = max(r, max(g, b))
    val mn = min(r, min(g, b))
    val l = (mx + mn) / 2
    var h = 0.0
    var s = 0.0
    if (mx != mn) {
        val d = mx - mn
        s = if (l > 0.5) d / (2 - mx - mn) else d / (mx + mn)
        h = when (mx) {
            r -> (g - b) / d + (if (g < b) 6 else 0)
            g -> (b - r) / d + 2
            else -> (r - g) / d + 4
        }
        h /= 6
    }
    return doubleArrayOf(h, s, l)
}

private fun hslToRgb(h: Double, s: Double, l: Double): Int {
    fun f(n: Int): Int {
        val k = (n + h * 12) % 12
        val a = s * min(l, 1 - l)
        return jsRound(255 * (l - a * max(-1.0, min(min(k - 3, 9 - k), 1.0))))
    }
    return (f(0) shl 16) or (f(8) shl 8) or f(4)
}

/** Light theme: darker tones of the same hue (dark theme keeps the true icon colours). */
private fun parrotColorLight(rgb: Int, layer: Int): Int {
    val hsl = rgbToHsl(rgb)
    val h = hsl[0]
    val s = hsl[1]
    val l = hsl[2]
    return when (layer) {
        3 -> 0x2A3138
        2 -> hslToRgb(h, s, min(l, 0.3))
        else -> hslToRgb(h, min(1.0, s * 1.05), 0.16 + (1 - l) * 0.42)
    }
}

/** Halftone ("dots") glyph: dot size follows brightness (light theme: darkness of the derived tone). */
private fun dotsGlyph(rgb: Int, layer: Int, light: Boolean): Char {
    if (light) {
        val d = 1 - lumRgb(parrotColorLight(rgb, layer))
        return if (d < 0.42) '·' else if (d < 0.62) '•' else '●'
    }
    val l = lumRgb(rgb)
    if (layer == 3) return '•'
    if (layer == 2) return if (l < 0.3) '●' else '•'
    return if (l < 0.22) '·' else if (l < 0.45) '•' else '●'
}

private fun lit(rgb: Int): Long = Ink.rgb(rgb.toLong())

private class ParrotCell(
    val x: Int,
    val y: Int,
    val layer: Int,
    val settle: Double,
    val glyphDark: Char,
    val glyphLight: Char,
    val inkDark: Long,
    val inkLight: Long,
)

private const val DOT_GLITCH = "·•●○"

/**
 * The parrot (halftone look): decodes out of dot glyphs, blinks, puts its traced shades on (they drop
 * with a little overshoot), then a glint crosses the lenses every few seconds. Without [intro] it starts
 * with the shades already on.
 */
private class ParrotScene(art: ParrotArt, private val intro: Boolean) {
    val cols = art.cols
    val rows = art.rows
    val fps = 30
    val still = if (intro) GLINT0 - 0.2 else 0.3

    private val bird: Array<ParrotCell>
    private val shades: Array<ParrotCell>
    private val eyes = art.eyes
    private val lx0: Int

    init {
        val b = ArrayList<ParrotCell>()
        val s = ArrayList<ParrotCell>()
        val cx = cols / 2.0
        val cy = rows / 2.0
        val maxD = hypot(cx * ASPECT, cy)
        for (y in 0 until rows) for (x in 0 until cols) {
            val layer = art.layers[y][x] - '0'
            if (layer == 0) continue
            val rgb = art.colors[y].substring(x * 6, x * 6 + 6).toInt(16)
            val settle = 0.15 + hypot((x - cx) * ASPECT, y - cy) / maxD * 1.25 + hash(x, y) * 0.45
            if (layer == 1) {
                b += ParrotCell(
                    x, y, layer, settle,
                    glyphDark = dotsGlyph(rgb, layer, light = false),
                    glyphLight = dotsGlyph(rgb, layer, light = true),
                    inkDark = lit(rgb),
                    inkLight = lit(parrotColorLight(rgb, 1)),
                )
            } else {
                // halftone: lift the dark lens and rim dots so the shades read against the background
                val darkRgb = if (layer == 3) 0xCFD8E3 else mixRgb(rgb, 0x7F97B5, 0.45)
                s += ParrotCell(
                    x, y, layer, settle,
                    glyphDark = dotsGlyph(rgb, layer, light = false),
                    glyphLight = dotsGlyph(rgb, layer, light = true),
                    inkDark = lit(darkRgb),
                    inkLight = lit(parrotColorLight(rgb, layer)),
                )
            }
        }
        bird = b.toTypedArray()
        shades = s.toTypedArray()
        lx0 = shades.minOfOrNull { it.x } ?: 0
    }

    fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val light = !env.dark
        val tt = if (intro) t else t + GLINT0 + 0.6
        val landed = tt >= DROP + DUR * 0.6
        for (c in bird) {
            val base = if (light) c.inkLight else c.inkDark
            if (intro) {
                if (t < c.settle - 0.55) continue
                if (t < c.settle) {
                    val i = floor(hash(c.x + floor(t * 18), c.y.toDouble()) * DOT_GLITCH.length).toInt()
                    g.set(c.x, c.y, DOT_GLITCH[i.coerceIn(0, DOT_GLITCH.length - 1)], base)
                    continue
                }
            }
            var col = base
            if (c.y < rows * 0.25 && hash(c.x.toDouble(), floor(tt * 2.5) + c.y * 13) > 0.95) col = if (light) Ink.P else HIGHLIGHT
            g.set(c.x, c.y, if (light) c.glyphLight else c.glyphDark, col)
        }
        if (!landed) {
            val pre = if (light) PRE_LIGHT else PRE_DARK
            for (c in shades) if (!intro || t >= c.settle) g.set(c.x, c.y, if ((c.x * 7 + c.y) % 4 != 0) ':' else '+', pre)
            if (tt > 1.2 && eyes.isNotEmpty()) {
                val blink = tt > 1.75 && tt < 1.9
                val w = if (light) EYE_W_LIGHT else EYE_W_DARK
                val w2 = if (light) EYE_W2_LIGHT else EYE_W2_DARK
                for (e in eyes) {
                    val ex = e[0]
                    val ey = e[1]
                    if (blink) { g.text(ex - 1, ey, "---", w); continue }
                    g.text(ex - 1, ey - 1, ".-.", w2)
                    g.text(ex - 1, ey, "(@)", w)
                    g.text(ex - 1, ey + 1, "'-'", w2)
                }
            }
        }
        if (tt >= DROP) {
            val off = (-10 * (1 - easeOutBack((tt - DROP) / DUR))).roundToInt()
            val gl = if (tt > GLINT0) ((tt - GLINT0) % PERIOD) * cols * 0.6 - 6 else -99.0
            for (c in shades) {
                val y = c.y + off
                if (y < 0) continue
                var ch = if (light) c.glyphLight else c.glyphDark
                var col = if (light) c.inkLight else c.inkDark
                if (c.layer == 2) {
                    val band = (c.x - lx0) + c.y * 2.2 - gl
                    if (band > -1.2 && band < 0.6) {
                        ch = '●'; col = if (light) GLINT_LIGHT else GLINT_DARK
                    } else if (band >= 0.6 && band < 2.2) {
                        ch = '•'; col = if (light) GLINT2_LIGHT else GLINT2_DARK
                    }
                }
                g.set(c.x, y, ch, col)
            }
        }
    }

    private companion object {
        const val DROP = 2.3
        const val DUR = 0.75
        const val GLINT0 = 3.4
        const val PERIOD = 4.2
        val HIGHLIGHT = lit(0xE8FBFF)
        val PRE_DARK = lit(0x5FD4EF)
        val PRE_LIGHT = lit(parrotColorLight(0x5FD4EF, 1))
        val EYE_W_DARK = lit(0xE8FBFF)
        val EYE_W_LIGHT = lit(parrotColorLight(0xE8FBFF, 1))
        val EYE_W2_DARK = lit(0xA6ECFA)
        val EYE_W2_LIGHT = lit(parrotColorLight(0xA6ECFA, 1))
        val GLINT_DARK = lit(0xF2FDFF)
        val GLINT_LIGHT = lit(0xFFFFFF)
        val GLINT2_DARK = lit(0xA6ECFA)
        val GLINT2_LIGHT = lit(0xD4F3FA)
    }
}

/** Welcome hero: the full parrot with its decode intro, on a dark tile in the light theme. */
object ParrotWelcomeScene : AsciiScene {
    private val impl = ParrotScene(ParrotFullArt, intro = true)
    override val cols: Int get() = impl.cols
    override val rows: Int get() = impl.rows
    override val fps: Int get() = impl.fps
    override val still: Double get() = impl.still
    override val darkTile: Boolean get() = true
    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) = impl.frame(t, g, env)
}

/** Small parrot (shades already on, glint only), on a dark tile in the light theme. */
object ParrotMiniScene : AsciiScene {
    private val impl = ParrotScene(ParrotMiniArt, intro = false)
    override val cols: Int get() = impl.cols
    override val rows: Int get() = impl.rows
    override val fps: Int get() = impl.fps
    override val still: Double get() = impl.still
    override val darkTile: Boolean get() = true
    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) = impl.frame(t, g, env)
}
