package com.fersaiyan.cyanbridge.shared.uitest.localmodels

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelCatalogUiItem
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelDownloadUiState
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsAction
import com.fersaiyan.cyanbridge.shared.localmodels.LocalModelsConfigureUiState
import com.fersaiyan.cyanbridge.shared.ui.localmodels.LocalModelsConfigureScreen
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../ui/localmodels/LocalModelsConfigureScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class LocalModelsConfigureScreenUiTest {
    @Test
    fun rendersRuntimeAndDispatchesImportAction() = runComposeUiTest {
        var action: LocalModelsAction? = null
        setContent {
            IosUiTestTheme {
                LocalModelsConfigureScreen(
                    state = LocalModelsConfigureUiState(
                        engineStatus = "Runtimes available: llama.cpp + LiteRT",
                        emptyStateMessage = "No local model installed yet.",
                    ),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithTag("local_models_configure").assertIsDisplayed()
        // Stale on Android: 4bbda4f0 renamed the button "Import model file" -> "Import model".
        onNodeWithText("Import model").performClick()

        runOnIdle {
            assertEquals(LocalModelsAction.ImportModel, action)
        }
    }

    @Test
    fun activeDownloadIsVisibleAndCanBeCancelled() = runComposeUiTest {
        var action: LocalModelsAction? = null
        setContent {
            IosUiTestTheme {
                LocalModelsConfigureScreen(
                    state = LocalModelsConfigureUiState(
                        download = LocalModelDownloadUiState(
                            isInFlight = true,
                            message = "Downloading qwen: 42%",
                            progressPercent = 42,
                        ),
                    ),
                    onAction = { action = it },
                )
            }
        }

        // Stale on Android: 4bbda4f0 dropped the "local_model_download_progress" tag; the bar now lives
        // in the bottom-bar download card. Match it by its progress semantics instead.
        onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.42f, 0f..1f))).assertIsDisplayed()
        onNodeWithText("Downloading qwen: 42%").assertIsDisplayed()
        onNodeWithText("Cancel download").performClick()

        runOnIdle {
            assertEquals(LocalModelsAction.CancelDownload, action)
        }
    }

    @Test
    fun activeDownloadRemainsVisibleWhenScrolledToBottomAndCanBeCancelled() = runComposeUiTest {
        var action: LocalModelsAction? = null
        val catalogEntries = List(10) { index ->
            LocalModelCatalogUiItem(
                id = "model_$index",
                title = "Catalog Model $index",
                details = "Test description $index · 1.5 GB",
                status = "Available",
                downloadLabel = "Download",
                canDownload = true,
            )
        }
        setContent {
            IosUiTestTheme {
                LocalModelsConfigureScreen(
                    state = LocalModelsConfigureUiState(
                        // Stale on Android: the curated catalog is a collapsed card unless
                        // catalogExpanded is set, so "Catalog Model 9" never exists without it.
                        catalogExpanded = true,
                        catalog = catalogEntries,
                        download = LocalModelDownloadUiState(
                            isInFlight = true,
                            message = "Downloading qwen: 75%",
                            progressPercent = 75,
                        ),
                    ),
                    onAction = { action = it },
                )
            }
        }

        // Scroll the list down to the bottom
        onNodeWithTag("local_models_configure")
            .performScrollToNode(hasText("Catalog Model 9"))

        // Assert progress bar and cancel button are still persistently visible on screen
        onNode(hasProgressBarRangeInfo(ProgressBarRangeInfo(0.75f, 0f..1f))).assertIsDisplayed()
        onNodeWithText("Downloading qwen: 75%").assertIsDisplayed()
        onNodeWithText("Cancel download").assertIsDisplayed().performClick()

        runOnIdle {
            assertEquals(LocalModelsAction.CancelDownload, action)
        }
    }

    @Test
    fun composeBackConfirmsEditedSettingsBeforeLeaving() = runComposeUiTest {
        var action: LocalModelsAction? = null
        setContent {
            IosUiTestTheme {
                LocalModelsConfigureScreen(
                    state = LocalModelsConfigureUiState(hasUnsavedChanges = true),
                    onAction = { action = it },
                )
            }
        }

        onNodeWithContentDescription("Back").performClick()
        onNodeWithText("Unsaved changes").assertIsDisplayed()
        onNodeWithText("Discard").performClick()

        runOnIdle {
            assertEquals(LocalModelsAction.DiscardChangesAndBack, action)
        }
    }
}
