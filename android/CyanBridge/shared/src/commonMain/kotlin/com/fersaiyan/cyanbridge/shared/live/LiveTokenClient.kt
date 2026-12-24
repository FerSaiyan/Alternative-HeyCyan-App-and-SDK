package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.json.optInt
import com.fersaiyan.cyanbridge.shared.json.optJsonObject
import com.fersaiyan.cyanbridge.shared.json.optLong
import com.fersaiyan.cyanbridge.shared.json.optString
import com.fersaiyan.cyanbridge.shared.platform.HttpRequest
import com.fersaiyan.cyanbridge.shared.platform.HttpResponse
import com.fersaiyan.cyanbridge.shared.platform.HttpTransport
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformCurrentTimeMillis
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The signed-in relay account a Live session is requested for. [activeLocally]: the stored plan is
 * active on this device (no network call). [toString] hides the token.
 */
class LiveAccount(val apiToken: String, val plan: String, val activeLocally: Boolean = false) {
    override fun toString(): String =
        "LiveAccount(plan=$plan, activeLocally=$activeLocally, token=${if (apiToken.isBlank()) "none" else "present"})"
}

/** The `mode` of a token request and of its response (Android `LiveTokenModes`). */
object LiveTokenModes {
    const val FREE = "free"
    const val ECONOMY = "economy"
    const val PRIVATE = "private"
    const val PROXY_RESERVATION = LiveSessionConfig.FREE_PROXY_RESERVATION
}

/** A token request for the next window of a running session ([reservationId] renews it). */
data class LiveTokenRenewal(
    val reservationId: String,
    val mode: String,
    /** Why the previous window's socket failed (not an expiry), so the server cools that key down. */
    val connectError: String? = null,
)

/** Grants one Live session, or the next window of a running one (Android: `GeminiLiveTokenProvider`). */
fun interface LiveTokenSource {
    /**
     * [tools]: [LiveTools] names the app handles this session; the relay declares them.
     * [renewal]: the next window of a running session (null for a new session).
     */
    suspend fun requestSession(language: String, imagePrompt: String, tools: List<String>, renewal: LiveTokenRenewal?): LiveSessionConfig
}

/**
 * An explicit relay rejection of a Live token request (Android `LiveTokenRequestException`). It is
 * not a connection failure; a start is never retried, a renewal only for transient codes
 * ([LiveTokenFailures.renewal]). The message prefers the relay's own (localized) [serverMessage].
 */
class LiveTokenRejection(
    val errorCode: String,
    val httpStatus: Int,
    val retryAfterMs: Long = 0L,
    val activeMode: String? = null,
    /** The relay's own (localized) message, when it sent one. */
    val serverMessage: String? = null,
    /** The plan the relay (or this device) has for the account. */
    val plan: String? = null,
    /** Replaces the whole message (tests, special cases). */
    detail: String? = null,
) : IllegalStateException(
    detail ?: when (errorCode) {
        "live_concurrent_session" ->
            "Another ${activeMode ?: "Live"} session is still active. End it and try again" +
                (if (retryAfterMs > 0) " (reservation expires in approximately ${(retryAfterMs + 999L) / 1000L} seconds)" else "") + "."
        "live_rate_limited" -> "Too many Private Live starts. Try again in ${((retryAfterMs + 999L) / 1000L).coerceAtLeast(1L)} seconds."
        "live_quota_exhausted" -> serverMessage ?: LiveAnnouncementMessages.text(LiveAnnouncement.quotaExhausted(plan), "en")
        "live_free_queued" -> serverMessage ?: "Too many free users on Live mode right now. Please try again in a moment."
        "live_free_daily_limit" -> serverMessage ?: LiveAnnouncementMessages.text(LiveAnnouncement.FREE_DAILY_LIMIT_REACHED, "en")
        "live_usage_busy" -> "Live is busy renewing the session. Try again in a moment."
        "live_paid_plan_required", "live_subscription_inactive" -> "Live Economy and Private need an active paid Pro plan."
        else -> serverMessage ?: "Gemini Live could not start ($errorCode, HTTP $httpStatus)."
    },
) {
    /** What is spoken for this rejection at a start (Android GeminiLiveTokenFailures.announcement). */
    val announcement: LiveAnnouncement get() = LiveTokenFailures.announcement(errorCode, plan)
}

