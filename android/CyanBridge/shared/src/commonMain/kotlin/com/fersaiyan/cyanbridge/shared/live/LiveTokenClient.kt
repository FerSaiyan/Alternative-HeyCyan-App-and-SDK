package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.json.optInt
import com.fersaiyan.cyanbridge.shared.json.optJsonObject
import com.fersaiyan.cyanbridge.shared.json.optLong
import com.fersaiyan.cyanbridge.shared.json.optString
import com.fersaiyan.cyanbridge.shared.platform.HttpRequest
import com.fersaiyan.cyanbridge.shared.platform.HttpTransport
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add

/** The signed-in relay account a Live session is requested for. [toString] hides the token. */
class LiveAccount(val apiToken: String, val plan: String) {
    override fun toString(): String = "LiveAccount(plan=$plan, token=${if (apiToken.isBlank()) "none" else "present"})"
}

/** Grants one Live session (Android: `GeminiLiveTokenProvider`). */
fun interface LiveTokenSource {
    /** [tools]: [LiveTools] names the app handles this session; the relay declares them. */
    suspend fun requestSession(language: String, imagePrompt: String, tools: List<String>): LiveSessionConfig
}

/**
 * An explicit relay rejection of a Live start (Android `LiveTokenRequestException`, and the
 * `live_quota_exhausted` IllegalStateException it threw separately). It is not a connection failure
 * and is never retried.
 */
class LiveTokenRejection(
    val errorCode: String,
    val httpStatus: Int,
    val retryAfterMs: Long = 0L,
    val activeMode: String? = null,
    detail: String? = null,
) : IllegalStateException(
    detail ?: when (errorCode) {
        "live_concurrent_session" ->
            "Another ${activeMode ?: "Live"} session is still active. End it and try again" +
                (if (retryAfterMs > 0) " (reservation expires in approximately ${(retryAfterMs + 999L) / 1000L} seconds)" else "") + "."
        "live_rate_limited" -> "Too many Private Live starts. Try again in ${((retryAfterMs + 999L) / 1000L).coerceAtLeast(1L)} seconds."
        "live_quota_exhausted" -> "Your Live quota is exhausted."
        else -> "Private Live could not start ($errorCode, HTTP $httpStatus)."
    },
) {
    /** What the service speaks for this rejection (GeminiLiveClient.start onFailure). */
    val announcement: LiveAnnouncement
        get() = when (errorCode) {
            "live_concurrent_session" -> LiveAnnouncement.PRIVATE_SESSION_BUSY
            "live_rate_limited" -> LiveAnnouncement.PRIVATE_RATE_LIMITED
            else -> LiveAnnouncement.GENERIC_FAILURE
        }
}

/** Plan rules of Android's DefaultGeminiLiveTokenProvider. */
object LiveRoutes {
    val PAID_PLANS = setOf("cheap", "standard", "max")

    fun isPaidPlan(plan: String): Boolean = plan.trim().lowercase() in PAID_PLANS

    /**
     * No paid plan: [LiveConnectionRoute.FREE]. A paid plan uses the Economy proxy unless Economy is
     * off ([economyPreferred], AssistantPrefs.GeminiLive.proEconomy, default on). A paid account is
     * never downgraded to the free proxy because of stale local preferences: the plan comes from
     * the relay account, and the server validates expiry/active status for the paid route.
     */
    fun select(plan: String, economyPreferred: Boolean): LiveConnectionRoute = when {
        !isPaidPlan(plan) -> LiveConnectionRoute.FREE
        economyPreferred -> LiveConnectionRoute.ECONOMY
        else -> LiveConnectionRoute.PRIVATE
    }
}

/**
 * Requests a Live session from the CyanBridge relay. Port of Android's
 * `DefaultGeminiLiveTokenProvider` (app/.../ai/live/GeminiLiveTokenProvider.kt):
 *
 * - Free / Economy: no HTTP call; the session is the relay's WebSocket proxy
 *   `wss://<relay>/api/pro/live/free?language=…&image_prompt=…[&mode=economy][&tools=…]`, opened with
 *   the account's `Authorization: Bearer <token>`. The proxy holds the Google credentials.
 * - Private: `POST <relay>/api/pro/live/token` (Bearer) with {language, image_prompt, system_prompt,
 *   tools} → {token, model, websocket_url, expire_time, reservation_id, setup_json?}: a Google
 *   ephemeral token in a constrained `BidiGenerateContentConstrained` URL. No Google API key ever
 *   reaches the phone.
 */
