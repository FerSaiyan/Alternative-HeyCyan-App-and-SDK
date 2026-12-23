package com.fersaiyan.cyanbridge.ai.image

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File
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
    }

    /** A changed profile needs its own name, version and event action, and tasks without a name. */
    @Test
    fun bundledProfilesUseTheVersionedNamesAndEventsTheAppSends() {
        val files = mapOf(
            ImageAutomationTarget.GEMINI to listOf("src/main/assets/tasker/CyanBridge_Gemini.xml", "../tasker/Tasker_AI.prj.xml"),
            ImageAutomationTarget.CHATGPT to listOf("src/main/assets/tasker/CyanBridge_ChatGPT.xml", "../tasker/Tasker_AI.prj.xml"),
        )
        files.forEach { (target, paths) ->
            paths.map(::File).forEach { file ->
                val xml = file.readText()
                listOf(
                    "<nme>${TaskerImageProfileCompatibility.profileName(target)}</nme>",
                    ">profile_version:${target.requiredProfileVersion}<",
                    ">${ExternalImageAutomationIntents.currentEventAction("com.fersaiyan.cyanbridge", target)}<",
                ).forEach { assertTrue("$it missing in $file", it in xml) }
                assertFalse("a named task makes Tasker fail the next import in $file", "<nme>" in xml.substringAfter("<Task "))
                assertFalse("$file still answers the old event", ">com.fersaiyan.cyanbridge.AI_EVENT<" in xml)
            }
        }
    }

    @Test
    fun geminiPhotosGoToTheGeminiAppAndTheGoogleAppIsKnownToOpenLens() {
        val target = ImageAutomationTarget.GEMINI

        assertEquals(ExternalImageAutomationIntents.GEMINI_ALTERNATE_PACKAGE, target.sharePackageNames.first())
        assertTrue(target.sharedPhotoReachesAssistant(ExternalImageAutomationIntents.GEMINI_ALTERNATE_PACKAGE))
        assertFalse(target.sharedPhotoReachesAssistant(ExternalImageAutomationIntents.GEMINI_PACKAGE))
        assertFalse(target.sharedPhotoReachesAssistant(null))
    }

    @Test
    fun otherPhoneDefaultIsVoiceOnlyForImages() {
        val target = ImageAutomationTarget.forDefaultAssistant("com.example.assistant")

        assertEquals(ImageAutomationTarget.NONE, target)
        assertFalse(target.imageAutomationSupported)
        assertTrue(target.packageNames.isEmpty())
    }
}
