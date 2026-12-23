package com.fersaiyan.cyanbridge.shared.glasses

import com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanAuthProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeyCyanControlReplyTest {
    private fun hex(text: String) = text.split(' ').map { it.toInt(16).toByte() }.toByteArray()

    private fun watch(vararg payloads: String) = HeyCyanCommandWatch(HeyCyanControlReply.TRANSFER).apply {
        payloads.forEach { onFrame(0x41, if (it.isEmpty()) ByteArray(0) else hex(it)) }
    }

    @Test
    fun acceptedTransferIsRead() {
        val watch = watch("02 01 04 01")
        assertEquals(TransferReply.ACCEPTED, watch.transferReply)
        assertNull(watch.busyWork)
    }

    @Test
    fun busyGlassesSayWhatTheyAreDoing() {
        val watch = watch("02 01 04 00 02")
        assertEquals(TransferReply.OTHER, watch.transferReply)
        assertEquals(GlassesBusyWork.VIDEO_RECORDING, watch.busyWork)
    }

    /** `bc 41 01 00 ff 41 03` is the refusal; the vendor SDK reports it like the harmless empty frame. */
    @Test
    fun onlyTheOneByteReplyIsARefusal() {
        assertEquals(0x41, HeyCyanAuthProtocol.refusedCommand(hex("bc 41 01 00 ff 41 03")))
        assertNull(HeyCyanAuthProtocol.refusedCommand(hex("bc 41 00 00 ff ff")))
        assertEquals(TransferReply.REFUSED, watch("03").transferReply)
        val empty = watch("")
        assertFalse(empty.answered)
        assertEquals(TransferReply.NO_REPLY, empty.transferReply)
    }

    @Test
    fun mediaCountsAndOtherModesAreNotTheReply() {
        assertFalse(watch("02 04 01 00 02 00 03 00", "02 01 01 01").answered)
        assertEquals(TransferReply.ACCEPTED, watch("02 04 01 00 02 00 03 00", "02 01 04 01").transferReply)
    }

    @Test
    fun liveHotspotUsesTheTransferLayout() {
        val name = "M02_A1".encodeToByteArray()
        val password = "123456789".encodeToByteArray()
        val payload = hex("02 01 14 01 06 00 09 00") + name + password
        assertEquals(AqcHotspotProtocol.HotspotCredentials("M02_A1", "123456789"), HeyCyanControlReply.liveHotspot(0x41, payload))
        assertNull(HeyCyanControlReply.liveHotspot(0x41, hex("02 01 14 01")))
    }

    /** The activation ticket (274 bytes with its header) is longer than one Bluetooth write. */
    @Test
    fun longFramesAreCutWithoutLoss() {
        val frame = HeyCyanAuthProtocol.bcFrame(0x72, ByteArray(268) { it.toByte() })
        for (size in listOf(20, 182, 274, 512)) {
            val pieces = splitForBluetooth(frame, size)
            assertTrue(pieces.all { it.isNotEmpty() && it.size <= size })
            assertTrue(frame.contentEquals(pieces.reduce { a, b -> a + b }))
        }
    }

    @Test
    fun missingMediaIndexIsToldApartFromTimeoutsAndOtherAnswers() {
        fun error(answer: String) = "The glasses hotspot did not serve the media list (no media list (vf_list.txt HTTP 500, media.config $answer))."
        assertTrue(HeyCyanSyncChecks.isMediaIndexListError(error("HTTP 500")))
        assertTrue(HeyCyanSyncChecks.isMediaIndexListError(error("A conexão de rede foi perdida.")))
        assertFalse(HeyCyanSyncChecks.isMediaIndexListError(error("HTTP 404")))
        assertFalse(HeyCyanSyncChecks.isMediaIndexListError(error("no answer in 8 s")))
        assertFalse(HeyCyanSyncChecks.isMediaIndexListError("Media download failed for a.jpg: HTTP 500"))
    }

    @Test
    fun liveCommandsAreTheVendorsHotspotForm() {
        assertTrue(hex("02 01 14 02").contentEquals(HeyCyanCommands.LIVE_START_HOTSPOT))
        assertTrue(hex("02 01 15 01").contentEquals(HeyCyanCommands.LIVE_STOP))
        assertTrue(hex("bc 45 02 00 c2 b0 04 01").contentEquals(HeyCyanAuthProtocol.bcFrame(0x45, HeyCyanCommands.heartbeat(4))))
    }
}
