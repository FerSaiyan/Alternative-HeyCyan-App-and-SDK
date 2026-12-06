package com.fersaiyan.cyanbridge.shared.uitest.chat

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.chat.ChatAppearanceMenuAction
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatAppearanceMenuDialog
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../ui/chat/ChatAppearanceMenuDialogTest.kt. */
@OptIn(ExperimentalTestApi::class)
class ChatAppearanceMenuDialogUiTest {
    @Test
    fun exposesComposeActionsAndRoutesTheSelectedOption() = runComposeUiTest {
        var selected: ChatAppearanceMenuAction? = null

        setContent {
            IosUiTestTheme {
                ChatAppearanceMenuDialog(
                    modelOptionLabel = "Change relay AI model",
                    onDismissRequest = {},
                    onAction = { selected = it },
                )
            }
        }

        onNodeWithText("Change relay AI model").assertExists()
        onNodeWithTag("chat_appearance_action_CHANGE_ASSISTANT_BUBBLE_COLOR")
            .performClick()

        runOnIdle {
            assertEquals(ChatAppearanceMenuAction.CHANGE_ASSISTANT_BUBBLE_COLOR, selected)
        }
    }
}
