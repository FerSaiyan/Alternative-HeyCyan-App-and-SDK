package com.fersaiyan.cyanbridge.shared.backup

import com.fersaiyan.cyanbridge.shared.persistence.ChatEntity
import com.fersaiyan.cyanbridge.shared.persistence.ChatMessageEntity
import com.fersaiyan.cyanbridge.shared.persistence.NoteEntity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The backup format and restore rules of Android's LocalDataBackupManager, read and written on iOS. */
class LocalDataBackupFormatTest {
    /** chats.json as Android writes it: org.json's toString(2), with its escaped slashes and a thread without messages. */
    private val androidChats = """
        {
          "threads": [
            {
              "id": "7b0c6a4e-1d55-4f3e-9a51-2d1f7c1f0a10",
              "title": "Trip \/ Lisbon",
              "created_at": 1765100000000,
              "updated_at": 1765100009000
            },
            {
              "id": "b2",
              "title": "",
              "created_at": 1765200000000,
              "updated_at": 1765200100000
            },
            {
              "id": "empty",
              "title": "Nothing yet",
              "created_at": 1765300000000,
              "updated_at": 1765300000000
            }
          ],
          "messages": {
            "7b0c6a4e-1d55-4f3e-9a51-2d1f7c1f0a10": [
              {
                "role": "USER",
                "content": "  Where should I eat?  ",
                "created_at": 1765100001000
              },
              {
                "role": "ASSISTANT",
                "content": "Try the Alfama.",
                "created_at": 1765100002000
              },
              {
                "role": "USER",
                "content": "   ",
                "created_at": 1765100003000
              },
              {
                "role": "SYSTEM",
                "content": "Kept as the user's",
                "created_at": 1765100004000
              }
            ],
            "b2": [
              {
                "role": "user",
                "content": "First question of an untitled chat",
                "created_at": 1765200050000
              }
            ],
            "empty": []
          },
          "message_count": 5
        }
    """.trimIndent()

    @Test
    fun parsesAndroidChats() {
        val threads = LocalDataBackupFormat.parseChats(androidChats)
        assertEquals(3, threads.size)
        assertEquals("Trip / Lisbon", threads[0].title)
        assertEquals(1765100000000L, threads[0].createdAt)
        assertEquals(4, threads[0].messages.size)
        assertEquals("ASSISTANT", threads[0].messages[1].role)
        assertTrue(threads[2].messages.isEmpty())
    }

    @Test
    fun restoreFollowsAndroidRestoreChats() {
        val restored = LocalDataBackupFormat.planChatRestore(LocalDataBackupFormat.parseChats(androidChats), nowMs = 1L)
        assertEquals(3, restored.size)

        val trip = restored[0]
        assertEquals("Trip / Lisbon", trip.chat.title)
        // Blank messages are skipped, content is trimmed, an unknown role is stored as the user's.
        assertEquals(listOf("Where should I eat?", "Try the Alfama.", "Kept as the user's"), trip.messages.map { it.content })
        assertEquals(listOf("user", "assistant", "user"), trip.messages.map { it.role })
        assertTrue(trip.messages.all { it.chatId == trip.chat.id })
        // Android's ChatStore leaves updatedAt at the last message's time.
        assertEquals(1765100004000L, trip.chat.updatedAt)

        // A blank title becomes "New chat"; the first user message renamed it, so the restore bumps updatedAt.
        val untitled = restored[1]
        assertEquals("New chat", untitled.chat.title)
        assertEquals(1765200100000L, untitled.chat.updatedAt)

        val empty = restored[2]
        assertTrue(empty.messages.isEmpty())
        assertEquals(1765300000000L, empty.chat.updatedAt)

        // Every chat and message gets a fresh, unique id.
        assertEquals(restored.size, restored.map { it.chat.id }.toSet().size)
        val messageIds = restored.flatMap { chat -> chat.messages.map { it.id } }
        assertEquals(messageIds.size, messageIds.toSet().size)
    }

    @Test
    fun chatsWithTheSameCreationTimeGetDistinctIds() {
        val thread = BackupThread("x", "A", 5L, 5L, emptyList())
        val restored = LocalDataBackupFormat.planChatRestore(listOf(thread, thread.copy(id = "y")), nowMs = 0L, takenChatIds = setOf("ios-5"))
        assertEquals(listOf("ios-5-1", "ios-5-2"), restored.map { it.chat.id })
    }

