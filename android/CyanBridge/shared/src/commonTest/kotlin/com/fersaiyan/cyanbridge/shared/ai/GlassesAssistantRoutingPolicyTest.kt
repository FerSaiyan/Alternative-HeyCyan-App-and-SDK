package com.fersaiyan.cyanbridge.shared.ai

import com.fersaiyan.cyanbridge.shared.glasses.GlassesAssistantMode
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import kotlin.test.assertEquals
import kotlin.test.Test

class GlassesAssistantRoutingPolicyTest {
    @Test
    fun phoneAssistantIgnoresCustomProviderSetting() {
        AgentProviderType.entries.forEach { provider ->
            assertEquals(
                GlassesAssistantRoute.PHONE_ASSISTANT,
                GlassesAssistantRoutingPolicy.resolve(GlassesAssistantMode.PHONE_ASSISTANT, provider, proActive = true),
            )
        }
    }

    @Test
    fun customModeRoutesEachSettingsChoiceExplicitly() {
        assertEquals(
            GlassesAssistantRoute.LOCAL,
            GlassesAssistantRoutingPolicy.resolve(
                GlassesAssistantMode.CUSTOM_AI_PROVIDER,
                AgentProviderType.LOCAL_AGENT,
                proActive = false,
            ),
        )
        assertEquals(
            GlassesAssistantRoute.PRO,
            GlassesAssistantRoutingPolicy.resolve(
                GlassesAssistantMode.CUSTOM_AI_PROVIDER,
                AgentProviderType.PRO_SUBSCRIPTION,
                proActive = true,
            ),
        )
        // A saved Pro choice without an active plan answers locally (no automatic free Gemini Live).
        assertEquals(
            GlassesAssistantRoute.LOCAL,
            GlassesAssistantRoutingPolicy.resolve(
                GlassesAssistantMode.CUSTOM_AI_PROVIDER,
                AgentProviderType.PRO_SUBSCRIPTION,
                proActive = false,
            ),
        )
        assertEquals(
            GlassesAssistantRoute.TASKER_EXTERNAL_UI,
            GlassesAssistantRoutingPolicy.resolve(
                GlassesAssistantMode.CUSTOM_AI_PROVIDER,
                AgentProviderType.TASKER,
                proActive = false,
            ),
        )
    }
}
