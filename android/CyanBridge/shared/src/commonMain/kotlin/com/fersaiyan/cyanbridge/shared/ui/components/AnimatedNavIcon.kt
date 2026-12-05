package com.fersaiyan.cyanbridge.shared.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.navigation.AppDestination
import com.fersaiyan.cyanbridge.shared.ui.theme.LocalReducedMotion

/*
 * Bottom-bar icons that move once when their tab becomes selected. They draw the same vectors as
 * the static icons (GlassesOutlined from GlassesIcon.kt; Material Outlined ChatBubbleOutline,
 * LibraryMusic, Extension and Settings), split into parts so each part can move:
 * - Glasses: the lenses draw themselves, the temples unfold, then a glint crosses the lenses.
 * - Chats: the bubble pops in from its tail and types three dots.
 * - Media: the back frame slides in, the front settles and the note hops.
 * - Plugins: the puzzle piece twists and snaps in, with a small spark.
 * - Settings: the gear turns a third of a turn.
 * Decorative only: no content description (the tab label is what TalkBack and VoiceOver read), and
 * with reduced motion the icon simply stays still.
 */

private val Emphasized: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
private val Overshoot: Easing = CubicBezierEasing(0.34f, 1.56f, 0.64f, 1f)
private val GearOvershoot: Easing = CubicBezierEasing(0.34f, 1.35f, 0.64f, 1f)

private fun path(d: String): Path = PathParser().parsePathString(d).toPath()

private object NavPaths {
    val lensLeft = path("M2.5 12.5H10V14.5A3 3 0 0 1 7 17.5H5.5A3 3 0 0 1 2.5 14.5Z")
    val lensRight = path("M14 12.5H21.5V14.5A3 3 0 0 1 18.5 17.5H17A3 3 0 0 1 14 14.5Z")
    val bridge = path("M10 13.2C11.2 12.2 12.8 12.2 14 13.2")
    val templeLeft = path("M2.5 12.5L4 7.5")
    val templeRight = path("M21.5 12.5L20 7.5")
    val lenses = Path().apply { addPath(lensLeft); addPath(lensRight) }
    val chat = path("M20 2H4c-1.1 0-2 .9-2 2v18l4-4h14c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm0 14H6l-2 2V4h16v12z")
    val mediaBack = path("M4 6H2v14c0 1.1.9 2 2 2h14v-2H4V6z")
    val mediaFront = path("M20 2H8c-1.1 0-2 .9-2 2v12c0 1.1.9 2 2 2h12c1.1 0 2-.9 2-2V4c0-1.1-.9-2-2-2zm0 14H8V4h12v12z")
    val mediaNote = path("M12.5 15c1.38 0 2.5-1.12 2.5-2.5V7h3V5h-4v5.51c-.42-.32-.93-.51-1.5-.51-1.38 0-2.5 1.12-2.5 2.5s1.12 2.5 2.5 2.5z")
    val extension = path("M10.5 4.5c.28 0 .5.22.5.5v2h6v6h2c.28 0 .5.22.5.5s-.22.5-.5.5h-2v6h-2.12c-.68-1.75-2.39-3-4.38-3s-3.7 1.25-4.38 3H4v-2.12c1.75-.68 3-2.39 3-4.38 0-1.99-1.24-3.7-2.99-4.38L4 7h6V5c0-.28.22-.5.5-.5m0-2C9.12 2.5 8 3.62 8 5H4c-1.1 0-1.99.9-1.99 2v3.8h.29c1.49 0 2.7 1.21 2.7 2.7s-1.21 2.7-2.7 2.7H2V20c0 1.1.9 2 2 2h3.8v-.3c0-1.49 1.21-2.7 2.7-2.7s2.7 1.21 2.7 2.7v.3H17c1.1 0 2-.9 2-2v-4c1.38 0 2.5-1.12 2.5-2.5S20.38 11 19 11V7c0-1.1-.9-2-2-2h-4c0-1.38-1.12-2.5-2.5-2.5z")
    val settings = path("M19.43 12.98c.04-.32.07-.64.07-.98 0-.34-.03-.66-.07-.98l2.11-1.65c.19-.15.24-.42.12-.64l-2-3.46c-.09-.16-.26-.25-.44-.25-.06 0-.12.01-.17.03l-2.49 1c-.52-.4-1.08-.73-1.69-.98l-.38-2.65C14.46 2.18 14.25 2 14 2h-4c-.25 0-.46.18-.49.42l-.38 2.65c-.61.25-1.17.59-1.69.98l-2.49-1c-.06-.02-.12-.03-.18-.03-.17 0-.34.09-.43.25l-2 3.46c-.13.22-.07.49.12.64l2.11 1.65c-.04.32-.07.65-.07.98 0 .33.03.66.07.98l-2.11 1.65c-.19.15-.24.42-.12.64l2 3.46c.09.16.26.25.44.25.06 0 .12-.01.17-.03l2.49-1c.52.4 1.08.73 1.69.98l.38 2.65c.03.24.24.42.49.42h4c.25 0 .46-.18.49-.42l.38-2.65c.61-.25 1.17-.59 1.69-.98l2.49 1c.06.02.12.03.18.03.17 0 .34-.09.43-.25l2-3.46c.12-.22.07-.49-.12-.64l-2.11-1.65zm-1.98-1.71c.04.31.05.52.05.73 0 .21-.02.43-.05.73l-.14 1.13.89.7 1.08.84-.7 1.21-1.27-.51-1.04-.42-.9.68c-.43.32-.84.56-1.25.73l-1.06.43-.16 1.13-.2 1.35h-1.4l-.19-1.35-.16-1.13-1.06-.43c-.43-.18-.83-.41-1.23-.71l-.91-.7-1.06.43-1.27.51-.7-1.21 1.08-.84.89-.7-.14-1.13c-.03-.31-.05-.54-.05-.74s.02-.43.05-.73l.14-1.13-.89-.7-1.08-.84.7-1.21 1.27.51 1.04.42.9-.68c.43-.32.84-.56 1.25-.73l1.06-.43.16-1.13.2-1.35h1.39l.19 1.35.16 1.13 1.06.43c.43.18.83.41 1.23.71l.91.7 1.06-.43 1.27-.51.7 1.21-1.07.85-.89.7.14 1.13zM12 8c-2.21 0-4 1.79-4 4s1.79 4 4 4 4-1.79 4-4-1.79-4-4-4zm0 6c-1.1 0-2-.9-2-2s.9-2 2-2 2 .9 2 2-.9 2-2 2z")
}

