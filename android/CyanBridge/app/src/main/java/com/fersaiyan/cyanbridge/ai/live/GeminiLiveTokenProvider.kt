package com.fersaiyan.cyanbridge.ai.live

import android.content.Context
import com.fersaiyan.cyanbridge.agent.ProSubscriptionAiPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionRelayClient
import com.fersaiyan.cyanbridge.ai.router.AiProviderPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import java.time.Instant
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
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
    /** Set only for the Live Translate model: BCP-47 target; the session then takes audio only. */
    val translationTargetLanguage: String? = null,
)

/** An explicit relay rejection is not a Google Live connection failure. */
class LiveTokenRequestException(
    val errorCode: String,
    val httpStatus: Int,
    val retryAfterMs: Long = 0L,
    val activeMode: String? = null,
) : IllegalStateException(
    when (errorCode) {
        "live_concurrent_session" -> "Another ${activeMode ?: "Live"} session is still active. End it and try again${if (retryAfterMs > 0) " (reservation expires in approximately ${((retryAfterMs + 999L) / 1000L)} seconds)" else ""}."
        "live_rate_limited" -> "Too many Private Live starts. Try again in ${((retryAfterMs + 999L) / 1000L).coerceAtLeast(1L)} seconds."
        "live_quota_exhausted" -> "Your Live quota is exhausted."
        else -> "Private Live could not start ($errorCode, HTTP $httpStatus)."
    },
)

/**
 * The user's own Google API key, sent as `x-goog-api-key` by [GeminiLiveProtocol.buildConnectRequest]
 * (a header, so it never appears in logged URLs). The client builds the full setup itself.
 */
internal object GeminiLiveDirectRoute {
    const val WEBSOCKET_URL =
        "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    const val RESERVATION_ID = "direct"
    /** No relay reservation expires; renewals use session resumption. Long enough for any session. */
    private const val SESSION_LIFETIME_MS = 12L * 60L * 60L * 1_000L

    fun config(
        apiKey: String,
        model: String,
        translationTarget: String = GeminiLiveOwnKeyPrefs.DEFAULT_TRANSLATE_TARGET,
        nowMs: Long = System.currentTimeMillis(),
    ): LiveTokenConfig {
        require(apiKey.isNotBlank()) { "A Gemini API key is required for the direct Live route" }
        val normalizedModel = GeminiLiveOwnKeyPrefs.normalizeModel(model)
        return LiveTokenConfig(
            token = "",
            model = normalizedModel,
            translationTargetLanguage = translationTarget.takeIf { GeminiLiveOwnKeyPrefs.isTranslationModel(normalizedModel) },
            websocketUrl = WEBSOCKET_URL,
            expiresAtMs = nowMs + SESSION_LIFETIME_MS,
            reservationId = RESERVATION_ID,
            authorizationHeader = null,
            apiKey = apiKey.trim(),
        )
    }
}

interface GeminiLiveTokenProvider {
    /** [tools]: [GeminiLiveTools] names the app handles this session; the relay declares them. */
    suspend fun requestToken(language: String, imagePrompt: String, tools: List<String> = emptyList()): LiveTokenConfig
}

class DefaultGeminiLiveTokenProvider(
    private val appContext: Context,
    private val http: OkHttpClient = OkHttpClient(),
) : GeminiLiveTokenProvider {
    override suspend fun requestToken(language: String, imagePrompt: String, tools: List<String>): LiveTokenConfig {
        // Own key: straight to Google, no CyanBridge account or relay quota involved.
        if (GeminiLiveOwnKeyPrefs.isActive(appContext)) {
            return GeminiLiveDirectRoute.config(
                apiKey = GeminiLiveOwnKeyPrefs.apiKey(appContext),
                model = GeminiLiveOwnKeyPrefs.model(appContext),
                translationTarget = GeminiLiveOwnKeyPrefs.translateTarget(appContext),
            )
        }
        val account = ProSubscriptionRelayClient.fetchAccountInfo(appContext).getOrThrow()
        val authToken = account.apiToken.trim()
        check(authToken.isNotBlank()) { "Sign in to CyanBridge before starting Gemini Live" }
        val base = AiProviderPrefs.getRelayBaseUrl(appContext).trim().trimEnd('/')
        check(base.startsWith("https://")) { "Gemini Live requires a secure relay URL" }
        // Never silently downgrade a paid account to the proxy because local prefs are stale.
        // The server validates expiry/active status for the selected paid route.
        val paidPlan = account.plan.lowercase() in setOf("cheap", "standard", "max")
        val economy = paidPlan && AssistantPrefs.GeminiLive.proEconomy[appContext]
        if (!paidPlan || economy) {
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
                reservationId = "free-proxy",
                authorizationHeader = "Bearer $authToken",
                economy = economy,
                freeTier = !paidPlan,
            )
        }
        val body = JSONObject()
            .put("language", language)
            .put("image_prompt", imagePrompt)
            .put("system_prompt", ProSubscriptionAiPrefs.getSystemPrompt(appContext))
            .apply { if (tools.isNotEmpty()) put(GeminiLiveTools.REQUEST_FIELD, org.json.JSONArray(tools)) }
            .toString()
            .toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = Request.Builder()
            .url("$base/api/pro/live/token")
            .header("Authorization", "Bearer $authToken")
            .post(body)
            .build()
        http.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            val json = JSONObject(raw.ifBlank { "{}" })
            if (!response.isSuccessful) {
                val error = json.optString("error", "gemini_live_token_request_failed")
                // Surface quota details for live_quota_exhausted so the UI can show remaining vs required.
                if (error == "live_quota_exhausted" || raw.contains("live_quota_exhausted")) {
                    val quota = json.optJSONObject("quota")
                    val plan = quota?.optString("plan") ?: json.optString("plan").takeIf { it.isNotBlank() } ?: ""
                    val remaining = quota?.optInt("remaining", -1)?.takeIf { it >= 0 }?.toString()
                        ?: json.optString("remaining", "")
                    val required = json.optInt("required_reference_tokens", -1).takeIf { it >= 0 }?.toString()
                        ?: json.optString("required", "")
                    val detail = buildString {
                        append(error)
                        if (plan.isNotBlank()) append(" plan $plan")
                        if (remaining?.isNotBlank() == true) append(" remaining $remaining")
                        if (required?.isNotBlank() == true) append(" required $required")
                        // Fall back to raw quota dump for debugging if fields are missing
                        if (plan.isBlank() && quota != null) append(" quota $quota")
                    }
                    throw IllegalStateException(detail)
                }
                throw LiveTokenRequestException(
                    errorCode = error,
                    httpStatus = response.code,
                    retryAfterMs = json.optLong("retry_after_ms", 0L).coerceAtLeast(0L),
                    activeMode = json.optString("active_mode").takeIf { it.isNotBlank() },
                )
            }
            val expiresAt = Instant.parse(json.getString("expire_time")).toEpochMilli()
            // Production Pro uses Google's client-to-server ephemeral-token flow.
            // The server returns a BidiGenerateContentConstrained URL containing only
            // the short-lived access_token. No long-lived Google API key is sent to Android.
            return LiveTokenConfig(
                token = json.getString("token"),
                model = json.getString("model"),
                websocketUrl = json.getString("websocket_url"),
                expiresAtMs = expiresAt,
                reservationId = json.getString("reservation_id"),
                authorizationHeader = null,
                apiKey = null,
                setupJson = json.optString("setup_json").takeIf { it.isNotBlank() },
            )
        }
    }
}
