package com.fersaiyan.cyanbridge.shared.media.rtsp

/** One picture: its slices as raw NAL units (no start codes), with the parameter sets that decode it. */
class H264AccessUnit(
    val nalUnits: List<ByteArray>,
    val rtpTimestamp: Long,
    val keyframe: Boolean,
    val parameterSets: H264ParameterSets,
)

/**
 * Turns the RTP payloads of an H.264 track (RFC 6184: single NAL, STAP-A, FU-A) into pictures. Nothing comes out
 * before the first keyframe with its parameter sets, nor after a loss until the next keyframe: a decoder would only
 * show smeared pictures.
 */
internal class H264Depacketizer(initialParameterSets: List<ByteArray> = emptyList()) {
    private val reorder = RtpReorderBuffer()
    private var sps: ByteArray? = null
    private val ppsById = linkedMapOf<Int, ByteArray>()
    private var parameterSets: H264ParameterSets? = null

    private val slices = mutableListOf<ByteArray>()
    private var slicesTimestamp = 0L
    private var hasKeyframeSlice = false

    /** Part of the current picture is missing, so it is not handed on. */
    private var damaged = false
    private var waitingForKeyframe = true

    private var fragment: MutableList<ByteArray>? = null
    private var fragmentSize = 0

    /** For the log: pictures not handed on because of loss or because no keyframe came yet. */
    var droppedPictures = 0L
        private set
    val lostPackets: Long get() = reorder.lostPackets

    init {
        initialParameterSets.forEach(::onParameterSet)
    }

    fun onPacket(bytes: ByteArray, onPicture: (H264AccessUnit) -> Unit) {
        val packet = RtpPacket.parse(bytes) ?: return
        reorder.offer(packet) { next, lossBefore -> onOrderedPacket(next, lossBefore, onPicture) }
    }

    private fun onOrderedPacket(packet: RtpPacket, lossBefore: Boolean, onPicture: (H264AccessUnit) -> Unit) {
        // Some cameras never set the marker bit: a new timestamp also ends the picture.
        if (lossBefore) damaged = true
        if ((slices.isNotEmpty() || fragment != null) && packet.timestamp != slicesTimestamp) {
            flush(onPicture)
            damaged = false
        }
        if (lossBefore) {
            fragment = null
            waitingForKeyframe = true
            // The missing packets may have been this picture's beginning, unless it visibly begins here.
            damaged = slices.isNotEmpty() || !beginsPicture(packet)
        }
        slicesTimestamp = packet.timestamp
        onPayload(packet)
        // Cameras that send SPS and PPS as marked packets of their own have no picture to end there.
        if (packet.marker && (slices.isNotEmpty() || damaged)) flush(onPicture)
    }

    /** A parameter set, a delimiter or a slice that starts at the first macroblock (its first bit is then set). */
    private fun beginsPicture(packet: RtpPacket): Boolean {
        val data = packet.data
        val start = packet.payloadStart
        val size = packet.payloadEnd - start
        fun at(offset: Int) = if (offset < size) data[start + offset].toInt() else 0
        return when (at(0) and 0x1F) {
            7, 9 -> true
            1, 5 -> at(1) and 0x80 != 0
            STAP_A -> (at(3) and 0x1F) in intArrayOf(7, 9)
            FU_A -> at(1) and 0x80 != 0 && at(2) and 0x80 != 0
            else -> false
        }
    }

    private fun onPayload(packet: RtpPacket) {
        val data = packet.data
        val start = packet.payloadStart
        val end = packet.payloadEnd
        val header = data[start].toInt()
        when (header and 0x1F) {
            STAP_A -> {
                var offset = start + 1
                while (offset + 2 <= end) {
                    val size = data.u16(offset)
                    offset += 2
                    if (size == 0 || offset + size > end) {
                        damaged = true
                        break
                    }
                    onNalUnit(data.copyOfRange(offset, offset + size))
                    offset += size
                }
            }
            FU_A -> onFragment(data, start, end)
            0 -> onAnnexB(data, start, end)
            in 1..23 -> onNalUnit(data.copyOfRange(start, end))
            else -> damaged = true // Interleaved modes; no glasses use them.
        }
    }

