package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.json.optBoolean
import com.fersaiyan.cyanbridge.shared.json.optInt
import com.fersaiyan.cyanbridge.shared.json.optJsonArray
import com.fersaiyan.cyanbridge.shared.json.optJsonObject
import com.fersaiyan.cyanbridge.shared.json.optString
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Which relay route a Live session uses (Android: DefaultGeminiLiveTokenProvider's plan rules). */
enum class LiveConnectionRoute {
    /** No paid plan: CyanBridge's authenticated proxy, daily minutes, ten images per session. */
    FREE,

    /** Paid plan with "Economy" Live (the default): the same proxy with `mode=economy`. */
    ECONOMY,

    /** Paid plan, Economy off: a Google ephemeral token, the phone connects to Google directly. */
    PRIVATE,
}

/**
 * One Live session as the relay granted it. Port of Android's `LiveTokenConfig`
 * (app/.../ai/live/GeminiLiveTokenProvider.kt). [toString] never prints a credential.
 */
data class LiveSessionConfig(
    val token: String,
    val model: String,
    val websocketUrl: String,
    val expiresAtMs: Long,
    val reservationId: String,
    val authorizationHeader: String? = null,
    /** Explicit local/debug providers only; production never receives a Google API key. */
    val apiKey: String? = null,
    /** The exact `bidiGenerateContentSetup` a Private token was minted with, echoed by [LiveProtocol.buildSetup]. */
    val setupJson: String? = null,
    val economy: Boolean = false,
    val freeTier: Boolean = false,
) {
    /** Free and Economy debit a daily allowance: never reconnected or renewed without a user action. */
    val metered: Boolean get() = freeTier || economy

    val route: LiveConnectionRoute
        get() = when {
            freeTier -> LiveConnectionRoute.FREE
            economy -> LiveConnectionRoute.ECONOMY
            else -> LiveConnectionRoute.PRIVATE
        }

    /** Reservations the relay bills and must be released (not the proxy, not a direct debug key). */
    val hasBilledReservation: Boolean
        get() = reservationId != FREE_PROXY_RESERVATION && reservationId != DIRECT_RESERVATION

    override fun toString(): String =
        "LiveSessionConfig(route=$route, model=$model, url=${websocketUrl.substringBefore('?')}, " +
            "expiresAtMs=$expiresAtMs, reservation=${reservationId.take(12)}, serverSetup=${setupJson != null})"

    companion object {
        const val FREE_PROXY_RESERVATION = "free-proxy"
        const val DIRECT_RESERVATION = "direct"
    }
}

/** One reaction-worthy item of a Gemini Live server message, in the order it must be handled. */
sealed interface LiveServerEvent {
    /** A top-level `error`; when present it is the only event of the message. */
    data class Error(val quotaExhausted: Boolean) : LiveServerEvent

    data object SetupComplete : LiveServerEvent

    data class SessionResumptionUpdate(val newHandle: String) : LiveServerEvent

    data class GoAway(val timeLeft: String) : LiveServerEvent

    /** Billed tokens for the turn, forwarded verbatim to the relay. */
    class UsageMetadata(val usage: JsonObject) : LiveServerEvent

    data class Transcription(val input: Boolean, val text: String) : LiveServerEvent

    data object Interrupted : LiveServerEvent

    /** Decoded 24 kHz mono PCM16 (little-endian) model audio from one `modelTurn` part. */
    class ModelAudio(val pcm: ByteArray) : LiveServerEvent

    data object TurnComplete : LiveServerEvent

    /**
     * CyanBridge's Free/Economy proxy, asked with `client_turns=image`, says it accepts a photo and
     * its question in one `clientContent` turn. Never sent by Google or older proxies.
     */
    data class ProxyCapabilities(val clientImageTurns: Boolean, val maxImageBytes: Int, val maxImagesPerTurn: Int) : LiveServerEvent

    /** One function call from `toolCall` ([LiveTools]); answered with [LiveProtocol.buildToolResponse]. */
    class ToolCall(val id: String, val name: String, val args: JsonObject) : LiveServerEvent

    /** `toolCallCancellation`: the model no longer needs these calls (e.g. the user interrupted). */
    data class ToolCallCancellation(val ids: List<String>) : LiveServerEvent
}

/** The WebSocket upgrade a platform transport opens: URL and headers (credentials included). */
class LiveConnectRequest(val url: String, val headers: Map<String, String>) {
    override fun toString(): String = "LiveConnectRequest(url=${url.substringBefore('?')}, headers=${headers.keys})"
}

/**
 * Pure Gemini Live WebSocket codec, ported from Android's `GeminiLiveProtocol`
 * (app/.../ai/live/GeminiLiveProtocol.kt): builds every outgoing frame and decodes incoming frames
 * into [LiveServerEvent]s. It owns no socket, audio or session state.
 */
@OptIn(ExperimentalEncodingApi::class)
object LiveProtocol {
    const val INPUT_SAMPLE_RATE_HZ = 16_000
    const val OUTPUT_SAMPLE_RATE_HZ = 24_000
    const val INPUT_AUDIO_MIME_TYPE = "audio/pcm;rate=$INPUT_SAMPLE_RATE_HZ"
    const val IMAGE_MIME_TYPE = "image/jpeg"
    const val REALTIME_AUDIO_FIELD = "audio"
    const val REALTIME_VIDEO_FIELD = "video"

    /** 40 ms of 16 kHz mono PCM16: Android's INPUT_CHUNK_BYTES (half the WebSocket message rate of 20 ms). */
    const val INPUT_CHUNK_BYTES = 1_280

    /** Query parameter asking the Free/Economy proxy to announce its client-turn capabilities. */
    const val PROXY_CAPABILITIES_QUERY = "client_turns"

    /** The model the Free/Economy proxy runs (Android DefaultGeminiLiveTokenProvider). */
    const val PROXY_MODEL = "models/gemini-3.1-flash-live-preview"

    /** Android: the default of resolveAssistantSystemPrompt when no prompt is stored. */
    const val DEFAULT_ASSISTANT_PROMPT =
        "You are CyanBridge's assistant for smart glasses. Answer the user's request directly. Give the most useful " +
            "answer first in one clear sentence, then stop when the request is fully answered. For simple spoken " +
            "requests, usually use 1-3 short sentences; for complex requests, include the important explanation, " +
            "steps, caveats, and safety information needed. Use the shortest complete answer. Avoid filler, long " +
            "preambles, repetition, and unnecessary formatting unless the user asks for them. Use the latest glasses " +
            "image as visual context when the user refers to what they see."

    private val base64 = Base64.Default.withPadding(Base64.PaddingOption.PRESENT_OPTIONAL)

    data class Setup(val json: String, val serverProvided: Boolean)

    /**
     * The `setup` frame. A Private token minted with an exact `bidiGenerateContentSetup` gets it
     * echoed with the token's model and the current resumption handle (the server otherwise waits
     * in CONNECTING for a matching setup). Without one the client builds the setup that mirrors the
     * relay's `buildLiveSystemInstruction` (website lib/gemini-live.ts).
     */
    fun buildSetup(
        config: LiveSessionConfig,
        sessionResumptionHandle: String?,
        language: String,
        imagePrompt: String,
        systemPrompt: String,
        tools: List<String> = emptyList(),
    ): Setup {
        val resumption = buildJsonObject {
            sessionResumptionHandle?.takeIf { it.isNotBlank() }?.let { put("handle", it) }
        }
        val serverSetup = config.setupJson?.let { raw -> runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() }
        val setup: JsonObject = if (serverSetup != null) {
            JsonObject(serverSetup + mapOf("sessionResumption" to resumption, "model" to JsonPrimitive(config.model)))
        } else {
            val cleanPrompt = imagePrompt.trim().replace(WHITESPACE, " ").take(400)
                .ifBlank { "Describe what you can see and answer the user's question." }
            val assistantPrompt = systemPrompt.trim().take(4000).ifBlank { DEFAULT_ASSISTANT_PROMPT }
            val systemInstructionText = listOf(
                assistantPrompt,
                "You are Gemini Live in CyanBridge smart glasses.",
                "You support 97 languages. Respond in the language the user is currently speaking, defaulting to $language only when unclear. Switch immediately when the user asks to speak another language.",
                "Keep spoken answers concise, helpful, and safe for a hands-free conversation.",
                "Default image question when the user gives no specific question and you have a fresh glasses image: $cleanPrompt",
            ).joinToString(" ")
            buildJsonObject {
                put("model", config.model)
                putJsonObject("generationConfig") { putJsonArray("responseModalities") { add("AUDIO") } }
                putJsonObject("realtimeInputConfig") {
                    putJsonObject("automaticActivityDetection") {
                        put("disabled", false)
                        put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                        put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                        put("prefixPaddingMs", 40)
                        put("silenceDurationMs", 500)
                    }
                    put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
                    put("turnCoverage", "TURN_INCLUDES_AUDIO_ACTIVITY_AND_ALL_VIDEO")
                }
                put("inputAudioTranscription", JsonObject(emptyMap()))
                put("outputAudioTranscription", JsonObject(emptyMap()))
                put("sessionResumption", resumption)
                putJsonObject("contextWindowCompression") {
                    put("triggerTokens", 25000)
                    putJsonObject("slidingWindow") { put("targetTokens", 8000) }
                }
                putJsonObject("systemInstruction") {
                    putJsonArray("parts") { addJsonObject { put("text", systemInstructionText) } }
                }
                LiveTools.declarations(tools)?.let { put("tools", it) }
            }
        }
        return Setup(
            json = buildJsonObject { put("setup", setup) }.toString(),
            serverProvided = serverSetup != null,
        )
    }

    /** A completed user text turn (`clientContent`), capped at 2,000 characters. */
    fun buildClientTextTurn(text: String): String = clientTurn(
        buildJsonArray { addJsonObject { put("text", text.take(2_000)) } },
    )

    /**
     * A photo question as one completed user turn: the image (`inlineData`) and then its text, both
     * in `clientContent`, so the model has the image before the question. Only sent to a proxy that
     * advertised [LiveServerEvent.ProxyCapabilities] ([LiveImageTurns]).
     */
    fun buildClientImageTurn(mimeType: String, bytes: ByteArray, text: String): String = clientTurn(
        buildJsonArray {
            addJsonObject {
                putJsonObject("inlineData") {
                    put("mimeType", mimeType)
                    put("data", base64.encode(bytes))
                }
            }
            addJsonObject { put("text", text.take(2_000)) }
        },
    )

    private fun clientTurn(parts: JsonArray): String = buildJsonObject {
        putJsonObject("clientContent") {
            putJsonArray("turns") {
                addJsonObject {
                    put("role", "user")
                    put("parts", parts)
                }
            }
            put("turnComplete", true)
        }
    }.toString()

    /** The result of one [LiveServerEvent.ToolCall]. */
    fun buildToolResponse(id: String, name: String, response: JsonObject): String = buildJsonObject {
        putJsonObject("toolResponse") {
            putJsonArray("functionResponses") {
                addJsonObject {
                    put("id", id)
                    put("name", name)
                    put("response", response)
                }
            }
        }
    }.toString()

    /** A `realtimeInput` media blob; [field] is [REALTIME_AUDIO_FIELD] or [REALTIME_VIDEO_FIELD]. */
    fun buildRealtimeBlob(field: String, mimeType: String, bytes: ByteArray): String = buildJsonObject {
        putJsonObject("realtimeInput") {
            putJsonObject(field) {
                put("mimeType", mimeType)
                put("data", base64.encode(bytes))
            }
        }
    }.toString()

    /** Explicit flush of cached server-side audio when the input stream is actually paused. */
    fun buildAudioStreamEnd(): String = buildJsonObject {
        putJsonObject("realtimeInput") { put("audioStreamEnd", true) }
    }.toString()

    /**
     * The WebSocket upgrade. Free/Economy proxy URLs get `vision_session_id` (and `client_turns=image`
     * when [requestImageTurns]); a constrained Google URL already carries its `access_token`, so the
     * token is never repeated in a header. [languageTag] only adds `Accept-Language` (the proxy
     * localizes its 429 queue message); a failure omits the header.
     */
    fun buildConnectRequest(
        config: LiveSessionConfig,
        visionReportId: String,
        requestImageTurns: Boolean = false,
        languageTag: () -> String,
    ): LiveConnectRequest {
        val url = if (config.freeTier || config.economy) {
            buildList {
                add("vision_session_id" to visionReportId)
                if (requestImageTurns) add(PROXY_CAPABILITIES_QUERY to "image")
            }.fold(config.websocketUrl) { acc, (key, value) -> appendQuery(acc, key, value) }
        } else {
            config.websocketUrl
        }
        val headers = linkedMapOf<String, String>()
        val authorization = config.authorizationHeader?.takeIf { it.isNotBlank() }
        if (authorization != null) {
            headers["Authorization"] = authorization
        } else if (config.token.isNotBlank() && !config.websocketUrl.contains("access_token=")) {
            headers["Authorization"] = "Token ${config.token}"
        }
        config.apiKey?.takeIf { it.isNotBlank() }?.let { headers["x-goog-api-key"] = it }
        runCatching { languageTag() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { headers["Accept-Language"] = it }
        return LiveConnectRequest(url, headers)
    }

    /** Decodes one server frame; null when it is not a JSON object. */
    fun parseServerMessage(raw: String): List<LiveServerEvent>? {
        val message = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        message.optJsonObject("error")?.let { error ->
            return listOf(LiveServerEvent.Error(quotaExhausted = error.optString("message") == "live_quota_exhausted"))
        }
        message.optJsonObject("cyanbridgeProxy")?.let { proxy ->
            return listOf(
                LiveServerEvent.ProxyCapabilities(
                    clientImageTurns = proxy.optBoolean("clientImageTurns", false),
                    maxImageBytes = proxy.optInt("maxImageBytes", 0),
                    maxImagesPerTurn = proxy.optInt("maxImagesPerTurn", 0),
                ),
            )
        }
        val events = mutableListOf<LiveServerEvent>()
        if (message.containsKey("setupComplete")) events += LiveServerEvent.SetupComplete

        message.optJsonObject("sessionResumptionUpdate")?.optString("newHandle")?.takeIf { it.isNotBlank() }
            ?.let { events += LiveServerEvent.SessionResumptionUpdate(it) }

        message.optJsonObject("goAway")?.let { goAway -> events += LiveServerEvent.GoAway(goAway.optString("timeLeft")) }

        message.optJsonObject("usageMetadata")?.let { usage -> events += LiveServerEvent.UsageMetadata(usage) }

        message.optJsonObject("toolCall")?.optJsonArray("functionCalls")?.forEach { element ->
            val call = element as? JsonObject ?: return@forEach
            val name = call.optString("name").takeIf { it.isNotBlank() } ?: return@forEach
            events += LiveServerEvent.ToolCall(
                id = call.optString("id"),
                name = name,
                args = call.optJsonObject("args") ?: JsonObject(emptyMap()),
            )
        }
        message.optJsonObject("toolCallCancellation")?.optJsonArray("ids")?.let { ids ->
            events += LiveServerEvent.ToolCallCancellation(
                ids.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf(String::isNotBlank) },
            )
        }

        val serverContent = message.optJsonObject("serverContent") ?: return events
        serverContent.optJsonObject("inputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }
            ?.let { events += LiveServerEvent.Transcription(input = true, text = it) }
        serverContent.optJsonObject("outputTranscription")?.optString("text")?.takeIf { it.isNotBlank() }
            ?.let { events += LiveServerEvent.Transcription(input = false, text = it) }

        if (serverContent.optBoolean("interrupted", false)) events += LiveServerEvent.Interrupted

        serverContent.optJsonObject("modelTurn")?.optJsonArray("parts")?.forEach { part ->
            val encoded = (part as? JsonObject)?.optJsonObject("inlineData")?.optString("data").orEmpty()
            if (encoded.isNotBlank()) {
                runCatching { base64.decode(encoded) }.getOrNull()?.let { events += LiveServerEvent.ModelAudio(it) }
            }
        }

        if (serverContent.optBoolean("turnComplete", false)) events += LiveServerEvent.TurnComplete
        return events
    }

    /** Top-level keys of a server frame, for logs that must not contain transcripts or audio. */
    fun describeServerMessage(raw: String): String {
        val keys = runCatching { (Json.parseToJsonElement(raw) as? JsonObject)?.keys }.getOrNull() ?: return "non-JSON"
        return keys.joinToString(",")
    }

    /** Appends one percent-encoded query parameter (OkHttp HttpUrl.addQueryParameter). */
    fun appendQuery(url: String, key: String, value: String): String {
        val separator = when {
            !url.contains('?') -> "?"
            url.endsWith('?') || url.endsWith('&') -> ""
            else -> "&"
        }
        return url + separator + encodeQueryComponent(key) + "=" + encodeQueryComponent(value)
    }

    /** RFC 3986 percent-encoding of a query key or value (UTF-8; unreserved characters stay). */
    fun encodeQueryComponent(value: String): String = buildString {
        for (byte in value.encodeToByteArray()) {
            val c = (byte.toInt() and 0xFF)
            val ch = c.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') {
                append(ch)
            } else {
                append('%')
                append(HEX[c shr 4])
                append(HEX[c and 0x0F])
            }
        }
    }

    private const val HEX = "0123456789ABCDEF"
    private val WHITESPACE = Regex("\\s+")
}
