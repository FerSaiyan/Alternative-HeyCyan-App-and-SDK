package com.fersaiyan.cyanbridge.shared.uitest.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.fersaiyan.cyanbridge.shared.notes.NoteSource
import com.fersaiyan.cyanbridge.shared.notes.NoteSummary
import com.fersaiyan.cyanbridge.shared.ui.chat.NotesChatsScreen
import com.fersaiyan.cyanbridge.shared.ui.chat.NotesChatsTab
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Port of app/src/androidTest/.../ui/chat/NotesChatsScreenTest.kt. */
@OptIn(ExperimentalTestApi::class)
class NotesChatsScreenUiTest {
    @Test
    fun switchesTabsAndKeepsPrimaryControlsAtLeast48Dp() = runComposeUiTest {
        var selectedTab by mutableStateOf(NotesChatsTab.CHATS)
        var newNoteClicks = 0
        setContent {
            IosUiTestTheme {
                NotesChatsScreen(
                    selectedTab = selectedTab,
                    onTabSelected = { selectedTab = it },
                    threads = emptyList(),
                    pendingDelete = null,
                    notes = listOf(
                        NoteSummary(1L, "App note", "Body", 1L, NoteSource.APP),
                        NoteSummary(2L, "Meeting note", "Summary", 2L, NoteSource.MEETING),
                        NoteSummary(3L, "Vault note", "Markdown", 3L, NoteSource.OBSIDIAN, "content://note"),
                    ),
                    formatTimestamp = { "now" },
                    onOpenThread = {},
                    onRequestDelete = {},
                    onConfirmDelete = {},
                    onDismissDelete = {},
                    onNewChat = {},
                    onOpenNote = {},
                    onNewNote = { newNoteClicks++ },
                    onChatAppearance = {},
                    onOpenNotesSettings = {},
                    onDestinationSelected = {},
                )
            }
        }

        onNodeWithTag("notes_chats_tab_chats").assertHeightIsAtLeast(48.dp)
        onNodeWithTag("notes_chats_tab_notes").assertHeightIsAtLeast(48.dp).performClick()
        runOnIdle { assertEquals(NotesChatsTab.NOTES, selectedTab) }
        onNodeWithText("Created in CyanBridge").assertExists()
        onNodeWithText("Meeting or transcript summary").assertExists()
        onNodeWithText("Stored in Obsidian").assertExists()
        onNodeWithTag("notes_chats_primary_action").assertHeightIsAtLeast(48.dp).performClick()
        runOnIdle { assertEquals(1, newNoteClicks) }
    }
}
