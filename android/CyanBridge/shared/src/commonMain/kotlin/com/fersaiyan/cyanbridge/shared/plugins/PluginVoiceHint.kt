package com.fersaiyan.cyanbridge.shared.plugins

import com.fersaiyan.cyanbridge.shared.generated.resources.*
import com.fersaiyan.cyanbridge.shared.glasses.guide.GlassesWakePhrase
import org.jetbrains.compose.resources.getString

/** What to say to a plugin that was just switched on (switching it on starts nothing); null for one without voice. */
suspend fun pluginVoiceHint(pluginId: String): String? {
    val phrase = getString(
        when (PluginVoiceRoutes.ofPlugin(pluginId) ?: return null) {
            PluginVoiceRoute.WALK -> Res.string.plugin_say_walk
            PluginVoiceRoute.CAPTIONS -> Res.string.plugin_say_captions
            PluginVoiceRoute.TRANSLATE -> Res.string.plugin_say_translate
            PluginVoiceRoute.NOTES -> Res.string.plugin_say_notes
            PluginVoiceRoute.REMIND -> Res.string.plugin_say_remind
        },
    )
    return getString(Res.string.plugin_say_hint, listOfNotNull(GlassesWakePhrase.selected()?.let { "$it." }, phrase).joinToString(" "))
}
