package com.fersaiyan.cyanbridge.ui.guide

import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.util.Log
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** The loops are 4:3 (720 × 540 video, 1200 × 900 stills). */
private const val LOOP_ASPECT = 4f / 3f

/**
 * One guide loop: the muted, looping MP4 while [play] is true and animations are on, otherwise the PNG
 * still. Decorative for screen readers: the row around it carries the full sentence.
 */
@Composable
internal fun GuideLoop(
    video: File?,
    still: File?,
    play: Boolean,
    reduced: Boolean,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .aspectRatio(LOOP_ASPECT)
            .clip(MaterialTheme.shapes.large)
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .clearAndSetSemantics {},
    ) {
        val animate = video != null && !reduced && (play || still == null)
        if (animate) {
            LoopingVideo(video, Modifier.fillMaxSize())
        } else if (still != null) {
            StillImage(still, Modifier.fillMaxSize())
        }
    }
}

@Composable
private fun StillImage(file: File, modifier: Modifier) {
    val bitmap by produceState<ImageBitmap?>(initialValue = null, file) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                // Half size is plenty for the row and the tour card.
                BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 2 })?.asImageBitmap()
            }.getOrNull()
        }
    }
    bitmap?.let { Image(bitmap = it, contentDescription = null, modifier = modifier, contentScale = ContentScale.Fit) }
}

/** MediaPlayer on a TextureView (scrolls cleanly in lists); silent, never takes audio focus. */
@Composable
private fun LoopingVideo(file: File, modifier: Modifier) {
    // A new TextureView per file: the factory runs once, so the tour's next card would keep the old view and its
    // listener (the first loop frozen on every card).
    key(file) {
        val holder = remember { LoopPlayer(file) }
        DisposableEffect(holder) {
            onDispose { holder.release() }
        }
        AndroidView(
            factory = { context -> TextureView(context).apply { surfaceTextureListener = holder } },
            modifier = modifier,
        )
    }
}

private class LoopPlayer(private val file: File) : TextureView.SurfaceTextureListener {
    private var player: MediaPlayer? = null
    private var surface: Surface? = null

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        release()
        val output = Surface(texture)
        surface = output
        player = runCatching {
            MediaPlayer().apply {
                setDataSource(file.path)
                setSurface(output)
                isLooping = true
                setVolume(0f, 0f)
                setOnPreparedListener { it.start() }
                setOnErrorListener { _, what, extra ->
                    Log.w("GlassesGuide", "loop playback error $what/$extra")
                    true
                }
                prepareAsync()
            }
        }.onFailure { Log.w("GlassesGuide", "loop could not start: ${it.javaClass.simpleName}") }.getOrNull()
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        release()
        return true
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit

    fun release() {
        player?.let { runCatching { it.release() } }
        player = null
        surface?.release()
        surface = null
    }
}
