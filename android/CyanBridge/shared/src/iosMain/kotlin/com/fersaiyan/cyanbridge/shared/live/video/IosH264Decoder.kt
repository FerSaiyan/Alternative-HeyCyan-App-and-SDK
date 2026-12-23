package com.fersaiyan.cyanbridge.shared.live.video

import com.fersaiyan.cyanbridge.shared.media.rtsp.H264AccessUnit
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264ParameterSets
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.Pinned
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.UByteVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pin
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlinx.cinterop.CPointerVar
import platform.CoreFoundation.CFDictionaryCreateMutable
import platform.CoreFoundation.CFDictionarySetValue
import platform.CoreFoundation.CFMutableDictionaryRef
import platform.CoreFoundation.CFNumberCreate
import platform.CoreFoundation.CFRelease
import platform.CoreFoundation.kCFAllocatorDefault
import platform.CoreFoundation.kCFBooleanTrue
import platform.CoreFoundation.kCFNumberSInt32Type
import platform.CoreFoundation.kCFTypeDictionaryKeyCallBacks
import platform.CoreFoundation.kCFTypeDictionaryValueCallBacks
import platform.CoreMedia.CMBlockBufferCreateWithMemoryBlock
import platform.CoreMedia.CMBlockBufferRefVar
import platform.CoreMedia.CMBlockBufferReplaceDataBytes
import platform.CoreMedia.CMSampleBufferCreateReady
import platform.CoreMedia.CMSampleBufferRefVar
import platform.CoreMedia.CMVideoFormatDescriptionCreateFromH264ParameterSets
import platform.CoreMedia.CMVideoFormatDescriptionRef
import platform.CoreMedia.CMVideoFormatDescriptionRefVar
import platform.CoreMedia.kCMBlockBufferAssureMemoryNowFlag
import platform.CoreVideo.CVPixelBufferRef
import platform.CoreVideo.kCVPixelBufferIOSurfacePropertiesKey
import platform.CoreVideo.kCVPixelBufferPixelFormatTypeKey
import platform.CoreVideo.kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange
import platform.VideoToolbox.VTDecompressionOutputCallbackRecord
import platform.VideoToolbox.VTDecompressionSessionCreate
import platform.VideoToolbox.VTDecompressionSessionDecodeFrame
import platform.VideoToolbox.VTDecompressionSessionInvalidate
import platform.VideoToolbox.VTDecompressionSessionRef
import platform.VideoToolbox.VTDecompressionSessionRefVar
import platform.VideoToolbox.VTSessionSetProperty
import platform.VideoToolbox.kVTDecompressionPropertyKey_RealTime
import platform.darwin.OSStatus
import platform.posix.size_tVar
import platform.posix.int32_tVar

