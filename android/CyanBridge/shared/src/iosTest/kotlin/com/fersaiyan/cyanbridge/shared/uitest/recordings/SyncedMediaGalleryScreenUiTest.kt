package com.fersaiyan.cyanbridge.shared.uitest.recordings

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.ui.recordings.SyncedMediaGalleryScreen
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../ui/recordings/SyncedMediaGalleryScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class SyncedMediaGalleryScreenUiTest {
    @Test
    fun showsEmptyStateAndRefreshesThroughCallback() = runComposeUiTest {
        var refreshCount = 0

        setContent {
            IosUiTestTheme {
                SyncedMediaGalleryScreen(
                    mediaItems = emptyList(),
                    isLoading = false,
                    folderHint = "Saved in DCIM/CyanBridge",
                    loadThumbnail = { null },
                    onNavigateBack = {},
                    onRefresh = { refreshCount += 1 },
                    onOpenMedia = {},
                    onShareItems = {},
                    onDeleteItems = {},
                )
            }
        }

        onNodeWithText("No synced photos or videos yet.")
            .assertTextContains("No synced photos or videos yet.")
        onNodeWithContentDescription("Refresh synced media").performClick()

        runOnIdle {
            assertEquals(1, refreshCount)
        }
    }
}
