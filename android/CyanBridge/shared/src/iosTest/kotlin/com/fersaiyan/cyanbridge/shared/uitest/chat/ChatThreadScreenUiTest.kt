package com.fersaiyan.cyanbridge.shared.uitest.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.chat.ChatAttachmentsUiState
import com.fersaiyan.cyanbridge.shared.chat.ChatComposerUiState
import com.fersaiyan.cyanbridge.shared.chat.ChatMessage
import com.fersaiyan.cyanbridge.shared.chat.ChatRole
import com.fersaiyan.cyanbridge.shared.chat.ChatThread
import com.fersaiyan.cyanbridge.shared.chat.ChatThreadEvent
import com.fersaiyan.cyanbridge.shared.chat.ChatThreadStateReducer
import com.fersaiyan.cyanbridge.shared.chat.ChatThreadUiState
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatThreadScreen
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../ui/chat/ChatThreadScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class ChatThreadScreenUiTest {
    @Test
    fun rendersMessagesAndRoutesComposerActionsThroughCallbacks() = runComposeUiTest {
        val thread = ChatThread("chat-1", "Trip plans", 1L, 2L)
        val messages = listOf(
            ChatMessage("message-1", "chat-1", ChatRole.USER, "Plan a weekend trip", 1L),
            ChatMessage("message-2", "chat-1", ChatRole.ASSISTANT, "Start with a destination.", 2L),
        )
        var state by mutableStateOf(ChatThreadUiState(thread = thread, messages = messages))
        var primaryActionCount = 0
        var attachActionCount = 0

        setContent {
            IosUiTestTheme {
                ChatThreadScreen(
                    state = state,
                    messages = messages,
                    composer = ChatComposerUiState(isMediaEnabled = true),
                    attachments = ChatAttachmentsUiState(),
                    modelBadge = "Relay model: auto",
                    dailySummaryProgress = null,
                    dailyReviewQueueStatus = null,
                    userBubbleColor = null,
                    assistantBubbleColor = null,
                    wallpaper = null,
                    isThinking = false,
                    onOpenChatList = {},
                    onChatAppearance = {},
                    onComposerTextChanged = { value ->
                        state = ChatThreadStateReducer.reduce(
                            state,
                            ChatThreadEvent.ComposerTextChanged(value),
                        )
                    },
                    onPrimaryAction = { primaryActionCount += 1 },
                    onAttachImage = { attachActionCount += 1 },
                    onRecordAudio = {},
                    onClearAttachments = {},
                    onDestinationSelected = {},
                )
            }
        }

        onNodeWithText("Trip plans").assertExists()
        onNodeWithText("Plan a weekend trip").assertExists()
        onNodeWithText("Start with a destination.").assertExists()
        onNodeWithTag("chat_input").performTextInput("Find train tickets")
        onNodeWithTag("chat_input").assertTextContains("Find train tickets")
        onNodeWithContentDescription("Send").performClick()
        onNodeWithContentDescription("Attach image").performClick()

        runOnIdle {
            assertEquals(1, primaryActionCount)
            assertEquals(1, attachActionCount)
        }
    }

    @Test
    fun exposesRecordingAndNavigationControlsWithAccessibleLabels() = runComposeUiTest {
        setContent {
            IosUiTestTheme {
                ChatThreadScreen(
                    state = ChatThreadUiState(),
                    messages = emptyList(),
                    composer = ChatComposerUiState(isMediaEnabled = true),
                    attachments = ChatAttachmentsUiState(
                        label = "Recording voice note",
                        isRecording = true,
                    ),
                    modelBadge = null,
                    dailySummaryProgress = null,
                    dailyReviewQueueStatus = null,
                    userBubbleColor = null,
                    assistantBubbleColor = null,
                    wallpaper = null,
                    isThinking = true,
                    onOpenChatList = {},
                    onChatAppearance = {},
                    onComposerTextChanged = {},
                    onPrimaryAction = {},
                    onAttachImage = {},
                    onRecordAudio = {},
                    onClearAttachments = {},
                    onDestinationSelected = {},
                )
            }
        }

        onNodeWithTag("chat_composer").assertExists()
        onNodeWithTag("chat_bottom_controls").assertExists()
        onNodeWithText("New Chat").assertExists()
        onNodeWithText("Notes & Chats").assertExists()
        onNodeWithText("Recording voice note").assertExists()
        onNodeWithContentDescription("Stop audio recording").assertExists()
        onNodeWithContentDescription("Chats list").assertExists()
        onNodeWithContentDescription("Chat appearance").assertExists()
    }
}