/** The relay could not be reached (Android: an IOException in the cause chain); renewals retry it. */
class LiveTokenNetworkException(message: String, cause: Throwable?) : IllegalStateException(message, cause)

/** What a refused Live token request means for the user (start) and for a running session (renewal). */
object LiveTokenFailures {
    sealed interface Renewal {
        /** Ask again after a backoff: the network, a 5xx, or the server still billing the last turn (409 live_usage_busy). */
        data object Retry : Renewal

        /** The session ends with this announcement. */
        data class End(val announcement: LiveAnnouncement) : Renewal
    }

    const val MAX_RENEWAL_ATTEMPTS = 5

    /** The spoken notice for a refused start. */
    fun announcement(errorCode: String?, plan: String? = null): LiveAnnouncement = when (errorCode) {
        "live_quota_exhausted" -> LiveAnnouncement.quotaExhausted(plan)
        "live_concurrent_session" -> LiveAnnouncement.PRIVATE_SESSION_BUSY
        "live_rate_limited" -> LiveAnnouncement.PRIVATE_RATE_LIMITED
        "live_free_queued" -> LiveAnnouncement.FREE_BUSY
        "live_free_daily_limit" -> LiveAnnouncement.FREE_DAILY_LIMIT_REACHED
        else -> LiveAnnouncement.GENERIC_FAILURE
    }

    fun renewal(error: Throwable, attempt: Int): Renewal {
        val rejection = error as? LiveTokenRejection
        val code = rejection?.errorCode
        val transient = code == "live_usage_busy" || (rejection == null && error.isNetworkFailure()) ||
            (rejection?.httpStatus?.let { it >= 500 } == true)
        if (transient && attempt < MAX_RENEWAL_ATTEMPTS) return Renewal.Retry
        return Renewal.End(
            when (code) {
                "live_free_queued" -> LiveAnnouncement.FREE_BUSY
                "live_quota_exhausted" -> LiveAnnouncement.quotaExhausted(rejection.plan)
                "live_free_daily_limit" -> LiveAnnouncement.FREE_DAILY_LIMIT_REACHED
                else -> LiveAnnouncement.SESSION_ENDED
            },
        )
    }

    /**
     * The UI detail of a refused request: used-up usage shows what is spoken, and a queued free start without its own
     * message gets the localized queue text.
     */
    fun detail(error: Throwable, languageTag: String): String {
        val rejection = error as? LiveTokenRejection
        rejection?.announcement?.takeIf { it.usageLimit }?.let { return LiveAnnouncementMessages.text(it, languageTag) }
        return if (rejection?.errorCode == "live_free_queued" && rejection.serverMessage == null) {
            LiveSocketFailurePolicy.freeQueueMessage(languageTag)
        } else {
            error.message ?: "Unable to start Gemini Live"
        }
    }

    private fun Throwable.isNetworkFailure(): Boolean =
        generateSequence(this) { it.cause }.any { it is LiveTokenNetworkException }
}

/** Plan rules of Android's DefaultGeminiLiveTokenProvider. */
object LiveRoutes {
    val PAID_PLANS = setOf("cheap", "standard", "max")

    fun isPaidPlan(plan: String): Boolean = plan.trim().lowercase() in PAID_PLANS

    /** The highest plan: nothing to upgrade to. */
    fun isTopPlan(plan: String): Boolean = plan.trim().lowercase() == "max"

    /**
     * No paid plan: [LiveConnectionRoute.FREE]. A paid plan asks for Economy unless Economy is off
     * ([economyPreferred], AssistantPrefs.GeminiLive.proEconomy, default on). A paid account is
     * never downgraded to free because of stale local preferences: the server validates the plan.
     */
    fun select(plan: String, economyPreferred: Boolean): LiveConnectionRoute = when {
        !isPaidPlan(plan) -> LiveConnectionRoute.FREE
        economyPreferred -> LiveConnectionRoute.ECONOMY
        else -> LiveConnectionRoute.PRIVATE
    }

