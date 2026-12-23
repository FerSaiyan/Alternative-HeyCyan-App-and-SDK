package com.fersaiyan.cyanbridge.devices.eyevue

import android.graphics.Bitmap
import android.graphics.Matrix
import com.fersaiyan.cyanbridge.media.rtsp.VlcFrameReader
import org.videolan.libvlc.MediaPlayer

/** VLC output without a window, turned upright: the same RTSP decoder can feed local vision. */
internal class EyevueVideoFrameOutput(
    onFrame: (Bitmap) -> Unit,
    onError: (Throwable) -> Unit,
    rotationDegrees: Float = -90f,
    width: Int = 640,
    height: Int = 480,
) {
    private val reader = VlcFrameReader(
        "EyevueVisionFrames", width, height,
        onFrame = { frame ->
            val upright = if (rotationDegrees == 0f) frame else Bitmap.createBitmap(
                frame, 0, 0, frame.width, frame.height, Matrix().apply { postRotate(rotationDegrees) }, true,
            )
            if (upright !== frame) frame.recycle()
            onFrame(upright)
        },
        onError = onError,
    )

    fun attach(player: MediaPlayer) = reader.attach(player)

    fun close(player: MediaPlayer?) = reader.close(player)
}
