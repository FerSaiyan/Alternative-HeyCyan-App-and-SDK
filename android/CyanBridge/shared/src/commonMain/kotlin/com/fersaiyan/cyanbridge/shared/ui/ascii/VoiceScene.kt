package com.fersaiyan.cyanbridge.shared.ui.ascii

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

/**
 * A mirrored speech waveform. With a live microphone level (AsciiEnv.level, 0..1) the bars follow the
 * voice; without one (level < 0) it plays a soft synthetic speech rhythm.
 */
object VoiceScene : AsciiScene {
    override val cols = 46
    override val rows = 11
    override val fps = 30
    override val still = 0.37

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        val cy = 5
        val envelope = if (env.level >= 0) {
            0.12 + 0.88 * clamp(env.level * 1.4)
        } else {
            val syllable = max(0.0, sin(t * 4.2)).pow(0.6)
            val phrase = if (sin(t * 0.9) > -0.35) 1.0 else 0.12
            0.15 + 0.85 * syllable * phrase
        }
        for (x in 1 until cols - 1) {
            val w = sin(PI * x / cols).pow(1.5)
            val a = abs(sin(x * 0.45 + t * 7) * 0.6 + sin(x * 0.17 - t * 3.3) * 0.4)
            val h = envelope * w * a * 5.2
            val full = floor(h).toInt()
            val frac = h - full
            g.set(x, cy, '█', Ink.P)
            for (k in 1..full) {
                val ink = if (k <= 1) Ink.P else if (k <= 3) Ink.P2 else Ink.T
                g.set(x, cy - k, '█', ink)
                g.set(x, cy + k, '█', ink)
            }
            if (frac > 0.35) {
                g.set(x, cy - full - 1, '▄', Ink.P3)
                g.set(x, cy + full + 1, '▀', Ink.P3)
            }
        }
    }
}
