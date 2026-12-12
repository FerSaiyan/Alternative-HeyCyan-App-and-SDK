package com.fersaiyan.cyanbridge.agent

import android.content.Context
import android.util.Log
import com.android.billingclient.api.ProductDetails
import com.fersaiyan.cyanbridge.ai.router.AiProviderPrefs
import com.fersaiyan.cyanbridge.shared.billing.ProCheckoutOffers
import com.fersaiyan.cyanbridge.shared.billing.ProPeriodUnit
import com.fersaiyan.cyanbridge.shared.billing.ProPlayOfferGrant
import com.fersaiyan.cyanbridge.shared.billing.ProStoreTrial
import com.fersaiyan.cyanbridge.shared.billing.parseProCheckoutOffers
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Which Google Play offer a Pro purchase uses. Each plan may name two free-trial offers:
 * a trial offer whose eligibility Play decides (Play lists it only for eligible buyers), and a
 * promotional offer whose eligibility the server decides (Play lists it for everyone, so it is
 * used only while GET /api/pro/play-offers grants it, see [CheckoutOffersClient]). Anything else buys the configured base plan.
 */
object PlayOfferSelection {

    /** One phase of an offer's price, copied from Play's ProductDetails. */
    data class Phase(
        val priceMicros: Long,
        val formattedPrice: String,
        val billingPeriod: String,
        val billingCycleCount: Int,
        val infiniteRecurring: Boolean,
    )

    /** An offer Play returned for the plan's base plan. */
    data class PlayOffer(val offerId: String, val phases: List<Phase>)

    /** The offer to buy, and the free trial it starts with (null for the base-plan path). */
    data class Choice(val offer: PlaySubscriptionCatalog.SubscriptionOffer, val trial: ProStoreTrial?)

    fun select(
        entry: PlaySubscriptionCatalog.SubscriptionOffer,
        playOffers: List<PlayOffer>,
        grants: List<ProPlayOfferGrant>,
        nowMs: Long,
    ): Choice {
        entry.promoOfferId?.let { promoId ->
            val granted = grants.any {
                it.plan == entry.plan && it.productId == entry.productId && it.basePlanId == entry.basePlanId &&
                    it.offerId == promoId && it.endsAtMs > nowMs
            }
            if (granted) trialChoice(entry, playOffers, promoId, gift = true)?.let { return it }
        }
        entry.trialOfferId?.let { trialId -> trialChoice(entry, playOffers, trialId, gift = false)?.let { return it } }
        return Choice(entry, null)
    }

    private fun trialChoice(
        entry: PlaySubscriptionCatalog.SubscriptionOffer,
        playOffers: List<PlayOffer>,
        offerId: String,
        gift: Boolean,
    ): Choice? {
        val offer = playOffers.firstOrNull { it.offerId == offerId } ?: return null
        val trial = trialTerms(offer.phases, gift) ?: return null
        return Choice(entry.copy(offerId = offerId), trial)
    }

    /**
     * A free first phase followed directly by the recurring price; null for anything else (an
     * intro discount, several steps), which this app does not describe or sell as a trial.
     */
    fun trialTerms(phases: List<Phase>, gift: Boolean): ProStoreTrial? {
        if (phases.size != 2) return null
        val (free, recurring) = phases
        if (free.priceMicros != 0L || recurring.priceMicros <= 0L || !recurring.infiniteRecurring) return null
        val (count, unit) = parsePeriod(free.billingPeriod) ?: return null
        val cycles = free.billingCycleCount.coerceAtLeast(1)
        val recurringUnit = parsePeriod(recurring.billingPeriod)?.takeIf { it.first == 1 }?.second
        return ProStoreTrial(count * cycles, unit, recurring.formattedPrice, recurringUnit, gift)
    }

    /** An ISO-8601 period with one unit ("P1M", "P2M", "P7D", "P1Y"); null for mixed or unknown ones. */
    fun parsePeriod(period: String): Pair<Int, ProPeriodUnit>? {
        val match = Regex("""P(\d+)([DWMY])""").matchEntire(period.trim().uppercase()) ?: return null
        val count = match.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val unit = when (match.groupValues[2]) {
            "D" -> ProPeriodUnit.DAY
            "W" -> ProPeriodUnit.WEEK
            "M" -> ProPeriodUnit.MONTH
            else -> ProPeriodUnit.YEAR
        }
        return count to unit
    }

    /** Play's offers under [basePlanId] that have an offer id (the base plan itself has none). */
    fun playOffers(productDetails: ProductDetails, basePlanId: String): List<PlayOffer> =
        productDetails.subscriptionOfferDetails.orEmpty()
            .filter { it.basePlanId == basePlanId && !it.offerId.isNullOrBlank() }
            .map { details ->
                PlayOffer(
                    offerId = details.offerId.orEmpty(),
                    phases = details.pricingPhases.pricingPhaseList.map { phase ->
                        Phase(
                            priceMicros = phase.priceAmountMicros,
                            formattedPrice = phase.formattedPrice,
                            billingPeriod = phase.billingPeriod,
                            billingCycleCount = phase.billingCycleCount,
                            infiniteRecurring = phase.recurrenceMode == ProductDetails.RecurrenceMode.INFINITE_RECURRING,
                        )
                    },
                )
            }
}

/** Fetches GET /api/pro/play-offers: the Play offers and web trials the server grants this account. */
internal object CheckoutOffersClient {
    private const val TAG = "CheckoutOffers"
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(3, TimeUnit.SECONDS)
        .callTimeout(4, TimeUnit.SECONDS)
        .build()

    fun fetch(context: Context): ProCheckoutOffers {
        val token = ProSubscriptionServerPrefs.getApiToken(context).trim()
        val base = AiProviderPrefs.getRelayBaseUrl(context).trim().trimEnd('/')
        if (token.isBlank() || !(base.startsWith("https://") || base.startsWith("http://"))) return ProCheckoutOffers()
        return runCatching {
            val request = Request.Builder()
                .url("$base/api/pro/play-offers")
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .get()
                .build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.i(TAG, "play-offers http=${response.code}")
                    return@use ProCheckoutOffers()
                }
                parseProCheckoutOffers(response.body?.string().orEmpty())
            }
        }.onFailure { Log.i(TAG, "play-offers unavailable: ${it.message}") }.getOrDefault(ProCheckoutOffers())
    }
}
