package com.fersaiyan.cyanbridge.shared.media.rtsp

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** What a decoder needs before the first picture: one SPS and its PPSs, as raw NAL units. */
class H264ParameterSets(val sps: ByteArray, val pps: List<ByteArray>) {
    /** Picture size after cropping; null when the SPS cannot be read. */
    val size: H264Size? by lazy { H264Size.fromSps(sps) }

    fun sameAs(other: H264ParameterSets?): Boolean =
        other != null && sps.contentEquals(other.sps) && pps.size == other.pps.size &&
            pps.indices.all { pps[it].contentEquals(other.pps[it]) }

    internal companion object {
        @OptIn(ExperimentalEncodingApi::class)
        fun decodeBase64(text: String): ByteArray? {
            if (text.isEmpty()) return null
            return runCatching { Base64.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL).decode(text) }
                .getOrNull()?.takeIf { it.isNotEmpty() }
        }
    }
}

data class H264Size(val width: Int, val height: Int) {
    internal companion object {
        /** H.264 7.3.2.1.1, up to the frame cropping rectangle. */
        fun fromSps(nal: ByteArray): H264Size? = runCatching {
            val bits = H264BitReader(unescape(nal, from = 1))
            val profile = bits.read(8)
            bits.read(16) // Constraint flags and level.
            bits.unsigned()
            var chroma = 1
            var separatePlanes = false
            if (profile in HIGH_PROFILES) {
                chroma = bits.unsigned()
                if (chroma == 3) separatePlanes = bits.flag()
                bits.unsigned()
                bits.unsigned()
                bits.flag()
                if (bits.flag()) {
                    repeat(if (chroma != 3) 8 else 12) { if (bits.flag()) skipScalingList(bits, if (it < 6) 16 else 64) }
                }
            }
            bits.unsigned()
            when (bits.unsigned()) {
                0 -> bits.unsigned()
                1 -> {
                    bits.flag()
                    bits.signed()
                    bits.signed()
                    repeat(bits.unsigned()) { bits.signed() }
                }
            }
            bits.unsigned()
            bits.flag()
            val widthMbs = bits.unsigned() + 1
            val heightUnits = bits.unsigned() + 1
            val framesOnly = bits.flag()
            if (!framesOnly) bits.flag()
            bits.flag()
            var width = widthMbs * 16
            var height = heightUnits * 16 * (if (framesOnly) 1 else 2)
            if (bits.flag()) {
                val planar = chroma != 0 && !separatePlanes
                val unitX = if (planar && chroma != 3) 2 else 1
                val unitY = (if (planar && chroma == 1) 2 else 1) * (if (framesOnly) 1 else 2)
                width -= (bits.unsigned() + bits.unsigned()) * unitX
                height -= (bits.unsigned() + bits.unsigned()) * unitY
            }
            H264Size(width, height).takeIf { width in 16..8192 && height in 16..8192 }
        }.getOrNull()

        private val HIGH_PROFILES = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)

        private fun skipScalingList(bits: H264BitReader, size: Int) {
            var last = 8
            var next = 8
            repeat(size) {
                if (next != 0) next = (last + bits.signed() + 256) % 256
                if (next != 0) last = next
            }
        }

        /** Removes the 0x03 bytes that keep start codes out of a NAL unit. */
        private fun unescape(nal: ByteArray, from: Int): ByteArray {
            val out = ByteArray(nal.size)
            var size = 0
            var zeros = 0
            for (i in from until nal.size) {
                if (zeros >= 2 && nal[i] == 3.toByte()) {
                    zeros = 0
                    continue
                }
                zeros = if (nal[i] == 0.toByte()) zeros + 1 else 0
                out[size++] = nal[i]
            }
            return out.copyOf(size)
        }
    }
}

/** Reads past the end throw, so a truncated unit fails instead of giving a wrong size. */
internal class H264BitReader(private val bytes: ByteArray) {
    private var position = 0

    fun read(count: Int): Int {
        var value = 0
        repeat(count) {
            value = (value shl 1) or ((bytes[position ushr 3].toInt() ushr (7 - (position and 7))) and 1)
            position++
        }
        return value
    }

    fun flag(): Boolean = read(1) == 1

    fun unsigned(): Int {
        var zeros = 0
        while (!flag()) if (++zeros > 31) throw RtspFormatException("Invalid Exp-Golomb code")
        return if (zeros == 0) 0 else (1 shl zeros) - 1 + read(zeros)
    }

    fun signed(): Int = unsigned().let { if (it and 1 == 1) (it + 1) / 2 else -(it / 2) }
}
