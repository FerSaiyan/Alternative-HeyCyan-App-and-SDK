package com.fersaiyan.cyanbridge.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs
import com.fersaiyan.cyanbridge.shared.prefs.clear
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProSubscriptionAudioModelsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Before
    fun clear() {
        ProPrefs.Ai.clear(context)
    }

    @Test
    fun unknownCatalogKeepsSttFirst() {
        ProSubscriptionAiPrefs.setRequestsModel(context, "google/gemini-3.7-flash")
        assertFalse(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = false))
        assertTrue(ProSubscriptionAiPrefs.audioCapableModelsStale(context))
    }

    @Test
    fun questionsModelHearsAudioOnlyWhenTheRelayListsIt() {
        ProSubscriptionAiPrefs.saveAudioCapableModels(context, listOf("google/gemini-3.7-flash", "xiaomi/mimo-v2.6-flash"), nowMs = 1_000L)
        // Glasses questions use the Non-live model (stored as the requests model).
        ProSubscriptionAiPrefs.setRequestsModel(context, "Google/Gemini-3.7-Flash")
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = false))
        ProSubscriptionAiPrefs.setRequestsModel(context, "deepseek/deepseek-v4-flash-vision-exp")
        assertFalse(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = false))
        assertFalse(ProSubscriptionAiPrefs.audioCapableModelsStale(context, nowMs = 2_000L))
        assertTrue(ProSubscriptionAiPrefs.audioCapableModelsStale(context, nowMs = 1_000L + 25 * 60 * 60 * 1000L))
    }

    @Test
    fun defaultAutoIsTheAudioCapableRouter() {
        // The server lists the cheap models router as openrouter/free; "auto" is the unset default.
        ProSubscriptionAiPrefs.saveAudioCapableModels(context, listOf("openrouter/free"), nowMs = 1_000L)
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = false))
        ProSubscriptionAiPrefs.setRequestsModel(context, "auto")
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = false))
        // The 2.5.2 server id, and a saved choice with the old id.
        ProSubscriptionAiPrefs.saveAudioCapableModels(context, listOf("cyanbridge/cheap"), nowMs = 1_500L)
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = false))
        ProSubscriptionAiPrefs.setRequestsModel(context, "openrouter/free")
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = false))
        // The router hears audio even when the list leaves it out (or was never fetched): cloud "auto" is audio-capable.
        ProSubscriptionAiPrefs.saveAudioCapableModels(context, listOf("xiaomi/mimo-v2.6-flash"), nowMs = 2_000L)
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = false))
        assertTrue(ProSubscriptionAiPrefs.hearsAudio(audioCapableModels = null, questionsModel = "auto", freeCloud = false))
    }

    @Test
    fun freeCloudCountsTheRouterAsAudioCapableWhileTheListIsUnknown() {
        // moto g05 2026-12-08 bug B: the first free cloud voice question went to the local model (and loaded it)
        // because the relay's list had not been fetched yet.
        ProSubscriptionAiPrefs.setRequestsModel(context, "google/gemini-3.7-flash")
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = true))
        // A paid plan with an unknown list keeps STT first.
        assertFalse(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = false))
        // Free cloud asks the router whatever model was picked earlier, and the router always hears audio.
        ProSubscriptionAiPrefs.saveAudioCapableModels(context, listOf("cyanbridge/cheap"), nowMs = 1_000L)
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = true))
        ProSubscriptionAiPrefs.saveAudioCapableModels(context, listOf("google/gemini-3.7-flash"), nowMs = 2_000L)
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = true))
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context, freeCloud = false))
    }

    @Test
    fun unknownListRoutesTheFreeCloudRecordingToTheRelayNotTheLocalModel() {
        val hears = ProSubscriptionAiPrefs.hearsAudio(audioCapableModels = null, questionsModel = "auto", freeCloud = true)
        assertTrue(hears)
        // Free cloud resolves to the PRO route (GlassesAssistantRoutingPolicy): the recording goes to the relay.
        assertTrue(
            com.fersaiyan.cyanbridge.shared.assistant.AssistantQuestionRouting.spokenQuestionProvider(
                com.fersaiyan.cyanbridge.shared.ai.GlassesAssistantRoute.PRO,
            ) { hears } == com.fersaiyan.cyanbridge.shared.settings.AgentProviderType.PRO_SUBSCRIPTION,
        )
        assertTrue(
            com.fersaiyan.cyanbridge.shared.assistant.AssistantQuestionRouting.questionAudioGoesToModel(
                com.fersaiyan.cyanbridge.shared.ai.GlassesAssistantRoute.PRO,
                hasLocalAudioModel = { true },
                proQuestionsModelHearsAudio = { hears },
            ),
        )
    }
}
