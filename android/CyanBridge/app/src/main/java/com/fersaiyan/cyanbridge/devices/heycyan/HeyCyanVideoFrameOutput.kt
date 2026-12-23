package com.fersaiyan.cyanbridge.devices.heycyan

import android.graphics.Bitmap
import com.fersaiyan.cyanbridge.media.rtsp.VlcFrameReader
import org.videolan.libvlc.MediaPlayer

/** Headless LibVLC output used by Walking Aid for HeyCyan continuous video. */
internal class HeyCyanVideoFrameOutput(onFrame: (Bitmap) -> Unit, onError: (Throwable) -> Unit) {
    private val reader = VlcFrameReader("HeyCyanVisionFrames", 640, 480, onFrame, onError)

    fun attach(player: MediaPlayer) = reader.attach(player)

    fun close(player: MediaPlayer?) = reader.close(player)
}
