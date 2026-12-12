package com.fersaiyan.cyanbridge.shared.ai

import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class BackgroundTextTest {
    private fun route(provider: AgentProviderType, tasker: AiProviderType = AiProviderType.CLI_RELAY, localReady: Boolean = true, cloud: Boolean = true) =
        BackgroundTextRouting.resolve(provider, { tasker }, { localReady }, { cloud })

    @Test
    fun followsTheChatProviderNotTheTaskerSetting() {
        // The Tasker backend defaults to the relay; it only counts when Tasker answers the chat.
        assertEquals(BackgroundTextRoute.LOCAL, route(AgentProviderType.LOCAL_AGENT, tasker = AiProviderType.CLI_RELAY))
        assertEquals(BackgroundTextRoute.SKIP, route(AgentProviderType.LOCAL_AGENT, localReady = false))
        assertEquals(BackgroundTextRoute.CLOUD, route(AgentProviderType.PRO_SUBSCRIPTION))
        assertEquals(BackgroundTextRoute.SKIP, route(AgentProviderType.PRO_SUBSCRIPTION, cloud = false))
        assertEquals(BackgroundTextRoute.LOCAL, route(AgentProviderType.TASKER, tasker = AiProviderType.LOCAL_MODELS))
        assertEquals(BackgroundTextRoute.SKIP, route(AgentProviderType.TASKER, tasker = AiProviderType.MOCK))
    }

    @Test
    fun localAnswersNeverCallTheCloudAndOnlyRealAnswersSucceed() = runTest {
        val cloudPrompts = mutableListOf<String>()
        fun model(route: BackgroundTextRoute, local: String = "{\"facts\":[]}", cloud: Result<String> = Result.success("ok")) =
            BackgroundTextModel({ route }, { local }, { cloudPrompts += it; cloud })

        assertEquals("{\"facts\":[]}", model(BackgroundTextRoute.LOCAL).reply("p").getOrThrow())
        assertTrue(model(BackgroundTextRoute.SKIP).reply("p").exceptionOrNull() is BackgroundTextSkipped)
        assertTrue(cloudPrompts.isEmpty())

        assertTrue(model(BackgroundTextRoute.CLOUD, cloud = Result.failure(IllegalStateException("401"))).reply("p").isFailure)
        assertTrue(model(BackgroundTextRoute.CLOUD, cloud = Result.success("Relay error: Unable to resolve host")).reply("p").isFailure)
        assertTrue(model(BackgroundTextRoute.LOCAL, local = "Error: on-device model failed").reply("p").isFailure)
        assertTrue(model(BackgroundTextRoute.CLOUD, cloud = Result.success(" ")).reply("p").isFailure)
    }
}