    /** The token request `mode` for [select]. */
    fun mode(paidPlan: Boolean, economyPreferred: Boolean): String = when {
        !paidPlan -> LiveTokenModes.FREE
        economyPreferred -> LiveTokenModes.ECONOMY
        else -> LiveTokenModes.PRIVATE
    }
}

/** Pure request/response handling of `POST /api/pro/live/token` (Android `LiveTokenResponses`, contract section 4). */
object LiveTokenResponses {
    fun isPaidPlan(plan: String): Boolean = LiveRoutes.isPaidPlan(plan)

    /**
     * Whether a token request may skip the account fetch: a stored token, and for a new session a
     * paid plan that is active locally (a renewal keeps its session's mode and needs only the token).
     */
    fun canUseStoredAccount(storedToken: String, storedPlan: String, planActiveLocally: Boolean, renewing: Boolean): Boolean =
        storedToken.isNotBlank() && (renewing || (planActiveLocally && isPaidPlan(storedPlan)))

    fun requestBody(
        language: String,
        imagePrompt: String,
        systemPrompt: String,
        tools: List<String>,
        mode: String,
        renewal: LiveTokenRenewal?,
    ): String = buildJsonObject {
        put("language", language)
        put("image_prompt", imagePrompt)
        put("system_prompt", systemPrompt)
        if (tools.isNotEmpty()) putJsonArray(LiveTools.REQUEST_FIELD) { tools.forEach { add(it) } }
        put("mode", mode)
        renewal?.let {
            put("reservation_id", it.reservationId)
            it.connectError?.takeIf(String::isNotBlank)?.let { error -> put("connect_error", error.take(160)) }
        }
    }.toString()

    /**
     * An older server: no token route (404), a free user refused by the paid-only route (403), or
     * a success without `mode` for a Free/Economy request (it ignored the mode).
     */
    fun isOldServer(mode: String, httpStatus: Int, json: JsonObject): Boolean = when {
        httpStatus == 404 -> true
        httpStatus == 403 && mode == LiveTokenModes.FREE -> true
        httpStatus in 200..299 && mode != LiveTokenModes.PRIVATE && !json.containsKey("mode") -> true
        else -> false
    }

    /** [plan]: the stored plan, when the relay names none. */
    fun failure(httpStatus: Int, json: JsonObject, plan: String? = null): LiveTokenRejection {
        val error = json.optString("error").ifBlank { "gemini_live_token_request_failed" }
        val message = json.optString("message").trim().takeIf { it.isNotBlank() && it != "null" }
        val quotaDetail = if (error == "live_quota_exhausted") {
            val quota = json.optJsonObject("quota")
            val remaining = quota?.optInt("remaining", -1)?.takeIf { it >= 0 }
            val required = json.optInt("required_reference_tokens", -1).takeIf { it >= 0 }
            listOfNotNull(
                "Live quota exhausted.",
                quota?.optString("plan")?.takeIf { it.isNotBlank() }?.let { "Plan $it." },
                remaining?.let { "Remaining $it." },
                required?.let { "Required $it." },
            ).joinToString(" ")
        } else {
            null
        }
        return LiveTokenRejection(
            errorCode = error,
            httpStatus = httpStatus,
            retryAfterMs = json.optLong("retry_after_ms", 0L).coerceAtLeast(0L),
            activeMode = json.optString("active_mode").takeIf { it.isNotBlank() && it != "null" },
            serverMessage = message ?: quotaDetail,
            plan = json.optJsonObject("quota")?.optString("plan")?.takeIf { it.isNotBlank() && it != "null" } ?: plan,
        )
    }

