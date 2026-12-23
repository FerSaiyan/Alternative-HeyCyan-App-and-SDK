package com.fersaiyan.cyanbridge.ai.image

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings

/** Resolves Android's selected assistant independently of CyanBridge's selected image target. */
object DefaultAssistantResolver {
    fun packageName(context: Context): String? {
        // Empty on phones without a voice-interaction assistant; "assistant" may still name one.
        for (setting in listOf("voice_interaction_service", "assistant")) {
            Settings.Secure.getString(context.contentResolver, setting)
                ?.let(ComponentName::unflattenFromString)?.packageName?.let { return it }
        }

        return Intent(Intent.ACTION_VOICE_COMMAND)
            .resolveActivity(context.packageManager)
            ?.packageName
            // Android's own app chooser is not an assistant.
            ?.takeUnless { it == "android" }
    }

    /** The assistant app's name, for messages. */
    fun label(context: Context): String = runCatching {
        val info = context.packageManager.getApplicationInfo(requireNotNull(packageName(context)), 0)
        context.packageManager.getApplicationLabel(info).toString()
    }.getOrDefault("Assistant")
}
