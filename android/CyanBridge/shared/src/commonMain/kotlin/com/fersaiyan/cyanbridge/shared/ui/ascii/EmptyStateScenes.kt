package com.fersaiyan.cyanbridge.shared.ui.ascii

import kotlin.math.floor
import kotlin.math.sin

/** Empty chat list: typing dots bounce in an empty speech bubble. */
object TypingScene : AsciiScene {
    override val cols = 28
    override val rows = 8
    override val fps = 20
    override val still = 0.4

    override fun frame(t: Double, g: AsciiGrid, env: AsciiEnv) {
        g.box(4, 0, 23, 5, Ink.DIM, round = true)
        g.set(7, 5, '┬', Ink.DIM)
        g.set(7, 6, '╯', Ink.DIM)
        for (i in 0..2) {
            val up = sin(t * 6 - i * 0.9) > 0.55
            g.set(10 + i * 4, if (up) 2 else 3, '●', if (up) Ink.P else Ink.P2)
        }
        if (floor(t * 2).toInt() % 2 == 1) g.set(24, 7, '▌', Ink.P)
    }
}
