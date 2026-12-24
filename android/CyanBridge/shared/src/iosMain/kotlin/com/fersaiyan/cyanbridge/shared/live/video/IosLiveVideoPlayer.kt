package com.fersaiyan.cyanbridge.shared.live.video

import com.fersaiyan.cyanbridge.shared.media.rtsp.H264AccessUnit
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoEndpoint
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoSink
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import com.fersaiyan.cyanbridge.shared.platform.toKotlinBytes
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import platform.CoreFoundation.CFRetain
import platform.CoreGraphics.CGAffineTransformMakeScale
import platform.CoreGraphics.CGAffineTransformMakeTranslation
import platform.CoreGraphics.CGColorSpaceCreateDeviceRGB
import platform.CoreGraphics.CGColorSpaceRelease
import platform.CoreGraphics.CGRectMake
import platform.CoreImage.CIContext
import platform.CoreImage.CIImage
import platform.CoreImage.JPEGRepresentationOfImage
import platform.CoreImage.kCIFormatRGBA8
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.CVPixelBufferRelease
import platform.CoreVideo.CVPixelBufferRetain
import platform.Foundation.CFBridgingRelease
import platform.ImageIO.kCGImageDestinationLossyCompressionQuality

/**
 * An upright frame as ARGB pixels, for a detector: a copy, valid for as long as it is kept. [receivedAtMs] is
 * platformElapsedRealtimeMillis() when it was decoded, and tells one frame from the next.
 */
internal class IosVideoPixels(val argb: IntArray, val width: Int, val height: Int, val receivedAtMs: Long)

/**
 * Decodes the live stream, draws it on the attached views and keeps the newest frame for the AI. One decoder serves
 * both. The newest frame is a retained `CVPixelBuffer`; it is released when the next one replaces it or the video ends.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal class IosLiveVideoPlayer : LiveVideoSink {
    private val lock = SynchronizedObject()
    private val decoder = IosH264Decoder(::onFrame)
    private val views = mutableSetOf<IosLiveVideoView>()
    private var newest: CVPixelBufferRef? = null
    private var newestAt = 0L
    private var rotationDegrees = 0
    private val context by lazy { CIContext() }

    override fun onOpened(endpoint: LiveVideoEndpoint) = synchronized(lock) {
        rotationDegrees = endpoint.profile.rotationDegrees
    }

    override fun onPicture(picture: H264AccessUnit) {
        autoreleasepool { decoder.decode(picture) }
    }

    override fun onClosed() {
        decoder.close()
        synchronized(lock) {
            newest?.let(::CVPixelBufferRelease)
            newest = null
        }
    }

    private fun onFrame(buffer: CVPixelBufferRef) {
        val targets = synchronized(lock) {
            CVPixelBufferRetain(buffer)
            newest?.let(::CVPixelBufferRelease)
            newest = buffer
            newestAt = platformElapsedRealtimeMillis()
            views.toList()
        }
        targets.forEach { it.show(buffer) }
    }

    fun attach(view: IosLiveVideoView) {
        synchronized(lock) { views += view }
        // The picture is there at once instead of at the camera's next frame.
        useNewestFrame(Long.MAX_VALUE) { buffer, _, _ -> view.show(buffer) }
    }

    fun detach(view: IosLiveVideoView) {
        synchronized(lock) { views -= view }
    }

    /**
     * Runs [block] with the newest frame as the camera sent it, the clockwise turn that makes it upright, and when it
     * was decoded (platformElapsedRealtimeMillis); null when there is none younger than [maxAgeMs]. The buffer is only
     * valid inside [block]. Any thread; decoding goes on meanwhile.
     */
    fun <T> useNewestFrame(maxAgeMs: Long, block: (buffer: CVPixelBufferRef, rotationDegrees: Int, receivedAtMs: Long) -> T): T? {
        val (buffer, rotation, receivedAt) = synchronized(lock) {
            val buffer = newest?.takeIf { platformElapsedRealtimeMillis() - newestAt <= maxAgeMs } ?: return@synchronized null
            CVPixelBufferRetain(buffer)
            Triple(buffer, rotationDegrees, newestAt)
        } ?: return null
        try {
            return block(buffer, rotation, receivedAt)
        } finally {
            CVPixelBufferRelease(buffer)
        }
    }

    /** There is a frame no older than [maxAgeMs]. */
    fun hasFrame(maxAgeMs: Long): Boolean = synchronized(lock) { newest != null && platformElapsedRealtimeMillis() - newestAt <= maxAgeMs }

    /** The newest frame upright, at most [maxEdge] pixels on its long side (Android toGeminiLiveJpeg). */
    fun newestJpeg(maxAgeMs: Long, maxEdge: Int = 768, quality: Double = 0.72): ByteArray? = autoreleasepool {
        useNewestFrame(maxAgeMs) { buffer, rotation, _ ->
            val image = upright(buffer, rotation, maxEdge)
            val colors = CGColorSpaceCreateDeviceRGB()
            try {
                val key = CFBridgingRelease(CFRetain(kCGImageDestinationLossyCompressionQuality))
                context.JPEGRepresentationOfImage(image, colors, mapOf<Any?, Any?>(key to quality))?.toKotlinBytes()
            } finally {
                CGColorSpaceRelease(colors)
            }
        }
    }

    /** The newest frame upright as pixels, at most [maxEdge] on its long side. Slow (a copy per pixel): not on main. */
    fun newestPixels(maxAgeMs: Long, maxEdge: Int = 640): IosVideoPixels? = autoreleasepool {
        useNewestFrame(maxAgeMs) { buffer, rotation, receivedAt ->
            val image = upright(buffer, rotation, maxEdge)
            val (width, height) = image.extent.useContents { size.width.toInt() to size.height.toInt() }
            if (width <= 0 || height <= 0) return@useNewestFrame null
            val rgba = ByteArray(width * height * 4)
            val colors = CGColorSpaceCreateDeviceRGB()
            try {
                rgba.usePinned {
                    context.render(
                        image, toBitmap = it.addressOf(0), rowBytes = width * 4L,
                        bounds = CGRectMake(0.0, 0.0, width.toDouble(), height.toDouble()), format = kCIFormatRGBA8, colorSpace = colors,
                    )
                }
            } finally {
                CGColorSpaceRelease(colors)
            }
            val argb = IntArray(width * height) { i ->
                val o = i * 4
                (0xFF shl 24) or ((rgba[o].toInt() and 0xFF) shl 16) or ((rgba[o + 1].toInt() and 0xFF) shl 8) or (rgba[o + 2].toInt() and 0xFF)
            }
            IosVideoPixels(argb, width, height, receivedAt)
        }
    }

    private fun upright(buffer: CVPixelBufferRef, rotation: Int, maxEdge: Int): CIImage {
        var image = CIImage.imageWithCVPixelBuffer(buffer)
        val orientation = when (rotation) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }
        if (orientation != 1) image = image.imageByApplyingOrientation(orientation)
        val longest = image.extent.useContents { maxOf(size.width, size.height) }
        if (longest > maxEdge) {
            val scale = maxEdge / longest
            image = image.imageByApplyingTransform(CGAffineTransformMakeScale(scale, scale))
        }
        // Core Image keeps the picture where the turn left it; the callers expect it at the origin.
        val (x, y) = image.extent.useContents { origin.x to origin.y }
        return if (x == 0.0 && y == 0.0) image else image.imageByApplyingTransform(CGAffineTransformMakeTranslation(-x, -y))
    }
}
