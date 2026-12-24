package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionRelayClient
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import com.fersaiyan.cyanbridge.ai.router.AiProviderPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import java.time.Instant
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

data class LiveTokenConfig(
    val token: String,
    val model: String,
    val websocketUrl: String,
    val expiresAtMs: Long,
    val reservationId: String,
    val authorizationHeader: String? = null,
    /** Optional API key reserved for explicit local/debug providers. Production Pro never receives one. */
    val apiKey: String? = null,
    /** Optional setup override retained for provider/test compatibility. */
    val setupJson: String? = null,
    val economy: Boolean = false,
    val freeTier: Boolean = false,
    /** The mode the server served: "free", "economy" or "private" (old servers: private). */
    val mode: String = if (economy) LiveTokenModes.ECONOMY else if (freeTier) LiveTokenModes.FREE else LiveTokenModes.PRIVATE,
    /** "economy" when an Economy request was served with a Private token (the user is told once). */
    val fallbackFrom: String? = null,
    /** A direct token of a server that renews windows: each window gets a new token (same mode + reservation_id). */
    val renewable: Boolean = false,
    /** The session's image cap from the token response; 0 for the app default. */
    val maxImagesPerSession: Int = 0,
) {
    /** The old Free/Economy WebSocket proxy (/api/pro/live/free), kept as the old-server fallback. */
    val viaProxy: Boolean get() = reservationId == LiveTokenModes.PROXY_RESERVATION
}

object LiveTokenModes {
    const val FREE = "free"
    const val ECONOMY = "economy"
    const val PRIVATE = "private"
    const val PROXY_RESERVATION = "free-proxy"
}

/** A token request for the next window of a running session ([reservationId] renews it). */
data class LiveTokenRenewal(
    val reservationId: String,
    val mode: String,
    /** Why the previous window's socket failed (not an expiry), so the server cools that key down. */
    val connectError: String? = null,
)

/** An explicit relay rejection is not a Google Live connection failure. */
class LiveTokenRequestException(
    val errorCode: String,
    val httpStatus: Int,
    val retryAfterMs: Long = 0L,
    val activeMode: String? = null,
    /** The relay's own (localized) message, when it sent one. */
    val serverMessage: String? = null,
    /** The account's plan as the relay reports it. */
    val plan: String? = null,
) : IllegalStateException(
    when (errorCode) {
        "live_concurrent_session" -> "Another ${activeMode ?: "Live"} session is still active. End it and try again${if (retryAfterMs > 0) " (reservation expires in approximately ${((retryAfterMs + 999L) / 1000L)} seconds)" else ""}."
        "live_rate_limited" -> "Too many Private Live starts. Try again in ${((retryAfterMs + 999L) / 1000L).coerceAtLeast(1L)} seconds."
        "live_quota_exhausted" -> serverMessage
            ?: GeminiLiveAnnouncementMessages.text(GeminiLiveAnnouncement.quotaExhausted(plan), "en")
        "live_free_queued" -> serverMessage ?: "Too many free users on Live mode right now. Please try again in a moment."
        "live_free_daily_limit" -> serverMessage
            ?: GeminiLiveAnnouncementMessages.text(GeminiLiveAnnouncement.FREE_DAILY_LIMIT_REACHED, "en")
        "live_usage_busy" -> "Live is busy renewing the session. Try again in a moment."
        "live_paid_plan_required", "live_subscription_inactive" -> "Live Economy and Private need an active paid Pro plan."
        else -> serverMessage ?: "Gemini Live could not start ($errorCode, HTTP $httpStatus)."
    },
)

interface GeminiLiveTokenProvider {
    /**
     * [tools]: [GeminiLiveTools] names the app handles this session; the relay declares them.
     * [renewal]: the next window of a running session (null for a new session).
     */
    suspend fun requestToken(
        language: String,
        imagePrompt: String,
        tools: List<String> = emptyList(),
        renewal: LiveTokenRenewal? = null,
    ): LiveTokenConfig
}

/**
 * Every Live mode (free users, Economy, Private) gets a direct Google ephemeral token from
 * `POST /api/pro/live/token` with `mode`; the client renews it each window. The old WebSocket proxy
 * (/api/pro/live/free) is used only against an older server (see [LiveTokenResponses.isOldServer]).
 */
