package com.fersaiyan.cyanbridge.shared.uitest.plugins

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.platform.NativePluginSettingsPlatform
import com.fersaiyan.cyanbridge.shared.platform.SharedPluginsHooks
import com.fersaiyan.cyanbridge.shared.platform.SharedPluginsPlatform
import com.fersaiyan.cyanbridge.shared.platform.createPlatformPreferences
import com.fersaiyan.cyanbridge.shared.plugins.CommunityPluginCardData
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginIds
import com.fersaiyan.cyanbridge.shared.plugins.PreferencesRemindMeStorage
import com.fersaiyan.cyanbridge.shared.plugins.RemindMeAlarms
import com.fersaiyan.cyanbridge.shared.plugins.RemindMeClock
import com.fersaiyan.cyanbridge.shared.plugins.RemindMeList
import com.fersaiyan.cyanbridge.shared.plugins.RemindMeReminder
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidModelOption
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidReadinessResult
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettingsMessage
import com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidSettingsPlatform
import com.fersaiyan.cyanbridge.shared.ui.CyanBridgeApp
import com.fersaiyan.cyanbridge.shared.ui.plugins.settings.PluginVoicesUi
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The iOS app shows the Plugins tab (Android parity): its native plugins, their switches and settings screens. */
@OptIn(ExperimentalTestApi::class)
class PluginsTabUiTest {
    private class FakePlugins : SharedPluginsPlatform, NativePluginSettingsPlatform {
        val toggles = mutableListOf<Pair<String, Boolean>>()
        override val availablePluginIds = setOf(
            NativePluginIds.WALKING_AID,
            NativePluginIds.MEETING_SPARK_NOTES,
            NativePluginIds.LIVE_CAPTION_RELAY,
            NativePluginIds.HANDS_FREE_TRANSLATOR,
            NativePluginIds.ERRAND_BRAIN,
        )
        override val enabledPluginIds: StateFlow<Set<String>> = MutableStateFlow(emptySet())
        override val selectedGlasses: DeviceClass = DeviceClass.HEY_CYAN
        override val nativePluginSettings: NativePluginSettingsPlatform get() = this

        override fun setPluginEnabled(id: String, enabled: Boolean) {
            toggles += id to enabled
        }

        override suspend fun fetchCommunityPlugins(): List<CommunityPluginCardData> = emptyList()
        override fun openLink(url: String) = Unit
        override suspend fun publishPlugin(title: String, author: String, description: String, category: String, link: String) = false

        override fun stopPlugin(pluginId: String) = Unit
        override fun clearHistory(pluginId: String) = Unit
        override fun setKeepRunning(pluginId: String, keep: Boolean) = Unit
        override fun shortcutChanged() = Unit
        override suspend fun voices(pluginId: String) = PluginVoicesUi(enrolled = false, labels = false)
        override fun summarizeLatestMeeting() = Unit
        override val remindMe = RemindMeList(
            PreferencesRemindMeStorage(
                createPlatformPreferences("plugins_tab_test_store").also { it.clear() },
                createPlatformPreferences("plugins_tab_test_settings").also { it.clear() },
            ),
            object : RemindMeClock {
                override val nowMs = 0L
                override fun dayOfWeek(ms: Long) = 1
                override fun atLocal(ms: Long, plusDays: Int, hour: Int, minute: Int) = 0L
            },
            object : RemindMeAlarms {
                override fun schedule(reminder: RemindMeReminder) = Unit
                override fun cancel(reminder: RemindMeReminder) = Unit
            },
        ) { "id" }
        override fun formatTime(ms: Long) = "10:00"
        override fun walkingAidSettings(): WalkingAidSettingsPlatform = object : WalkingAidSettingsPlatform {
            override val hasCamera = true
            override val cameraUnavailableReason: String? = null
            override fun videoMode(store: com.fersaiyan.cyanbridge.shared.platform.PlatformPreferences) = com.fersaiyan.cyanbridge.shared.plugins.walkingaid.WalkingAidVideoMode.PERIODIC_PHOTOS
            override fun isServiceRunning() = false
            override fun checkReadiness() = WalkingAidReadinessResult(true, true, true, true, false, emptyList())
            override suspend fun installModel(entryId: String, onProgress: (percent: Int) -> Unit) = Unit
            override suspend fun runLatencyBenchmark(depthEnabled: Boolean, depthSource: String, focusDescription: String) = ""
            override suspend fun runAcquisitionBenchmark() = ""
            override suspend fun translateFocusToEnglish(original: String, source: String) = original
            override suspend fun fetchCloudModels(): List<WalkingAidModelOption> = emptyList()
            override fun clearImageHistory() = Unit
            override fun showMessage(message: WalkingAidSettingsMessage, detail: String?) = Unit
        }
        override fun startWalkingAid() = Unit
        override fun stopWalkingAid() = Unit
    }

    @AfterTest
    fun tearDown() {
        SharedPluginsHooks.platform = null
    }

    @Test
    fun pluginsTabIsReachableAndOpensNativePluginSettings() = runComposeUiTest {
        val plugins = FakePlugins()
        SharedPluginsHooks.platform = plugins
        setContent {
            IosUiTestTheme { CyanBridgeApp(useSharedDestinations = true, accessibleMode = false) }
        }
        onNodeWithText("Plugins").performClick()
        waitForIdle()
        val list = onNodeWithTag("community_plugins_list")
        list.performScrollToNode(hasTestTag("native_plugin_card_${NativePluginIds.LIVE_CAPTION_RELAY}"))
        onNodeWithTag("native_plugin_card_${NativePluginIds.LIVE_CAPTION_RELAY}").assertExists()
        list.performScrollToNode(hasTestTag("native_plugin_card_${NativePluginIds.ERRAND_BRAIN}"))
        onNodeWithText("Remind Me").assertExists()
        // Tasker-based plugins are not offered on iOS.
        onNodeWithTag("native_plugin_card_${NativePluginIds.LOCAL_AGENT}").assertDoesNotExist()

        list.performScrollToNode(hasTestTag("native_plugin_card_${NativePluginIds.LIVE_CAPTION_RELAY}"))
        onNodeWithContentDescription("Live Caption Relay settings").performClick()
        waitForIdle()
        onNodeWithText("Live Caption Relay Settings").assertExists()
        onNodeWithText("Live Caption Relay enabled").assertExists()
        onNodeWithContentDescription("Back").performClick()
        waitForIdle()
        onNodeWithTag("community_plugins_list").assertExists()
        assertEquals(emptyList(), plugins.toggles)
    }
}
