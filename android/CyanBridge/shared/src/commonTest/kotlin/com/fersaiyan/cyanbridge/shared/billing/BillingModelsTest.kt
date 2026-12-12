package com.fersaiyan.cyanbridge.shared.billing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BillingModelsTest {
    @Test
    fun webProviderOffersKeepSeparateFeeAdjustedPricesAndChargeCurrencies() {
        val standard = BillingCatalog.plan("standard")

        assertEquals(5.25, standard.asaasOffer.referencePriceUsd)
        assertEquals(0.25, standard.asaasOffer.adjustmentUsd)
        assertEquals("USD", standard.asaasOffer.currency)
        assertEquals("BRL", standard.asaasOffer.chargeCurrency)
        assertEquals(5.75, standard.paddleOffer.referencePriceUsd)
        assertEquals(0.75, standard.paddleOffer.adjustmentUsd)
        assertEquals("USD", standard.paddleOffer.chargeCurrency)
    }

    @Test
    fun unknownPlanFallsBackToStandard() {
        assertEquals("standard", BillingCatalog.plan("unknown").id)
    }

    @Test
    fun unavailableCheckoutDoesNotClaimPaymentOrAccess() {
        val state = ProSubscriptionUiState()

        assertFalse(state.isSubscribed)
        assertFalse(state.webCheckoutAvailable)
        assertEquals(
            "Subscription checkout is unavailable on this host. No payment was started and no Pro access was granted.",
            unavailableProSubscriptionStatus(ProSubscriptionAction.SUBSCRIBE),
        )
    }

    @Test
    fun aPlayTrialShowsOnlyWhenGooglePlayCheckoutCanBeUsed() {
        val trial = ProStoreTrial(1, ProPeriodUnit.MONTH, "$1.00", ProPeriodUnit.MONTH)
        val state = ProSubscriptionUiState(playTrials = mapOf("cheap" to trial), playCheckoutAvailablePlans = setOf("cheap"))

        assertEquals(trial, state.playTrialFor("cheap"))
        assertEquals(null, state.playTrialFor("standard"))
        assertEquals(null, state.copy(googlePlayCheckoutAllowed = false).playTrialFor("cheap"))
        assertEquals(null, state.copy(playCheckoutAvailablePlans = emptySet()).playTrialFor("cheap"))
    }

    @Test
    fun webTrialsApplyPerProviderAndTheMainButtonNeedsTheSameTrialEverywhere() {
        val play = ProStoreTrial(1, ProPeriodUnit.MONTH, "$1.00", ProPeriodUnit.MONTH)
        val web = ProWebTrial("cheap", 1, setOf(BillingProvider.ASAAS, BillingProvider.PADDLE), endsAtMs = null)
        val state = ProSubscriptionUiState(
            playTrials = mapOf("cheap" to play),
            playCheckoutAvailablePlans = setOf("cheap"),
            webTrials = mapOf("cheap" to web),
            webCheckoutAvailable = true,
        )

        assertEquals(1, state.sharedTrialMonths("cheap", storeOffered = true))
        assertEquals(null, state.copy(webCheckoutAvailable = false).webTrialFor("cheap", BillingProvider.ASAAS))
        assertEquals(null, state.copy(webTrials = mapOf("cheap" to web.copy(providers = setOf(BillingProvider.ASAAS)))).sharedTrialMonths("cheap", true))
        assertEquals(null, state.copy(playTrials = emptyMap()).sharedTrialMonths("cheap", true))
        assertEquals(1, state.copy(playTrials = emptyMap()).sharedTrialMonths("cheap", storeOffered = false))
        assertEquals(null, state.giftMonthsFor("cheap"))
        assertEquals(2, state.copy(webTrials = mapOf("cheap" to web.copy(freeMonths = 2, campaign = "xmas"))).giftMonthsFor("cheap"))
    }

    @Test
    fun checkoutOffersParseLeniently() {
        val offers = parseProCheckoutOffers(
            """
            {"offers":[{"plan":"standard","product_id":"pro_standard","base_plan_id":"pro-standard",
                        "offer_id":"xmas-2026-trial-2-months","free_months":2,"ends_at_ms":1767225600000},
                       {"plan":"standard","offer_id":""}, "junk"],
             "web_trials":[{"plan":"cheap","free_months":1,"providers":["asaas","paddle"],"ends_at_ms":null},
                           {"plan":"Standard","free_months":2,"providers":["ASAAS","stripe"],"ends_at_ms":1767225600000,"campaign":"xmas-2026-winback"},
                           {"free_months":1}, 7]}
            """.trimIndent(),
        )
        assertEquals(
            listOf(ProPlayOfferGrant("standard", "pro_standard", "pro-standard", "xmas-2026-trial-2-months", 2, 1_767_225_600_000)),
            offers.play,
        )
        assertEquals(
            listOf(
                ProWebTrial("cheap", 1, setOf(BillingProvider.ASAAS, BillingProvider.PADDLE), null),
                ProWebTrial("standard", 2, setOf(BillingProvider.ASAAS), 1_767_225_600_000, "xmas-2026-winback"),
            ),
            offers.web,
        )
        assertTrue(offers.web[0].isLive(Long.MAX_VALUE))
        assertFalse(offers.web[1].isLive(1_767_225_600_000))
        assertEquals(ProCheckoutOffers(), parseProCheckoutOffers("""{"offers":[]}"""))
        assertEquals(ProCheckoutOffers(), parseProCheckoutOffers("not json"))
    }
}
