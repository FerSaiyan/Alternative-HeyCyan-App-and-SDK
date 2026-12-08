package com.fersaiyan.cyanbridge.shared.persistence

import com.fersaiyan.cyanbridge.shared.platform.createPlatformPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * iPhone 13 log 2026-11-25: "Legacy chat import failed (Job was cancelled)". The cancelled caller used to mark the
 * import as checked, so the chats of the older build stayed hidden until the next launch.
 */
class LegacyChatImportCancellationTest {
    @Test
    fun cancelledImportIsFinishedByTheNextCallerInTheSameSession() = runTest {
        val prefs = createPlatformPreferences("legacy-chat-import-cancellation-test").apply { clear() }
        val legacy = MemoryChatRepository().apply {
            insertChat(ChatEntity("old-chat", "From the older build", 1L, 2L))
            insertMessage(ChatMessageEntity("m1", "old-chat", "user", "hello", 1L))
        }
        val gate = CompletableDeferred<Unit>()
        val slowLegacy = object : ChatRepository by legacy {
            override suspend fun getAllChats(): List<ChatEntity> {
                gate.await()
                return legacy.getAllChats()
            }
        }
        val repository = LegacyImportingChatRepository(MemoryChatRepository(), slowLegacy, prefs)

        val firstCaller = async { repository.getAllChats() }
        testScheduler.runCurrent()
        firstCaller.cancel()
        testScheduler.runCurrent()

        gate.complete(Unit)
        assertEquals(listOf("old-chat"), repository.getAllChats().map { it.id })
        assertEquals(listOf("m1"), repository.getMessages("old-chat").map { it.id })
        prefs.clear()
    }
}

private class MemoryChatRepository : ChatRepository {
    private val chats = linkedMapOf<String, ChatEntity>()
    private val messages = mutableListOf<ChatMessageEntity>()

    override suspend fun getAllChats() = chats.values.toList()
    override suspend fun getChat(id: String) = chats[id]
    override suspend fun insertChat(chat: ChatEntity) { chats[chat.id] = chat }
    override suspend fun updateChat(chat: ChatEntity) { chats[chat.id] = chat }
    override suspend fun deleteChat(id: String) { chats.remove(id) }
    override suspend fun getMessages(chatId: String) = messages.filter { it.chatId == chatId }
    override suspend fun insertMessage(message: ChatMessageEntity) { messages += message }
    override suspend fun deleteMessage(id: String) { messages.removeAll { it.id == id } }
    override suspend fun deleteMessagesForChat(chatId: String) { messages.removeAll { it.chatId == chatId } }
}
