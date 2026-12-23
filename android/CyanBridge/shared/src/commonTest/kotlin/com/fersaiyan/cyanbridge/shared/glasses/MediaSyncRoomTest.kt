package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaSyncRoomTest {
    private val mb = 1024L * 1024L

    @Test
    fun photosStillSyncWhereAVideoNoLongerFits() {
        assertTrue(MediaSyncRoom.isEnough(100 * mb, isVideo = false))
        assertFalse(MediaSyncRoom.isEnough(100 * mb, isVideo = true))
        assertTrue(MediaSyncRoom.isEnough(300 * mb, isVideo = true))
        assertFalse(MediaSyncRoom.isEnough(49 * mb, isVideo = false))
    }

    @Test
    fun anUnknownFreeSpaceDoesNotStopTheSync() {
        assertTrue(MediaSyncRoom.isEnough(null, isVideo = true))
    }
}
