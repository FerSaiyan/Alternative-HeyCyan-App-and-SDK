package com.fersaiyan.cyanbridge.ai.live

/** Session lifecycle policy independent of the local voice-action experiment. */
internal object GeminiLiveSessionPolicy {
    /** Starts only once Gemini's server has completed a model turn. */
    const val POST_RESPONSE_IDLE_MS = com.fersaiyan.cyanbridge.shared.live.GeminiLiveViewModel.POST_RESPONSE_IDLE_MS

    /** The old Free/Economy proxy can debit a daily session allowance; do not silently renew it. */
    const val METERED_SESSION_LIMIT_MS = 5L * 60L * 1_000L

    /**
     * Only the old proxy session (older servers) needs a new user action after it ends; direct
     * tokens (every mode) renew each window with a new token.
     */
    fun requiresExplicitRestart(config: LiveTokenConfig): Boolean = config.viaProxy

    /** The image cap of a session: the token's, else 20 (the old proxy closes after its tenth). */
    fun imageLimit(config: LiveTokenConfig?): Int = when {
        config == null -> DEFAULT_IMAGES_PER_SESSION
        config.maxImagesPerSession > 0 -> config.maxImagesPerSession
        config.viaProxy -> PROXY_IMAGES_PER_SESSION
        else -> DEFAULT_IMAGES_PER_SESSION
    }

    /** A window that Google closed because its token expired (renew it at once, no backoff). */
    fun closedForExpiry(code: Int?, reason: String?, expiresAtMs: Long, nowMs: Long): Boolean =
        nowMs >= expiresAtMs - EXPIRY_SLACK_MS ||
            (code == 1011 && reason.orEmpty().contains("expired", ignoreCase = true))

    /** A short reason for a renewal after a non-expiry socket failure (the server cools that key down). */
    fun connectError(code: Int?, reason: String?): String =
        listOfNotNull(code?.let { "close $it" }, reason?.trim()?.takeIf { it.isNotEmpty() }?.take(120))
            .joinToString(": ").ifBlank { "socket failed" }

    const val DEFAULT_IMAGES_PER_SESSION = 20
    const val PROXY_IMAGES_PER_SESSION = 10

    /** Rotate to the next window this long before the token expires. */
    const val RENEW_LEAD_MS = 15_000L

    /**
     * Fetch the next window's token this long before the current one expires, so the rotation
     * ([RENEW_LEAD_MS]) does not wait for the relay (the token route takes about 0.35-0.6 s). The
     * relay accepts a renewal at any time before the window's end plus its grace; a later prefetch
     * loses less of each window and is discarded as stale (forfeiting a paid window's pre-charge)
     * less often.
     */
    const val RENEWAL_PREFETCH_LEAD_MS = 25_000L

    /**
     * A minted token must open its socket within 60 s (Google's newSessionExpireTime). A
     * prefetched token older than this (from its request) is replaced by a fresh one.
     */
    const val PREFETCHED_TOKEN_MAX_AGE_MS = 50_000L

    fun renewalPrefetchDelayMs(expiresAtMs: Long, nowMs: Long): Long =
        (expiresAtMs - RENEWAL_PREFETCH_LEAD_MS - nowMs).coerceAtLeast(0L)

    fun prefetchedTokenUsable(requestedAtMs: Long, nowMs: Long): Boolean =
        nowMs - requestedAtMs in 0..PREFETCHED_TOKEN_MAX_AGE_MS
    private const val EXPIRY_SLACK_MS = 2_000L
}

/** What a refused Live token request means for the user (start) and for a running session (renewal). */
internal object GeminiLiveTokenFailures {
    sealed interface Renewal {
        /** Ask again after a backoff: the network, or the server still billing the last turn (409 live_usage_busy). */
        object Retry : Renewal

        /** The session ends with this announcement. */
        data class End(val announcement: GeminiLiveAnnouncement) : Renewal
    }

    /** The spoken notice for a refused start. */
    fun announcement(errorCode: String?, plan: String? = null): GeminiLiveAnnouncement = when (errorCode) {
        "live_quota_exhausted" -> GeminiLiveAnnouncement.quotaExhausted(plan)
        "live_concurrent_session" -> GeminiLiveAnnouncement.PRIVATE_SESSION_BUSY
        "live_rate_limited" -> GeminiLiveAnnouncement.PRIVATE_RATE_LIMITED
        "live_free_queued" -> GeminiLiveAnnouncement.FREE_BUSY
        "live_free_daily_limit" -> GeminiLiveAnnouncement.FREE_DAILY_LIMIT_REACHED
        else -> GeminiLiveAnnouncement.GENERIC_FAILURE
    }

    fun renewal(error: Throwable, attempt: Int, plan: String? = null): Renewal {
        val code = (error as? LiveTokenRequestException)?.errorCode
        val transient = code == "live_usage_busy" || (code == null && error.isNetworkFailure()) ||
            (error as? LiveTokenRequestException)?.httpStatus?.let { it >= 500 } == true
        if (transient && attempt < MAX_RENEWAL_ATTEMPTS) return Renewal.Retry
        return Renewal.End(
            when (code) {
                "live_free_queued" -> GeminiLiveAnnouncement.FREE_BUSY
                "live_quota_exhausted" -> GeminiLiveAnnouncement.quotaExhausted(plan)
                "live_free_daily_limit" -> GeminiLiveAnnouncement.FREE_DAILY_LIMIT_REACHED
                else -> GeminiLiveAnnouncement.SESSION_ENDED
            },
        )
    }

    private fun Throwable.isNetworkFailure(): Boolean =
        generateSequence(this) { it.cause }.any { it is java.io.IOException }

    const val MAX_RENEWAL_ATTEMPTS = 5
}
