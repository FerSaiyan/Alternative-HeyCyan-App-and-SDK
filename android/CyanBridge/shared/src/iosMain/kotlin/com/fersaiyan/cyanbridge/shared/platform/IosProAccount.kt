package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.shared.ai.CliRelayBackend
import com.fersaiyan.cyanbridge.shared.ai.DEFAULT_RELAY_URL
import com.fersaiyan.cyanbridge.shared.ai.RelaySettings
import com.fersaiyan.cyanbridge.shared.ai.RelayTicket
import com.fersaiyan.cyanbridge.shared.billing.BillingProvider
import com.fersaiyan.cyanbridge.shared.billing.ProAccount
import com.fersaiyan.cyanbridge.shared.billing.ProAccountCredentials
import com.fersaiyan.cyanbridge.shared.billing.ProAccountEmail
import com.fersaiyan.cyanbridge.shared.billing.ProAccountPlatform
import com.fersaiyan.cyanbridge.shared.billing.ProAccountRelayClient
import com.fersaiyan.cyanbridge.shared.billing.ProBetaSignup
import com.fersaiyan.cyanbridge.shared.billing.ProCancelResult
import com.fersaiyan.cyanbridge.shared.billing.ProCheckoutUrlPolicy
import com.fersaiyan.cyanbridge.shared.billing.ProDonation
import com.fersaiyan.cyanbridge.shared.billing.ProDonationStatus
import com.fersaiyan.cyanbridge.shared.billing.ProEmailVerification
import com.fersaiyan.cyanbridge.shared.billing.ProEntitlementStatus
import com.fersaiyan.cyanbridge.shared.billing.ProEntitlementStore
import com.fersaiyan.cyanbridge.shared.billing.ProLiveModelChoice
import com.fersaiyan.cyanbridge.shared.billing.ProLiveMode
import com.fersaiyan.cyanbridge.shared.billing.ProModelCatalog
import com.fersaiyan.cyanbridge.shared.billing.ProQuota
import com.fersaiyan.cyanbridge.shared.billing.ProSettingsStore
import com.fersaiyan.cyanbridge.shared.billing.ProSettingsToggles
import com.fersaiyan.cyanbridge.shared.billing.ProTrialActivation
import com.fersaiyan.cyanbridge.shared.billing.ProVerifyRequest
import com.fersaiyan.cyanbridge.shared.billing.isActiveLocally
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.ProPrefs
import com.fersaiyan.cyanbridge.shared.settings.AgentProviderType
import com.fersaiyan.cyanbridge.shared.settings.LocalizedPromptDefaults
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import platform.Foundation.NSThread
import platform.Foundation.NSUUID
import platform.UIKit.UIDevice

/**
 * THE switch for every purchase surface of the iOS app: plan choice, free trial, the Asaas/Paddle
 * website checkout, "Change plan" and "I already paid — check again". App Store review may require
 * turning it off (guideline 3.1.1: digital subscriptions sold inside an iOS app must use In-App
 * Purchase). With it off the app still signs in to a Pro account bought elsewhere (3.1.3(b)) and
 * shows its status, models and quota, and can cancel it. Google Play billing and donations are
 * never offered on iOS.
 */
internal const val IOS_WEB_CHECKOUT_ENABLED = true

/** The Android application id, sent as `package_name` to /pro/verify like the Android app does. */
private const val ANDROID_PACKAGE_NAME = "com.fersaiyan.cyanbridge"
private const val TAG = "IosProAccount"

/**
 * This device's relay account token, in the Keychain (IosSecurityBridgeImpl: service
 * com.cyanbridge.vault, kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly). The account email
 * lives in the plain Pro server preferences, as on Android.
 */
internal object IosProAccountCredentials : ProAccountCredentials {
    private const val KEYCHAIN_ACCOUNT = "pro_api_token"
    private var cached: String? = null

