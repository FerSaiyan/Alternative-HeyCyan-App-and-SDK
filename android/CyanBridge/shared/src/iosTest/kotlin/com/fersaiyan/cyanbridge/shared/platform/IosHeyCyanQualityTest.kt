package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.ai.image.ImageThumbnailQuality
import com.fersaiyan.cyanbridge.shared.assistant.QuestionPhotoDetail.Level
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IosHeyCyanQualityTest {
    @Test
    fun theChosenImageQualityIsUsed() {
        assertEquals(ImageThumbnailQuality.QUICK, questionThumbnailQuality(Level.FAST, null))
        assertNull(questionThumbnailQuality(Level.SHARP, null))
        assertEquals(ImageThumbnailQuality.DETAILED, questionThumbnailQuality(Level.FAST, ImageThumbnailQuality.DETAILED))
        assertEquals(ImageThumbnailQuality.CLEARER, questionThumbnailQuality(Level.SHARP, ImageThumbnailQuality.CLEARER))
        // Smaller than the AI photo: a question that needs reading still gets that one.
        assertNull(questionThumbnailQuality(Level.SHARP, ImageThumbnailQuality.INSTANT))
    }
}
