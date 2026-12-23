package com.fersaiyan.cyanbridge.shared.glasses

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaSyncTallyTest {
    @Test
    fun oneBadFileIsLeftOutAndTheRestGoesOn() {
        val tally = MediaSyncTally()
        tally.imported()
        assertTrue(tally.skip("a.mp4"))
        tally.imported()
        assertTrue(tally.skip("b.mp4"))
        assertTrue(tally.skip("c.mp4"))
        tally.imported()
        assertEquals(3, tally.imported)
        assertEquals(listOf("a.mp4", "b.mp4", "c.mp4"), tally.skipped)
    }

    @Test
    fun threeFailuresInARowStopTheSync() {
        val tally = MediaSyncTally()
        assertTrue(tally.skip("a.mp4"))
        assertTrue(tally.skip("b.mp4"))
        assertFalse(tally.skip("c.mp4"))
    }

    @Test
    fun theMessageNamesTheFilesLeftOut() {
        assertEquals(
            "1 file was imported. This one could not be:\n\na.mp4\n\nIt may be damaged on the glasses.",
            MediaSyncTally.skippedMessage(1, listOf("a.mp4")),
        )
        val many = MediaSyncTally.skippedMessage(8, (1..7).map { "$it.jpg" })
        assertTrue("5.jpg\nand 2 more" in many)
        assertFalse("6.jpg" in many)
    }
}
