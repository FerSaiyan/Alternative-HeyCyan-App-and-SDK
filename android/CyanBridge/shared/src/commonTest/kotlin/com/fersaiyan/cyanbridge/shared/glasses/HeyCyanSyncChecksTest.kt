package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeyCyanSyncChecksTest {
    @Test
    fun busyRepliesStopTheSyncButAnOpenTransferDoesNot() {
        assertEquals(GlassesBusyWork.VIDEO_RECORDING, HeyCyanSyncChecks.busyWork(1, 0, 2))
        assertEquals(GlassesBusyWork.CAMERA, HeyCyanSyncChecks.busyWork(1, 0, 1))
        assertEquals(GlassesBusyWork.CAMERA, HeyCyanSyncChecks.busyWork(1, 0, 6))
        assertEquals(GlassesBusyWork.OTA, HeyCyanSyncChecks.busyWork(1, 0, 5))
        assertEquals(GlassesBusyWork.AI_CONVERSATION, HeyCyanSyncChecks.busyWork(1, 0, 7))
        assertEquals(GlassesBusyWork.AUDIO_RECORDING, HeyCyanSyncChecks.busyWork(1, 0, 8))
        // Already in transfer mode (a session left open), unknown work, accepted (error 1) or other replies: go on.
        assertNull(HeyCyanSyncChecks.busyWork(1, 0, 4))
        assertNull(HeyCyanSyncChecks.busyWork(1, 0, 0))
        assertNull(HeyCyanSyncChecks.busyWork(1, 1, 2))
        assertNull(HeyCyanSyncChecks.busyWork(4, 0, 2))
        assertEquals(
            "The glasses are recording a video. Wait until it finishes, then sync again.",
            HeyCyanSyncChecks.busyMessage(GlassesBusyWork.VIDEO_RECORDING),
        )
    }

    @Test
    fun zeroPendingMediaMeansNothingToSync() {
        assertTrue(HeyCyanSyncChecks.nothingToSync(0, 0, 0))
        assertFalse(HeyCyanSyncChecks.nothingToSync(0, 1, 0))
        assertFalse(HeyCyanSyncChecks.nothingToSync(3, 0, 2))
    }

    @Test
    fun theFieldMediaIndexErrorsAreRecognised() {
        // Wi-Fi Direct, HeyCyan app flow (field log_mxcbqoui and others).
        assertTrue(HeyCyanSyncChecks.isMediaIndexFailure(
            "Failed to download media list with HeyCyan downloader: code=0, detail=unexpected end of stream on http://192.168.49.115/...",
        ))
        // Hotspot: closed, and HTTP 500 (A02S 5.40.01 on a Pixel 6 Pro).
        assertTrue(HeyCyanSyncChecks.isMediaIndexFailure(
            "The glasses hotspot did not serve the media list (no media list (vf_list.txt HTTP 400, media.config unexpected end of stream on http://192.168.31.1/...)).",
        ))
        assertTrue(HeyCyanSyncChecks.isMediaIndexFailure(
            "The glasses hotspot did not serve the media list (no media list (vf_list.txt HTTP 500, media.config HTTP 500)).",
        ))
        // Other failures keep their own handling (and the hotspot fallback).
        assertFalse(HeyCyanSyncChecks.isMediaIndexFailure("Timed out joining the glasses hotspot E03_C6CF3ADE2259"))
        assertFalse(HeyCyanSyncChecks.isMediaIndexFailure("no media list over Wi-Fi Direct after 45s"))
        assertFalse(HeyCyanSyncChecks.isMediaIndexFailure("The glasses reported Wi-Fi Direct error 255."))
        assertFalse(HeyCyanSyncChecks.isMediaIndexFailure(null))
    }

    @Test
    fun theHotspotIsJoinedOnlyWhenTheGlassesAcceptedOrAnnouncedIt() {
        assertEquals(TransferReply.ACCEPTED, HeyCyanSyncChecks.transferReply(1, 1, refused = false))
        assertEquals(TransferReply.REFUSED, HeyCyanSyncChecks.transferReply(0, 1, refused = true))
        assertEquals(TransferReply.REFUSED, HeyCyanSyncChecks.transferReply(null, null, refused = true))
        assertEquals(TransferReply.NO_REPLY, HeyCyanSyncChecks.transferReply(null, null, refused = false))
        // The empty 0x41 frame decodes like a refusal but is none.
        assertEquals(TransferReply.OTHER, HeyCyanSyncChecks.transferReply(0, 1, refused = false))
        // Already in transfer mode (work 4) or an error code: neither accepted nor refused.
        assertEquals(TransferReply.OTHER, HeyCyanSyncChecks.transferReply(1, 0, refused = false))
        assertEquals(TransferReply.OTHER, HeyCyanSyncChecks.transferReply(1, -1, refused = false))

        // The announcement proves the hotspot, whatever the reply was.
        TransferReply.entries.forEach { assertEquals(HotspotStep.JOIN, HeyCyanSyncChecks.hotspotStep(it, announced = true)) }
        assertEquals(HotspotStep.JOIN, HeyCyanSyncChecks.hotspotStep(TransferReply.ACCEPTED, announced = false))
        assertEquals(HotspotStep.JOIN, HeyCyanSyncChecks.hotspotStep(TransferReply.OTHER, announced = false))
        assertEquals(HotspotStep.STOP_REFUSED, HeyCyanSyncChecks.hotspotStep(TransferReply.REFUSED, announced = false))
        assertEquals(HotspotStep.STOP_NOT_RESPONDING, HeyCyanSyncChecks.hotspotStep(TransferReply.NO_REPLY, announced = false))
    }
}
