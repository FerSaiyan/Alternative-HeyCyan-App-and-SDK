package com.fersaiyan.cyanbridge.localmodels.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Owner defaults 2026-12-07: hybrid vision on the 6 GB tier only; vision preload at question start from 6 GB. */
class LocalVisionDefaultsTest {
    @Test fun hybridOnlyOnTheSixGigabyteTier() {
        assertFalse(LocalVision.defaultHybrid(4.0))
        assertTrue(LocalVision.defaultHybrid(6.0))
        assertFalse(LocalVision.defaultHybrid(8.0))
        assertFalse(LocalVision.defaultHybrid(12.0))
        assertFalse(LocalVision.defaultHybrid(0.0)) // unknown tier: the GPU default, no hybrid
    }

    @Test fun preloadAtQuestionStartFromSixGigabytes() {
        assertEquals(LocalVision.Preload.ON_PHOTO_SIGNAL, LocalVision.defaultPreload(4.0))
        assertEquals(LocalVision.Preload.AT_QUESTION_START, LocalVision.defaultPreload(6.0))
        assertEquals(LocalVision.Preload.AT_QUESTION_START, LocalVision.defaultPreload(16.0))
    }

    @Test fun fullVisualTokensOnEveryTier() {
        // Owner 2026-12-07: the model's full 280 tokens everywhere (fewer tokens invented sign text).
        for (tier in listOf(0.0, 3.0, 4.0, 6.0, 8.0, 12.0, 16.0)) assertEquals(null, LocalVision.defaultVisualTokenBudget(tier))
    }
}
