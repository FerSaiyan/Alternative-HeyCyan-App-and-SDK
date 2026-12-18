package com.fersaiyan.cyanbridge.ai.image

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = Application::class)
class ExternalAssistantAutomationInspectorTest {
    private lateinit var context: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Settings.Secure.putString(context.contentResolver, "voice_interaction_service", null)
        Settings.Secure.putString(context.contentResolver, "assistant", null)
    }

    @Test
    fun prefersDedicatedGeminiAppForImageSharesWhenBothGeminiPackagesHandleImages() {
        Settings.Secure.putString(
            context.contentResolver,
            "voice_interaction_service",
            "${ExternalImageAutomationIntents.GEMINI_PACKAGE}/.GsaVoiceInteractionService",
        )
        installAppWithImageShare(ExternalImageAutomationIntents.GEMINI_PACKAGE)
        installAppWithImageShare(ExternalImageAutomationIntents.GEMINI_ALTERNATE_PACKAGE)

        val capability = ExternalAssistantAutomationInspector.inspect(context)

        assertEquals(ImageAutomationTarget.GEMINI, capability.target)
        assertEquals(ExternalImageAutomationIntents.GEMINI_ALTERNATE_PACKAGE, capability.targetPackage)
        assertTrue(capability.imageShareAvailable)
    }

    @Test
    fun fallsBackToGoogleAppWhenDedicatedGeminiAppIsNotInstalled() {
        Settings.Secure.putString(
            context.contentResolver,
            "voice_interaction_service",
            "${ExternalImageAutomationIntents.GEMINI_PACKAGE}/.GsaVoiceInteractionService",
        )
        installAppWithImageShare(ExternalImageAutomationIntents.GEMINI_PACKAGE)

        val capability = ExternalAssistantAutomationInspector.inspect(context)

        assertEquals(ImageAutomationTarget.GEMINI, capability.target)
        assertEquals(ExternalImageAutomationIntents.GEMINI_PACKAGE, capability.targetPackage)
        assertTrue(capability.imageShareAvailable)
    }

    @Test
    fun fallsBackToGoogleAppWhenDedicatedGeminiAppCannotReceiveImages() {
        Settings.Secure.putString(
            context.contentResolver,
            "voice_interaction_service",
            "${ExternalImageAutomationIntents.GEMINI_PACKAGE}/.GsaVoiceInteractionService",
        )
        installAppWithImageShare(ExternalImageAutomationIntents.GEMINI_PACKAGE)
        // Dedicated Gemini app installed without an image/jpeg share target should fall back cleanly.
        shadowOf(context.packageManager).installPackage(
            PackageInfo().apply { packageName = ExternalImageAutomationIntents.GEMINI_ALTERNATE_PACKAGE },
        )

        val capability = ExternalAssistantAutomationInspector.inspect(context)

        assertEquals(ImageAutomationTarget.GEMINI, capability.target)
        assertEquals(ExternalImageAutomationIntents.GEMINI_PACKAGE, capability.targetPackage)
        assertTrue(capability.imageShareAvailable)
    }

    @Test
    fun selectsChatGptPackageWhenConfiguredAsDefaultAssistant() {
        Settings.Secure.putString(
            context.contentResolver,
            "voice_interaction_service",
            "${ExternalImageAutomationIntents.CHATGPT_PACKAGE}/.ChatGptAssistant",
        )
        installAppWithImageShare(ExternalImageAutomationIntents.CHATGPT_PACKAGE)

        val capability = ExternalAssistantAutomationInspector.inspect(context)

        assertEquals(ImageAutomationTarget.CHATGPT, capability.target)
        assertEquals(ExternalImageAutomationIntents.CHATGPT_PACKAGE, capability.targetPackage)
        assertTrue(capability.imageShareAvailable)
    }

    private fun installAppWithImageShare(packageName: String) {
        val shadowPm = shadowOf(context.packageManager)
        shadowPm.installPackage(PackageInfo().apply { this.packageName = packageName })
        val component = ComponentName(packageName, "$packageName.ShareActivity")
        shadowPm.addActivityIfNotPresent(component)
        shadowPm.addIntentFilterForActivity(
            component,
            IntentFilter(Intent.ACTION_SEND).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                addDataType("image/jpeg")
            },
        )
    }
}
