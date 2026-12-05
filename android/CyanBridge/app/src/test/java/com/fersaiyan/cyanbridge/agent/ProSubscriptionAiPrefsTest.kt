package com.fersaiyan.cyanbridge.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProSubscriptionAiPrefsTest {
    @Test
    fun freeNeverOpensGeminiLiveByItselfRegardlessOfPersistedProModel() {
        listOf("deepseek/deepseek-v4-flash-vision-exp", "google/gemini-3.1-flash-live-preview").forEach {
            assertFalse(it, ProSubscriptionAiPrefs.shouldUseGeminiLiveForQuestions(isProActive = false, questionsModel = it))
        }
    }

    @Test
    fun activeProQuestionsUseTheNonLiveModel() {
        // The default Non-live model (the cheap router) no longer opens Live.
        listOf("auto", "", "openrouter/free", "~google/gemini-flash-latest", "google/gemini-3.1-flash-lite").forEach {
            assertFalse(it, ProSubscriptionAiPrefs.shouldUseGeminiLiveForQuestions(isProActive = true, questionsModel = it))
        }
        // Only a Live id stored as the model (never offered by the picker) still opens Live.
        listOf("google/gemini-3.1-flash-live-preview", "google/gemini-3.8-live").forEach {
            assertTrue(it, ProSubscriptionAiPrefs.shouldUseGeminiLiveForQuestions(isProActive = true, questionsModel = it))
        }
    }
}
