package com.fersaiyan.cyanbridge.shared.ui.chat

import com.fersaiyan.cyanbridge.shared.chat.ChatRepository
import com.fersaiyan.cyanbridge.shared.chat.ChatRole

/**
 * The Chats tab's rule (Android AppDestinationNavigator.recentChatIntent and ChatThreadDestination.chatsTabIntent):
 * the latest chat reopens while its user wrote in it in the last 30 minutes; otherwise the tab starts a new chat.
 */
object RecentChatRule {
    const val WINDOW_MS = 30 * 60 * 1000L

    /** The chat the Chats tab reopens, or null to start a new chat. */
    suspend fun chatToReopen(chats: ChatRepository, nowMs: Long): String? {
        val last = chats.listNonEmptyThreads().firstOrNull() ?: return null
        return last.id.takeIf { wroteRecently(chats, it, nowMs) }
    }

    /** True while the user's last message in [chatId] is less than 30 minutes old. */
    suspend fun wroteRecently(chats: ChatRepository, chatId: String, nowMs: Long): Boolean {
        val lastUserAt = chats.listMessages(chatId).lastOrNull { it.role == ChatRole.USER }?.createdAt ?: 0L
        return lastUserAt > 0L && nowMs - lastUserAt < WINDOW_MS
    }
}