class DefaultGeminiLiveTokenProvider(
    private val appContext: Context,
    private val http: OkHttpClient = GeminiLiveHttp.client(appContext),
) : GeminiLiveTokenProvider {
    /**
     * The stored account token and plan are used without asking the relay for the account first
     * (a renewal needs only the token; its mode is the session's). The relay validates the plan for
     * the requested mode anyway: a 401/403 refreshes the account once and asks again. Without a
     * stored paid plan the account is fetched first, so a stale local plan never downgrades a paid
     * account to free.
     */
    override suspend fun requestToken(
        language: String,
        imagePrompt: String,
        tools: List<String>,
        renewal: LiveTokenRenewal?,
    ): LiveTokenConfig {
        val storedToken = ProSubscriptionServerPrefs.getApiToken(appContext).trim()
        val storedPlan = ProSubscriptionPrefs.getPlan(appContext)
        if (LiveTokenResponses.canUseStoredAccount(
                storedToken = storedToken,
                storedPlan = storedPlan,
                planActiveLocally = ProSubscriptionPrefs.isActiveLocally(appContext),
                renewing = renewal != null,
            )
        ) {
            try {
                return postToken(storedToken, LiveTokenResponses.isPaidPlan(storedPlan), language, imagePrompt, tools, renewal)
            } catch (refused: LiveTokenRequestException) {
                if (refused.httpStatus != 401 && refused.httpStatus != 403) throw refused
                Log.i(TAG, "Live token refused with the stored account (HTTP ${refused.httpStatus}); refreshing the account")
            }
        }
        val account = ProSubscriptionRelayClient.fetchAccountInfo(appContext).getOrThrow()
        // Never silently downgrade a paid account because local prefs are stale: the server
        // validates expiry/active status for the requested mode.
        return postToken(account.apiToken.trim(), LiveTokenResponses.isPaidPlan(account.plan), language, imagePrompt, tools, renewal)
    }

    private fun postToken(
        authToken: String,
        paidPlan: Boolean,
        language: String,
        imagePrompt: String,
        tools: List<String>,
        renewal: LiveTokenRenewal?,
    ): LiveTokenConfig {
        check(authToken.isNotBlank()) { "Sign in to CyanBridge before starting Gemini Live" }
        val base = AiProviderPrefs.getRelayBaseUrl(appContext).trim().trimEnd('/')
        check(base.startsWith("https://")) { "Gemini Live requires a secure relay URL" }
        val mode = renewal?.mode ?: when {
            !paidPlan -> LiveTokenModes.FREE
            AssistantPrefs.GeminiLive.proEconomy[appContext] -> LiveTokenModes.ECONOMY
            else -> LiveTokenModes.PRIVATE
        }
        val body = LiveTokenResponses.requestBody(
            language = language,
            imagePrompt = imagePrompt,
            systemPrompt = ProSubscriptionAiPrefs.getSystemPrompt(appContext),
            tools = tools,
            mode = mode,
            renewal = renewal,
        ).toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url("$base/api/pro/live/token")
            .header("Authorization", "Bearer $authToken")
            .header("Accept-Language", languageTag())
            .post(body)
            .build()
        val (code, raw) = http.newCall(request).execute().use { response -> response.code to response.body?.string().orEmpty() }
        val json = runCatching { JSONObject(raw.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        if (renewal == null && LiveTokenResponses.isOldServer(mode, code, json)) {
            Log.i(TAG, "Older relay: $mode Live uses the WebSocket proxy (HTTP $code)")
            // An older server ignored the mode and reserved a Private session: release it unused.
            json.optString("reservation_id").takeIf { code in 200..299 && it.isNotBlank() }?.let { releaseUnused(base, authToken, it) }
            return proxyConfig(base, authToken, language, imagePrompt, tools, economy = mode == LiveTokenModes.ECONOMY)
        }
        if (code !in 200..299) throw LiveTokenResponses.failure(code, json)
        return LiveTokenResponses.parse(json, requestedMode = mode)
    }

    private fun languageTag(): String =
        runCatching { com.fersaiyan.cyanbridge.ui.localization.AppLanguagePreferences.selected(appContext).languageTag }
            .getOrDefault("").ifBlank { java.util.Locale.getDefault().toLanguageTag() }

    private fun releaseUnused(base: String, authToken: String, reservationId: String) {
        val request = Request.Builder()
            .url("$base/api/pro/live/end")
            .header("Authorization", "Bearer $authToken")
            .post(GeminiLiveRelayPayloads.reservationEnd(reservationId, 0L, 0L, 0).toRequestBody("application/json".toMediaType()))
            .build()
        runCatching { http.newCall(request).execute().use { } }.onFailure { Log.w(TAG, "Could not release the unused reservation", it) }
    }

    /** The old Free/Economy proxy session (older servers only). */
    private fun proxyConfig(
        base: String,
        authToken: String,
        language: String,
        imagePrompt: String,
        tools: List<String>,
        economy: Boolean,
    ): LiveTokenConfig {
        val httpUrl = base.toHttpUrl().newBuilder()
            .addPathSegments("api/pro/live/free")
            .addQueryParameter("language", language)
            .addQueryParameter("image_prompt", imagePrompt.take(400))
            .apply { if (economy) addQueryParameter("mode", "economy") }
            .apply { if (tools.isNotEmpty()) addQueryParameter(GeminiLiveTools.REQUEST_FIELD, tools.joinToString(",")) }
            .build()
            .toString()
        val websocketUrl = httpUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://")
        return LiveTokenConfig(
            token = "",
            model = "models/gemini-3.1-flash-live-preview",
            websocketUrl = websocketUrl,
            expiresAtMs = System.currentTimeMillis() + 13 * 60 * 1000L,
            reservationId = LiveTokenModes.PROXY_RESERVATION,
            authorizationHeader = "Bearer $authToken",
            economy = economy,
            freeTier = !economy,
        )
    }

    private companion object {
        const val TAG = "GeminiLiveClient"
    }
}

/** Pure request/response handling of `POST /api/pro/live/token` (contract section 4). */
internal object LiveTokenResponses {
    private val PAID_PLANS = setOf("cheap", "standard", "max")

    fun isPaidPlan(plan: String): Boolean = plan.trim().lowercase() in PAID_PLANS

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
    ): String = JSONObject()
        .put("language", language)
        .put("image_prompt", imagePrompt)
        .put("system_prompt", systemPrompt)
        .apply { if (tools.isNotEmpty()) put(GeminiLiveTools.REQUEST_FIELD, JSONArray(tools)) }
        .put("mode", mode)
        .apply {
            renewal?.let {
                put("reservation_id", it.reservationId)
                it.connectError?.takeIf(String::isNotBlank)?.let { error -> put("connect_error", error.take(160)) }
            }
        }
        .toString()

    /**
     * An older server: no token route (404), a free user refused by the paid-only route (403), or
     * a success without `mode` for a Free/Economy request (it ignored the mode).
     */
    fun isOldServer(mode: String, httpStatus: Int, json: JSONObject): Boolean = when {
        httpStatus == 404 -> true
        httpStatus == 403 && mode == LiveTokenModes.FREE -> true
        httpStatus in 200..299 && mode != LiveTokenModes.PRIVATE && !json.has("mode") -> true
        else -> false
    }

    fun failure(httpStatus: Int, json: JSONObject): Exception {
        val error = json.optString("error").ifBlank { "gemini_live_token_request_failed" }
        val message = json.optString("message").trim().takeIf { it.isNotBlank() }
        val quotaDetail = if (error == "live_quota_exhausted") {
            val quota = json.optJSONObject("quota")
            val remaining = quota?.optInt("remaining", -1)?.takeIf { it >= 0 }
            val required = json.optInt("required_reference_tokens", -1).takeIf { it >= 0 }
            listOfNotNull(
                "Live quota exhausted.",
                quota?.optString("plan")?.takeIf { it.isNotBlank() }?.let { "Plan $it." },
                remaining?.let { "Remaining $it." },
                required?.let { "Required $it." },
            ).joinToString(" ")
        } else null
        return LiveTokenRequestException(
            errorCode = error,
            httpStatus = httpStatus,
            retryAfterMs = json.optLong("retry_after_ms", 0L).coerceAtLeast(0L),
            activeMode = json.optString("active_mode").takeIf { it.isNotBlank() },
            serverMessage = message ?: quotaDetail,
            plan = json.optJSONObject("quota")?.optString("plan")?.takeIf { it.isNotBlank() },
        )
    }

    fun parse(json: JSONObject, requestedMode: String): LiveTokenConfig {
        val expiresAt = Instant.parse(json.getString("expire_time")).toEpochMilli()
        val served = json.optString("mode").trim().lowercase().ifBlank { LiveTokenModes.PRIVATE }
        // The server returns a BidiGenerateContentConstrained URL carrying only the short-lived
        // access_token. No long-lived Google API key is sent to Android.
        return LiveTokenConfig(
            token = json.getString("token"),
            model = json.getString("model"),
            websocketUrl = json.getString("websocket_url"),
            expiresAtMs = expiresAt,
            reservationId = json.getString("reservation_id"),
            authorizationHeader = null,
            apiKey = null,
            setupJson = json.optString("setup_json").takeIf { it.isNotBlank() },
            economy = served == LiveTokenModes.ECONOMY,
            freeTier = served == LiveTokenModes.FREE,
            mode = served,
            fallbackFrom = json.optString("fallback_from").trim().lowercase().takeIf {
                it.isNotBlank() && it != "null" && it != served
            },
            renewable = json.has("mode") || json.has("window_ms"),
            maxImagesPerSession = json.optInt("max_images_per_session", 0).coerceAtLeast(0),
        ).also {
            if (it.renewable && served != requestedMode && it.fallbackFrom == null) {
                Log.i("GeminiLiveClient", "Live served mode=$served for requested=$requestedMode")
            }
        }
    }
}
