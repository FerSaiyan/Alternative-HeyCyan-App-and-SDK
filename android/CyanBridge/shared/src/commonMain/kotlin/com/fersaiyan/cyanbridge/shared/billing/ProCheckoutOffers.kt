package com.fersaiyan.cyanbridge.shared.billing

import com.fersaiyan.cyanbridge.shared.json.optJsonArray
import com.fersaiyan.cyanbridge.shared.json.optLong
import com.fersaiyan.cyanbridge.shared.json.optString
import com.fersaiyan.cyanbridge.shared.json.optStringOrNull
import com.fersaiyan.cyanbridge.shared.json.parseJsonObject
import com.fersaiyan.cyanbridge.shared.json.toLongOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** A developer-determined Google Play offer the server grants this account (`offers`). */
data class ProPlayOfferGrant(
    val plan: String,
    val productId: String,
    val basePlanId: String,
    val offerId: String,
    val freeMonths: Int,
    val endsAtMs: Long,
)

/**
 * A free trial the website checkout applies (`web_trials`): [freeMonths] free on [plan] with the
 * listed [providers]. [endsAtMs] null: no end. [campaign]: a seasonal gift (e.g. Christmas).
 */
data class ProWebTrial(
    val plan: String,
    val freeMonths: Int,
    val providers: Set<BillingProvider>,
    val endsAtMs: Long?,
    val campaign: String? = null,
) {
    fun isLive(nowMs: Long): Boolean = freeMonths > 0 && providers.isNotEmpty() && (endsAtMs == null || endsAtMs > nowMs)
    val gift: Boolean get() = campaign != null
}

/** GET /api/pro/play-offers: the trials this account may get. Empty when there are none or the call failed. */
data class ProCheckoutOffers(
    val play: List<ProPlayOfferGrant> = emptyList(),
    val web: List<ProWebTrial> = emptyList(),
)

/** Lenient: malformed entries are skipped and anything unreadable means no offers. */
fun parseProCheckoutOffers(body: String): ProCheckoutOffers {
    val json = runCatching { parseJsonObject(body) }.getOrNull() ?: return ProCheckoutOffers()
    val play = json.objects("offers").mapNotNull { offer ->
        val offerId = offer.optString("offer_id").trim().ifBlank { return@mapNotNull null }
        ProPlayOfferGrant(
            plan = offer.optString("plan").trim(),
            productId = offer.optString("product_id").trim(),
            basePlanId = offer.optString("base_plan_id").trim(),
            offerId = offerId,
            freeMonths = offer.optLong("free_months").toInt(),
            endsAtMs = offer.optLong("ends_at_ms"),
        )
    }
    val web = json.objects("web_trials").mapNotNull { trial ->
        val plan = trial.optString("plan").trim().lowercase().ifBlank { return@mapNotNull null }
        val providers = (trial.optJsonArray("providers") ?: JsonArray(emptyList())).mapNotNull { name ->
            val wire = runCatching { name.toString().trim('"').trim().lowercase() }.getOrNull()
            BillingProvider.entries.firstOrNull { it.wireName == wire && it != BillingProvider.GOOGLE_PLAY }
        }.toSet()
        ProWebTrial(
            plan = plan,
            freeMonths = trial.optLong("free_months").toInt(),
            providers = providers,
            endsAtMs = trial["ends_at_ms"].toLongOrNull(),
            campaign = trial.optStringOrNull("campaign")?.trim()?.ifBlank { null },
        )
    }
    return ProCheckoutOffers(play, web)
}

private fun JsonObject.objects(key: String): List<JsonObject> =
    (runCatching { optJsonArray(key) }.getOrNull() ?: emptyList()).filterIsInstance<JsonObject>()
