package com.fersaiyan.cyanbridge.shared.platform

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** iOS QCSDK reports the HeyCyan camera button only as a higher photo count. */
class CameraButtonPhotoTriggerTest {
    private fun trigger(
        previous: Int?,
        photos: Int,
        transfer: Boolean = false,
        settling: Boolean = false,
        paused: Boolean = false,
    ) = isCameraButtonPhoto(previous, photos, wifiTransferActive = transfer, settlingAfterTransfer = settling, paused = paused)

    @Test
    fun aHigherCountIsTheCameraButton() {
        assertTrue(trigger(previous = 4, photos = 5))
    }

    @Test
    fun theFirstReportOnlySetsTheBaseline() {
        assertFalse(trigger(previous = null, photos = 5))
    }

    @Test
    fun anUnchangedOrLowerCountIsNot() {
        assertFalse(trigger(previous = 5, photos = 5))
        assertFalse(trigger(previous = 5, photos = 2))
    }

    @Test
    fun noQuestionWhileASyncOrTheButtonsOwnWifiFetchRuns() {
        assertFalse(trigger(previous = 4, photos = 5, transfer = true))
    }

    @Test
    fun noQuestionForCountsReportedRightAfterATransfer() {
        assertFalse(trigger(previous = 0, photos = 5, settling = true))
    }

    @Test
    fun noQuestionWhilePaused() {
        assertFalse(trigger(previous = 4, photos = 5, paused = true))
    }
}
