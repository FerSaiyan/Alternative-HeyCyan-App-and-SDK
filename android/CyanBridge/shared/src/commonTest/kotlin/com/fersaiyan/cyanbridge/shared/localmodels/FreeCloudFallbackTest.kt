package com.fersaiyan.cyanbridge.shared.localmodels

import com.fersaiyan.cyanbridge.shared.ai.GlassesAssistantRoute
import com.fersaiyan.cyanbridge.shared.ai.GlassesAssistantRoutingPolicy
import com.fersaiyan.cyanbridge.shared.ai.MediaInferenceRouting
import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FreeCloudFallbackTest {
    @Test
    fun withoutAUsableLocalModelQuestionsUseFreeCloud() {
        assertTrue(FreeCloudFallback.applies(LocalModelReadiness.NotSelected))
        assertTrue(FreeCloudFallback.applies(LocalModelReadiness.Downloading(42)))
        assertTrue(FreeCloudFallback.applies(LocalModelReadiness.Verifying))
        assertTrue(FreeCloudFallback.applies(LocalModelReadiness.Failed(LocalModelReadiness.INTERRUPTED, retryable = true)))
        assertTrue(FreeCloudFallback.applies(LocalModelReadiness.Unsupported))
        assertFalse(FreeCloudFallback.applies(LocalModelReadiness.Preparing))
        assertFalse(FreeCloudFallback.applies(LocalModelReadiness.Ready))
        assertFalse(FreeCloudFallback.applies(null))
        assertEquals(10, FreeCloudFallback.DAILY_FREE_QUESTIONS)
    }

    @Test
    fun freeCloudRoutesLocalAndLapsedProChoicesToTheCloud() {
        val custom = GlassesAssistantMode.CUSTOM_AI_PROVIDER
        assertEquals(GlassesAssistantRoute.PRO, GlassesAssistantRoutingPolicy.resolve(custom, AgentProviderType.LOCAL_AGENT, proActive = false, freeCloud = true))
        assertEquals(GlassesAssistantRoute.PRO, GlassesAssistantRoutingPolicy.resolve(custom, AgentProviderType.PRO_SUBSCRIPTION, proActive = false, freeCloud = true))
        assertEquals(GlassesAssistantRoute.LOCAL, GlassesAssistantRoutingPolicy.resolve(custom, AgentProviderType.LOCAL_AGENT, proActive = false, freeCloud = false))
        // Tasker and the phone assistant are the user's explicit choices.
        assertEquals(GlassesAssistantRoute.TASKER_EXTERNAL_UI, GlassesAssistantRoutingPolicy.resolve(custom, AgentProviderType.TASKER, proActive = false, freeCloud = true))
        assertEquals(GlassesAssistantRoute.PHONE_ASSISTANT, GlassesAssistantRoutingPolicy.resolve(GlassesAssistantMode.PHONE_ASSISTANT, AgentProviderType.LOCAL_AGENT, proActive = false, freeCloud = true))

        assertEquals(AgentProviderType.PRO_SUBSCRIPTION, MediaInferenceRouting.resolve(AgentProviderType.LOCAL_AGENT, localMediaAvailable = false, proAvailable = false, freeCloud = true))
        assertEquals(AgentProviderType.LOCAL_AGENT, MediaInferenceRouting.resolve(AgentProviderType.LOCAL_AGENT, localMediaAvailable = false, proAvailable = false))
    }

    @Test
    fun theDownloadOfferIsOnlyForPhonesWithoutAUsableModel() {
        // Weak-phone user who chose free cloud questions with Gemma installed (Ready, or its re-preparation running):
        // questions use free cloud, but no "download a model" offer.
        for (installed in listOf(LocalModelReadiness.Ready, LocalModelReadiness.Preparing)) {
            assertTrue(FreeCloudFallback.routes(installed, WeakPhoneChoice.CLOUD, limitReachedToday = false))
            assertFalse(FreeCloudFallback.showsOffer(installed))
        }
        // No model (or one still downloading, failed, or a phone that runs none): the offer stays.
        assertTrue(FreeCloudFallback.showsOffer(LocalModelReadiness.NotSelected))
        assertTrue(FreeCloudFallback.showsOffer(LocalModelReadiness.Downloading(10)))
        assertTrue(FreeCloudFallback.showsOffer(LocalModelReadiness.Failed(LocalModelReadiness.INTERRUPTED, retryable = true)))
        assertTrue(FreeCloudFallback.showsOffer(LocalModelReadiness.Unsupported))
    }
}
