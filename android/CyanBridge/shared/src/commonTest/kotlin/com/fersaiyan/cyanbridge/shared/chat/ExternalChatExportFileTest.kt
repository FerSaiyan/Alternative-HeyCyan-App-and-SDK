package com.fersaiyan.cyanbridge.shared.chat

import com.fersaiyan.cyanbridge.shared.backup.BackupZipWriter
import com.fersaiyan.cyanbridge.shared.chat.ExternalChatExportParser.Provider
import com.fersaiyan.cyanbridge.shared.devices.memomind.webplugin.RawInflater
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class ExternalChatExportFileTest {
    private val stored = RawInflater { _, _ -> error("stored") }

    private fun claude(id: String) =
        """[{"uuid":"$id","name":"Chat $id","chat_messages":[{"sender":"human","text":"Hello","created_at":"2026-12-01T10:00:00Z"}]}]"""

    private fun zip(vararg files: Pair<String, String>): ByteArray {
        val out = mutableListOf<Byte>()
        val writer = BackupZipWriter({ bytes, offset, length -> out += bytes.copyOfRange(offset, offset + length).toList() }, 0L)
        files.forEach { (name, text) -> writer.putText(name, text) }
        writer.finish()
        return out.toByteArray()
    }

    @Test
    fun theServicesZipAndTheFileInItGiveTheSameChats() {
        val ids = { bytes: ByteArray -> ExternalChatExportParser.parseFile(bytes, Provider.CLAUDE, stored).map { it.id } }
        assertEquals(listOf("a"), ids(claude("a").encodeToByteArray()))
        assertEquals(listOf("a"), ids(zip("users.json" to "[]", "conversations.json" to claude("a"))))
        // Large exports come in pieces, in a folder.
        assertEquals(listOf("a", "b"), ids(zip("x/conversations-001.json" to claude("b"), "x/conversations-000.json" to claude("a"), "x/shared_conversations.json" to "[]")))
        assertFails { ids(zip("photos.json" to "[]")) }
    }
}
