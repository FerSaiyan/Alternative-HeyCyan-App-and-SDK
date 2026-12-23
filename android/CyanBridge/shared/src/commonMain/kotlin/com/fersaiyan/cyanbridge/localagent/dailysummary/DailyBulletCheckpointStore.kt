package com.fersaiyan.cyanbridge.localagent.dailysummary

import com.fersaiyan.cyanbridge.shared.dailyfacts.LocalAgentMemoryLayout
import com.fersaiyan.cyanbridge.shared.json.optLong
import com.fersaiyan.cyanbridge.shared.json.optString
import com.fersaiyan.cyanbridge.shared.json.parseJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Per-event checkpoints prevent expensive bullet calls from repeating after interruption. */
class DailyBulletCheckpointStore(
    private val read: (path: String) -> String,
    private val write: (path: String, text: String) -> Unit,
    private val sha256Hex: (String) -> String,
) {
    data class Record(
        val key: String,
        val tsMs: Long,
        val packageName: String,
        val bullet: String,
    )

    fun eventKey(tsMs: Long, packageName: String, text: String): String = sha256Hex("$tsMs\n$packageName\n$text")

    fun load(date: String): Map<String, Record> =
        read(LocalAgentMemoryLayout.dailyBullets(date)).lineSequence().mapNotNull { line ->
            val json = runCatching { parseJsonObject(line) }.getOrNull() ?: return@mapNotNull null
            val key = json.optString("key").trim()
            val bullet = json.optString("bullet").trim()
            if (key.isBlank() || bullet.isBlank()) return@mapNotNull null
            key to Record(
                key = key,
                tsMs = json.optLong("ts_ms", 0L),
                packageName = json.optString("package", "?"),
                bullet = bullet,
            )
        }.toMap()

    fun put(date: String, record: Record) {
        val current = load(date).toMutableMap()
        current[record.key] = record
        val text = current.values.sortedBy { it.tsMs }.joinToString("\n") { item ->
            buildJsonObject {
                put("key", item.key)
                put("ts_ms", item.tsMs)
                put("package", item.packageName)
                put("bullet", item.bullet)
            }.toString()
        }
        write(LocalAgentMemoryLayout.dailyBullets(date), if (text.isBlank()) "" else "$text\n")
    }
}
