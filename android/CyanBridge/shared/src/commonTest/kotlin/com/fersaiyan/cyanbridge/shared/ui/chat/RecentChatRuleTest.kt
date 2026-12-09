package com.fersaiyan.cyanbridge.shared.ui.chat

import com.fersaiyan.cyanbridge.shared.chat.ChatMessage
import com.fersaiyan.cyanbridge.shared.chat.ChatRepository
import com.fersaiyan.cyanbridge.shared.chat.ChatRole
import com.fersaiyan.cyanbridge.shared.chat.ChatThread
import com.fersaiyan.cyanbridge.shared.ui.formatEpochDay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Android AppDestinationNavigator.recentChatIntent: reopen the latest chat for 30 minutes after the user wrote. */
class RecentChatRuleTest {
    private val now = 1_800_000_000_000L
    private val minute = 60_000L

    @Test
    fun reopensTheLatestChatWhileTheUserWroteInTheLast30Minutes() = runTest {
        val chats = Chats(
            thread("old", updatedAt = now - 5 * minute, userAt = now - 5 * minute),
            thread("latest", updatedAt = now - minute, userAt = now - 29 * minute),
        )
        assertEquals("latest", RecentChatRule.chatToReopen(chats, now))
    }

    @Test
    fun startsANewChatAt30MinutesOrWithoutChats() = runTest {
        assertNull(RecentChatRule.chatToReopen(Chats(), now))
        val chats = Chats(thread("latest", updatedAt = now, userAt = now - 30 * minute))
        assertNull(RecentChatRule.chatToReopen(chats, now))
    }

    @Test
    fun onlyTheUsersMessagesCount() = runTest {
        val chats = Chats(thread("latest", updatedAt = now, userAt = now - 45 * minute, assistantAt = now - minute))
        assertFalse(RecentChatRule.wroteRecently(chats, "latest", now))
        assertTrue(RecentChatRule.wroteRecently(Chats(thread("x", now, userAt = now - minute)), "x", now))
    }

    @Test
    fun dailyReviewDatesAreCalendarDays() {
        assertEquals("1970-01-01", formatEpochDay(0))
        assertEquals("2026-12-09", formatEpochDay(20_796))
        assertEquals("2024-02-29", formatEpochDay(19_782))
    }

    private data class Seed(val thread: ChatThread, val messages: List<ChatMessage>)

    private fun thread(id: String, updatedAt: Long, userAt: Long, assistantAt: Long? = null) = Seed(
        ChatThread(id, id, updatedAt - minute, updatedAt),
        listOfNotNull(
            ChatMessage("$id-u", id, ChatRole.USER, "hello", userAt),
            assistantAt?.let { ChatMessage("$id-a", id, ChatRole.ASSISTANT, "hi", it) },
        ),
    )

    private class Chats(vararg seeds: Seed) : ChatRepository {
        private val threads = seeds.map { it.thread }
        private val messages = seeds.flatMap { it.messages }
        override suspend fun listThreads() = threads.sortedByDescending { it.updatedAt }
        override suspend fun listNonEmptyThreads() = listThreads()
        override suspend fun getThread(chatId: String) = threads.firstOrNull { it.id == chatId }
        override suspend fun createThread(title: String?, nowMs: Long) = error("unused")
        override suspend fun listMessages(chatId: String) = messages.filter { it.chatId == chatId }.sortedBy { it.createdAt }
        override suspend fun addMessage(chatId: String, role: ChatRole, content: String, nowMs: Long) = error("unused")
        override suspend fun updateThreadTitle(chatId: String, title: String, nowMs: Long) = false
        override suspend fun deleteThread(chatId: String) = Unit
        override suspend fun clearAll() = Unit
    }
}