    private fun onFragment(data: ByteArray, start: Int, end: Int) {
        if (end - start < 3) {
            damaged = true
            return
        }
        val indicator = data[start].toInt()
        val header = data[start + 1].toInt()
        if (header and 0x80 != 0) {
            if (fragment != null) damaged = true
            fragment = mutableListOf(byteArrayOf(((indicator and 0xE0) or (header and 0x1F)).toByte()))
            fragmentSize = 1
        }
        val parts = fragment ?: run {
            damaged = true
            return
        }
        parts += data.copyOfRange(start + 2, end)
        fragmentSize += end - start - 2
        if (fragmentSize > MAX_NAL_BYTES) {
            fragment = null
            damaged = true
            return
        }
        if (header and 0x40 != 0) {
            val nal = ByteArray(fragmentSize)
            var offset = 0
            parts.forEach {
                it.copyInto(nal, offset)
                offset += it.size
            }
            fragment = null
            onNalUnit(nal)
        }
    }

    /** NAL units sent with their start codes, which RTP should not carry. */
    private fun onAnnexB(data: ByteArray, start: Int, end: Int) {
        var nalStart = -1
        var i = start
        while (i + 2 < end) {
            if (data[i] == ZERO && data[i + 1] == ZERO && data[i + 2] == ONE) {
                if (nalStart >= 0) onNalUnit(data.copyOfRange(nalStart, trimZeros(data, nalStart, i)))
                nalStart = i + 3
                i += 3
            } else {
                i++
            }
        }
        if (nalStart in 0 until end) onNalUnit(data.copyOfRange(nalStart, end)) else damaged = true
    }

    private fun trimZeros(data: ByteArray, from: Int, until: Int): Int {
        var end = until
        while (end > from && data[end - 1] == ZERO) end--
        return end
    }

    private fun onNalUnit(nal: ByteArray) {
        if (nal.isEmpty()) return
        when (nal[0].toInt() and 0x1F) {
            in 1..4 -> slices += nal
            5 -> {
                slices += nal
                hasKeyframeSlice = true
            }
            7, 8 -> onParameterSet(nal)
            else -> Unit // SEI, access unit delimiters and filler are not needed to decode.
        }
    }

    private fun onParameterSet(nal: ByteArray) {
        when (nal[0].toInt() and 0x1F) {
            7 -> {
                if (sps?.contentEquals(nal) == true) return
                sps = nal
                ppsById.clear() // They belong to the old SPS; the new ones follow it.
            }
            8 -> {
                val id = runCatching { H264BitReader(nal.copyOfRange(1, minOf(nal.size, 6))).unsigned() }.getOrNull() ?: return
                if (ppsById[id]?.contentEquals(nal) == true) return
                ppsById[id] = nal
            }
            else -> return
        }
        parameterSets = sps?.takeIf { ppsById.isNotEmpty() }?.let { H264ParameterSets(it, ppsById.values.toList()) }
    }

    private fun flush(onPicture: (H264AccessUnit) -> Unit) {
        val nals = slices.toList()
        val keyframe = hasKeyframeSlice
        val broken = damaged || fragment != null
        slices.clear()
        hasKeyframeSlice = false
        damaged = false
        fragment = null
        if (broken) waitingForKeyframe = true
        val sets = parameterSets
        if (broken || nals.isEmpty() || sets == null || (waitingForKeyframe && !keyframe)) {
            droppedPictures++
            return
        }
        waitingForKeyframe = false
        onPicture(H264AccessUnit(nals, slicesTimestamp, keyframe, sets))
    }

    private companion object {
        const val STAP_A = 24
        const val FU_A = 28
        const val MAX_NAL_BYTES = 4 * 1024 * 1024
        const val ZERO: Byte = 0
        const val ONE: Byte = 1
    }
}
