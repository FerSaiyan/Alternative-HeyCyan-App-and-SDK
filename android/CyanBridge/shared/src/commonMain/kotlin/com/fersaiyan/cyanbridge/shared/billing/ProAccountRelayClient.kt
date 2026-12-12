package com.fersaiyan.cyanbridge.shared.billing

import com.fersaiyan.cyanbridge.shared.ai.DEFAULT_RELAY_URL
import com.fersaiyan.cyanbridge.shared.json.optBoolean
import com.fersaiyan.cyanbridge.shared.json.optJsonArray
import com.fersaiyan.cyanbridge.shared.json.optJsonObject
import com.fersaiyan.cyanbridge.shared.json.optLong
import com.fersaiyan.cyanbridge.shared.json.optString
import com.fersaiyan.cyanbridge.shared.json.optStringOrNull
import com.fersaiyan.cyanbridge.shared.json.parseJsonObject
import com.fersaiyan.cyanbridge.shared.json.toBooleanOrNull
import com.fersaiyan.cyanbridge.shared.json.toIntOrNull
import com.fersaiyan.cyanbridge.shared.json.toLongOrNull
import com.fersaiyan.cyanbridge.shared.platform.HttpRequest
import com.fersaiyan.cyanbridge.shared.platform.HttpTransport
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Where [ProAccountRelayClient] keeps this device's relay account token. */
interface ProAccountCredentials {
    /** The relay account token; blank while this device has no account. */
    var apiToken: String

    /** Each account the relay returned (/auth/me or /auth/register); hosts keep its email here. */
    fun onAccount(account: ProAccount) {}
}

/** The fields Android posts to /pro/verify (the bearer token identifies the account). */
data class ProVerifyRequest(
    val purchaseToken: String,
    val packageName: String,
    val plan: String,
    val provider: String,
    val platform: String,
)

/** The relay's entitlement answer; null fields were missing from the reply. */
data class ProVerifyAnswer(
    val active: Boolean,
    val plan: String?,
    val expiresAtMs: Long?,
    val provider: String,
)

/**
 * Platform-neutral client for the CyanBridge relay's account endpoints, ported from Android's
 * ProSubscriptionRelayClient and ProSubscriptionVerifier (Android keeps its own copies). It uses
 * the shared [HttpTransport]; every request carries `Authorization: Bearer <token>` once this
 * device has an account token. Calls suspend and return [Result]; nothing here touches storage
 * except [ProAccountCredentials].
 */
