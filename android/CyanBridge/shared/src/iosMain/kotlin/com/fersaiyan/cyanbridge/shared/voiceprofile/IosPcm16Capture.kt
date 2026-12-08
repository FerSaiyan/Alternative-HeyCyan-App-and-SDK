package com.fersaiyan.cyanbridge.shared.voiceprofile

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.cinterop.pointed
import kotlinx.cinterop.value
import platform.AVFAudio.AVAudioConverter
import platform.AVFAudio.AVAudioConverterInputStatus_HaveData
import platform.AVFAudio.AVAudioConverterInputStatus_NoDataNow
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatInt16
import platform.Foundation.NSLock

/**
 * Converts microphone tap buffers (any rate and channel count, usually 48 kHz float on the iPhone mic or 16/8 kHz on a
 * Bluetooth HFP mic) to 16 kHz mono PCM16 with AVAudioConverter, the format the speaker check and enrollment use
 * (Android records it natively). [append] is called on the audio thread; [snapshot] from any thread.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosPcm16Capture(private val maxSamples: Int = 16_000 * 30) {
    private val lock = NSLock()
    private var converter: AVAudioConverter? = null
    private var converterInput: AVAudioFormat? = null
    private val target = AVAudioFormat(commonFormat = AVAudioPCMFormatInt16, sampleRate = 16_000.0, channels = 1u, interleaved = true)
    private var samples = ShortArray(16_000 * 4)
    private var size = 0

    /** Converts and keeps [buffer]; returns the new 16 kHz samples (for level meters and endpointing). */
    fun append(buffer: AVAudioPCMBuffer): ShortArray {
        val pcm = convert(buffer)
        if (pcm.isEmpty()) return pcm
        lock.lock()
        try {
            val room = maxSamples - size
            val n = minOf(room, pcm.size)
            if (n > 0) {
                if (size + n > samples.size) samples = samples.copyOf(minOf(maxSamples, maxOf(size + n, samples.size * 2)))
                pcm.copyInto(samples, size, 0, n)
                size += n
            }
        } finally {
            lock.unlock()
        }
        return pcm
    }

    /** Everything kept so far (at most [maxSamples], the start of a longer recording). */
    fun snapshot(): ShortArray {
        lock.lock()
        try {
            return samples.copyOf(size)
        } finally {
            lock.unlock()
        }
    }

    fun clear() {
        lock.lock()
        size = 0
        lock.unlock()
    }

    private fun convert(buffer: AVAudioPCMBuffer): ShortArray {
        val frames = buffer.frameLength.toInt()
        if (frames == 0) return ShortArray(0)
        val format = buffer.format
        val conv = converter?.takeIf { converterInput?.isEqual(format) == true }
            ?: AVAudioConverter(fromFormat = format, toFormat = target).also {
                converter = it
                converterInput = format
            }
        val capacity = (frames.toLong() * 16_000L / format.sampleRate.toLong().coerceAtLeast(1L)).toInt() + 64
        val out = AVAudioPCMBuffer(pCMFormat = target, frameCapacity = capacity.toUInt()) ?: return ShortArray(0)
        var supplied = false
        conv.convertToBuffer(out, error = null) { _, status ->
            if (supplied) {
                status?.pointed?.value = AVAudioConverterInputStatus_NoDataNow
                null
            } else {
                supplied = true
                status?.pointed?.value = AVAudioConverterInputStatus_HaveData
                buffer
            }
        }
        val n = out.frameLength.toInt()
        val channel = out.int16ChannelData?.get(0) ?: return ShortArray(0)
        return ShortArray(n) { channel[it] }
    }
}