/** Progress 0..1 of a part that starts at [delay] ms and runs [dur] ms, through [easing]. */
private fun part(ms: Float, delay: Float, dur: Float, easing: Easing = LinearEasing): Float =
    easing.transform(((ms - delay) / dur).coerceIn(0f, 1f))

private fun lerp(a: Float, b: Float, k: Float) = a + (b - a) * k

private fun durationOf(d: AppDestination): Int = when (d) {
    AppDestination.GLASSES -> 1140
    AppDestination.CHATS -> 1550
    AppDestination.MEDIA -> 820
    AppDestination.PLUGINS -> 880
    AppDestination.SETTINGS -> 760
}

@Composable
fun AnimatedNavIcon(
    destination: AppDestination,
    selected: Boolean,
    modifier: Modifier = Modifier,
    tint: Color = LocalContentColor.current,
) {
    val reduced = LocalReducedMotion.current
    val duration = durationOf(destination)
    val clock = remember { Animatable(duration.toFloat()) }
    var first by remember { mutableStateOf(true) }
    LaunchedEffect(selected) {
        // Play when a tab becomes selected, not when the screen first appears already selected.
        if (selected && !first && !reduced) {
            clock.snapTo(0f)
            clock.animateTo(duration.toFloat(), tween(duration, easing = LinearEasing))
        }
        first = false
    }
    Canvas(modifier.size(24.dp).clearAndSetSemantics {}) {
        val ms = clock.value
        scale(size.width / 24f, size.height / 24f, pivot = Offset.Zero) {
            when (destination) {
                AppDestination.GLASSES -> drawGlasses(ms, tint)
                AppDestination.CHATS -> drawChat(ms, tint)
                AppDestination.MEDIA -> drawMedia(ms, tint)
                AppDestination.PLUGINS -> drawPlugins(ms, tint)
                AppDestination.SETTINGS -> drawSettings(ms, tint)
            }
        }
    }
}

private val GlassesStroke = Stroke(width = 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round)

