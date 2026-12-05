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
        assertFalse(ProSubscriptionAiPrefs.questionsModelHearsAudio(context))
        assertTrue(ProSubscriptionAiPrefs.audioCapableModelsStale(context))
    }

    @Test
    fun questionsModelHearsAudioOnlyWhenTheRelayListsIt() {
        ProSubscriptionAiPrefs.saveAudioCapableModels(context, listOf("google/gemini-3.7-flash", "xiaomi/mimo-v2.6-flash"), nowMs = 1_000L)
        // Glasses questions use the Non-live model (stored as the requests model).
        ProSubscriptionAiPrefs.setRequestsModel(context, "Google/Gemini-3.7-Flash")
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context))
        ProSubscriptionAiPrefs.setRequestsModel(context, "deepseek/deepseek-v4-flash-vision-exp")
        assertFalse(ProSubscriptionAiPrefs.questionsModelHearsAudio(context))
        assertFalse(ProSubscriptionAiPrefs.audioCapableModelsStale(context, nowMs = 2_000L))
        assertTrue(ProSubscriptionAiPrefs.audioCapableModelsStale(context, nowMs = 1_000L + 25 * 60 * 60 * 1000L))
    }

    @Test
    fun defaultAutoIsTheAudioCapableRouter() {
        // The server lists the cheap models router as openrouter/free; "auto" is the unset default.
        ProSubscriptionAiPrefs.saveAudioCapableModels(context, listOf("openrouter/free"), nowMs = 1_000L)
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context))
        ProSubscriptionAiPrefs.setRequestsModel(context, "auto")
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context))
        // The 2.5.2 server id, and a saved choice with the old id.
        ProSubscriptionAiPrefs.saveAudioCapableModels(context, listOf("cyanbridge/cheap"), nowMs = 1_500L)
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context))
        ProSubscriptionAiPrefs.setRequestsModel(context, "openrouter/free")
        assertTrue(ProSubscriptionAiPrefs.questionsModelHearsAudio(context))
        ProSubscriptionAiPrefs.saveAudioCapableModels(context, listOf("xiaomi/mimo-v2.6-flash"), nowMs = 2_000L)
        assertFalse(ProSubscriptionAiPrefs.questionsModelHearsAudio(context))
    }
}
