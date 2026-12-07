package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanThumbnailFrames
import com.fersaiyan.cyanbridge.shared.platform.HeyCyanThumbnailAssembly.Outcome
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The AI thumbnail download resumes like Android 2.6.0's HeyCyanThumbnailReceiver (resume mode). */
class HeyCyanThumbnailAssemblyTest {
    /** A 0xFD reply frame `[BC FD len(2) crc(2) ?? total(2 LE) index(2 LE) data…]`, parsed as the download loop does. */
    private fun packet(total: Int, index: Int, vararg data: Int): HeyCyanThumbnailFrames.Packet {
        val frame = byteArrayOf(
            0xBC.toByte(), 0xFD.toByte(), 0, 0, 0, 0, 0,
            total.toByte(), (total shr 8).toByte(), index.toByte(), (index shr 8).toByte(),
        ) + ByteArray(data.size) { data[it].toByte() }
        return HeyCyanThumbnailFrames.parse(frame)!!
    }

    @Test
    fun packetsInOrderMakeThePicture() {
        val assembly = HeyCyanThumbnailAssembly()
        assertEquals(Outcome.NEXT, assembly.accept(packet(3, 0, 0xFF, 0xD8)))
        assertEquals(3, assembly.total)
        assertEquals(Outcome.NEXT, assembly.accept(packet(3, 1, 1, 2)))
        assertEquals(Outcome.COMPLETE, assembly.accept(packet(3, 2, 0xFF, 0xD9)))
        assertTrue(assembly.isComplete)
        assertContentEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 0xFF.toByte(), 0xD9.toByte()), assembly.bytes())
        assertTrue(HeyCyanThumbnailFrames.isCompleteJpeg(assembly.bytes()))
        assertEquals(Outcome.IGNORED, assembly.accept(packet(3, 2, 9)), "nothing changes once complete")
    }

    @Test
    fun aStalledTransferResumesAtTheLastPacketReceived() {
        val assembly = HeyCyanThumbnailAssembly()
        assembly.accept(packet(4, 0, 0xFF, 0xD8))
        assembly.accept(packet(4, 1, 7))
        // Packet 2 never came: the next attempt asks for 2, not 0.
        assertFalse(assembly.mustRestart)
        assertEquals(2, assembly.nextIndex)
        // The glasses repeat what they had sent before the resumed one.
        assertEquals(Outcome.IGNORED, assembly.accept(packet(4, 1, 7)))
        assertEquals(Outcome.NEXT, assembly.accept(packet(4, 2, 8)))
        assertEquals(Outcome.COMPLETE, assembly.accept(packet(4, 3, 0xFF, 0xD9)))
        assertContentEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 7, 8, 0xFF.toByte(), 0xD9.toByte()), assembly.bytes())
    }

    @Test
    fun aCountZeroReplyRestartsFromPacketZero() {
        val assembly = HeyCyanThumbnailAssembly()
        assembly.accept(packet(3, 0, 0xFF, 0xD8))
        assertEquals(Outcome.RESTART, assembly.accept(packet(0, 1)))
        assertTrue(assembly.mustRestart)
        assembly.restart()
        assertEquals(0, assembly.nextIndex)
        assertEquals(-1, assembly.total)
        assertFalse(assembly.mustRestart)
        assertEquals(Outcome.NEXT, assembly.accept(packet(2, 0, 0xFF, 0xD8)))
        assertEquals(Outcome.COMPLETE, assembly.accept(packet(2, 1, 0xFF, 0xD9)))
    }

    @Test
    fun aCountZeroReplyToTheFirstRequestRestartsToo() {
        // Android's Assembler threw here and the whole capture returned null.
        val assembly = HeyCyanThumbnailAssembly()
        assertEquals(Outcome.RESTART, assembly.accept(packet(0, 0)))
        assertTrue(assembly.mustRestart)
    }

    @Test
    fun packetsAheadOfTheMissingOneAreToleratedNotFatal() {
        val assembly = HeyCyanThumbnailAssembly()
        assembly.accept(packet(5, 0, 0xFF, 0xD8))
        assertEquals(Outcome.IGNORED, assembly.accept(packet(5, 3, 3)))
        assertEquals(Outcome.IGNORED, assembly.accept(packet(5, 2, 2)))
        assertEquals(1, assembly.nextIndex)
        assertFalse(assembly.mustRestart)
        assertEquals(Outcome.NEXT, assembly.accept(packet(5, 1, 1)))
    }

    @Test
    fun lateTailsOfAnEarlierTransferCannotStartOne() {
        val assembly = HeyCyanThumbnailAssembly()
        assertEquals(Outcome.IGNORED, assembly.accept(packet(3, 2, 9)))
        assertEquals(Outcome.IGNORED, assembly.accept(packet(0, 1)), "even a count-0 tail")
        assertEquals(0, assembly.nextIndex)
        assertFalse(assembly.mustRestart)
    }

    @Test
    fun anotherPictureRestartsAndBogusPacketsFailTheAttemptOnly() {
        val assembly = HeyCyanThumbnailAssembly()
        assembly.accept(packet(3, 0, 0xFF, 0xD8))
        assertEquals(Outcome.FAILED, assembly.accept(packet(3, 1)), "an empty packet")
        assertEquals(1, assembly.nextIndex, "the next attempt resumes")
        assertEquals(Outcome.FAILED, assembly.accept(packet(3, 3, 1)), "an index past the count")
        assertFalse(assembly.mustRestart)
        assertEquals(Outcome.RESTART, assembly.accept(packet(4, 1, 1)), "the count changed: another picture")
        assertTrue(assembly.mustRestart)
    }

    @Test
    fun anOversizedPictureRestarts() {
        val assembly = HeyCyanThumbnailAssembly(maxBytes = 3)
        assertEquals(Outcome.NEXT, assembly.accept(packet(3, 0, 1, 2)))
        assertEquals(Outcome.RESTART, assembly.accept(packet(3, 1, 3, 4)))
    }
}