private fun DrawScope.drawGlasses(ms: Float, tint: Color) {
    val draw = part(ms, 0f, 420f, Emphasized)
    for (lens in listOf(NavPaths.lensLeft, NavPaths.lensRight)) {
        if (draw >= 1f) drawPath(lens, tint, style = GlassesStroke)
        else {
            val m = PathMeasure().apply { setPath(lens, false) }
            val seg = Path()
            m.getSegment(0f, m.length * draw, seg, true)
            drawPath(seg, tint, style = GlassesStroke)
        }
    }
    drawPath(NavPaths.bridge, tint, style = GlassesStroke)
    val fold = 1f - part(ms, 200f, 520f, Overshoot)
    rotate(-80f * fold, pivot = Offset(2.5f, 12.5f)) { drawPath(NavPaths.templeLeft, tint, style = GlassesStroke) }
    rotate(80f * fold, pivot = Offset(21.5f, 12.5f)) { drawPath(NavPaths.templeRight, tint, style = GlassesStroke) }
    val g = (ms - 620f) / 520f
    if (g in 0f..1f) {
        val a = when { g < 0.2f -> g / 0.2f; g > 0.8f -> (1f - g) / 0.2f; else -> 1f } * 0.9f
        val x = 24f * g
        clipPath(NavPaths.lenses) {
            drawLine(tint.copy(alpha = a), Offset(3f + x, 10f), Offset(x, 20f), strokeWidth = 2.2f)
        }
    }
}

private fun DrawScope.drawChat(ms: Float, tint: Color) {
    val pop = part(ms, 0f, 520f, Overshoot)
    withTransform({
        scale(lerp(0.55f, 1f, pop), lerp(0.55f, 1f, pop), pivot = Offset(4f, 20f))
        rotate(lerp(-12f, 0f, pop), pivot = Offset(4f, 20f))
    }) { drawPath(NavPaths.chat, tint) }
    for (i in 0..2) {
        val p = (ms - 260f - i * 120f) / 1150f
        if (p !in 0f..1f) continue
        val a = when { p < 0.18f -> p / 0.18f; p > 0.75f -> (1f - p) / 0.25f; else -> 1f }
        val dy = if (p < 0.18f) 2f * (1f - p / 0.18f) else 0f
        drawCircle(tint.copy(alpha = a), radius = 1.25f, center = Offset(8f + i * 4f, 9.5f + dy))
    }
}

private fun DrawScope.drawMedia(ms: Float, tint: Color) {
    val back = part(ms, 120f, 460f, Overshoot)
    translate(lerp(3f, 0f, back), lerp(-3f, 0f, back)) { drawPath(NavPaths.mediaBack, tint.copy(alpha = lerp(0.2f, 1f, back))) }
    val front = part(ms, 0f, 320f, Emphasized)
    translate(0f, lerp(1.5f, 0f, front)) { drawPath(NavPaths.mediaFront, tint) }
    val hop = ((ms - 180f) / 640f).coerceIn(0f, 1f)
    val up = if (hop < 0.4f) hop / 0.4f else 1f - (hop - 0.4f) / 0.6f
    translate(0f, -3.5f * up) {
        rotate(-14f * up, pivot = Offset(12.5f, 13f)) { drawPath(NavPaths.mediaNote, tint) }
    }
}

private fun DrawScope.drawPlugins(ms: Float, tint: Color) {
    val snap = part(ms, 0f, 560f, Overshoot)
    withTransform({
        rotate(lerp(-30f, 0f, snap), pivot = Offset(12f, 12f))
        scale(lerp(0.8f, 1f, snap), lerp(0.8f, 1f, snap), pivot = Offset(12f, 12f))
    }) { drawPath(NavPaths.extension, tint) }
    val s = (ms - 360f) / 520f
    if (s in 0f..1f) {
        val a = if (s < 0.4f) s / 0.4f else 1f - (s - 0.4f) / 0.6f
        val k = if (s < 0.4f) lerp(0.4f, 1f, s / 0.4f) else lerp(1f, 1.15f, (s - 0.4f) / 0.6f)
        scale(k, k, pivot = Offset(20f, 4f)) {
            val c = tint.copy(alpha = a)
            drawLine(c, Offset(20.6f, 3.4f), Offset(22.2f, 1.8f), strokeWidth = 1.6f, cap = StrokeCap.Round)
            drawLine(c, Offset(22.2f, 7f), Offset(24f, 7f), strokeWidth = 1.6f, cap = StrokeCap.Round)
            drawLine(c, Offset(17f, 1.8f), Offset(17f, 0f), strokeWidth = 1.6f, cap = StrokeCap.Round)
        }
    }
}

private fun DrawScope.drawSettings(ms: Float, tint: Color) {
    val turn = part(ms, 0f, 760f, GearOvershoot)
    rotate(120f * turn, pivot = Offset(12f, 12f)) { drawPath(NavPaths.settings, tint) }
}