    override var apiToken: String
        get() = cached ?: IosSecurityRegistry.bridge?.keychainGet(KEYCHAIN_ACCOUNT)?.toKotlinBytes()?.decodeToString()
            .orEmpty().trim().also { if (it.isNotBlank()) cached = it }
        set(value) {
            val token = value.trim()
            val bridge = IosSecurityRegistry.bridge
            val saved = when {
                bridge == null -> false
                token.isBlank() -> {
                    bridge.keychainDelete(KEYCHAIN_ACCOUNT)
                    true
                }
                else -> bridge.keychainSet(KEYCHAIN_ACCOUNT, token.encodeToByteArray().toNSData())
            }
            check(saved) { "Unable to securely store the server account token" }
            cached = token
        }

    override fun onAccount(account: ProAccount) {
        if (!ProAccountEmail.isUsable(account.email)) return
        IosProAccountPlatform.setAccountEmail(account.email)
        if (account.emailVerified) IosProAccountPlatform.setVerifiedAccountEmail(account.email)
    }
}

/**
 * The Pro account services on iOS for the shared ProSubscriptionViewModel and
 * ProSubscriptionSettingsViewModel: the entitlement in the shared Pro preferences, the token in
 * the Keychain and the relay through [ProAccountRelayClient] (NSURLSession). Server calls block
 * their caller (the ViewModels run them on Dispatchers.IO), with a 30 s limit.
 */
internal object IosProAccountPlatform : ProAccountPlatform {
    private const val CALL_TIMEOUT_MS = 30_000L
    private const val PURCHASES_OFF = "Purchases are not available in the iOS app. Sign in with the email of an existing Pro subscription instead."

    val relayBaseUrl: String get() = DEFAULT_RELAY_URL
    val client = ProAccountRelayClient(PlatformHttpTransport(), IosProAccountCredentials, ::platformLanguageTag) { relayBaseUrl }

    override val entitlement = object : ProEntitlementStore {
        private val prefs = ProPrefs.Subscription
        override var isSubscribed: Boolean
            get() = prefs.isSubscribed.get()
            set(value) = prefs.isSubscribed.set(value)
        override var plan: String
            get() = prefs.plan.get()
            set(value) = prefs.plan.set(value)
        override var expiresAt: Long
            get() = prefs.expiresAt.get()
            set(value) = prefs.expiresAt.set(value)
        override var purchaseToken: String
            get() = prefs.purchaseToken.get().orEmpty()
            set(value) = prefs.purchaseToken.set(value)
        override var provider: String
            get() = prefs.provider.get()
            set(value) = prefs.provider.set(value)
        override var lastVerifiedAt: Long
            get() = prefs.lastVerifiedAt.get()
            set(value) = prefs.lastVerifiedAt.set(value)

        override fun clear(provider: String, clearPurchaseToken: Boolean) {
            isSubscribed = false
            plan = "none"
            expiresAt = 0L
            this.provider = provider
            lastVerifiedAt = platformCurrentTimeMillis()
            if (clearPurchaseToken) prefs.purchaseToken.set(null)
        }
    }

    /** Pro is active locally and this device holds the account token the relay needs. */
    val isSignedInAndActive: Boolean
        get() = entitlement.isActiveLocally() && apiToken().isNotBlank()

    override fun localStatus(): ProEntitlementStatus {
        val now = platformCurrentTimeMillis()
        val subscribed = entitlement.isSubscribed
        val expiresAt = entitlement.expiresAt
        val message = when {
            !subscribed -> "No active subscription"
            expiresAt in 1..now -> "Subscription expired"
            else -> "Subscription active (local status)"
        }
        return ProEntitlementStatus(entitlement.isActiveLocally(now), entitlement.plan, expiresAt, message)
    }

