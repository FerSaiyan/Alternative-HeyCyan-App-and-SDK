package com.fersaiyan.cyanbridge.shared.ui.ascii

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** Empty recordings: a cassette whose reels turn slowly. */
object CassetteScene : AsciiScene {
    override val cols = 32
    override val rows = 9
    override val fps = 12
    override val still = 0.0

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        g.box(1, 0, 30, 7, Ink.V, round = true)
        g.box(6, 2, 25, 4, Ink.DIM)
        g.textC(15.5, 1.0, "C · B  —  side A", Ink.DIM)
        val sp = "|/─\\"[floor(t * 6).toInt() % 4]
        for (rx in intArrayOf(10, 21)) { g.set(rx - 1, 3, '(', Ink.P); g.set(rx, 3, sp, Ink.P); g.set(rx + 1, 3, ')', Ink.P) }
        for (x in 12..19) g.set(x, 3, '─', Ink.FAINT)
        g.text(8, 6, "╱", Ink.DIM); g.text(23, 6, "╲", Ink.DIM)
        for (x in 9..22) g.set(x, 5, '_', Ink.FAINT)
        g.set(4, 6, '○', Ink.DIM); g.set(27, 6, '○', Ink.DIM)
    }
}

/** Empty media: a Polaroid develops out of noise, holds, then fades back. */
object PolaroidScene : AsciiScene {
    override val cols = 26
    override val rows = 12
    override val fps = 16
    override val still = 4.5

    private const val NOISE = " .:░"

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val period = 8.0
        val tt = t % period
        val lvl = if (tt < 4) easeOut(tt / 4) else if (tt < 6.5) 1.0 else 1 - (tt - 6.5) / 1.5
        g.box(3, 0, 22, 11, Ink.V, round = true)
        for (y in 1..7) for (x in 5..20) {
            var ch = ' '
            var role = Ink.V
            val ridge = 4 + (abs(sin(x * 0.42 + 1)) * 2.4).roundToInt()
            val sdx = (x - 16) * ASPECT
            val sdy = y - 2.5
            val sd = hypot(sdx, sdy)
            if (sd < 1.1) { ch = if (sd < 0.6) '█' else '▓'; role = Ink.P }
            else if (sd < 1.9 && (x + y) % 2 == 1) { ch = '·'; role = Ink.P2 }
            else if (y == ridge) {
                val r2 = 4 + (abs(sin((x + 1) * 0.42 + 1)) * 2.4).roundToInt()
                ch = if (r2 > ridge) '\\' else if (r2 < ridge) '/' else '^'
                role = Ink.T
            } else if (y > ridge) { ch = if ((x + y) % 3 != 0) '.' else ':'; role = Ink.T2 }
            if (hash(x, y) < lvl) { if (ch != ' ') g.set(x, y, ch, role) }
            else g.set(x, y, NOISE[floor(hash(x + floor(t * 10), y.toDouble()) * 4).toInt()], Ink.FAINT)
        }
    }
}

/** Loading ribbon: an indeterminate shimmer for full-panel waits (model loading). */
object RibbonScene : AsciiScene {
    override val cols = 30
    override val rows = 3
    override val fps = 30
    override val still = 0.7

    private const val RAMP = " .:-=+*#%@"

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        for (y in 0 until 3) for (x in 0 until g.cols) {
            val v = (sin(x * 0.45 - t * 6 + y * 0.8) + 1) / 2 * sin(PI * x / g.cols)
            val k = floor(v * (RAMP.length - 1)).toInt()
            if (k > 0) g.set(x, y, RAMP[k], if (k > 6) Ink.P else if (k > 3) Ink.P2 else Ink.P3)
        }
    }
}

/** Firmware update dialog: hex bytes stream into the chip while a bar fills. */
object FirmwareScene : AsciiScene {
    override val cols = 40
    override val rows = 7
    override val fps = 20
    override val still = 3.0

    private const val HEX = "0123456789ABCDEF"

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        g.box(28, 1, 37, 5, Ink.O)
        g.textC(33.0, 3.0, "FW", Ink.P)
        for (x in 30..35 step 2) { g.set(x, 0, '┬', Ink.DIM); g.set(x, 6, '┴', Ink.DIM) }
        for (x in 0 until 27) {
            val s = floor(x - t * 10).toInt()
            if (((s % 3) + 3) % 3 == 2) continue
            val ch = HEX[floor(hash(s, 9) * 16 + (x % 3)).toInt() % 16]
            g.set(x, 3, ch, if (x > 20) Ink.P else if (x > 10) Ink.V else Ink.DIM)
        }
        val f = (t % 7) / 7
        for (y in 2..4) for (x in 29..36) if ((x - 29) / 8.0 < f && y != 3) g.set(x, y, '░', Ink.P2)
    }
}

/** Pairing issue dialog: a broken link between glasses and phone, with a probe pulse bouncing at the break. */
object BrokenLinkScene : AsciiScene {
    override val cols = 34
    override val rows = 5
    override val fps = 20
    override val still = 1.0

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        g.text(1, 2, "■-■", Ink.O)
        g.text(30, 1, "┌─┐", Ink.O); g.text(30, 2, "│▪│", Ink.O); g.text(30, 3, "└─┘", Ink.O)
        for (x in 6..27) if (x < 15 || x > 18) g.set(x, 2, if (x % 2 == 1) '─' else ' ', Ink.DIM)
        val blink = floor(t * 2.5).toInt() % 2 == 1
        g.set(16, 2, '×', if (blink) Ink.ERR else Ink.DIM)
        g.set(17, 2, '×', if (blink) Ink.DIM else Ink.ERR)
        val p = (t % 2.4) / 2.4
        val x = if (p < 0.5) 27 - (p / 0.5) * 8 else 19 + ((p - 0.5) / 0.5) * 8
        g.set(x, 2.0, '•', Ink.P)
    }
}
