package com.fersaiyan.cyanbridge.shared.dailyfacts

import com.fersaiyan.cyanbridge.shared.prefs.MemoryPrefs
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The settings the daily facts review reads and writes, all in Android's preference files and keys
 * ([MemoryPrefs]), so they move between platforms with the rest of the app's settings. Tests pass a fake.
 */
interface DailyFactsPrefs {
    /** Settings ▸ Memory: screen OCR retention, which also bounds a daily review's look-back (1..365). */
    fun screenOcrRetentionDays(): Int

    /** `daily_facts_review_threads/thread_map_json`. */
    var reviewThreadMapJson: String

    /** `nightly_enrichment/<date>_status`. */
    fun enrichmentStatus(date: String): String
    fun setEnrichmentStatus(date: String, status: String)

    /** `chat_memory_prefs`. */
    val autoSaveDailyFacts: Boolean
    val extractUserFactCandidates: Boolean
    var lastExtractAtMs: Long

    /** `memory_vault_lock_state/locked`: a locked vault reads memory as empty and skips writes. */
    val vaultLocked: Boolean
}

/** [DailyFactsPrefs] over the platform's preference files. */
object MemoryPrefsDailyFacts : DailyFactsPrefs {
    override fun screenOcrRetentionDays(): Int = MemoryPrefs.MemoryMode.ocrRetentionDays.get()

    override var reviewThreadMapJson: String
        get() = MemoryPrefs.DailyFactsReviewThreads.threadMapJson.get()
        set(value) = MemoryPrefs.DailyFactsReviewThreads.threadMapJson.set(value)

    override fun enrichmentStatus(date: String): String = MemoryPrefs.NightlyEnrichment.status[date.trim()].get()

    override fun setEnrichmentStatus(date: String, status: String) =
        MemoryPrefs.NightlyEnrichment.status[date.trim()].set(status)

    override val autoSaveDailyFacts: Boolean get() = MemoryPrefs.ChatMemory.autoSaveDailyFacts.get()
    override val extractUserFactCandidates: Boolean get() = MemoryPrefs.ChatMemory.extractUserFactCandidates.get()

    override var lastExtractAtMs: Long
        get() = MemoryPrefs.ChatMemory.lastExtractAtMs.get()
        set(value) = MemoryPrefs.ChatMemory.lastExtractAtMs.set(value)

    override val vaultLocked: Boolean get() = MemoryPrefs.VaultLock.locked.get()
}

/** Android NightlyEnrichmentPrefs: the parts the review uses (READY batches, marking a day reviewed). */
class NightlyEnrichmentStatus(private val prefs: DailyFactsPrefs) {
    enum class Status { COLLECTING, PROCESSING, READY, REVIEWED }

    fun isReady(date: String): Boolean = prefs.enrichmentStatus(date.trim()) == Status.READY.name

    fun markReviewed(date: String) = prefs.setEnrichmentStatus(date.trim(), Status.REVIEWED.name)
}

/**
 * Android DailyFactsReviewThreadStore: which chats are daily review chats, with their date and look-back, as one JSON
 * object keyed by chat id (`{"<chatId>":{"date":"2026-12-08","lookback_days":3}}`), the same JSON on both platforms.
 */
class DailyFactsReviewThreadStore(private val prefs: DailyFactsPrefs) {
    data class Config(val date: String, val lookbackDays: Int)

    fun save(chatId: String, date: String, lookbackDays: Int) {
        val id = chatId.trim()
        val d = date.trim()
        if (id.isBlank() || d.isBlank()) return
        val map = loadMap()
        map[id] = buildJsonObject {
            put("date", d)
            put("lookback_days", lookbackDays.coerceIn(1, 365))
        }
        prefs.reviewThreadMapJson = JsonObject(map).toString()
    }

    fun load(chatId: String): Config? {
        val id = chatId.trim()
        if (id.isBlank()) return null
        val raw = runCatching { AndroidJson.parseObject(prefs.reviewThreadMapJson) }.getOrNull() ?: return null
        val entry = raw.optObject(id) ?: return null
        val date = entry.optString("date", "").trim()
        if (date.isBlank()) return null
        val lookback = entry.optInt("lookback_days", 1).coerceIn(1, 365)
        return Config(date = date, lookbackDays = lookback)
    }

    fun remove(chatId: String) {
        val id = chatId.trim()
        if (id.isBlank()) return
        val map = loadMap()
        map.remove(id)
        prefs.reviewThreadMapJson = JsonObject(map).toString()
    }

    /** The stored map as JSON elements, keeping its order; a broken value starts empty, as on Android. */
    private fun loadMap(): LinkedHashMap<String, JsonElement> {
        val parsed = runCatching { AndroidJson.parseObject(prefs.reviewThreadMapJson) }.getOrNull()
            ?: return LinkedHashMap()
        val out = LinkedHashMap<String, JsonElement>()
        parsed.entries.forEach { (key, value) -> out[key] = AndroidJson.toJsonElement(value) }
        return out
    }
}