/**
 * H.264 pictures to pixel buffers with VideoToolbox. [decode] is synchronous: [onFrame] has run when it returns, on the
 * same call, and must retain the buffer to keep it. Used from one thread at a time.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosH264Decoder(private val onFrame: (CVPixelBufferRef) -> Unit) {
    private var session: VTDecompressionSessionRef? = null
    private var format: CMVideoFormatDescriptionRef? = null
    private var parameterSets: H264ParameterSets? = null
    private var self: StableRef<IosH264Decoder>? = null
    private var waitingForKeyframe = true
    private var failures = 0

    fun decode(picture: H264AccessUnit) {
        if (waitingForKeyframe && !picture.keyframe) return
        if (session == null || !picture.parameterSets.sameAs(parameterSets)) {
            // New parameters only take effect at a keyframe.
            if (!picture.keyframe || !open(picture.parameterSets)) return
        }
        val status = decodeNow(picture)
        if (status == 0) {
            waitingForKeyframe = false
            failures = 0
            return
        }
        // iOS takes the hardware decoder away at times (-12903); a new one starts at the next keyframe.
        if (failures++ % LOG_EVERY == 0) PlatformLogger.w(TAG, "Decoding failed ($status, ${failures}x); starting again at the next keyframe")
        close()
    }

    fun close() {
        session?.let {
            VTDecompressionSessionInvalidate(it)
            CFRelease(it)
        }
        session = null
        format?.let { CFRelease(it) }
        format = null
        parameterSets = null
        self?.dispose()
        self = null
        waitingForKeyframe = true
    }

    private fun open(sets: H264ParameterSets): Boolean = memScoped {
        close()
        val units = listOf(sets.sps) + sets.pps
        val pinned: List<Pinned<ByteArray>> = units.map { it.pin() }
        val description = alloc<CMVideoFormatDescriptionRefVar>()
        val formatStatus = try {
            val pointers = allocArray<CPointerVar<UByteVar>>(units.size)
            val sizes = allocArray<size_tVar>(units.size)
            units.indices.forEach {
                pointers[it] = pinned[it].addressOf(0).reinterpret()
                sizes[it] = units[it].size.convert()
            }
            CMVideoFormatDescriptionCreateFromH264ParameterSets(
                kCFAllocatorDefault, units.size.convert(), pointers, sizes, LENGTH_BYTES, description.ptr,
            )
        } finally {
            pinned.forEach { it.unpin() }
        }
        if (formatStatus != 0) {
            PlatformLogger.w(TAG, "iOS refused the camera's H.264 parameters ($formatStatus): ${sets.size}")
            return false
        }
        format = description.value

        val reference = StableRef.create(this@IosH264Decoder)
        self = reference
        val callback = alloc<VTDecompressionOutputCallbackRecord>()
        callback.decompressionOutputRefCon = reference.asCPointer()
        callback.decompressionOutputCallback = staticCFunction { refCon, _, status, _, image, _, _ ->
            if (status == 0 && image != null) refCon?.asStableRef<IosH264Decoder>()?.get()?.onFrame?.invoke(image)
        }
        val attributes = pixelBufferAttributes()
        val created = alloc<VTDecompressionSessionRefVar>()
        val status = VTDecompressionSessionCreate(kCFAllocatorDefault, format, null, attributes, callback.ptr, created.ptr)
        CFRelease(attributes)
        if (status != 0) {
            PlatformLogger.w(TAG, "No H.264 decoder ($status) for ${sets.size}")
            close()
            return false
        }
        session = created.value
        VTSessionSetProperty(created.value, kVTDecompressionPropertyKey_RealTime, kCFBooleanTrue)
        parameterSets = sets
        PlatformLogger.i(TAG, "H.264 decoder ready for ${sets.size}")
        true
    }

    /** NV12 in shareable memory, which the display layer and Core Image both take without a copy. */
    private fun pixelBufferAttributes(): CFMutableDictionaryRef? = memScoped {
        val attributes = CFDictionaryCreateMutable(kCFAllocatorDefault, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        val pixelFormat = alloc<int32_tVar>()
        pixelFormat.value = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange.toInt()
        val number = CFNumberCreate(kCFAllocatorDefault, kCFNumberSInt32Type, pixelFormat.ptr)
        CFDictionarySetValue(attributes, kCVPixelBufferPixelFormatTypeKey, number)
        CFRelease(number)
        val surface = CFDictionaryCreateMutable(kCFAllocatorDefault, 0, kCFTypeDictionaryKeyCallBacks.ptr, kCFTypeDictionaryValueCallBacks.ptr)
        CFDictionarySetValue(attributes, kCVPixelBufferIOSurfacePropertiesKey, surface)
        CFRelease(surface)
        attributes
    }

    private fun decodeNow(picture: H264AccessUnit): OSStatus = memScoped {
        val data = lengthPrefixed(picture.nalUnits)
        val size = data.size.toULong()
        val block = alloc<CMBlockBufferRefVar>()
        var status = CMBlockBufferCreateWithMemoryBlock(
            kCFAllocatorDefault, null, size, kCFAllocatorDefault, null, 0u, size, kCMBlockBufferAssureMemoryNowFlag, block.ptr,
        )
        if (status != 0) return status
        val sample = alloc<CMSampleBufferRefVar>()
        try {
            status = data.usePinned { CMBlockBufferReplaceDataBytes(it.addressOf(0), block.value, 0u, size) }
            if (status != 0) return status
            val sampleSize = alloc<size_tVar>()
            sampleSize.value = size
            status = CMSampleBufferCreateReady(kCFAllocatorDefault, block.value, format, 1, 0, null, 1, sampleSize.ptr, sample.ptr)
            if (status != 0) return status
            // No asynchronous flag: the callback runs before this returns.
            status = VTDecompressionSessionDecodeFrame(session, sample.value, 0u, null, null)
        } finally {
            sample.value?.let { CFRelease(it) }
            CFRelease(block.value)
        }
        status
    }

    /** VideoToolbox wants each NAL unit behind its length instead of a start code. */
    private fun lengthPrefixed(nalUnits: List<ByteArray>): ByteArray {
        val out = ByteArray(nalUnits.sumOf { it.size + LENGTH_BYTES })
        var offset = 0
        for (nal in nalUnits) {
            for (shift in 24 downTo 0 step 8) out[offset++] = (nal.size shr shift).toByte()
            nal.copyInto(out, offset)
            offset += nal.size
        }
        return out
    }

    private companion object {
        const val TAG = "GlassesLiveVideo"
        const val LENGTH_BYTES = 4
        const val LOG_EVERY = 50
    }
}
