package com.fersaiyan.cyanbridge.shared.analytics

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What the anonymous usage counts can name. The website accepts only these [wire] names (lib/app-usage.ts there). */
enum class UsageFeature(val wire: String) {
    /** START once per active day; FAILURE after a crash. */
    APP("app"),

    /** START per step shown, SUCCESS when setup finished, CANCEL when it was skipped (step = where). */
    ONBOARDING("onboarding"),

    /** The scan for glasses: SUCCESS when a pair was picked, CANCEL when the person left without one. */
    GLASSES_SEARCH("glasses_search"),

    /** A pairing the person started: SUCCESS once the glasses were connected. */
    CONNECTION("connection"),

    /** Glasses were connected at least once that day (also by the automatic reconnect). */
    CONNECTED_DAY("connected_day"),
    VOICE_QUESTION("voice_question"),
    IMAGE_QUESTION("image_question"),

    /** The live conversation (Gemini Live). */
    GEMINI_LIVE("gemini_live"),

    /** The glasses' live video on the phone. */
    LIVESTREAM("livestream"),
    MEDIA_SYNC("media_sync"),
    MODEL_DOWNLOAD("model_download"),
    WALKING_AID("walking_aid"),
    CAPTIONS("captions"),
    TRANSLATOR("translator"),
    MEETING_NOTES("meeting_notes"),
}

enum class UsageOutcome(val wire: String) { START("start"), SUCCESS("success"), FAILURE("failure"), CANCEL("cancel") }

/**
 * One anonymous usage count. [step] and [reason] are the app's own short names (a glasses family, a setup step, "no_photo"),
 * never text a person or a model wrote: [UsageQueue.key] keeps only `[a-z0-9_]`, at most 40 characters.
 */
data class UsageEvent(
    val feature: UsageFeature,
    val outcome: UsageOutcome,
    val step: String = "",
    val reason: String = "",
    /** The phone's screen was off (Android) or the app was in the background (iPhone) when a question started. */
    val screenOff: Boolean = false,
)

/** The counts waiting for the next upload: a JSON map of `day|feature|outcome|step|reason|screenOff` to count. */
object UsageQueue {
    /** Different counts kept while offline; beyond it new kinds are dropped and known ones still count up. */
    const val MAX_KEYS = 300

    fun key(day: String, event: UsageEvent): String = listOf(
        day,
        event.feature.wire,
        event.outcome.wire,
        SyncCensus.token(event.step),
        SyncCensus.token(event.reason),
        if (event.screenOff) "1" else "0",
    ).joinToString("|")

    fun add(queue: String, key: String): String {
        val counts = SyncCensus.counts(queue)
        return if (key !in counts && counts.size >= MAX_KEYS) queue else SyncCensus.add(queue, key)
    }

    fun remove(queue: String, sent: String): String = SyncCensus.remove(queue, sent)

    /** The upload's `events`. */
    fun rows(queue: String): JsonArray = buildJsonArray {
        SyncCensus.counts(queue).forEach { (key, count) ->
            val parts = key.split("|")
            if (parts.size != 6 || count <= 0) return@forEach
            add(
                buildJsonObject {
                    put("day", parts[0])
                    put("feature", parts[1])
                    put("outcome", parts[2])
                    if (parts[3].isNotEmpty()) put("step", parts[3])
                    if (parts[4].isNotEmpty()) put("reason", parts[4])
                    if (parts[5] == "1") put("screen_off", true)
                    put("count", count)
                },
            )
        }
    }

    /** A stored key as the upload's `last_event` / `last_problem`; null when nothing was stored. */
    fun event(key: String): JsonObject? {
        val parts = key.split("|")
        if (parts.size != 6) return null
        return buildJsonObject {
            put("day", parts[0])
            put("feature", parts[1])
            put("outcome", parts[2])
            if (parts[3].isNotEmpty()) put("step", parts[3])
            if (parts[4].isNotEmpty()) put("reason", parts[4])
        }
    }
}