    /** Android's ProSubscriptionVerifier.verifyNow; iOS has no debug strict mode, so a null [strict] is false. */
    override fun verifyNow(strict: Boolean?, applyActivationRouting: Boolean): ProEntitlementStatus {
        val strictMode = strict ?: false
        val base = localStatus()
        val purchaseToken = entitlement.purchaseToken.trim()
        if (apiToken().isBlank() && purchaseToken.isBlank()) {
            if (strictMode && base.active) return strictFailure("Verification required (no Pro account on this device)", base.plan)
            entitlement.lastVerifiedAt = platformCurrentTimeMillis()
            return base.copy(message = "Using local status (no Pro account on this device)")
        }
        val request = ProVerifyRequest(
            purchaseToken = purchaseToken,
            packageName = ANDROID_PACKAGE_NAME,
            plan = entitlement.plan,
            provider = entitlement.provider,
            platform = "ios",
        )
        return blocking { client.verifyEntitlement(request) }.fold(
            onSuccess = { answer ->
                val plan = answer.plan ?: entitlement.plan
                val expires = answer.expiresAtMs ?: entitlement.expiresAt
                entitlement.isSubscribed = answer.active
                entitlement.plan = plan
                entitlement.expiresAt = expires
                entitlement.provider = if (answer.provider == "google_play") "play_billing" else "server_verified"
                entitlement.lastVerifiedAt = platformCurrentTimeMillis()
                if (answer.active && (!base.active || applyActivationRouting)) applyActivationRouting()
                ProEntitlementStatus(answer.active, plan, expires, if (answer.active) "Subscription verified" else "Subscription inactive")
            },
            onFailure = { error ->
                PlatformLogger.w(TAG, "Pro verification failed: ${error.message}")
                if (strictMode && base.active) return strictFailure("Verification failed: ${error.message}", base.plan)
                entitlement.lastVerifiedAt = platformCurrentTimeMillis()
                base.copy(message = "Verification failed, using local status: ${error.message}")
            },
        )
    }

    private fun strictFailure(message: String, fallbackPlan: String): ProEntitlementStatus {
        val plan = fallbackPlan.ifBlank { "none" }
        entitlement.isSubscribed = false
        entitlement.expiresAt = 0L
        entitlement.plan = plan
        entitlement.provider = "verification_required"
        entitlement.lastVerifiedAt = platformCurrentTimeMillis()
        return ProEntitlementStatus(false, plan, 0L, message)
    }

    override fun forceStrictVerification(): Boolean = false

    /** Pro becomes the AI provider (Settings ▸ AI provider), as Android does after an activation. */
    override fun applyActivationRouting(): String {
        val pro = AgentProviderType.PRO_SUBSCRIPTION.name
        val wasPro = AppPrefs.SharedSettings.providerType.get() == pro
        AppPrefs.SharedSettings.providerType.set(pro)
        return if (wasPro) "" else "Switched provider to Pro Subscription"
    }

    override fun hasVerifyUrl(): Boolean = true
    override fun isWebCheckoutEnabled(): Boolean = IOS_WEB_CHECKOUT_ENABLED
    override fun relayConfigured(): Boolean = true
    override fun relayUnavailableHint(error: Throwable): String? = ProAccountRelayClient.relayUnavailableHint(error)

    // ── Account email (ProPrefs.Server, as on Android) ──

    override fun accountEmail(): String = ProAccountEmail.sanitize(ProPrefs.Server.accountEmail.get())

    override fun setAccountEmail(email: String) {
        val value = ProAccountEmail.sanitize(email)
        val verified = ProAccountEmail.sanitize(ProPrefs.Server.verifiedAccountEmail.get())
        if (value.isBlank()) ProPrefs.Server.accountEmail.set("") else ProPrefs.Server.accountEmail.set(value)
        if (value != verified) ProPrefs.Server.verifiedAccountEmail.set("")
    }

    override fun normalizeAccountEmail(raw: String): String = ProAccountEmail.normalize(raw)
    override fun isValidAccountEmail(email: String): Boolean = ProAccountEmail.isUsable(email)

    override fun isAccountEmailVerified(email: String): Boolean {
        val verified = ProAccountEmail.sanitize(ProPrefs.Server.verifiedAccountEmail.get())
        return verified.isNotBlank() && ProAccountEmail.normalize(email) == verified
    }

