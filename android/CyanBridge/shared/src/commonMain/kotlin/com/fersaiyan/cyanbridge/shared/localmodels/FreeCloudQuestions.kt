package com.fersaiyan.cyanbridge.shared.localmodels

/**
 * When the free cloud download/trial offer appears (Android: app ai/router/FreeCloudOffer; iOS: IosFreeCloudOffer).
 * Whether a question uses free cloud is [FreeCloudFallback.routes]; the relay counts the questions (10 per UTC day,
 * follow-ups not counted: shared/ai/FreeCloudFollowup).
 */
object FreeCloudQuestions {
    /** How long after an offer at the daily limit another refused question may bring it again. */
    const val LIMIT_OFFER_DEBOUNCE_MS = 10_000L

    /**
     * The offer appears with the first free cloud question of a (local) day: only without a usable local model
     * ([FreeCloudFallback.showsOffer]) and not when it was already shown on [today] ([lastOfferDay]).
     */
    fun offerDueOnFreeQuestion(readiness: LocalModelReadiness?, lastOfferDay: String, today: String): Boolean =
        FreeCloudFallback.showsOffer(readiness) && lastOfferDay != today

    /** The offer at the limit, at most once per [LIMIT_OFFER_DEBOUNCE_MS] ([lastOfferAtMs] 0: never shown). */
    fun limitOfferDue(nowMs: Long, lastOfferAtMs: Long): Boolean = nowMs - lastOfferAtMs > LIMIT_OFFER_DEBOUNCE_MS
}
