package com.fersaiyan.cyanbridge.shared.ai

import com.fersaiyan.cyanbridge.shared.json.optLong
import com.fersaiyan.cyanbridge.shared.json.optString
import com.fersaiyan.cyanbridge.shared.json.optStringOrNull
import com.fersaiyan.cyanbridge.shared.json.parseJsonObject
import com.fersaiyan.cyanbridge.shared.platform.HttpResponse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The relay's streamed reply (`Accept: text/event-stream` on /chat, /voice-query, /image-query and
 * /audio-query): `delta` events carry the next chunk of text, `done` the same object as the JSON
 * reply and `error` a failure after the stream started. `:` comment lines (pings) are ignored.
 * Feed it line by line with [line]; [finish] closes the last event.
 */
class RelayEventStream(private val onDelta: ((String) -> Unit)? = null) {
    private var event = ""
    private val data = StringBuilder()
    private var hasData = false
    private val joined = StringBuilder()

    /** The text of every delta so far. */
    val text: String get() = joined.toString()

    /** The `done` object, once it arrived. */
    var done: JsonObject? = null
        private set

    /** The `error` event, once it arrived. */
    var error: RelayStreamException? = null
        private set

    fun line(raw: String) {
        val line = raw.removeSuffix("\r")
        if (line.isEmpty()) {
            dispatch()
            return
        }
        if (line.startsWith(":")) return
        val field = line.substringBefore(':')
        val value = if (':' in line) line.substringAfter(':').removePrefix(" ") else ""
        when (field) {
            "event" -> event = value.trim()
            "data" -> {
                if (hasData) data.append('\n')
                data.append(value)
                hasData = true
            }
        }
    }

    fun finish() = dispatch()

    /**
     * The reply object: `done` (its `reply` filled from the deltas when it has none), else the
     * deltas alone. Throws the stream's `error` (with the text already received) or, when nothing
     * came, an empty-reply error.
     */
    fun result(): JsonObject {
        finish()
        error?.let { throw it }
        val reply = done
        val streamed = text
        if (reply != null) {
            if (reply.optString("reply").isNotBlank() || streamed.isBlank()) return reply
            return JsonObject(reply + ("reply" to JsonPrimitive(streamed)))
        }
        if (streamed.isNotBlank()) return JsonObject(mapOf("reply" to JsonPrimitive(streamed)))
        throw IllegalStateException("Relay stream ended without a reply")
    }

    private fun dispatch() {
        if (!hasData && event.isEmpty()) return
        val payload = runCatching { parseJsonObject(data.toString()) }.getOrNull()
        when (event.ifEmpty { "message" }) {
            "delta" -> payload?.optString("text")?.takeIf { it.isNotEmpty() }?.let { chunk ->
                joined.append(chunk)
                onDelta?.invoke(chunk)
            }
            "done" -> done = payload ?: JsonObject(emptyMap())
            "error" -> error = RelayStreamException(
                code = payload?.optString("error").orEmpty(),
                detail = payload?.optString("message").orEmpty(),
                partialText = text,
            )
        }
        event = ""
        data.clear()
        hasData = false
    }

    companion object {
        const val CONTENT_TYPE = "text/event-stream"

        /**
         * The ticket for the next reply request that a newer relay adds to a reply's `done` object
         * (`next_ticket`, `next_ticket_expires_at_ms`; same one-use semantics as /api/relay/prepare's).
         * Null when either field is missing or invalid (older servers).
         */
        fun nextTicket(reply: JsonObject): RelayTicket? {
            val value = reply.optStringOrNull("next_ticket")?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return null
            val expiresAtMs = reply.optLong("next_ticket_expires_at_ms", 0L).takeIf { it > 0L } ?: return null
            return RelayTicket(value, expiresAtMs)
        }

        /**
         * The free cloud follow-up token a reply to a free answer carries (`free_cloud_followup`,
         * `free_cloud_followup_expires_at_ms`; [FreeCloudFollowup]). Null when missing or invalid.
         */
        fun freeCloudFollowup(reply: JsonObject): RelayTicket? {
            val value = reply.optStringOrNull("free_cloud_followup")?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return null
            val expiresAtMs = reply.optLong("free_cloud_followup_expires_at_ms", 0L).takeIf { it > 0L } ?: return null
            return RelayTicket(value, expiresAtMs)
        }

        /** A reply that is an event stream: by its Content-Type, or (buffered transports) by its first line. */
        fun isEventStream(response: HttpResponse): Boolean {
            val type = response.headers.entries.firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                ?.value?.firstOrNull().orEmpty()
            if (type.isNotBlank()) return type.trim().startsWith(CONTENT_TYPE, ignoreCase = true)
            val first = response.body.trimStart().substringBefore('\n')
            return first.startsWith("event:") || first.startsWith("data:") || first.startsWith(":")
        }
    }
}

/** A one-use relay ticket (`X-Relay-Ticket`) and its expiry in epoch milliseconds. */
data class RelayTicket(val value: String, val expiresAtMs: Long)

/**
 * A relay stream that failed after it started (an `error` event, or the connection dropping).
 * [partialText] is what had already arrived (and may have been spoken); the message reads like an
 * HTTP error's (`code: message`) so the usual error texts apply.
 */
class RelayStreamException(
    val code: String,
    val detail: String,
    val partialText: String,
    cause: Throwable? = null,
) : IllegalStateException(
    when {
        code.isNotBlank() && detail.isNotBlank() -> "$code: $detail"
        code.isNotBlank() -> code
        detail.isNotBlank() -> detail
        else -> "Relay stream failed"
    },
    cause,
)