    override fun setVerifiedAccountEmail(email: String) {
        val value = ProAccountEmail.sanitize(email)
        ProPrefs.Server.verifiedAccountEmail.set(value)
        ProPrefs.Server.accountEmail.set(value)
    }

    override fun apiToken(): String = IosProAccountCredentials.apiToken

    // ── Relay account ──

    override fun fetchAccount(): Result<ProAccount> = blocking { client.fetchAccount() }

    override fun requestEmailVerification(email: String): Result<ProEmailVerification> =
        blocking { client.requestEmailVerification(email) }

    override fun verifyEmailCode(code: String): Result<Unit> = blocking { client.verifyEmailCode(code) }.map { }

    override fun cancelSubscription(): Result<ProCancelResult> = blocking { client.cancelSubscription() }

    /** Asaas or Paddle website checkout (behind [IOS_WEB_CHECKOUT_ENABLED]); never Google Play. */
    override fun createWebCheckout(plan: String, provider: BillingProvider, changePlan: Boolean): Result<String> {
        if (!IOS_WEB_CHECKOUT_ENABLED) return Result.failure(IllegalStateException(PURCHASES_OFF))
        // Same verified HTTPS return link Android sends (the relay may require it). Without
        // Associated Domains iOS does not open it in the app: the browser closing triggers the check.
        val returnUrl = ProCheckoutUrlPolicy.createVerifiedCallbackUrl(NSUUID().UUIDString)
        return blocking { client.createWebCheckout(plan, provider, returnUrl, changePlan) }
    }

    override fun activateTrial(email: String): ProTrialActivation {
        if (!IOS_WEB_CHECKOUT_ENABLED) return ProTrialActivation(ok = false, message = PURCHASES_OFF, expiresAtMs = 0L, plan = "none")
        return blocking { client.activateTrial(email) }.getOrThrow()
    }

    /** "Pro subscription not found" ▸ Send logs: a short report to the relay's /logs/submit. */
    override suspend fun sendRestoreFailureLogs(email: String): Result<String> = runCatching {
        val device = UIDevice.currentDevice
        val status = localStatus()
        val payload = buildJsonObject {
            put("issue_type", "pro_subscription_restore_failed")
            put("description", "iOS user tried to restore an existing Pro subscription, but no active subscription was found after email verification.")
            put("contact_email", email)
            put("logs", PlatformLogger.recentLogs())
            put("device_info", "${device.model} · ${device.systemName} ${device.systemVersion}")
            put("extra_info", "Local active=${status.active} plan=${status.plan} provider=${entitlement.provider}")
        }.toString()
        val response = PlatformHttpClient().post(
            "$relayBaseUrl/logs/submit",
            payload,
            mapOf("Content-Type" to "application/json; charset=utf-8"),
        )
        check(response.isSuccessful) { "HTTP ${response.statusCode}" }
        runCatching {
            val json = com.fersaiyan.cyanbridge.shared.json.parseJsonObject(response.body)
            listOf("log_id", "id", "reference").firstNotNullOfOrNull { key ->
                (json[key] as? kotlinx.serialization.json.JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
            }
        }.getOrNull() ?: "sent"
    }

    // ── Donations: not offered on iOS ──

    override fun createDonation(amount: String, email: String): ProDonation =
        throw UnsupportedOperationException("Donations are not available in the iOS app.")

    override fun checkDonation(donation: ProDonation): ProDonationStatus =
        ProDonationStatus(confirmed = false, message = "Donations are not available in the iOS app.")

    override fun pendingDonation(): ProDonation? = null
    override fun isAwaitingDonationReturn(): Boolean = false
    override fun setAwaitingDonationReturn(awaiting: Boolean) = Unit
    override fun clearDonation() = Unit

    // ── Models, quota, beta ──

    override fun fetchQuota(model: String): Result<ProQuota> = blocking { client.fetchQuota(model) }

    /** Also caches which models hear audio, for spoken glasses questions ([IosProSpokenModels]). */
    override fun fetchModelCatalog(): Result<ProModelCatalog> =
        blocking { client.fetchModelCatalog() }.onSuccess(IosProSpokenModels::save)

    override fun registerBetaCloudInterest(): Result<ProBetaSignup> = blocking {
        client.registerBetaCloudInterest(
            mapOf(
                "installation_id" to installationId(),
                "package_name" to ANDROID_PACKAGE_NAME,
                "plan" to entitlement.plan,
                "provider" to entitlement.provider,
                "requests_model" to IosProSettingsStore.requestsModel,
                "platform" to "ios",
            ),
        )
    }

    /** Signs this device out: forgets the token, the verified email and the local entitlement. */
    fun signOut() {
        runCatching { IosProAccountCredentials.apiToken = "" }
            .onFailure { PlatformLogger.w(TAG, "Could not remove the account token: ${it.message}") }
        ProPrefs.Server.verifiedAccountEmail.set("")
        entitlement.clear(provider = "signed_out", clearPurchaseToken = true)
    }

    private fun installationId(): String {
        val current = ProPrefs.Feedback.installationId.get().trim()
        if (current.isNotBlank()) return current
        return NSUUID().UUIDString.lowercase().also { ProPrefs.Feedback.installationId.set(it) }
    }

    /** Runs a relay call to completion on the calling (background) thread. */
    private fun <T> blocking(call: suspend () -> Result<T>): Result<T> {
        if (NSThread.currentThread.isMainThread) PlatformLogger.w(TAG, "Pro server call on the main thread")
        return try {
            runBlocking { withTimeout(CALL_TIMEOUT_MS) { call() } }
        } catch (e: TimeoutCancellationException) {
            Result.failure(IllegalStateException("Relay request timeout", e))
        }
    }
}

/** The Pro settings screen's preferences on iOS (the shared Pro preference files). */
internal object IosProSettingsStore : ProSettingsStore {
    private const val DEFAULT_MODEL = "auto"
    private const val MAX_SYSTEM_PROMPT_CHARS = 4000

