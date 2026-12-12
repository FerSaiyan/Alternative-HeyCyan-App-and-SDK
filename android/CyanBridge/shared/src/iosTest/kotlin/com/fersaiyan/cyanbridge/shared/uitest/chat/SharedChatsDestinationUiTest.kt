package com.fersaiyan.cyanbridge.shared.uitest.chat

import androidx.compose.foundation.layout.Box
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import com.fersaiyan.cyanbridge.shared.chat.ChatMessage
import com.fersaiyan.cyanbridge.shared.chat.ChatModelInfo
import com.fersaiyan.cyanbridge.shared.chat.ChatProviderKind
import com.fersaiyan.cyanbridge.shared.chat.ChatRepository
import com.fersaiyan.cyanbridge.shared.chat.ChatRole
import com.fersaiyan.cyanbridge.shared.chat.ChatThread
import com.fersaiyan.cyanbridge.shared.chat.ChatThreadSummary
import com.fersaiyan.cyanbridge.shared.notes.NoteSummary
import com.fersaiyan.cyanbridge.shared.platform.SharedChatHooks
import com.fersaiyan.cyanbridge.shared.ui.SharedChatsDestination
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatListSource
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatReplyRequest
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatReplyStream
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatThreadBackend
import com.fersaiyan.cyanbridge.shared.ui.chat.ChatVoiceRecorder
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogHost
import com.fersaiyan.cyanbridge.shared.ui.dialog.AppDialogs
import com.fersaiyan.cyanbridge.shared.uitest.IosUiTestTheme
import com.fersaiyan.cyanbridge.shared.uitest.waitUntilReal
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlin.test.BeforeTest
import kotlin.test.Test

/**
 * The Chats tab on iOS follows Android 2.6.1 (AppDestinationNavigator.recentChatIntent): it reopens the latest
 * chat while its user wrote in it in the last 30 minutes, otherwise it starts a new chat.
 */
@OptIn(ExperimentalTestApi::class)
class SharedChatsDestinationUiTest {
    @BeforeTest
    fun setUp() {
        SharedChatHooks.initialThreadId = null
        SharedChatHooks.models = null
        AppDialogs.reset()
    }

    @Test
    fun chatsTabReopensAChatWrittenInTheLast30Minutes() = runComposeUiTest {
        val chats = InMemoryChats().apply { addThread("trip", "Trip plans", lastUserMessageAt = NOW - 10 * MINUTE) }
        showChats(chats)
        waitUntilReal("Trip plans shown") { onAllNodes(hasText("Trip plans")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Where should we stay?").assertExists()
        onNodeWithText("New Chat").assertDoesNotExist()
    }

    @Test
    fun chatsTabStartsANewChatAfter30Minutes() = runComposeUiTest {
        val chats = InMemoryChats().apply { addThread("trip", "Trip plans", lastUserMessageAt = NOW - 40 * MINUTE) }
        showChats(chats)
        waitUntilReal("New Chat shown") { onAllNodes(hasText("New Chat")).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithText("Where should we stay?").assertDoesNotExist()
    }

    @Test
    fun chatsTabStartsANewChatWhenOnlyTheAssistantWroteRecently() = runComposeUiTest {
        val chats = InMemoryChats().apply {
            addThread("trip", "Trip plans", lastUserMessageAt = NOW - 50 * MINUTE)
            addAssistantMessage("trip", "Here is a late answer", NOW - 2 * MINUTE)
        }
        showChats(chats)
        waitUntilReal("New Chat shown") { onAllNodes(hasText("New Chat")).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.showChats(chats: InMemoryChats) {
        setContent {
            IosUiTestTheme {
                Box {
                    SharedChatsDestination(
                        onDestinationSelected = {},
                        chats = chats,
                        listSource = FakeListSource(chats),
                        backend = FakeBackend,
                        recorder = FakeRecorder,
                        now = { NOW },
                    )
                    AppDialogHost()
                }
            }
        }
    }

    private companion object {
        const val MINUTE = 60_000L
        const val NOW = 1_800_000_000_000L
    }
}

private class InMemoryChats : ChatRepository {
    private val threads = mutableListOf<ChatThread>()
    private val messages = mutableListOf<ChatMessage>()

    fun addThread(id: String, title: String, lastUserMessageAt: Long) {
        threads += ChatThread(id, title, lastUserMessageAt - 60_000L, lastUserMessageAt)
        messages += ChatMessage("$id-user", id, ChatRole.USER, "Where should we stay?", lastUserMessageAt)
    }

    fun addAssistantMessage(chatId: String, text: String, at: Long) {
        messages += ChatMessage("$chatId-assistant-$at", chatId, ChatRole.ASSISTANT, text, at)
    }

    override suspend fun listThreads() = threads.sortedByDescending { it.updatedAt }
    override suspend fun listNonEmptyThreads() = listThreads().filter { thread -> messages.any { it.chatId == thread.id } }
    override suspend fun getThread(chatId: String) = threads.firstOrNull { it.id == chatId }
    override suspend fun createThread(title: String?, nowMs: Long) =
        ChatThread("new-$nowMs", title ?: "New chat", nowMs, nowMs).also { threads += it }
    override suspend fun listMessages(chatId: String) = messages.filter { it.chatId == chatId }.sortedBy { it.createdAt }
    override suspend fun addMessage(chatId: String, role: ChatRole, content: String, nowMs: Long) =
        ChatMessage("$chatId-${messages.size}", chatId, role, content, nowMs).also { messages += it }
    override suspend fun updateThreadTitle(chatId: String, title: String, nowMs: Long) = false
    override suspend fun deleteThread(chatId: String) {
        threads.removeAll { it.id == chatId }
        messages.removeAll { it.chatId == chatId }
    }
    override suspend fun clearAll() {
        threads.clear()
        messages.clear()
    }
}

private class FakeListSource(private val chats: InMemoryChats) : ChatListSource {
    override suspend fun threads() = chats.listNonEmptyThreads().map { ChatThreadSummary(it.id, it.title, it.updatedAt) }
    override fun appNotes(): Flow<List<NoteSummary>> = flowOf(emptyList())
    override suspend fun deleteThread(id: String) = chats.deleteThread(id)
    override fun modelInfo() = ChatModelInfo(ChatProviderKind.OTHER)
}

private object FakeBackend : ChatThreadBackend {
    override fun modelInfo() = ChatModelInfo(ChatProviderKind.OTHER)
    override fun bubbleColors(): Pair<Int?, Int?> = null to null
    override suspend fun wallpaper(): ImageBitmap? = null
    override suspend fun reply(request: ChatReplyRequest, stream: ChatReplyStream?) = "ok"
    override suspend fun cloudTitle(prompt: String) = Result.success("Title")
    override suspend fun cancelGeneration() = Unit
}

private object FakeRecorder : ChatVoiceRecorder {
    override fun hasPermission() = true
    override suspend fun start() = false
    override suspend fun stop(keep: Boolean): String? = null
    override fun release() = Unit
}