class LiveTokenClient(
    private val transport: HttpTransport,
    private val relayBaseUrl: () -> String,
    /** The signed-in account with its current plan (relay /auth/me). */
    private val account: suspend () -> LiveAccount,
    private val economyPreferred: () -> Boolean,
    private val systemPrompt: () -> String,
    private val clock: () -> Long = ::platformCurrentTimeMillis,
) : LiveTokenSource {

    override suspend fun requestSession(language: String, imagePrompt: String, tools: List<String>): LiveSessionConfig {
        val current = account()
        val authToken = current.apiToken.trim()
        check(authToken.isNotBlank()) { SIGN_IN_REQUIRED }
        val base = relayBaseUrl().trim().trimEnd('/')
        check(base.startsWith("https://")) { "Gemini Live requires a secure relay URL" }
        return when (val route = LiveRoutes.select(current.plan, economyPreferred())) {
            LiveConnectionRoute.FREE, LiveConnectionRoute.ECONOMY -> proxySession(base, authToken, route, language, imagePrompt, tools)
            LiveConnectionRoute.PRIVATE -> privateSession(base, authToken, language, imagePrompt, tools)
        }
    }

    private fun proxySession(
        base: String,
        authToken: String,
        route: LiveConnectionRoute,
        language: String,
        imagePrompt: String,
        tools: List<String>,
    ): LiveSessionConfig {
        val economy = route == LiveConnectionRoute.ECONOMY
        val query = buildList {
            add("language" to language)
            add("image_prompt" to imagePrompt.take(400))
            if (economy) add("mode" to "economy")
            if (tools.isNotEmpty()) add(LiveTools.REQUEST_FIELD to tools.joinToString(","))
        }
        val httpUrl = query.fold("$base/api/pro/live/free") { url, (key, value) -> LiveProtocol.appendQuery(url, key, value) }
        return LiveSessionConfig(
            token = "",
            model = LiveProtocol.PROXY_MODEL,
            websocketUrl = httpUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://"),
            expiresAtMs = clock() + PROXY_SESSION_LIFETIME_MS,
            reservationId = LiveSessionConfig.FREE_PROXY_RESERVATION,
            authorizationHeader = "Bearer $authToken",
            economy = economy,
            freeTier = route == LiveConnectionRoute.FREE,
        )
    }

    @OptIn(ExperimentalTime::class)
    private suspend fun privateSession(
        base: String,
        authToken: String,
        language: String,
        imagePrompt: String,
        tools: List<String>,
    ): LiveSessionConfig {
        val body = buildJsonObject {
            put("language", language)
            put("image_prompt", imagePrompt)
            put("system_prompt", systemPrompt())
            if (tools.isNotEmpty()) putJsonArray(LiveTools.REQUEST_FIELD) { tools.forEach { add(it) } }
        }
        val response = transport.execute(
            HttpRequest(
                method = "POST",
                url = "$base/api/pro/live/token",
                headers = mapOf(
                    "Authorization" to "Bearer $authToken",
                    "Content-Type" to "application/json; charset=utf-8",
                    "Accept" to "application/json",
                ),
                body = body.toString(),
                connectTimeoutMs = 15_000,
                readTimeoutMs = 30_000,
            ),
        )
        val raw = response.body
        val json = runCatching { Json.parseToJsonElement(raw.ifBlank { "{}" }) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        if (!response.isSuccessful) {
            val error = json.optString("error", "gemini_live_token_request_failed")
            if (error == "live_quota_exhausted" || raw.contains("live_quota_exhausted")) {
                // Surface quota details so the UI can show remaining vs required.
                val quota = json.optJsonObject("quota")
                val plan = quota?.optString("plan")?.takeIf { it.isNotBlank() } ?: json.optString("plan")
                val remaining = quota?.optInt("remaining", -1)?.takeIf { it >= 0 }?.toString() ?: json.optString("remaining")
                val required = json.optInt("required_reference_tokens", -1).takeIf { it >= 0 }?.toString() ?: json.optString("required")
                val detail = buildString {
                    append("live_quota_exhausted")
                    if (plan.isNotBlank()) append(" plan $plan")
                    if (remaining.isNotBlank()) append(" remaining $remaining")
                    if (required.isNotBlank()) append(" required $required")
                    if (plan.isBlank() && quota != null) append(" quota $quota")
                }
                throw LiveTokenRejection("live_quota_exhausted", response.statusCode, detail = detail)
            }
            throw LiveTokenRejection(
                errorCode = error,
                httpStatus = response.statusCode,
                retryAfterMs = json.optLong("retry_after_ms", 0L).coerceAtLeast(0L),
                activeMode = json.optString("active_mode").takeIf { it.isNotBlank() },
            )
        }
        fun required(key: String): String = json.optString(key).takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Private Live token response is missing $key")
        val expiresAt = runCatching { Instant.parse(required("expire_time")).toEpochMilliseconds() }
            .getOrElse { throw IllegalStateException("Private Live token response has an invalid expire_time") }
        return LiveSessionConfig(
            token = required("token"),
            model = required("model"),
            websocketUrl = required("websocket_url"),
            expiresAtMs = expiresAt,
            reservationId = required("reservation_id"),
            authorizationHeader = null,
            apiKey = null,
            setupJson = json.optString("setup_json").takeIf { it.isNotBlank() },
        )
    }

    companion object {
        const val SIGN_IN_REQUIRED = "Sign in to CyanBridge before starting Gemini Live"

        /** Android gives proxy sessions 13 minutes (the Vercel proxy rotates before 15). */
        const val PROXY_SESSION_LIFETIME_MS = 13L * 60L * 1000L
    }
}

enum class LiveUsageResult { OK, QUOTA_EXHAUSTED, FAILED }

/** The relay side-channel of a Private session: reservation release and usage debit. */
interface LiveRelayReporter {
    suspend fun releaseReservation(reservationId: String, inputAudioMs: Long, outputAudioMs: Long, imageCount: Int)

    suspend fun reportUsage(
        reservationId: String,
        usageMetadata: JsonObject?,
        deltaInputMs: Long,
        deltaOutputMs: Long,
        deltaImages: Int,
    ): LiveUsageResult
}

/**
 * Port of the billing half of Android's `GeminiLiveRelayReporter` + `GeminiLiveRelayPayloads`
 * (app/.../ai/live/GeminiLiveRelayReporter.kt): `POST /api/pro/live/end` and `/api/pro/live/usage`.
 * Every call is a no-op without a signed-in https relay. The nonbillable `/api/pro/live/vision`
 * diagnostics are not ported.
 */
class LiveRelayClient(
    private val transport: HttpTransport,
    private val relayBaseUrl: () -> String,
    private val apiToken: () -> String,
) : LiveRelayReporter {
    override suspend fun releaseReservation(reservationId: String, inputAudioMs: Long, outputAudioMs: Long, imageCount: Int) {
        post("/api/pro/live/end", reservationEndPayload(reservationId, inputAudioMs, outputAudioMs, imageCount))
    }

    override suspend fun reportUsage(
        reservationId: String,
        usageMetadata: JsonObject?,
        deltaInputMs: Long,
        deltaOutputMs: Long,
        deltaImages: Int,
    ): LiveUsageResult {
        val response = post("/api/pro/live/usage", usagePayload(reservationId, usageMetadata, deltaInputMs, deltaOutputMs, deltaImages))
            ?: return LiveUsageResult.FAILED
        if (response.isSuccessful) return LiveUsageResult.OK
        val error = runCatching { (Json.parseToJsonElement(response.body) as? JsonObject)?.optString("error") }.getOrNull()
            ?: response.body
        return if (response.statusCode == 402 && error.contains("live_quota_exhausted")) LiveUsageResult.QUOTA_EXHAUSTED else LiveUsageResult.FAILED
    }

    private suspend fun post(path: String, body: String): com.fersaiyan.cyanbridge.shared.platform.HttpResponse? {
        val token = apiToken().trim()
        val base = relayBaseUrl().trim().trimEnd('/')
        if (token.isBlank() || !base.startsWith("https://")) return null
        return runCatching {
            transport.execute(
                HttpRequest(
                    method = "POST",
                    url = "$base$path",
                    headers = mapOf("Authorization" to "Bearer $token", "Content-Type" to "application/json"),
                    body = body,
                    connectTimeoutMs = 10_000,
                    readTimeoutMs = 15_000,
                ),
            )
        }.getOrNull()
    }

    companion object {
        fun reservationEndPayload(reservationId: String, inputAudioMs: Long, outputAudioMs: Long, imageCount: Int): String =
            buildJsonObject {
                put("reservation_id", reservationId)
                put("input_audio_ms", inputAudioMs)
                put("output_audio_ms", outputAudioMs)
                put("image_count", imageCount)
            }.toString()

        fun usagePayload(
            reservationId: String,
            usageMetadata: JsonObject?,
            deltaInputMs: Long,
            deltaOutputMs: Long,
            deltaImages: Int,
        ): String = buildJsonObject {
            put("reservation_id", reservationId)
            if (usageMetadata != null) {
                put("usage_metadata", usageMetadata)
            } else {
                put("delta_input_audio_ms", deltaInputMs)
                put("delta_output_audio_ms", deltaOutputMs)
                put("delta_image_count", deltaImages)
                put("input_audio_ms", deltaInputMs)
                put("output_audio_ms", deltaOutputMs)
                put("image_count", deltaImages)
            }
        }.toString()
    }
}