    override fun loadToggles(): ProSettingsToggles {
        val s = ProPrefs.Settings
        return ProSettingsToggles(
            cloudSync = s.cloudSync.get(),
            prioritySupport = s.prioritySupport.get(),
            pluginRewards = s.pluginRewards.get(),
            earlyAccessDevices = s.earlyAccessDevices.get(),
            backupFrequencyIndex = s.backupFrequencyIndex.get(),
            supportChannelIndex = s.supportChannelIndex.get(),
        )
    }

    override fun saveToggles(toggles: ProSettingsToggles) {
        val s = ProPrefs.Settings
        s.cloudSync.set(toggles.cloudSync)
        s.prioritySupport.set(toggles.prioritySupport)
        s.pluginRewards.set(toggles.pluginRewards)
        s.earlyAccessDevices.set(toggles.earlyAccessDevices)
        s.backupFrequencyIndex.set(toggles.backupFrequencyIndex)
        s.supportChannelIndex.set(toggles.supportChannelIndex)
    }

    private fun normalize(model: String?): String = model.orEmpty().trim().substringBefore(" · ").trim().ifBlank { DEFAULT_MODEL }

    override var requestsModel: String
        get() = normalize(ProPrefs.Ai.requestsModel.get())
        set(value) = ProPrefs.Ai.requestsModel.set(normalize(value))

    /**
     * Android 2.6.0 (ProSubscriptionAiPrefs): glasses photo/voice questions, transcription and tasks all use the
     * Non-live model, stored as the requests model. There is no separate Questions or Tasks model any more.
     */
    val questionsModel: String get() = requestsModel

    /** Settings ▸ Pro ▸ "Use my memory with cloud models" (off by default). */
    override var memoryForCloud: Boolean
        get() = ProPrefs.Ai.memoryForCloud.get()
        set(value) = ProPrefs.Ai.memoryForCloud.set(value)

