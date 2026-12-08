package com.fersaiyan.cyanbridge.shared.uitest.plugins

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.plugins.PublishPluginUiState
import com.fersaiyan.cyanbridge.shared.ui.plugins.PublishPluginScreen
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../ui/plugins/PublishPluginScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class PublishPluginScreenUiTest {
    @Test
    fun updatesFormFieldsAndSubmitsThroughCallback() = runComposeUiTest {
        var state by mutableStateOf(PublishPluginUiState())
        var submitCount = 0

        setContent {
            IosUiTestTheme {
                PublishPluginScreen(
                    state = state,
                    categories = listOf("Productivity", "Other"),
                    onTitleChanged = { state = state.copy(title = it) },
                    onAuthorChanged = { state = state.copy(author = it) },
                    onDescriptionChanged = { state = state.copy(description = it) },
                    onCategorySelected = { state = state.copy(category = it) },
                    onTaskerNetLinkChanged = { state = state.copy(taskerNetLink = it) },
                    onSubmit = { submitCount += 1 },
                    onNavigateBack = {},
                )
            }
        }

        onNodeWithTag("publish_plugin_category_Productivity").performClick()
        onNodeWithTag("publish_plugin_title").performTextInput("Meeting helper")
        onNodeWithTag("publish_plugin_author").performTextInput("cyanlabs")
        onNodeWithTag("publish_plugin_submit").performClick()

        runOnIdle {
            assertEquals("Meeting helper", state.title)
            assertEquals("cyanlabs", state.author)
            assertEquals("Productivity", state.category)
            assertEquals(1, submitCount)
        }
    }
}
