package com.fersaiyan.cyanbridge.shared.uitest.plugins

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.plugins.CommunityPluginCardData
import com.fersaiyan.cyanbridge.shared.plugins.NativePluginCardData
import com.fersaiyan.cyanbridge.shared.plugins.PluginTimeWindow
import com.fersaiyan.cyanbridge.shared.ui.plugins.CommunityPluginsScreen
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../ui/plugins/CommunityPluginsScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class CommunityPluginsScreenUiTest {
    @Test
    fun rendersServerTaskerPluginAndRoutesItsInstallAction() = runComposeUiTest {
        var selectedWindow by mutableStateOf(PluginTimeWindow.ALL_TIME)
        var taskerActions = 0
        var publishActions = 0
        val plugin = CommunityPluginCardData(
            title = "Meeting Spark Notes",
            author = "cyanlabs",
            description = "Builds concise action summaries.",
            badge = "Productivity",
            downloadsAll = 100,
            downloadsMonthly = 20,
            downloadsWeekly = 5,
            votesAll = 50,
            votesMonthly = 10,
            votesWeekly = 2,
            trendAll = 70,
            trendMonthly = 80,
            trendWeekly = 90,
            taskerNetLink = "https://taskernet.com/example",
        )

        setContent {
            IosUiTestTheme {
                CommunityPluginsScreen(
                    plugins = listOf(plugin),
                    selectedWindow = selectedWindow,
                    isRefreshing = false,
                    onWindowSelected = { selectedWindow = it },
                    onRefresh = {},
                    onOpenCommunityPlugin = { taskerActions += 1 },
                    onPublishPlugin = { publishActions += 1 },
                    onDestinationSelected = {},
                )
            }
        }

        onNodeWithText("Community Plugins").assertExists()
        onAllNodesWithText("Image Questions Automation").assertCountEquals(0)
        onNodeWithContentDescription("Publish plugin").performClick()
        onNodeWithText("Weekly").performClick()
        onAllNodesWithText("Open in Tasker")[0].performClick()
        onNodeWithTag("community_plugins_list")
            .performScrollToNode(hasText("1. Meeting Spark Notes"))
        onAllNodesWithText("1. Meeting Spark Notes")[0].assertExists()

        runOnIdle {
            assertEquals(PluginTimeWindow.WEEKLY, selectedWindow)
            assertEquals(1, taskerActions)
            assertEquals(1, publishActions)
        }
    }

    @Test
    fun nativePluginCardsRenderWithSettingsButton() = runComposeUiTest {
        var settingsOpened = false
        var toggledValue: Boolean? = null
        val nativePlugin = NativePluginCardData(
            id = "walking_aid",
            title = "Walking Aid",
            description = "Scene description for navigation.",
            badge = "Accessibility",
            enabled = false,
            hasSettings = true,
        )
        setContent {
            IosUiTestTheme {
                CommunityPluginsScreen(
                    plugins = emptyList(),
                    selectedWindow = PluginTimeWindow.ALL_TIME,
                    isRefreshing = false,
                    nativePlugins = listOf(nativePlugin),
                    onOpenNativePluginSettings = { settingsOpened = true },
                    onToggleNativePlugin = { _, enabled -> toggledValue = enabled },
                    onWindowSelected = {},
                    onRefresh = {},
                    onPublishPlugin = {},
                    onDestinationSelected = {},
                )
            }
        }
        onNodeWithTag("native_plugin_card_walking_aid").assertExists()
        onNodeWithText("Walking Aid").assertExists()
        onNodeWithContentDescription("Walking Aid settings").performClick()
        runOnIdle {
            assertEquals(true, settingsOpened)
        }
    }

    @Test
    fun downloadUrlOnlyPluginHasAnAction() = runComposeUiTest {
        var opened = false
        val plugin = CommunityPluginCardData(
            title = "Downloaded Workflow",
            author = "cyanlabs",
            description = "A plugin distributed as a direct download.",
            badge = "Other",
            downloadsAll = 1,
            downloadsMonthly = 1,
            downloadsWeekly = 1,
            votesAll = 1,
            votesMonthly = 1,
            votesWeekly = 1,
            trendAll = 1,
            trendMonthly = 1,
            trendWeekly = 1,
            downloadUrl = "https://example.com/plugin.apk",
        )

        setContent {
            IosUiTestTheme {
                CommunityPluginsScreen(
                    plugins = listOf(plugin),
                    selectedWindow = PluginTimeWindow.ALL_TIME,
                    isRefreshing = false,
                    onWindowSelected = {},
                    onRefresh = {},
                    onOpenCommunityPlugin = { opened = true },
                    onPublishPlugin = {},
                    onDestinationSelected = {},
                )
            }
        }

        onAllNodesWithText("Download plugin")[0].performClick()
        runOnIdle {
            assertEquals(true, opened)
        }
    }
}
