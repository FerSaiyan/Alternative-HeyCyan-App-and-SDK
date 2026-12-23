package com.fersaiyan.cyanbridge.shared.media.rtsp

import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples.PPS
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples.SPS_1600x1200_BASELINE
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples.SPS_1920x1080_CROPPED
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples.SPS_640x360
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples.fuA
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples.slice
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples.stapA
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class H264DepacketizerTest {
    private val pictures = mutableListOf<H264AccessUnit>()
    private var sequence = 65_530 // Wraps during most tests.
    private var time = 0xFFFF_F000L

    private fun H264Depacketizer.send(payload: ByteArray, marker: Boolean = true) {
        onPacket(rtp(sequence and 0xFFFF, time and 0xFFFF_FFFFL, payload, marker)) { pictures += it }
        sequence++
    }

    private fun nextPicture() {
        time += 3_000
    }

    @Test
    fun readsPictureSizesFromParameterSets() {
        assertEquals(H264Size(640, 360), H264Size.fromSps(SPS_640x360))
        assertEquals(H264Size(1600, 1200), H264Size.fromSps(SPS_1600x1200_BASELINE))
        assertEquals(H264Size(1920, 1080), H264Size.fromSps(SPS_1920x1080_CROPPED))
        assertNull(H264Size.fromSps(SPS_640x360.copyOf(6)))
    }

    @Test
    fun singleStapAAndFragmentedUnitsBecomePictures() {
        val video = H264Depacketizer()
        val key = slice(keyframe = true, size = 20_000)
        video.send(stapA(SPS_640x360, PPS), marker = false)
        val parts = fuA(key, pieces = 3)
        parts.forEachIndexed { i, part -> video.send(part, marker = i == parts.lastIndex) }
        nextPicture()
        video.send(slice(keyframe = false))

        assertEquals(listOf(true, false), pictures.map { it.keyframe })
        assertContentEquals(key, pictures[0].nalUnits.single())
        assertContentEquals(SPS_640x360, pictures[0].parameterSets.sps)
        assertContentEquals(PPS, pictures[0].parameterSets.pps.single())
    }

    @Test
    fun startsAtAKeyframeOnly() {
        val video = H264Depacketizer(listOf(SPS_640x360, PPS))
        repeat(3) {
            video.send(slice(keyframe = false))
            nextPicture()
        }
        assertTrue(pictures.isEmpty())
        video.send(slice(keyframe = true))
        assertEquals(1, pictures.size)
    }

    @Test
    fun parameterSetsMarkedAsPicturesOfTheirOwnStayWithTheKeyframe() {
        val video = H264Depacketizer()
        video.send(SPS_640x360, marker = true)
        video.send(PPS, marker = true)
        nextPicture()
        video.send(slice(keyframe = true))
        assertEquals(1, pictures.size)
    }

    @Test
    fun withoutMarkerBitsANewTimestampEndsThePicture() {
        val video = H264Depacketizer(listOf(SPS_640x360, PPS))
        video.send(slice(keyframe = true), marker = false)
        video.send(slice(keyframe = true, fill = 2), marker = false)
        assertTrue(pictures.isEmpty())
        nextPicture()
        video.send(slice(keyframe = false), marker = false)
        assertEquals(2, pictures.single().nalUnits.size)
    }

    @Test
    fun aLossDropsPicturesUntilTheNextKeyframe() {
        val video = H264Depacketizer(listOf(SPS_640x360, PPS))
        video.send(slice(keyframe = true))
        nextPicture()
        sequence++ // Lost.
        repeat(12) {
            video.send(slice(keyframe = false))
            nextPicture()
        }
        assertEquals(1, pictures.size)
        assertEquals(1, video.lostPackets)
        video.send(slice(keyframe = true, fill = 9))
        nextPicture()
        video.send(slice(keyframe = false))
        assertEquals(3, pictures.size)
    }

    @Test
    fun aCompleteKeyframeRightAfterTheLossIsUsed() {
        val video = H264Depacketizer(listOf(SPS_640x360, PPS))
        video.send(slice(keyframe = true))
        nextPicture()
        sequence += 5
        fuA(slice(keyframe = true, size = 900, fill = 7), pieces = 9).let { parts ->
            parts.forEachIndexed { i, part -> video.send(part, marker = i == parts.lastIndex) }
        }
        nextPicture()
        video.send(slice(keyframe = false))
        assertEquals(listOf(true, true, false), pictures.map { it.keyframe })
    }

    @Test
    fun aFragmentLostInsideAKeyframeNeverReachesTheDecoder() {
        val video = H264Depacketizer(listOf(SPS_640x360, PPS))
        val parts = fuA(slice(keyframe = true, size = 2_000), pieces = 20)
        parts.forEachIndexed { i, part -> if (i == 4) sequence++ else video.send(part, marker = i == parts.lastIndex) }
        nextPicture()
        video.send(slice(keyframe = false))
        assertTrue(pictures.isEmpty())
    }

    @Test
    fun swappedAndRepeatedPacketsAreRepaired() {
        val video = H264Depacketizer(listOf(SPS_640x360, PPS))
        video.send(slice(keyframe = true))
        nextPicture()
        val parts = fuA(slice(keyframe = false, size = 500), pieces = 4)
        val packets = parts.mapIndexed { i, part -> rtp((sequence + i) and 0xFFFF, time and 0xFFFF_FFFFL, part, i == parts.lastIndex) }
        for (i in listOf(0, 2, 2, 1, 0, 3)) video.onPacket(packets[i]) { pictures += it }
        assertEquals(2, pictures.size)
        assertEquals(500, pictures[1].nalUnits.single().size)
        assertEquals(0, video.lostPackets)
    }

    @Test
    fun aNewPictureSizeReplacesTheParameterSets() {
        val video = H264Depacketizer(listOf(SPS_640x360, PPS))
        video.send(slice(keyframe = true))
        nextPicture()
        video.send(SPS_1600x1200_BASELINE, marker = false)
        video.send(PPS, marker = false)
        video.send(slice(keyframe = true))
        assertEquals(listOf(H264Size(640, 360), H264Size(1600, 1200)), pictures.map { it.parameterSets.size })
        assertFalse(pictures[0].parameterSets.sameAs(pictures[1].parameterSets))
    }

    @Test
    fun startCodesInsideThePayloadAreRemoved() {
        val video = H264Depacketizer()
        val code = byteArrayOf(0, 0, 0, 1)
        val key = slice(keyframe = true)
        video.send(code + SPS_640x360 + code + PPS + code + key)
        assertContentEquals(key, pictures.single().nalUnits.single())
        assertContentEquals(PPS, pictures.single().parameterSets.pps.single())
    }

    @Test
    fun paddingExtensionsAndGarbageAreHandled() {
        val video = H264Depacketizer(listOf(SPS_640x360, PPS))
        val key = slice(keyframe = true)
        val packet = rtp(0, 0, byteArrayOf(0xBE.toByte(), 0xDE.toByte(), 0, 1, 9, 9, 9, 9) + key + byteArrayOf(0, 0, 3), marker = true)
        packet[0] = (0x80 or 0x10 or 0x20).toByte()
        listOf(ByteArray(0), ByteArray(11), ByteArray(40), packet.copyOf(14)).forEach { bad -> video.onPacket(bad) { pictures += it } }
        video.onPacket(packet) { pictures += it }
        assertContentEquals(key, pictures.single().nalUnits.single())
    }
}
