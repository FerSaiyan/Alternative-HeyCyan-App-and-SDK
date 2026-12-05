package com.fersaiyan.cyanbridge.shared.ui.ascii

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.jetbrains_mono_bold
import com.fersaiyan.cyanbridge.shared.generated.resources.jetbrains_mono_regular
import com.fersaiyan.cyanbridge.shared.ui.theme.LocalReducedMotion
import org.jetbrains.compose.resources.Font
import kotlin.math.floor
import kotlin.math.min

/** The surface an animation sits on: faded inks blend toward it, and cut-outs show it. */
enum class AsciiGround { Background, Surface, SurfaceContainerLow, SurfaceContainer, SurfaceContainerHigh, PrimaryContainer, SecondaryContainer, TertiaryContainer, ErrorContainer }

private fun AsciiGround.color(s: ColorScheme): Color = when (this) {
    AsciiGround.Background -> s.background
    AsciiGround.Surface -> s.surface
    AsciiGround.SurfaceContainerLow -> s.surfaceContainerLow
    AsciiGround.SurfaceContainer -> s.surfaceContainer
    AsciiGround.SurfaceContainerHigh -> s.surfaceContainerHigh
    AsciiGround.PrimaryContainer -> s.primaryContainer
    AsciiGround.SecondaryContainer -> s.secondaryContainer
    AsciiGround.TertiaryContainer -> s.tertiaryContainer
    AsciiGround.ErrorContainer -> s.errorContainer
}

private fun AsciiGround.content(s: ColorScheme): Color = when (this) {
    AsciiGround.PrimaryContainer -> s.onPrimaryContainer
    AsciiGround.SecondaryContainer -> s.onSecondaryContainer
    AsciiGround.TertiaryContainer -> s.onTertiaryContainer
    AsciiGround.ErrorContainer -> s.onErrorContainer
    else -> s.onSurfaceVariant
}

/**
 * Resolves an [Ink] against the colour scheme. On light surfaces thin dark strokes already read
 * lighter than light strokes on dark, so faded inks fade much less there.
 */
internal fun resolveInk(ink: Long, s: ColorScheme, ground: Color, kind: AsciiGround, light: Boolean): Color {
    if (Ink.isLiteral(ink)) return Color(0xFF000000 or Ink.literalRgb(ink))
    val fg = kind.content(s)
    val onContainer = kind == AsciiGround.PrimaryContainer || kind == AsciiGround.SecondaryContainer
    return when (ink) {
        Ink.P -> s.primary
        Ink.P2 -> lerp(s.primary, ground, if (light) 0.25f else 0.42f)
        Ink.P3 -> lerp(s.primary, ground, if (light) 0.45f else 0.66f)
        Ink.PC -> s.primaryContainer
        Ink.ONPC -> s.onPrimaryContainer
        Ink.T -> s.tertiary
        Ink.T2 -> lerp(s.tertiary, ground, if (light) 0.25f else 0.42f)
        Ink.V -> if (onContainer) lerp(fg, ground, 0.15f) else s.onSurfaceVariant
        Ink.O -> s.onSurface
        Ink.DIM -> lerp(fg, ground, if (light) 0.3f else 0.5f)
        Ink.FAINT -> lerp(fg, ground, if (light) 0.5f else 0.72f)
        Ink.ERR -> s.error
        Ink.ERRC -> s.errorContainer
        Ink.ONERRC -> s.onErrorContainer
        Ink.BG -> ground
        Ink.ONP -> s.onPrimary
        Ink.ONTC -> s.onTertiaryContainer
        else -> s.onSurface
    }
}

private class GlyphCache {
    var fontPx = -1f
    var bold = false
    val map = HashMap<Char, TextLayoutResult>()
}

private val DarkTile = Color(0xFF0D1114)

/**
 * Plays an [AsciiScene]: a character grid drawn one glyph per cell in JetBrains Mono (bundled, so
 * Android and iOS draw the same glyphs). The size follows the available width; the height keeps
 * the grid's proportions. Purely decorative:
 * - hidden from TalkBack and VoiceOver (clearAndSetSemantics), so nothing in it is ever read aloud;
 * - with the platform's reduced-motion setting it draws one still frame;
 * - frames step at the scene's own rate and stop when the screen is not shown (the frame clock
 *   pauses with the window's lifecycle, and lazy lists dispose items scrolled away).
 */
@Composable
fun AsciiAnimation(
    scene: AsciiScene,
    modifier: Modifier = Modifier,
    ground: AsciiGround = AsciiGround.Surface,
    /** Optional live level 0..1 (for example the microphone), read when each frame is drawn. */
    level: (() -> Float)? = null,
) {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.background.luminance() < 0.5f
    val reduced = LocalReducedMotion.current
    val family = FontFamily(
        Font(Res.font.jetbrains_mono_regular, FontWeight.Normal),
        Font(Res.font.jetbrains_mono_bold, FontWeight.Bold),
    )
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val grid = remember(scene) { AsciiGrid(scene.cols, scene.rows) }
    val cache = remember(scene, family) { GlyphCache() }
    var time by remember(scene) { mutableDoubleStateOf(scene.still) }

    LaunchedEffect(scene, reduced) {
        if (reduced) {
            time = scene.still
            return@LaunchedEffect
        }
        var start = -1L
        var last = -1L
        while (true) {
            withFrameNanos { now ->
                if (start < 0) start = now
                val t = (now - start) / 1e9
                val frame = floor(t * scene.fps).toLong()
                if (frame != last) { last = frame; time = t }
            }
        }
    }

    val tile = scene.darkTile && !dark
    val kind = ground
    val groundColor = if (tile) DarkTile else ground.color(scheme)
    val light = !dark && !tile
    val bold = !dark // light theme: heavier glyphs (thin dark strokes on light read lighter)

    Canvas(
        modifier
            .aspectRatio(scene.cols * 0.6f / (scene.rows * 1.15f))
            .clearAndSetSemantics {},
    ) {
        val cw = size.width / scene.cols
        val chh = size.height / scene.rows
        val fontPx = cw / 0.6f
        if (cache.fontPx != fontPx || cache.bold != bold) {
            cache.map.clear(); cache.fontPx = fontPx; cache.bold = bold
        }
        val style = TextStyle(
            fontFamily = family,
            fontSize = fontPx.toSp(),
            fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        )
        grid.clear()
        scene.frame(time, grid, AsciiEnv(dark = !light, level = level?.invoke()?.toDouble() ?: -1.0))
        if (tile) drawRoundRect(DarkTile, cornerRadius = CornerRadius(min(size.width, size.height) * 0.16f))
        val colors = HashMap<Long, Color>()
        fun color(ink: Long) = colors.getOrPut(ink) { resolveInk(ink, scheme, groundColor, kind, light) }
        for (i in grid.bg.indices) {
            val b = grid.bg[i]
            if (b == 0L) continue
            drawRect(color(b), Offset((i % grid.cols) * cw, (i / grid.cols) * chh), Size(cw + 1f, chh + 1f))
        }
        for (i in grid.ch.indices) {
            val c = grid.ch[i]
            if (c == ' ') continue
            val layout = cache.map.getOrPut(c) { measurer.measure(c.toString(), style) }
            val x = (i % grid.cols) * cw + (cw - layout.size.width) / 2f
            val y = (i / grid.cols) * chh + (chh - layout.size.height) / 2f
            drawText(layout, color = color(grid.ink[i]), topLeft = Offset(x, y))
        }
    }
}
