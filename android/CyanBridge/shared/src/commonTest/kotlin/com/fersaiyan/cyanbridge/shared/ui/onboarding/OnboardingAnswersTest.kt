package com.fersaiyan.cyanbridge.shared.ui.onboarding

import com.fersaiyan.cyanbridge.shared.accessibility.UsagePurpose
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelReadiness
import com.fersaiyan.cyanbridge.shared.ui.live.LiveVoiceTip
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OnboardingAnswersTest {
    @Test fun twoAnswersMapToTheStoredPurpose() {
        assertEquals(UsagePurpose.BLIND, purposeFor(needsAssistance = true, screenReaderDetected = true))
        assertEquals(UsagePurpose.LOW_VISION, purposeFor(needsAssistance = true, screenReaderDetected = false))
        assertEquals(UsagePurpose.STANDARD, purposeFor(needsAssistance = false, screenReaderDetected = true))
        assertEquals(UsagePurpose.STANDARD, purposeFor(needsAssistance = false, screenReaderDetected = false))
    }

    @Test fun liveTipMentionsFreeCloudOnlyWhileTheFirstModelDownloads() {
        assertTrue(LiveVoiceTip.showsDownloadNote(LocalModelReadiness.Downloading(40), freeCloudActive = true))
        assertTrue(LiveVoiceTip.showsDownloadNote(LocalModelReadiness.Verifying, freeCloudActive = true))
        // A paid plan or an own server answers instead: no free-cloud note.
        assertFalse(LiveVoiceTip.showsDownloadNote(LocalModelReadiness.Downloading(40), freeCloudActive = false))
        assertFalse(LiveVoiceTip.showsDownloadNote(LocalModelReadiness.Ready, freeCloudActive = true))
        assertFalse(LiveVoiceTip.showsDownloadNote(LocalModelReadiness.Preparing, freeCloudActive = true))
        assertFalse(LiveVoiceTip.showsDownloadNote(null, freeCloudActive = true))
    }
}
