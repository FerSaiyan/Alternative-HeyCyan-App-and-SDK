package com.fersaiyan.cyanbridge.shared.localmodels

import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NoLocalModelNoticeTest {
    @Test
    fun appliesOnlyToLocalModelsWithNothingDownloadedOnACapablePhone() {
        val local = AgentProviderType.LOCAL_AGENT
        assertTrue(NoLocalModelNotice.applies(local, LocalModelReadiness.NotSelected))
        // A model is installed, downloading, or the phone can't run one.
        assertFalse(NoLocalModelNotice.applies(local, LocalModelReadiness.Ready))
        assertFalse(NoLocalModelNotice.applies(local, LocalModelReadiness.Downloading(10)))
        assertFalse(NoLocalModelNotice.applies(local, LocalModelReadiness.Unsupported))
        assertFalse(NoLocalModelNotice.applies(AgentProviderType.PRO_SUBSCRIPTION, LocalModelReadiness.NotSelected))
        assertFalse(NoLocalModelNotice.applies(AgentProviderType.TASKER, LocalModelReadiness.NotSelected))
    }

    @Test
    fun questionsWithoutAModelSayHowToGetAnswers() {
        assertEquals(
            "Local models are selected, but none is downloaded yet. Open CyanBridge on your phone to download one, " +
                "or start Gemini Live from the app.",
            LocalModelReadinessCues.spoken(LocalModelReadiness.NotSelected, "en-US"),
        )
    }
}