    /**
     * A granted token. The server returns a `BidiGenerateContentConstrained` URL carrying only the
     * short-lived access_token; no long-lived Google API key reaches the phone.
     */
    @OptIn(ExperimentalTime::class)
    fun parse(json: JsonObject, requestedMode: String): LiveSessionConfig {
        fun required(key: String): String = json.optString(key).takeIf { it.isNotBlank() && it != "null" }
            ?: throw IllegalStateException("Live token response is missing $key")
        val expiresAt = runCatching { Instant.parse(required("expire_time")).toEpochMilliseconds() }
            .getOrElse { throw IllegalStateException("Live token response has an invalid expire_time") }
        val served = json.optString("mode").trim().lowercase().takeIf { it.isNotBlank() && it != "null" } ?: LiveTokenModes.PRIVATE
        val config = LiveSessionConfig(
            token = required("token"),
            model = required("model"),
            websocketUrl = required("websocket_url"),
            expiresAtMs = expiresAt,
            reservationId = required("reservation_id"),
            authorizationHeader = null,
            apiKey = null,
            setupJson = json.optString("setup_json").takeIf { it.isNotBlank() && it != "null" },
            economy = served == LiveTokenModes.ECONOMY,
            freeTier = served == LiveTokenModes.FREE,
            mode = served,
            fallbackFrom = json.optString("fallback_from").trim().lowercase().takeIf {
                it.isNotBlank() && it != "null" && it != served
            },
            renewable = json.containsKey("mode") || json.containsKey("window_ms"),
            maxImagesPerSession = json.optInt("max_images_per_session", 0).coerceAtLeast(0),
        )
        if (config.renewable && served != requestedMode && config.fallbackFrom == null) {
            PlatformLogger.i(TAG, "Live served mode=$served for requested=$requestedMode")
        }
        return config
    }

    private const val TAG = "GeminiLive"
}

/**
 * Requests Live sessions and their windows from the CyanBridge relay. Port of Android 2.6.0's
 * `DefaultGeminiLiveTokenProvider` (app/.../ai/live/GeminiLiveTokenProvider.kt):
 *
 * - Every mode (free users, Economy, Private) `POST <relay>/api/pro/live/token` (Bearer, Accept-Language)
 *   with {language, image_prompt, system_prompt, tools, mode[, reservation_id, connect_error]} →
 *   {token, model, websocket_url, expire_time, reservation_id, setup_json?, mode, fallback_from?,
 *   window_ms, max_images_per_session}: a single-use Google ephemeral token for one window in a
 *   constrained `BidiGenerateContentConstrained` URL. A renewal asks for the next window with the
 *   session's `reservation_id`.
 * - Fast path: a stored account token with a locally active paid plan (or any renewal) skips the
 *   account fetch; a 401/403 then refreshes the account once and asks again.
 * - Old servers ([LiveTokenResponses.isOldServer]) fall back to the relay's WebSocket proxy
 *   `wss://<relay>/api/pro/live/free?…` (a reservation an old server made for it is released unused).
 */
