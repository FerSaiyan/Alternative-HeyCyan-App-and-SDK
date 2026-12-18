package com.fersaiyan.cyanbridge.ai.questions

import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExternalAssistantLaunchTargetTest {
    @Test
    fun prefersTargetedAssistForDefaultAssistant() {
        val target = resolvePhoneAssistantLaunchTarget("com.google.android.googlequicksearchbox") { action, pkg ->
            action == Intent.ACTION_ASSIST && pkg == "com.google.android.googlequicksearchbox"
        }

        assertEquals(Intent.ACTION_ASSIST, target.action)
        assertEquals("com.google.android.googlequicksearchbox", target.packageName)
    }

    @Test
    fun fallsBackToTargetedVoiceCommandWhenAssistIsUnsupported() {
        val target = resolvePhoneAssistantLaunchTarget("com.example.assistant") { action, pkg ->
            action == Intent.ACTION_VOICE_COMMAND && pkg == "com.example.assistant"
        }

        assertEquals(Intent.ACTION_VOICE_COMMAND, target.action)
        assertEquals("com.example.assistant", target.packageName)
    }

    @Test
    fun fallsBackToUntargetedVoiceCommandWhenDefaultIsMissingOrUnresolvable() {
        val missingDefault = resolvePhoneAssistantLaunchTarget(null) { _, _ -> true }
        val unresolvableDefault = resolvePhoneAssistantLaunchTarget("com.example.assistant") { _, _ -> false }

        assertEquals(Intent.ACTION_VOICE_COMMAND, missingDefault.action)
        assertNull(missingDefault.packageName)
        assertEquals(Intent.ACTION_VOICE_COMMAND, unresolvableDefault.action)
        assertNull(unresolvableDefault.packageName)
    }

    @Test
    fun ignoresAndroidSystemResolverPackageAndBuildsOrderedFallbacks() {
        val resolverPkg = resolvePhoneAssistantLaunchTarget("android") { _, _ -> true }
        assertEquals(Intent.ACTION_VOICE_COMMAND, resolverPkg.action)
        assertNull(resolverPkg.packageName)

        val candidates = phoneAssistantLaunchTargets("com.google.android.googlequicksearchbox") { _, _ -> true }
        assertEquals(
            listOf(
                PhoneAssistantLaunchTarget(Intent.ACTION_ASSIST, "com.google.android.googlequicksearchbox"),
                PhoneAssistantLaunchTarget(Intent.ACTION_VOICE_COMMAND, "com.google.android.googlequicksearchbox"),
                PhoneAssistantLaunchTarget(Intent.ACTION_VOICE_COMMAND, null),
            ),
            candidates,
        )
    }
}
