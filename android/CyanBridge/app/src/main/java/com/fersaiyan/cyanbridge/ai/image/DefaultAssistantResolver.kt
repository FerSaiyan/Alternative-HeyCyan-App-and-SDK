package com.fersaiyan.cyanbridge.ai.image

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings

/** Resolves Android's selected assistant independently of CyanBridge's selected image target. */
object DefaultAssistantResolver {
    private const val ANDROID_SYSTEM_PACKAGE = "android"

    fun packageName(context: Context): String? {
        secureSettingPackage(context, "voice_interaction_service")?.let { return it }
        secureSettingPackage(context, "assistant")?.let { return it }
        resolvedActivityPackage(context, Intent.ACTION_ASSIST)?.let { return it }
        return resolvedActivityPackage(context, Intent.ACTION_VOICE_COMMAND)
    }

    private fun secureSettingPackage(context: Context, settingKey: String): String? =
        runCatching {
            ComponentName.unflattenFromString(
                Settings.Secure.getString(context.contentResolver, settingKey),
            )?.packageName?.takeUnless { it.isBlank() || it == ANDROID_SYSTEM_PACKAGE }
        }.getOrNull()

    private fun resolvedActivityPackage(context: Context, action: String): String? =
        runCatching {
            Intent(action)
                .resolveActivity(context.packageManager)
                ?.packageName
                ?.takeUnless { it.isBlank() || it == ANDROID_SYSTEM_PACKAGE }
        }.getOrNull()
}
