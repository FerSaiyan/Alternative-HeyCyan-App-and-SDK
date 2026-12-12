package com.fersaiyan.cyanbridge.agent

import com.fersaiyan.cyanbridge.agent.PlayOfferSelection.Phase
import com.fersaiyan.cyanbridge.agent.PlayOfferSelection.PlayOffer
import com.fersaiyan.cyanbridge.shared.billing.ProPeriodUnit
import com.fersaiyan.cyanbridge.shared.billing.ProPlayOfferGrant
import com.fersaiyan.cyanbridge.shared.billing.ProStoreTrial
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaySubscriptionOfferSelectionTest {
    private val now = 1_765_000_000_000L

    private val cheap = PlaySubscriptionCatalog.SubscriptionOffer(
        plan = "cheap", productId = "pro_cheap", basePlanId = "pro-cheap", offerId = null,
        trialOfferId = "trial-1-month",
    )
    private val standard = PlaySubscriptionCatalog.SubscriptionOffer(
        plan = "standard", productId = "pro_standard", basePlanId = "pro-standard", offerId = null,
        promoOfferId = "xmas-2026-trial-2-months",
    )

    private fun free(period: String) = Phase(0, "Free", period, 1, infiniteRecurring = false)
    private fun monthly(price: String) = Phase(5_990_000, price, "P1M", 0, infiniteRecurring = true)
    private val cheapTrial = PlayOffer("trial-1-month", listOf(free("P1M"), monthly("R$ 5,99")))
    private val xmas = PlayOffer("xmas-2026-trial-2-months", listOf(free("P2M"), monthly("R$ 29,99")))
    private val xmasGrant = ProPlayOfferGrant("standard", "pro_standard", "pro-standard", "xmas-2026-trial-2-months", 2, now + 60_000)

    @Test
    fun cheapUsesTheNewCustomerTrialWhenPlayListsIt() {
        val choice = PlayOfferSelection.select(cheap, listOf(cheapTrial), emptyList(), now)
        assertEquals("trial-1-month", choice.offer.offerId)
        assertEquals(ProStoreTrial(1, ProPeriodUnit.MONTH, "R$ 5,99", ProPeriodUnit.MONTH, gift = false), choice.trial)
    }

    @Test
    fun cheapBuysTheBasePlanWhenPlayDoesNotListTheTrial() {
        val choice = PlayOfferSelection.select(cheap, emptyList(), emptyList(), now)
        assertEquals(cheap, choice.offer)
        assertNull(choice.trial)
    }

    @Test
    fun standardUsesTheGiftWhenTheServerGrantsItAndPlayListsIt() {
        val choice = PlayOfferSelection.select(standard, listOf(xmas), listOf(xmasGrant), now)
        assertEquals("xmas-2026-trial-2-months", choice.offer.offerId)
        assertEquals("pro-standard", choice.offer.basePlanId)
        assertEquals(ProStoreTrial(2, ProPeriodUnit.MONTH, "R$ 29,99", ProPeriodUnit.MONTH, gift = true), choice.trial)
    }

    @Test
    fun standardBuysTheBasePlanWhenTheServerGrantsAnOfferPlayLacks() {
        val choice = PlayOfferSelection.select(standard, emptyList(), listOf(xmasGrant), now)
        assertEquals(standard, choice.offer)
        assertNull(choice.trial)
    }

    @Test
    fun standardNeverUsesTheDeveloperDeterminedOfferWithoutAGrant() {
        // Play lists developer-determined offers to everyone.
        val choice = PlayOfferSelection.select(standard, listOf(xmas), emptyList(), now)
        assertEquals(standard, choice.offer)
        assertNull(choice.trial)
    }

    @Test
    fun standardIgnoresEndedOrMismatchedGrants() {
        val grants = listOf(
            xmasGrant.copy(endsAtMs = now),
            xmasGrant.copy(endsAtMs = 0),
            xmasGrant.copy(plan = "cheap"),
            xmasGrant.copy(basePlanId = "pro-standard-yearly"),
            xmasGrant.copy(offerId = "some-other-offer"),
        )
        grants.forEach { grant ->
            assertEquals(grant.toString(), standard, PlayOfferSelection.select(standard, listOf(xmas), listOf(grant), now).offer)
        }
    }

    @Test
    fun anOfferThatIsNotAPlainFreeTrialIsNotUsed() {
        val intro = PlayOffer("trial-1-month", listOf(Phase(990_000, "R$ 0,99", "P1M", 1, false), monthly("R$ 5,99")))
        val stepped = PlayOffer("trial-1-month", listOf(free("P1M"), Phase(990_000, "R$ 0,99", "P1M", 2, false), monthly("R$ 5,99")))
        assertEquals(cheap, PlayOfferSelection.select(cheap, listOf(intro), emptyList(), now).offer)
        assertEquals(cheap, PlayOfferSelection.select(cheap, listOf(stepped), emptyList(), now).offer)
    }

    @Test
    fun aServerGrantWinsOverThePlayDecidedTrial() {
        val both = standard.copy(trialOfferId = "trial-1-month")
        val standardTrial = cheapTrial.copy(phases = listOf(free("P1M"), monthly("R$ 29,99")))
        assertEquals("xmas-2026-trial-2-months", PlayOfferSelection.select(both, listOf(standardTrial, xmas), listOf(xmasGrant), now).offer.offerId)
        assertEquals("trial-1-month", PlayOfferSelection.select(both, listOf(standardTrial, xmas), emptyList(), now).offer.offerId)
    }

    @Test
    fun trialTermsReadPlayPeriods() {
        assertEquals(7 to ProPeriodUnit.DAY, PlayOfferSelection.parsePeriod("P7D"))
        assertEquals(2 to ProPeriodUnit.WEEK, PlayOfferSelection.parsePeriod("P2W"))
        assertEquals(1 to ProPeriodUnit.YEAR, PlayOfferSelection.parsePeriod("P1Y"))
        assertNull(PlayOfferSelection.parsePeriod("P1M15D"))
        assertNull(PlayOfferSelection.parsePeriod(""))

        val weekly = PlayOfferSelection.trialTerms(listOf(free("P1W").copy(billingCycleCount = 2), monthly("$4.99")), gift = false)
        assertEquals(ProStoreTrial(2, ProPeriodUnit.WEEK, "$4.99", ProPeriodUnit.MONTH), weekly)
        val quarterly = PlayOfferSelection.trialTerms(listOf(free("P1M"), monthly("$9.99").copy(billingPeriod = "P3M")), gift = false)
        assertNull(quarterly?.recurringUnit)
    }
}
