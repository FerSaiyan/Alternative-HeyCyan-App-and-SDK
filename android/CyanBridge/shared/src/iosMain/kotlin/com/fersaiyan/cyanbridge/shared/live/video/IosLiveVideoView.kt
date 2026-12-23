package com.fersaiyan.cyanbridge.shared.live.video

import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.UIKitView
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.readValue
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.useContents
import kotlinx.cinterop.value
import platform.AVFoundation.AVLayerVideoGravityResizeAspect
import platform.AVFoundation.AVQueuedSampleBufferRenderingStatusFailed
import platform.AVFoundation.AVSampleBufferDisplayLayer
import platform.AVFoundation.enqueueSampleBuffer
import platform.AVFoundation.flushAndRemoveImage
import platform.AVFoundation.status
import platform.CoreFoundation.CFArrayGetValueAtIndex
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreGraphics.CGAffineTransformMakeRotation
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGRectZero
import platform.CoreMedia.CMSampleBufferCreateReadyWithImageBuffer
import platform.CoreMedia.CMSampleBufferGetSampleAttachmentsArray
import platform.CoreMedia.CMSampleBufferRefVar
import platform.CoreMedia.CMSampleTimingInfo
import platform.CoreMedia.CMVideoFormatDescriptionCreateForImageBuffer
import platform.CoreMedia.CMVideoFormatDescriptionRefVar
import platform.CoreMedia.kCMSampleAttachmentKey_DisplayImmediately
import platform.CoreMedia.kCMTimeInvalid
import platform.CoreVideo.CVPixelBufferRef
import platform.QuartzCore.CATransaction
import platform.UIKit.UIColor
import platform.UIKit.UIView
import kotlin.math.PI

/** Shows decoded frames as they come, turned upright. */
@OptIn(ExperimentalForeignApi::class)
internal class IosLiveVideoView(private val rotationDegrees: Int) : UIView(frame = CGRectZero.readValue()) {
    private val display = AVSampleBufferDisplayLayer()

    init {
        backgroundColor = UIColor.blackColor
        clipsToBounds = true
        userInteractionEnabled = false
        display.videoGravity = AVLayerVideoGravityResizeAspect
        layer.addSublayer(display)
    }

    override fun layoutSubviews() {
        super.layoutSubviews()
        val (width, height) = bounds.useContents { size.width to size.height }
        val sideways = rotationDegrees % 180 != 0
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        display.setBounds(if (sideways) CGRectMake(0.0, 0.0, height, width) else CGRectMake(0.0, 0.0, width, height))
        display.setPosition(CGPointMake(width / 2, height / 2))
        // Positive angles turn clockwise in UIKit's coordinates.
        display.setAffineTransform(CGAffineTransformMakeRotation(rotationDegrees * PI / 180))
        CATransaction.commit()
    }

    /** Any thread. */
    fun show(buffer: CVPixelBufferRef) = memScoped {
        if (display.status == AVQueuedSampleBufferRenderingStatusFailed) display.flushAndRemoveImage()
        val format = alloc<CMVideoFormatDescriptionRefVar>()
        if (CMVideoFormatDescriptionCreateForImageBuffer(kCFAllocatorDefault, buffer, format.ptr) != 0) return@memScoped
        val timing = alloc<CMSampleTimingInfo>()
        listOf(timing.duration, timing.presentationTimeStamp, timing.decodeTimeStamp).forEach { time ->
            time.value = kCMTimeInvalid.value
            time.timescale = kCMTimeInvalid.timescale
            time.flags = kCMTimeInvalid.flags
            time.epoch = kCMTimeInvalid.epoch
        }
        val sample = alloc<CMSampleBufferRefVar>()
        val status = CMSampleBufferCreateReadyWithImageBuffer(kCFAllocatorDefault, buffer, format.value, timing.ptr, sample.ptr)
        CFRelease(format.value)
        if (status != 0) return@memScoped
        // Live: every frame is shown as soon as it is there, not at a time of its own.
        CMSampleBufferGetSampleAttachmentsArray(sample.value, true)?.let { attachments ->
            CFDictionarySetValue(CFArrayGetValueAtIndex(attachments, 0)?.reinterpret(), kCMSampleAttachmentKey_DisplayImmediately, kCFBooleanTrue)
        }
        display.enqueueSampleBuffer(sample.value)
        CFRelease(sample.value)
    }
}

/** The running video in a Compose layout; [aspectRatio] is that of the upright picture. */
@Composable
internal fun IosLiveVideo(player: IosLiveVideoPlayer, rotationDegrees: Int, aspectRatio: Float, description: String, modifier: Modifier = Modifier) {
    UIKitView(
        factory = { IosLiveVideoView(rotationDegrees).also(player::attach) },
        onRelease = player::detach,
        modifier = modifier.fillMaxWidth().aspectRatio(aspectRatio).semantics { contentDescription = description },
    )
}
