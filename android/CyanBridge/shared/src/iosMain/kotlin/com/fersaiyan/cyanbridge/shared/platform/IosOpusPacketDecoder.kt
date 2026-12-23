package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.audio.OpusPacketDecoder
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioCompressedBuffer
import platform.AVFAudio.AVAudioConverter
import platform.AVFAudio.AVAudioConverterInputStatus_HaveData
import platform.AVFAudio.AVAudioConverterInputStatus_NoDataNow
import platform.AVFAudio.AVAudioConverterOutputStatus_Error
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatInt16
import platform.CoreAudioTypes.AudioStreamBasicDescription
import platform.CoreAudioTypes.kAudioFormatOpus
import platform.Foundation.NSError
import platform.posix.memcpy

/**
 * Single Opus packets (20 ms, mono) to 16 kHz PCM16 with Apple's own Opus decoder: the same conversion the Swift host
 * does for HeyCyan's stream (QCSDKGlassesBridge.swift, OpusPacketDecoder), for streams that arrive in Kotlin.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal class IosOpusPacketDecoder : OpusPacketDecoder {
    override val sampleRateHz: Int = 16_000

    private var converter: AVAudioConverter? = null
    private var inputFormat: AVAudioFormat? = null
    private val outputFormat = AVAudioFormat(
        commonFormat = AVAudioPCMFormatInt16,
        sampleRate = sampleRateHz.toDouble(),
        channels = 1u,
        interleaved = true,
    )
    private var failureLogged = false

    override fun start() {
        release()
        val input = memScoped {
            val description = alloc<AudioStreamBasicDescription>().apply {
                mSampleRate = sampleRateHz.toDouble()
                mFormatID = kAudioFormatOpus
                mFormatFlags = 0u
                mBytesPerPacket = 0u
                mFramesPerPacket = FRAMES_PER_PACKET
                mBytesPerFrame = 0u
                mChannelsPerFrame = 1u
                mBitsPerChannel = 0u
                mReserved = 0u
            }
            AVAudioFormat(streamDescription = description.ptr)
        }
        inputFormat = input
        converter = AVAudioConverter(fromFormat = input, toFormat = outputFormat)
        failureLogged = false
    }

    override fun decode(packet: ByteArray): ByteArray {
        val decoder = converter ?: return EMPTY
        val format = inputFormat ?: return EMPTY
        if (packet.isEmpty()) return EMPTY
        val compressed = AVAudioCompressedBuffer(format = format, packetCapacity = 1u, maximumPacketSize = packet.size.toLong())
        packet.usePinned { memcpy(compressed.data, it.addressOf(0), packet.size.toULong()) }
        compressed.byteLength = packet.size.toUInt()
        compressed.packetCount = 1u
        compressed.packetDescriptions?.pointed?.apply {
            mStartOffset = 0
            mVariableFramesInPacket = 0u
            mDataByteSize = packet.size.toUInt()
        }
        val output = AVAudioPCMBuffer(pCMFormat = outputFormat, frameCapacity = OUTPUT_CAPACITY) ?: return EMPTY
        var supplied = false
        val problem = memScoped {
            val error = alloc<ObjCObjectVar<NSError?>>()
            val status = decoder.convertToBuffer(output, error = error.ptr) { _, inputStatus ->
                if (supplied) {
                    inputStatus?.pointed?.value = AVAudioConverterInputStatus_NoDataNow
                    null
                } else {
                    supplied = true
                    inputStatus?.pointed?.value = AVAudioConverterInputStatus_HaveData
                    compressed
                }
            }
            error.value?.localizedDescription ?: if (status == AVAudioConverterOutputStatus_Error) "conversion error" else null
        }
        val bytes = output.frameLength.toInt() * 2
        val channel = output.int16ChannelData?.get(0)
        if (problem != null || bytes == 0 || channel == null) {
            if (!failureLogged && problem != null) {
                failureLogged = true
                PlatformLogger.w("IosOpusDecoder", "An Opus packet (${packet.size} bytes) did not decode: $problem")
            }
            return EMPTY
        }
        return ByteArray(bytes).also { pcm -> pcm.usePinned { memcpy(it.addressOf(0), channel, bytes.toULong()) } }
    }

    override fun release() {
        converter = null
        inputFormat = null
    }

    private companion object {
        val EMPTY = ByteArray(0)
        const val FRAMES_PER_PACKET = 320u
        const val OUTPUT_CAPACITY = 1_920u
    }
}