class ProAccountRelayClient(
    private val transport: HttpTransport,
    private val credentials: ProAccountCredentials,
    /** The app language for Accept-Language, so the relay localizes its texts (/models' `model_picker_note`). */
    private val languageTag: () -> String = { "" },
    /** Last, so `ProAccountRelayClient(transport, credentials) { url }` keeps meaning the relay URL. */
    private val relayBaseUrl: () -> String = { DEFAULT_RELAY_URL },
) {
    // ── Account and email sign-in ──

    /** GET /auth/me with the stored token (POST /auth/register {api_token} when that fails); register a new account without one. */
    suspend fun fetchAccount(): Result<ProAccount> = attempt {
        val existingToken = credentials.apiToken.trim()
        val payload = if (existingToken.isNotBlank()) {
            try {
                getJson("/auth/me")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                postJson("/auth/register", buildJsonObject { put("api_token", existingToken) })
            }
        } else {
            postJson("/auth/register", JsonObject(emptyMap()))
        }
        parseAccount(payload).also { account ->
            if (account.apiToken.isNotBlank()) credentials.apiToken = account.apiToken
            credentials.onAccount(account)
        }
    }

    /**
     * POST /api/auth/relay/access-link {email}. `email_match` means the relay linked the email
     * without a code and must echo the same email; `magic_link`/`direct_link` send a code.
     */
    suspend fun requestEmailVerification(email: String): Result<ProEmailVerification> = attempt {
        ensureToken()
        val payload = postJson("/api/auth/relay/access-link", buildJsonObject { put("email", email) })
        check(payload.optBoolean("ok", false)) { payload.optString("message", "Unable to send verification email.") }
        val verificationUrl = payload.optStringOrNull("verification_url")?.trim()?.ifBlank { null }
        check(verificationUrl == null || verificationUrl.startsWith("https://")) {
            "The server returned an invalid verification link."
        }
        val method = payload.optStringOrNull("verification_method")?.trim().orEmpty().ifBlank {
            if (verificationUrl != null) "direct_link" else "magic_link"
        }
        check(method == "magic_link" || method == "email_match" || method == "direct_link") {
            "Unsupported email verification response."
        }
        if (method == "email_match") {
            check(payload.optString("email").trim().equals(email.trim(), ignoreCase = true)) {
                "The server confirmed a different email address."
            }
        }
        ProEmailVerification(
            emailMatched = method == "email_match",
            message = payload.optString("message", "Check your email to verify this CyanBridge account."),
            verificationUrl = verificationUrl,
        )
    }

    /** POST /api/auth/relay/verify-code {code}, then /auth/me must report the email verified. */
    suspend fun verifyEmailCode(code: String): Result<ProAccount> = attempt {
        ensureToken()
        val normalized = normalizeVerificationCode(code)
        require(SIX_DIGITS.matches(normalized)) { "Enter the 6-digit code from your email." }
        val payload = postJson("/api/auth/relay/verify-code", buildJsonObject { put("code", normalized) })
        check(payload.optBoolean("ok", false)) { payload.optString("message", "Invalid code.") }
        val account = fetchAccount().getOrThrow()
        check(account.emailVerified) { "Email not verified yet." }
        account
    }

    // ── Entitlement ──

    /** POST /pro/verify; a non-2xx reply fails with `verify_http_<code>` as on Android. */
    suspend fun verifyEntitlement(request: ProVerifyRequest): Result<ProVerifyAnswer> = attempt {
        val response = transport.execute(
            HttpRequest(
                method = "POST",
                url = endpoint("/pro/verify"),
                headers = jsonHeaders(),
                body = buildJsonObject {
                    put("purchase_token", request.purchaseToken)
                    put("package_name", request.packageName)
                    put("plan", request.plan)
                    put("provider", request.provider)
                    put("platform", request.platform)
                }.toString(),
                connectTimeoutMs = CONNECT_TIMEOUT_MS,
                readTimeoutMs = READ_TIMEOUT_MS,
            ),
        )
        check(response.isSuccessful) { "verify_http_${response.statusCode}" }
        val json = parseJsonObject(response.body.ifBlank { "{}" })
        ProVerifyAnswer(
            active = json.optBoolean("active", false),
            plan = json.optStringOrNull("plan")?.trim()?.ifBlank { null },
            expiresAtMs = json["expires_at_ms"].toLongOrNull(),
            provider = json.optString("provider").trim(),
        )
    }

    /** POST /web-subscribe/cancel {api_token}: cancels at the end of the billing period. */
    suspend fun cancelSubscription(): Result<ProCancelResult> = attempt {
        val token = ensureToken()
        val json = postJson("/web-subscribe/cancel", buildJsonObject { put("api_token", token) })
        ProCancelResult(
            active = json.optBoolean("active", false),
            plan = json.optString("plan").trim().ifBlank { "none" },
            expiresAtMs = json.optLong("expires_at_ms", 0L),
            message = json.optString("message").trim().ifBlank {
                if (json.optBoolean("ok", false)) "Subscription updated" else "Subscription cancel failed"
            },
        )
    }

    // ── Website checkout and trial ──

    /**
     * Creates an Asaas or Paddle checkout session for [plan] on [checkoutPageUrl]'s host and
     * returns its checkout page link, after the same checks as Android (HTTPS page, verified
     * return link, a session link on the checkout page without credentials).
     */
    suspend fun createWebCheckout(
        plan: String,
        provider: BillingProvider,
        returnUrl: String,
        changePlan: Boolean,
        checkoutPageUrl: String = ProCheckoutUrlPolicy.webCheckoutUrl(relayBaseUrl()),
    ): Result<String> = attempt {
        check(provider == BillingProvider.ASAAS || provider == BillingProvider.PADDLE) {
            "Website checkout requires Asaas or Paddle"
        }
        ensureToken()
        check(ProCheckoutUrlPolicy.callbackResultFrom(returnUrl) != null) {
            "Checkout must return through the verified app link"
        }
        val page = checkoutPageUrl.trim()
        check(ProCheckoutUrlPolicy.isHttps(page)) { "Website checkout must use HTTPS" }
        val response = postJsonTo(
            ProCheckoutUrlPolicy.checkoutSessionEndpoint(page),
            buildJsonObject {
                put("plan", plan)
                put("provider", provider.wireName)
                put("return_url", returnUrl)
                put("change_plan", changePlan)
            },
        )
        val checkoutUrl = response.optString("checkout_url").trim()
        check(checkoutUrl.isNotBlank()) { "Checkout session did not return a checkout URL" }
        check(ProCheckoutUrlPolicy.isExpectedCheckoutSessionUrl(page, checkoutUrl)) {
            "Checkout session returned an unexpected checkout URL"
        }
        checkoutUrl
    }

    // ── Models, quota, beta ──

    /**
     * GET /models and /v1/models, merged; the two Live modes always present (server values win); the speech-to-text
     * models of the first list that has them.
     */
    suspend fun fetchModelCatalog(): Result<ProModelCatalog> = attempt {
        val models = linkedMapOf<String, ProModelOption>()
        val liveModes = linkedMapOf<String, ProLiveMode>()
        var pickerNote: String? = null
        var transcriptionModels = emptyList<ProTranscriptionModel>()
        for (path in listOf("/models", "/v1/models")) {
            val json = try {
                getJson(path)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                continue
            }
            if (pickerNote == null) pickerNote = parseModelPickerNote(json)
            parseModels(json).forEach { option -> models.getOrPut(option.id.lowercase()) { option } }
            parseLiveModes(json).forEach { mode -> liveModes.getOrPut(mode.id) { mode } }
            if (transcriptionModels.isEmpty()) transcriptionModels = ProTranscriptionModels.parse(json)
        }
        check(models.isNotEmpty()) { "No models returned by relay" }
        ProModelCatalog(models.values.toList(), resolveLiveModes(liveModes.values.toList()), pickerNote, transcriptionModels)
    }

    /** The first quota answer among GET /pro/quota, /quota, /usage/quota (with and without the model), then POST. */
    suspend fun fetchQuota(model: String): Result<ProQuota> = attempt {
        val encoded = ProCheckoutUrlPolicy.percentEncode(model)
        var lastError: Throwable? = null
        val getPaths = QUOTA_PATHS.map { "$it?model=$encoded" } + QUOTA_PATHS
        for (path in getPaths) {
            try {
                return@attempt parseQuota(getJson(path), model)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                lastError = t
            }
        }
        for (path in QUOTA_PATHS) {
            try {
                return@attempt parseQuota(postJson(path, buildJsonObject { put("model", model) }), model)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("Quota endpoint unavailable")
    }

    suspend fun registerBetaCloudInterest(fields: Map<String, String>): Result<ProBetaSignup> = attempt {
        val payload = buildJsonObject { fields.forEach { (key, value) -> put(key, value) } }
        var lastError: Throwable? = null
        for (path in BETA_PATHS) {
            try {
                val json = postJson(path, payload)
                val accepted = json.optBoolean("accepted", true)
                val count = json["interested_count"].toIntOrNull()
                    ?: json["count"].toIntOrNull()
                    ?: json["total_interested"].toIntOrNull()
                val message = json.optString("message").ifBlank {
                    if (accepted) "Interest registered" else "Interest request rejected"
                }
                return@attempt ProBetaSignup(message, count)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("Beta cloud interest endpoint unavailable")
    }

    /** GET /api/pro/play-offers (short timeout): Play offers and web trials granted to this account. */
    suspend fun fetchCheckoutOffers(): Result<ProCheckoutOffers> = attempt {
        if (credentials.apiToken.isBlank()) return@attempt ProCheckoutOffers()
        val response = transport.execute(
            HttpRequest("GET", endpoint("/api/pro/play-offers"), authHeaders(), null, OFFERS_TIMEOUT_MS, OFFERS_TIMEOUT_MS),
        )
        if (!response.isSuccessful) ProCheckoutOffers() else parseProCheckoutOffers(response.body)
    }

    // ── HTTP ──

    private suspend fun ensureToken(): String {
        val token = credentials.apiToken.trim().ifBlank { fetchAccount().getOrThrow().apiToken.trim() }
        check(token.isNotBlank()) { "Server account token unavailable" }
        return token
    }

    private fun endpoint(path: String): String {
        val base = relayBaseUrl().trim().trimEnd('/')
        require(base.startsWith("http://") || base.startsWith("https://")) {
            "Relay URL must start with http:// or https://"
        }
        return "$base$path"
    }

    private fun authHeaders(): Map<String, String> = buildMap {
        put("Accept", "application/json")
        // Android (ProSubscriptionRelayClient.addLanguageHeader): the relay localizes its texts, and catalog v2 lists
        // the cheap models router as cyanbridge/cheap (older apps get openrouter/free).
        languageTag().trim().takeIf { it.isNotEmpty() }?.let { put("Accept-Language", it) }
        put("X-CyanBridge-Catalog", "2")
        val token = credentials.apiToken.trim()
        if (token.isNotBlank()) put("Authorization", "Bearer $token")
    }

    private fun jsonHeaders(): Map<String, String> =
        authHeaders() + ("Content-Type" to "application/json; charset=utf-8")

    private suspend fun getJson(path: String): JsonObject = execute(
        HttpRequest("GET", endpoint(path), authHeaders(), null, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS),
    )

    private suspend fun postJson(path: String, body: JsonObject): JsonObject = postJsonTo(endpoint(path), body)

    private suspend fun postJsonTo(url: String, body: JsonObject): JsonObject = execute(
        HttpRequest("POST", url, jsonHeaders(), body.toString(), CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS),
    )

    private suspend fun execute(request: HttpRequest): JsonObject {
        val response = transport.execute(request)
        if (!response.isSuccessful) {
            throw IllegalStateException("HTTP ${response.statusCode}: ${response.body}")
        }
        return parseJsonObject(response.body.ifBlank { "{}" })
    }

    companion object {
        /** `model_picker_note` of /models (localized by Accept-Language); null when absent or blank. */
        fun parseModelPickerNote(payload: JsonObject): String? =
            (payload["model_picker_note"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
                ?.trim()?.takeIf { it.isNotEmpty() && it != "null" }

        private const val CONNECT_TIMEOUT_MS = 7000
        private const val READ_TIMEOUT_MS = 15000
        private const val OFFERS_TIMEOUT_MS = 3500
        private val SIX_DIGITS = Regex("^[0-9]{6}$")
        private val QUOTA_PATHS = listOf("/pro/quota", "/quota", "/usage/quota")
        private val BETA_PATHS = listOf(
            "/pro/beta-cloud-interest",
            "/beta-cloud-interest",
            "/pro/beta-cloud/signup",
            "/beta-cloud/signup",
        )
        private const val RELAY_DOWN_HINT =
            "Server may be down or this app may need an update to use the new server address."

        /** Spaces and dashes removed ("123 456", "123-456"), as on Android. */
        fun normalizeVerificationCode(code: String): String =
            code.trim().uppercase().replace(Regex("[\\s-]"), "")

        /** The Live modes Android offers before the server catalog loads. */
        fun defaultLiveModes(): List<ProLiveMode> = listOf(
            liveMode(
                id = "economy",
                label = "Gemini Live Economy",
                description = "Lower-cost conversations. Usage costs 7 quota tokens per Gemini token. Google may use conversations to improve its models.",
                quotaMultiplier = 7,
            ),
            liveMode(
                id = "private",
                label = "Gemini Live Private",
                description = "Conversations are not used to train Google's models under its paid API terms. Standard Pro Live usage pricing applies.",
                quotaMultiplier = 9,
            ),
        )

        /** A short "server unreachable" note for connection failures, null for server answers. */
        fun relayUnavailableHint(error: Throwable?): String? {
            var current = error
            while (current != null) {
                val message = current.message.orEmpty().lowercase()
                if (UNREACHABLE_MARKERS.any { it in message }) return RELAY_DOWN_HINT
                current = current.cause
            }
            return null
        }

        // Android's markers plus the NSURLError descriptions iOS reports.
        private val UNREACHABLE_MARKERS = listOf(
            "failed to connect", "connection refused", "timeout", "timed out", "unreachable",
            "unable to resolve host", "no address associated", "relay unavailable",
            "could not connect", "offline", "network connection was lost", "hostname could not be found",
            "cannot find host", "not connected to the internet",
        )

        private fun liveMode(id: String, label: String, description: String, quotaMultiplier: Int): ProLiveMode {
            val displayLabel = if (Regex("\\d+\\s*[x×]", RegexOption.IGNORE_CASE).containsMatchIn(label)) {
                label
            } else {
                "$label · ${quotaMultiplier}×"
            }
            return ProLiveMode(id, displayLabel, description, quotaMultiplier)
        }

        private fun resolveLiveModes(serverModes: List<ProLiveMode>): List<ProLiveMode> {
            val byId = serverModes.associateBy { it.id.trim().lowercase() }
            return defaultLiveModes().map { fallback -> byId[fallback.id] ?: fallback }
        }

        internal fun parseAccount(payload: JsonObject) = ProAccount(
            apiToken = payload.optString("api_token").trim(),
            email = payload.optString("email").trim(),
            emailVerified = payload.optBoolean("email_verified", false),
            plan = payload.optString("plan").trim().ifBlank { "free" },
            subscriptionStatus = payload.optString("subscription_status").trim().ifBlank { "inactive" },
        )

        private fun parseModels(payload: JsonObject): List<ProModelOption> {
            val out = linkedMapOf<String, ProModelOption>()
            fun read(array: JsonArray?) {
                array?.forEach { item ->
                    when {
                        item is JsonPrimitive && item.isString -> {
                            val id = item.content.trim()
                            if (id.isNotBlank()) out.getOrPut(id.lowercase()) { ProModelOption(id, id, supportsVision = false) }
                        }
                        item is JsonObject -> {
                            val id = listOf("id", "model", "name").map { item.optString(it).trim() }.firstOrNull { it.isNotBlank() }
                                ?: return@forEach
                            val label = listOf("label", "display_name", "name").map { item.optString(it).trim() }
                                .firstOrNull { it.isNotBlank() } ?: id
                            val vision = item["supports_vision"].toBooleanOrNull()
                                ?: item["supportsVision"].toBooleanOrNull()
                                ?: modalitiesContain(item, "image")
                                ?: false
                            val audio = item["supports_audio"].toBooleanOrNull()
                                ?: modalitiesContain(item, "audio")
                                ?: false
                            out.getOrPut(id.lowercase()) { ProModelOption(id, label, vision, audio) }
                        }
                    }
                }
            }
            read(payload.optJsonArray("data"))
            read(payload.optJsonArray("models"))
            read(payload.optJsonObject("result")?.optJsonArray("models"))
            return out.values.toList()
        }

        private fun modalitiesContain(item: JsonObject, expected: String): Boolean? {
            val array = item.optJsonArray("input_modalities") ?: item.optJsonArray("inputModalities") ?: return null
            return array.any { (it as? JsonPrimitive)?.content.equals(expected, ignoreCase = true) }
        }

        private fun parseLiveModes(payload: JsonObject): List<ProLiveMode> {
            val array = payload.optJsonArray("live_modes")
                ?: payload.optJsonArray("liveModes")
                ?: payload.optJsonObject("result")?.optJsonArray("live_modes")
                ?: return emptyList()
            val out = linkedMapOf<String, ProLiveMode>()
            array.forEach { element ->
                val item = element as? JsonObject ?: return@forEach
                val id = item.optString("id").trim().lowercase()
                if (id.isBlank() || out.containsKey(id)) return@forEach
                val multiplier = item["quota_multiplier"].toIntOrNull() ?: item["quotaMultiplier"].toIntOrNull() ?: return@forEach
                if (multiplier < 1) return@forEach
                out[id] = liveMode(
                    id = id,
                    label = item.optString("label").trim().ifBlank { id },
                    description = item.optString("description").trim(),
                    quotaMultiplier = multiplier,
                )
            }
            return out.values.toList()
        }

        private fun parseQuota(payload: JsonObject, fallbackModel: String): ProQuota {
            val remaining = firstInt(payload, "remaining", "remaining_requests", "quota_remaining")
            val limit = firstInt(payload, "limit", "request_limit", "quota_limit")
            val used = firstInt(payload, "used", "used_requests", "quota_used")
            val finalUsed = used ?: if (limit != null && remaining != null) (limit - remaining).coerceAtLeast(0) else 0
            val finalLimit = limit ?: if (used != null && remaining != null) used + remaining else 0
            val finalRemaining = remaining ?: if (finalLimit > 0) (finalLimit - finalUsed).coerceAtLeast(0) else 0
            return ProQuota(
                used = finalUsed,
                limit = finalLimit,
                remaining = finalRemaining,
                resetAtMs = payload["reset_at_ms"].toLongOrNull() ?: payload["resetAtMs"].toLongOrNull() ?: 0L,
                model = payload.optString("model").ifBlank { fallbackModel },
            )
        }

        private fun firstInt(payload: JsonObject, vararg keys: String): Int? =
            keys.firstNotNullOfOrNull { payload[it].toIntOrNull() }
    }
}

/** [runCatching] that lets coroutine cancellation through. */
private inline fun <T> attempt(block: () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (t: Throwable) {
    Result.failure(t)
}

/** Account email rules shared by hosts without android.util.Patterns (Android: ProSubscriptionServerPrefs). */
object ProAccountEmail {
    // Android's Patterns.EMAIL_ADDRESS.
    private val EMAIL = Regex(
        "[a-zA-Z0-9+._%\\-]{1,256}@[a-zA-Z0-9][a-zA-Z0-9\\-]{0,64}(\\.[a-zA-Z0-9][a-zA-Z0-9\\-]{0,25})+",
    )

    fun normalize(email: String?): String = email?.trim()?.lowercase().orEmpty()

    /** Relay placeholder accounts (`relay_…`, `@cyanbridge.placeholder`) are not usable emails. */
    fun isUsable(email: String?): Boolean {
        val normalized = normalize(email)
        if (normalized.isBlank()) return false
        if (normalized.startsWith("relay_")) return false
        if (normalized.endsWith("@cyanbridge.placeholder")) return false
        return EMAIL.matches(normalized)
    }

    fun sanitize(email: String?): String = normalize(email).let { if (isUsable(it)) it else "" }
}
