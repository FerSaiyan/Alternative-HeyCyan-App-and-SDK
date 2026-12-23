package com.fersaiyan.cyanbridge.ai.image

import com.fersaiyan.cyanbridge.shared.automation.AssistantAutomationSetupViewModel
import com.fersaiyan.cyanbridge.shared.automation.AssistantAutomationSnapshot
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The setup screen said "ready" while voice did nothing and photos opened in Google Lens. */
@RunWith(RobolectricTestRunner::class)
class AssistantSetupStateTest {
    private val good = AssistantAutomationSnapshot(
        taskerInstalled = true, taskerVersion = "6.6", taskerPackage = "tasker", taskerAccessibilityEnabled = true,
        autoInputInstalled = true, autoInputVersion = "3.0", autoInputAccessibilityEnabled = true,
        integrations = emptyList(), nextAction = null,
        targetId = "gemini", targetLabel = "Gemini", targetPackage = "google", defaultAssistantPackage = "google",
        assistantTaskerInstalled = true, profileCompatible = true, phoneLocked = false, imageShareAvailable = true,
        voiceBlockingReason = null, lastImageState = null,
        voiceOpened = true, photoQuestionSent = true,
    )

    private fun failures(s: AssistantAutomationSnapshot) = runBlocking {
        val state = AssistantAutomationSetupViewModel.setupState(s)
        val failed = state.checks.filterNot { it.passed }
        assertEquals("ready only without a failed check", failed.isEmpty(), state.ready)
        failed
    }

    @Test
    fun onlyAStartThatWasSeenToWorkCountsAsReady() {
        assertTrue(failures(good).isEmpty())
        assertEquals(1, failures(good.copy(voiceOpened = null)).size)
        assertEquals(1, failures(good.copy(voiceOpened = false)).size)
        assertEquals(1, failures(good.copy(photoQuestionSent = false)).size)
        assertEquals(1, failures(good.copy(canOpenFromBackground = false)).size)
    }

    @Test
    fun photosThatOpenInLensAreAFailedCheckThatNamesLens() {
        val failed = failures(good.copy(sharedPhotoReachesAssistant = false)).single()
        assertFalse(failed.passed)
        assertTrue(failed.detail, "Lens" in failed.detail && "Gemini" in failed.detail)
    }
}
