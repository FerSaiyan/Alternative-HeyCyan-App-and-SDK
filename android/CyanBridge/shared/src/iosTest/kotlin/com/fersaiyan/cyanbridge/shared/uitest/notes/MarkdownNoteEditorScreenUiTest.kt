package com.fersaiyan.cyanbridge.shared.uitest.notes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.ui.notes.MarkdownNoteEditorScreen
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../ui/notes/MarkdownNoteEditorScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class MarkdownNoteEditorScreenUiTest {
    @Test
    fun markdownToolbarEditsSelectionAndSaveTargetIs48Dp() = runComposeUiTest {
        var body by mutableStateOf(TextFieldValue("hello", TextRange(0, 5)))
        setContent {
            IosUiTestTheme {
                MarkdownNoteEditorScreen(
                    screenTitle = "New note",
                    title = "Greeting",
                    tags = "personal",
                    body = body,
                    sourceLabel = "Created in CyanBridge",
                    isSaving = false,
                    onTitleChange = {},
                    onTagsChange = {},
                    onBodyChange = { body = it },
                    onSave = {},
                    onCopy = {},
                    onShare = {},
                    onBack = {},
                )
            }
        }

        onNodeWithText("Bold").assertHeightIsAtLeast(48.dp).performClick()
        runOnIdle { assertEquals("**hello**", body.text) }
        onNodeWithText("Save").assertHeightIsAtLeast(48.dp)
    }
}
