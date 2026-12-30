package com.fersaiyan.cyanbridge.shared.analytics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The anonymous media-sync counters both apps send to `/api/analytics/glasses-census`: attempts by flow, family,
 * outcome, purpose, failure stage and glasses firmware. The queue is a JSON map of key to count.
 */
object SyncCensus {
    data class Key(
        val flow: String,
        val family: String,
        val outcome: String,
        val hotspotFallback: Boolean,
        val purpose: String,
        val stage: String,
        /** The glasses' BLE firmware when the sync ran ("" when unknown). */
        val firmware: String,
    )

    fun key(
        flow: String,
        family: String,
        success: Boolean,
        hotspotFallback: Boolean,
        purpose: String,
        stage: String,
        firmware: String?,
    ): String {
        val outcome = if (success) "success" else "failure"
        val firmwareField = firmware?.trim().orEmpty().replace("|", "/").take(64)
        return "$flow|$family|$outcome|${if (hotspotFallback) 1 else 0}|${token(purpose)}|${token(stage)}|$firmwareField"
    }

    /**
     * A queued counter key: 7 parts since 2.6.1 (purpose, stage, firmware); 4 parts were queued by 2.6.0 and 6 by
     * 2.6.1 development builds (no firmware); anything else is null.
     */
    fun parseKey(key: String): Key? {
        val parts = key.split("|")
        if (parts.size != 4 && parts.size != 6 && parts.size != 7) return null
        return Key(
            flow = parts[0],
            family = parts[1],
            outcome = parts[2],
            hotspotFallback = parts[3] == "1",
            purpose = parts.getOrNull(4).orEmpty(),
            stage = parts.getOrNull(5).orEmpty(),
            firmware = parts.getOrNull(6).orEmpty(),
        )
    }

    /** Lower-case `[a-z0-9_]`, at most 40 chars (the website's validation); anything else is dropped. */
    fun token(value: String): String =
        value.trim().lowercase().filter { it in 'a'..'z' || it in '0'..'9' || it == '_' }.take(40)

    /** [queue] with one more [key]. */
    fun add(queue: String, key: String): String = encode(counts(queue).also { it[key] = (it[key] ?: 0) + 1 })

    /** [queue] without what was [sent]; attempts counted meanwhile stay. */
    fun remove(queue: String, sent: String): String {
        val left = counts(queue)
        counts(sent).forEach { (key, count) ->
            val remaining = (left[key] ?: 0) - count
            if (remaining > 0) left[key] = remaining else left.remove(key)
        }
        return encode(left)
    }

    /** The `sync_counts` rows of [queue]. */
    fun rows(queue: String): JsonArray = buildJsonArray {
        counts(queue).forEach { (key, count) ->
            val parsed = parseKey(key) ?: return@forEach
            add(
                buildJsonObject {
                    put("flow", parsed.flow)
                    put("family", parsed.family)
                    put("outcome", parsed.outcome)
                    put("hotspot_fallback", parsed.hotspotFallback)
                    put("count", count)
                    if (parsed.purpose.isNotEmpty()) put("purpose", parsed.purpose)
                    if (parsed.stage.isNotEmpty()) put("stage", parsed.stage)
                    if (parsed.firmware.isNotEmpty()) put("firmware", parsed.firmware)
                },
            )
        }
    }

    internal fun counts(queue: String): MutableMap<String, Int> = runCatching {
        Json.parseToJsonElement(queue).jsonObject.mapValues { it.value.jsonPrimitive.int }.toMutableMap()
    }.getOrDefault(mutableMapOf())

    private fun encode(counts: Map<String, Int>): String =
        JsonObject(counts.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) }).toString()
}