    @Test
    fun missingNumbersUseAndroidDefaults() {
        val threads = LocalDataBackupFormat.parseChats(
            """{"threads":[{"id":"a","title":"T"}],"messages":{"a":[{"role":"USER","content":"hi"}]}}""",
        )
        val restored = LocalDataBackupFormat.planChatRestore(threads, nowMs = 42L).single()
        assertEquals(42L, restored.chat.createdAt)
        assertEquals(42L, restored.messages.single().timestamp, "message time falls back to the thread's updatedAt")
    }

    @Test
    fun iosChatsRoundTripThroughAndroidJson() {
        val chat = ChatEntity("ios-1", "Notes \"quoted\"", 10L, 30L)
        val messages = listOf(
            ChatMessageEntity("m1", "ios-1", "user", "Olá ☕", 20L),
            ChatMessageEntity("m2", "ios-1", "assistant", "Oi", 30L),
        )
        val json = LocalDataBackupFormat.chatsJson(LocalDataBackupFormat.toBackupThreads(listOf(chat to messages)))
        assertTrue("\"message_count\": 2" in json || "\"message_count\":2" in json)
        val thread = LocalDataBackupFormat.parseChats(json).single()
        assertEquals("Notes \"quoted\"", thread.title)
        assertEquals(listOf("USER", "ASSISTANT"), thread.messages.map { it.role })
        assertEquals(listOf("Olá ☕", "Oi"), thread.messages.map { it.content })
    }

    @Test
    fun manifestNamesThePlatform() {
        val android = """{"format":"cyanbridge_backup","version":1,"created_at_ms":1765190000000}"""
        assertNull(LocalDataBackupFormat.manifestPlatform(android))
        assertNull(LocalDataBackupFormat.manifestPlatform(null))
        assertEquals("ios", LocalDataBackupFormat.manifestPlatform(LocalDataBackupFormat.manifestJson(1L, LocalDataBackupFormat.PLATFORM_IOS)))
    }

    @Test
    fun notesRoundTrip() {
        val notes = listOf(
            NoteEntity("note-1", "Groceries", "- milk", 1L, 2L, "manual"),
            NoteEntity("meeting-9", "Standup", "## Summary", 3L, 4L, null),
        )
        assertEquals(notes.sortedBy { it.createdAt }, LocalDataBackupFormat.parseNotes(LocalDataBackupFormat.notesJson(notes), nowMs = 0L))
    }

    @Test
    fun safePathsFollowAndroid() {
        assertTrue(LocalDataBackupFormat.isSafeRelativePath("daily_facts/2026-12-08.md"))
        assertTrue(LocalDataBackupFormat.isSafeRelativePath("meeting_20261208_101010.m4a"))
        assertFalse(LocalDataBackupFormat.isSafeRelativePath("../escape.md"))
        assertFalse(LocalDataBackupFormat.isSafeRelativePath("a/../../b"))
        assertFalse(LocalDataBackupFormat.isSafeRelativePath("/etc/passwd"))
        assertFalse(LocalDataBackupFormat.isSafeRelativePath("a//b"))
        assertFalse(LocalDataBackupFormat.isSafeRelativePath(""))
    }

    @Test
    fun readsTheEarlierIosJsonBackup() {
        val text = """
            {"format":"cyanbridge-ios-backup-v1","exportedAt":5,
             "chats":[{"chat":{"id":"ios-1","title":"Hi","createdAt":1,"updatedAt":2},
                       "messages":[{"id":"user-1","role":"user","content":"hello","timestamp":1}]}],
             "notes":[{"id":"note-1","title":"N","content":"c","createdAt":1,"updatedAt":1}]}
        """.trimIndent()
        val backup = LegacyIosBackup.parse(text)
        assertNotEquals(null, backup)
        assertEquals("hello", backup!!.chats.single().messages.single().content)
        assertNull(backup.notes.single().source)
        assertNull(LegacyIosBackup.parse(text.replace("cyanbridge-ios-backup-v1", "other")))
        assertNull(LegacyIosBackup.parse("not json"))
    }
}
