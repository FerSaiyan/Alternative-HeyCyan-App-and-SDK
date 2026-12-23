package com.fersaiyan.cyanbridge.shared.plugins

import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.compose_plugin_name_handsfree_translator
import com.fersaiyan.cyanbridge.shared.generated.resources.compose_plugin_name_live_caption_relay
import com.fersaiyan.cyanbridge.shared.generated.resources.compose_plugin_name_meeting_spark_notes
import com.fersaiyan.cyanbridge.shared.generated.resources.ios_more_diary_name
import com.fersaiyan.cyanbridge.shared.generated.resources.plugin_remind_me_name
import com.fersaiyan.cyanbridge.shared.generated.resources.walking_aid_title
import org.jetbrains.compose.resources.StringResource

/**
 * The native plugins of the shared Plugins tab (the iOS host), in Android CommunityPluginsDestination's card order,
 * with their names. The tab and the setup's "Optional features" step both list them from here, so they name the same
 * plugins.
 */
object SharedNativePlugins {
    val order: List<String> = listOf(
        NativePluginIds.WALKING_AID,
        NativePluginIds.MEETING_SPARK_NOTES,
        NativePluginIds.LIVE_CAPTION_RELAY,
        NativePluginIds.HANDS_FREE_TRANSLATOR,
        NativePluginIds.ERRAND_BRAIN,
        NativePluginIds.VISUAL_DIARY,
    )

    /** The plugins shown for a platform that runs [available], in [order]. */
    fun shown(available: Set<String>): List<String> = order.filter { it in available }

    /** The plugin's name as its card shows it. */
    fun name(id: String): StringResource = when (id) {
        NativePluginIds.WALKING_AID -> Res.string.walking_aid_title
        NativePluginIds.MEETING_SPARK_NOTES -> Res.string.compose_plugin_name_meeting_spark_notes
        NativePluginIds.LIVE_CAPTION_RELAY -> Res.string.compose_plugin_name_live_caption_relay
        NativePluginIds.HANDS_FREE_TRANSLATOR -> Res.string.compose_plugin_name_handsfree_translator
        NativePluginIds.ERRAND_BRAIN -> Res.string.plugin_remind_me_name
        NativePluginIds.VISUAL_DIARY -> Res.string.ios_more_diary_name
        else -> error("Not a shared Plugins tab plugin: $id")
    }
}
