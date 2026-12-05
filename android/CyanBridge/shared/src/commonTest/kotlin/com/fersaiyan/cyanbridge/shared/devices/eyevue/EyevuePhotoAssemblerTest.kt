package com.fersaiyan.cyanbridge.shared.devices.eyevue

import com.fersaiyan.cyanbridge.shared.customization.GlassesMicFraming
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevuePhotoResult.EndReason
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EyevuePhotoAssemblerTest {
    private var now = 0L
    private val assembler = EyevuePhotoAssembler(clock = { now })

    /** A 1,200-byte stand-in JPEG: chunks at 0, 496 and 992 (the last one 208 bytes). */
    private val jpeg = ByteArray(1_200) { (it * 7).toByte() }.also {
        it[0] = 0xFF.toByte(); it[1] = 0xD8.toByte(); it[it.size - 2] = 0xFF.toByte(); it[it.size - 1] = 0xD9.toByte()
    }

    private fun start(size: Int = jpeg.size) =
        EyevuePhotoAssembler.buildFrame(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_START, be32(size) + byteArrayOf(2))

    private fun chunk(address: Int, data: ByteArray = jpeg.copyOfRange(address, minOf(address + 496, jpeg.size))) =
        EyevuePhotoAssembler.buildFrame(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA, be32(address) + data)

    private val end = EyevuePhotoAssembler.buildFrame(EyevueProtocol.CMD_RECEIVE_PHOTO_DATA_END, byteArrayOf(0))

    @Test
    fun inOrderPhotoCompletesOnFullBitmapAndEndMarkerWithoutTheEndFrame() {
        assertEquals(listOf(0x52, 0x58, 0, 7, 0x97), start().take(5).map { it.toInt() and 0xFF })
        assertNull(assembler.append(start()))
        assertNull(assembler.append(chunk(0)))
        assertNull(assembler.append(chunk(496)))
        val result = assembler.append(chunk(992))!!
        assertEquals(EndReason.COMPLETE, result.reason)
        assertContentEquals(jpeg, result.jpeg)
        assertEquals(1_200, result.announcedSize)
        assertNull(assembler.append(end)) // A late end frame is only a hint.
    }

    @Test
    fun outOfOrderDuplicateAndCorruptChunksAreIgnoredByAddress() {
        assembler.append(start())
        assembler.append(chunk(992))
        assembler.append(chunk(0))
        assertNull(assembler.append(chunk(0, ByteArray(496)))) // Duplicate: first copy wins.
        assertNull(assembler.append(chunk(496).also { it[20] = (it[20] + 1).toByte() })) // Bad checksum.
        assertNull(assembler.append(chunk(500, ByteArray(496)))) // Not on a chunk boundary.
        assertNull(assembler.append(chunk(496, ByteArray(100)))) // Wrong length for its address.
        val result = assembler.append(chunk(496))!!
        assertEquals(EndReason.COMPLETE, result.reason)
        assertContentEquals(jpeg, result.jpeg)
    }

    @Test
    fun gapIsReportedWithMissingAddressesAndTheImageStillHandedOn() {
        assembler.append(start())
        assembler.append(chunk(0))
        assembler.append(chunk(992))
        val result = assembler.append(end)!!
        assertEquals(EndReason.END_FRAME, result.reason)
        assertTrue(result.hasGap)
        assertEquals(listOf(496), result.missingAddresses)
        assertEquals(1_200, result.jpeg!!.size)
        assertContentEquals(ByteArray(496), result.jpeg!!.copyOfRange(496, 992))
        assertTrue(result.endMarker)
    }

    @Test
    fun missingStartFrameInfersTheSizeFromTheShortLastChunk() {
        assembler.arm()
        assembler.append(chunk(496))
        assembler.append(chunk(0))
        val result = assembler.append(chunk(992))!!
        assertEquals(EndReason.COMPLETE, result.reason)
        assertNull(result.announcedSize)
        assertContentEquals(jpeg, result.jpeg)
    }

    @Test
    fun missingEndFrameEndsOnInactivityAndASilentCommandOnTheStartTimeout() {
        assembler.append(start())
        assembler.append(chunk(0))
        now += 1_000
        assembler.append(chunk(992))
        now += EyevuePhotoAssembler.INACTIVITY_TIMEOUT_MS - 1
        assertNull(assembler.expire())
        now += 1
        val stalled = assembler.expire()!!
        assertEquals(EndReason.INACTIVITY, stalled.reason)
        assertEquals(listOf(496), stalled.missingAddresses)
        assertNull(assembler.nextDeadline())

        assembler.arm()
        assertEquals(now + EyevuePhotoAssembler.START_TIMEOUT_MS, assembler.nextDeadline())
        now += EyevuePhotoAssembler.START_TIMEOUT_MS
        val silent = assembler.expire()!!
        assertEquals(EndReason.NO_START, silent.reason)
        assertNull(silent.jpeg)
        assertEquals(3_000L + 8_666L, EyevuePhotoAssembler.hardCapMs(13_000))
    }

    @Test
    fun voiceFramesAreChecksummedThenSplitInto40BytePackets() {
        val payload = ByteArray(80) { it.toByte() }
        val frame = EyevueProtocol.buildDatagram(EyevueProtocol.CMD_RECEIVE_VOICE_DATA, payload).also { it[0] = 0xAC.toByte() }
        val corrupt = frame.copyOf().also { it[10] = (it[10] + 1).toByte() }
        val decoder = EyevueFrameDecoder()
        assertTrue(decoder.append(corrupt + frame.copyOfRange(0, 30)).isEmpty())
        val voice = decoder.append(frame.copyOfRange(30, frame.size)).single()
        assertEquals(0x46, voice.commandId)
        val packets = GlassesMicFraming.eyevuePackets(voice.payload)
        assertEquals(2, packets.size)
        assertContentEquals(payload.copyOfRange(40, 80), packets[1])
    }

    private fun be32(value: Int) = byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())
}