    /** The saved instructions, or the default ones in the app language. */
    override var systemPrompt: String
        get() = ProPrefs.Ai.systemPrompt.get().orEmpty().trim()
            .takeUnless(LocalizedPromptDefaults::isDefaultSystemPrompt)
            ?.take(MAX_SYSTEM_PROMPT_CHARS)
            ?: LocalizedPromptDefaults.systemPrompt(platformLanguageTag())
        set(value) = ProPrefs.Ai.systemPrompt.set(value.take(MAX_SYSTEM_PROMPT_CHARS))

    override fun resetSystemPrompt() = ProPrefs.Ai.systemPrompt.set(null)

    override var liveEconomy: Boolean
        get() = AssistantPrefs.GeminiLive.proEconomy.get()
        set(value) = AssistantPrefs.GeminiLive.proEconomy.set(value)

    override fun defaultLiveModes(): List<ProLiveMode> = ProAccountRelayClient.defaultLiveModes()

    /** Model for photo questions: the Non-live model, or the relay's default for "auto" (a Live id never answers a photo). */
    val imageQuestionsModel: String?
        get() = questionsModel.takeUnless { ProLiveModelChoice.isLiveModel(it) || it.equals(DEFAULT_MODEL, ignoreCase = true) }
}

/**
 * Relay settings of the iOS app: the public relay, the app language and, while Pro is active on
 * this device or glasses questions use free cloud ([IosFreeCloud], counted on the relay account),
 * `Authorization: Bearer <token>` and the Pro instructions (Android: AndroidRelaySettings).
 */
internal object IosRelaySettings : RelaySettings {
    override val baseUrl: String get() = IosProAccountPlatform.relayBaseUrl
    override val backend: CliRelayBackend? get() = null
    override val systemPrompt: String?
        get() = if (IosProAccountPlatform.isSignedInAndActive || IosFreeCloud.isActive) IosProSettingsStore.systemPrompt else null

    override val headers: Map<String, String>
        get() = buildMap {
            platformLanguageTag().takeIf { it.isNotBlank() }?.let { put("Accept-Language", it) }
            // Pro, or free cloud questions (counted on this account's free allowance, IosFreeCloud).
            if (IosProAccountPlatform.entitlement.isActiveLocally() || IosFreeCloud.isActive) {
                val token = IosProAccountPlatform.apiToken()
                if (token.isNotBlank()) put("Authorization", "Bearer $token")
            }
        }

    /** Replies stream (spoken answers start with their first sentence); older servers answer with JSON (Android 2.6.0). */
    override val streamReplies: Boolean get() = true

    /** The ticket [IosRelayPrepare] fetched while the question was being recorded, if still valid. */
    override fun takeReplyHeaders(): Map<String, String> =
        IosRelayPrepare.takeTicket()?.let { mapOf(IosRelayPrepare.TICKET_HEADER to it) } ?: emptyMap()

    /** A reply's chained ticket goes where [IosRelayPrepare] keeps its own, for the next reply request. */
    override fun offerReplyTicket(ticket: RelayTicket) = IosRelayPrepare.offerTicket(ticket.value, ticket.expiresAtMs)

    /** Free cloud: a continued turn sends the last free answer's follow-up token, so the relay doesn't count it. */
    override fun followUpHeaders(continued: Boolean): Map<String, String> =
        com.fersaiyan.cyanbridge.shared.ai.FreeCloudFollowup.headers(continued, platformCurrentTimeMillis())

    override fun offerFollowUpToken(token: RelayTicket) = com.fersaiyan.cyanbridge.shared.ai.FreeCloudFollowup.offer(token)
}

/** Settings ▸ AI provider is Pro and this device holds an active Pro account: chats and glasses questions go to the relay. */
internal object IosProRouting {
    val isActive: Boolean
        get() = AppPrefs.SharedSettings.providerType.get() == AgentProviderType.PRO_SUBSCRIPTION.name &&
            IosProAccountPlatform.isSignedInAndActive
}