class LiveTokenClient(
    private val transport: HttpTransport,
    private val relayBaseUrl: () -> String,
    /** The signed-in account with its current plan from the relay (/auth/me). */
    private val account: suspend () -> LiveAccount,
    private val economyPreferred: () -> Boolean,
    private val systemPrompt: () -> String,
    private val clock: () -> Long = ::platformCurrentTimeMillis,
    /** The account stored on this device, without a network call; null skips the fast path. */
    private val storedAccount: () -> LiveAccount? = { null },
    /** App language tag for Accept-Language (the relay localizes its refusals); blank omits the header. */
    private val languageTag: () -> String = { "" },
) : LiveTokenSource {

    override suspend fun requestSession(
        language: String,
        imagePrompt: String,
        tools: List<String>,
        renewal: LiveTokenRenewal?,
    ): LiveSessionConfig {
        val stored = storedAccount()
        if (stored != null) {
            val storedToken = stored.apiToken.trim()
            if (LiveTokenResponses.canUseStoredAccount(storedToken, stored.plan, stored.activeLocally, renewing = renewal != null)) {
                try {
                    return postToken(storedToken, stored.plan, language, imagePrompt, tools, renewal)
                } catch (refused: LiveTokenRejection) {
                    if (refused.httpStatus != 401 && refused.httpStatus != 403) throw refused
                    PlatformLogger.i(TAG, "Live token refused with the stored account (HTTP ${refused.httpStatus}); refreshing the account")
                }
            }
        }
        val current = account()
        // Never silently downgrade a paid account because local prefs are stale: the server
        // validates expiry/active status for the requested mode.
        return postToken(current.apiToken.trim(), current.plan, language, imagePrompt, tools, renewal)
    }

    private suspend fun postToken(
        authToken: String,
        plan: String,
        language: String,
        imagePrompt: String,
        tools: List<String>,
        renewal: LiveTokenRenewal?,
    ): LiveSessionConfig {
        check(authToken.isNotBlank()) { SIGN_IN_REQUIRED }
        val base = relayBaseUrl().trim().trimEnd('/')
        check(base.startsWith("https://")) { "Gemini Live requires a secure relay URL" }
        val mode = renewal?.mode ?: LiveRoutes.mode(LiveRoutes.isPaidPlan(plan), economyPreferred())
        val body = LiveTokenResponses.requestBody(language, imagePrompt, systemPrompt(), tools, mode, renewal)
        val headers = linkedMapOf(
            "Authorization" to "Bearer $authToken",
            "Content-Type" to "application/json; charset=utf-8",
            "Accept" to "application/json",
        )
        runCatching { languageTag() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { headers["Accept-Language"] = it }
        val response = execute(HttpRequest("POST", "$base/api/pro/live/token", headers, body, connectTimeoutMs = 15_000, readTimeoutMs = 30_000))
        val json = runCatching { Json.parseToJsonElement(response.body.ifBlank { "{}" }) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())
        val code = response.statusCode
        if (renewal == null && LiveTokenResponses.isOldServer(mode, code, json)) {
            PlatformLogger.i(TAG, "Older relay: $mode Live uses the WebSocket proxy (HTTP $code)")
            // An older server ignored the mode and reserved a Private session: release it unused.
            json.optString("reservation_id").takeIf { code in 200..299 && it.isNotBlank() && it != "null" }
                ?.let { releaseUnused(base, authToken, it) }
            return proxySession(base, authToken, language, imagePrompt, tools, economy = mode == LiveTokenModes.ECONOMY)
                .copy(plan = plan)
        }
        if (code !in 200..299) throw LiveTokenResponses.failure(code, json, plan)
        return LiveTokenResponses.parse(json, requestedMode = mode).copy(plan = plan)
    }

    private suspend fun execute(request: HttpRequest): HttpResponse = try {
        transport.execute(request)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        throw LiveTokenNetworkException("Could not reach the CyanBridge relay: ${e.message ?: e::class.simpleName}", e)
    }

    private suspend fun releaseUnused(base: String, authToken: String, reservationId: String) {
        runCatching {
            transport.execute(
                HttpRequest(
                    method = "POST",
                    url = "$base/api/pro/live/end",
                    headers = mapOf("Authorization" to "Bearer $authToken", "Content-Type" to "application/json"),
                    body = LiveRelayClient.reservationEndPayload(reservationId, 0L, 0L, 0),
                    connectTimeoutMs = 10_000,
                    readTimeoutMs = 15_000,
                ),
            )
        }.onFailure {
            if (it is CancellationException) throw it
            PlatformLogger.w(TAG, "Could not release the unused reservation: ${it.message}")
        }
    }

    /** The old Free/Economy proxy session (older servers only); the proxy holds the Google credentials. */
    private fun proxySession(
        base: String,
        authToken: String,
        language: String,
        imagePrompt: String,
        tools: List<String>,
        economy: Boolean,
    ): LiveSessionConfig {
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
            freeTier = !economy,
        )
    }

    companion object {
        const val SIGN_IN_REQUIRED = "Sign in to CyanBridge before starting Gemini Live"

        /** Android gives proxy sessions 13 minutes (the Vercel proxy rotates before 15). */
        const val PROXY_SESSION_LIFETIME_MS = 13L * 60L * 1000L

        private const val TAG = "GeminiLive"
    }
}

enum class LiveUsageResult { OK, QUOTA_EXHAUSTED, FAILED }

/** The relay side-channel of a direct session: reservation release and usage debit (every mode). */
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

    private suspend fun post(path: String, body: String): HttpResponse? {
        val token = apiToken().trim()
        val base = relayBaseUrl().trim().trimEnd('/')
        if (token.isBlank() || !base.startsWith("https://")) return null
        return try {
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
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            null
        }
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
