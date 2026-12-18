package com.fersaiyan.cyanbridge.ai.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageAutomationTargetTest {
    @Test
    fun defaultGeminiUsesGeminiImageProfile() {
        assertEquals(
            ImageAutomationTarget.GEMINI,
            ImageAutomationTarget.forDefaultAssistant(ExternalImageAutomationIntents.GEMINI_PACKAGE),
        )
    }

    @Test
    fun phoneDefaultGeminiUsesGeminiImageProfile() {
        assertEquals(
            ImageAutomationTarget.GEMINI,
            ImageAutomationTarget.forDefaultAssistant(ExternalImageAutomationIntents.GEMINI_ALTERNATE_PACKAGE),
        )
    }

    @Test
    fun defaultChatGptHasItsOwnSupportedProfile() {
        val target = ImageAutomationTarget.forDefaultAssistant(ExternalImageAutomationIntents.CHATGPT_PACKAGE)

        assertEquals(ImageAutomationTarget.CHATGPT, target)
        assertTrue(target.imageAutomationSupported)
        assertTrue(TaskerImageProfileCompatibility.supports(target, "chatgpt", "chatgpt-v1"))
        assertEquals(listOf(ExternalImageAutomationIntents.CHATGPT_PACKAGE), target.sharePackageNames)
    }

    @Test
    fun geminiPrefersDedicatedGeminiPackageForImageShares() {
        assertEquals(
            listOf(
                ExternalImageAutomationIntents.GEMINI_ALTERNATE_PACKAGE,
                ExternalImageAutomationIntents.GEMINI_PACKAGE,
            ),
            ImageAutomationTarget.GEMINI.sharePackageNames,
        )
    }

    @Test
    fun otherPhoneDefaultIsVoiceOnlyForImages() {
        val target = ImageAutomationTarget.forDefaultAssistant("com.example.assistant")

        assertEquals(ImageAutomationTarget.NONE, target)
        assertFalse(target.imageAutomationSupported)
        assertTrue(target.packageNames.isEmpty())
    }
}
