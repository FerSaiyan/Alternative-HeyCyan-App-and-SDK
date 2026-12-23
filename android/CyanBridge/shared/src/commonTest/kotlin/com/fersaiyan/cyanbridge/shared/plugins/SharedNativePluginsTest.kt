package com.fersaiyan.cyanbridge.shared.plugins

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SharedNativePluginsTest {
    @Test
    fun thePluginsTabAndTheSetupStepListThePlatformsPluginsInAndroidsOrder() {
        assertEquals(
            listOf(
                NativePluginIds.WALKING_AID,
                NativePluginIds.MEETING_SPARK_NOTES,
                NativePluginIds.LIVE_CAPTION_RELAY,
                NativePluginIds.HANDS_FREE_TRANSLATOR,
                NativePluginIds.ERRAND_BRAIN,
                NativePluginIds.VISUAL_DIARY,
            ),
            SharedNativePlugins.order,
        )
        // Only what the platform runs, in the tab's order (Tasker-based and Android-only plugins are never listed).
        val available = setOf(NativePluginIds.ERRAND_BRAIN, NativePluginIds.WALKING_AID, NativePluginIds.LOCAL_AGENT)
        assertEquals(listOf(NativePluginIds.WALKING_AID, NativePluginIds.ERRAND_BRAIN), SharedNativePlugins.shown(available))
    }

    @Test
    fun everyListedPluginHasItsCardName() {
        SharedNativePlugins.order.forEach { SharedNativePlugins.name(it) }
        assertFailsWith<IllegalStateException> { SharedNativePlugins.name(NativePluginIds.LOCAL_AGENT) }
    }
}
