package com.fersaiyan.cyanbridge.ai.router

import android.content.Context
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.shared.ai.RelayErrorClassifier
import com.fersaiyan.cyanbridge.shared.ai.RelayErrorClassifier.Kind
import com.fersaiyan.cyanbridge.shared.localmodels.FreeCloudFallback

/** Android text for [RelayErrorClassifier]'s verdict. */
object RelayErrorLocalizer {
    @Volatile
    private var lastFreeLimitOfferAtMs = 0L

    /**
     * Every relay failure a glasses question speaks passes here. Today's free cloud questions used up: the relay's own
     * sentence (already in the user's language) is spoken, and the download/trial offer appears (once per failure).
     */
    fun localizedMessage(context: Context, throwable: Throwable): String {
        val error = RelayErrorClassifier.classify(throwable)
        // A weak phone that chose free cloud questions: its own model answers from now on, no download offer.
        if (error.kind == Kind.FREE_CLOUD_DAILY_LIMIT && FreeCloudRoute.onDailyLimit(context)) {
            return context.getString(R.string.relay_free_cloud_limit_local, FreeCloudFallback.DAILY_FREE_QUESTIONS)
        }
        if (error.kind == Kind.FREE_CLOUD_DAILY_LIMIT) {
            val now = System.currentTimeMillis()
            if (now - lastFreeLimitOfferAtMs > FREE_LIMIT_OFFER_DEBOUNCE_MS) {
                lastFreeLimitOfferAtMs = now
                val activity = runCatching {
                    com.fersaiyan.cyanbridge.ai.questions.GlassesQuestions.get(context).host?.activity
                }.getOrNull()
                FreeCloudOffer.onLimitReached(context.applicationContext, activity)
            }
        }
        return when (error.kind) {
            Kind.FREE_CLOUD_DAILY_LIMIT -> error.argument.ifBlank {
                context.getString(R.string.relay_free_cloud_daily_limit, FreeCloudFallback.DAILY_FREE_QUESTIONS)
            }
            Kind.QUOTA_EXHAUSTED -> context.getString(R.string.relay_quota_exhausted, error.argument)
            Kind.SUBSCRIPTION_REQUIRED -> context.getString(R.string.relay_subscription_required)
            Kind.AUTHENTICATION_REQUIRED -> context.getString(R.string.relay_authentication_required)
            Kind.GENERIC -> context.getString(R.string.relay_error_generic, error.argument)
        }
    }

    fun isQuotaError(throwable: Throwable): Boolean = RelayErrorClassifier.isQuotaError(throwable)

    private const val FREE_LIMIT_OFFER_DEBOUNCE_MS = 10_000L
}
