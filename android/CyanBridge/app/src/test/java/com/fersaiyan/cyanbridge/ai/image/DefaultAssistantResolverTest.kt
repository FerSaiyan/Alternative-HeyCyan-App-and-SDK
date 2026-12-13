package com.fersaiyan.cyanbridge.ai.image

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34], application = Application::class)
class DefaultAssistantResolverTest {
    private lateinit var context: Application

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Settings.Secure.putString(context.contentResolver, "voice_interaction_service", null)
        Settings.Secure.putString(context.contentResolver, "assistant", null)
    }

    @Test
    fun readsPackageFromVoiceInteractionServiceFirst() {
        Settings.Secure.putString(
            context.contentResolver,
            "voice_interaction_service",
            "com.google.android.googlequicksearchbox/com.google.android.voiceinteraction.GsaVoiceInteractionService",
        )
        Settings.Secure.putString(
            context.contentResolver,
            "assistant",
            "com.openai.chatgpt/.AssistantService",
        )

        assertEquals(
            "com.google.android.googlequicksearchbox",
            DefaultAssistantResolver.packageName(context),
        )
    }

    @Test
    fun fallsBackToAssistantSecureSettingWhenVoiceInteractionServiceIsBlank() {
        Settings.Secure.putString(
            context.contentResolver,
            "assistant",
            "com.google.android.apps.bard/.assistant.BardAssistant",
        )

        assertEquals(
            "com.google.android.apps.bard",
            DefaultAssistantResolver.packageName(context),
        )
    }

    @Test
    @Suppress("DEPRECATION")
    fun fallsBackToAssistBeforeVoiceCommandWhenSecureSettingsMissing() {
        val shadowPm = shadowOf(context.packageManager)
        shadowPm.addResolveInfoForIntent(
            Intent(Intent.ACTION_ASSIST),
            resolveInfo("com.example.assist", "AssistActivity"),
        )
        shadowPm.addResolveInfoForIntent(
            Intent(Intent.ACTION_VOICE_COMMAND),
            resolveInfo("com.example.voice", "VoiceActivity"),
        )

        assertEquals("com.example.assist", DefaultAssistantResolver.packageName(context))
    }

    @Test
    @Suppress("DEPRECATION")
    fun ignoresAndroidSystemResolverPackage() {
        val shadowPm = shadowOf(context.packageManager)
        shadowPm.addResolveInfoForIntent(
            Intent(Intent.ACTION_ASSIST),
            resolveInfo("android", "com.android.internal.app.ResolverActivity"),
        )
        shadowPm.addResolveInfoForIntent(
            Intent(Intent.ACTION_VOICE_COMMAND),
            resolveInfo("android", "com.android.internal.app.ResolverActivity"),
        )

        assertNull(DefaultAssistantResolver.packageName(context))
    }

    private fun resolveInfo(packageName: String, className: String) = ResolveInfo().apply {
        activityInfo = ActivityInfo().apply {
            this.packageName = packageName
            name = className
        }
    }
}
