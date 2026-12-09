package com.fersaiyan.cyanbridge.shared.localmodels

import com.fersaiyan.cyanbridge.shared.ai.FreeCloudFollowup
import com.fersaiyan.cyanbridge.shared.ai.RelayErrorClassifier
import com.fersaiyan.cyanbridge.shared.ai.RelayTicket
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FreeCloudQuestionsTest {
    @BeforeTest
    fun startClean() = FreeCloudFollowup.reset()

    @AfterTest
    fun forgetTokens() = FreeCloudFollowup.reset()

    @Test
    fun theOfferComesOnceADayAndOnlyWithoutAUsableModel() {
        assertTrue(FreeCloudQuestions.offerDueOnFreeQuestion(LocalModelReadiness.NotSelected, lastOfferDay = "", today = "2026-12-08"))
        assertFalse(FreeCloudQuestions.offerDueOnFreeQuestion(LocalModelReadiness.NotSelected, "2026-12-08", "2026-12-08"))
        assertTrue(FreeCloudQuestions.offerDueOnFreeQuestion(LocalModelReadiness.NotSelected, "2026-12-07", "2026-12-08"))
        // A usable model on the phone: no offer.
        assertFalse(FreeCloudQuestions.offerDueOnFreeQuestion(LocalModelReadiness.Ready, "", "2026-12-08"))
    }

    @Test
    fun theLimitOfferIsDebounced() {
        assertTrue(FreeCloudQuestions.limitOfferDue(nowMs = 1_000_000L, lastOfferAtMs = 0L))
        assertFalse(FreeCloudQuestions.limitOfferDue(nowMs = 1_005_000L, lastOfferAtMs = 1_000_000L))
        assertTrue(FreeCloudQuestions.limitOfferDue(nowMs = 1_010_001L, lastOfferAtMs = 1_000_000L))
    }

    @Test
    fun theLimitDayIsTheStoredUtcDay() {
        assertTrue(FreeCloudLoadDeferral.limitReachedOn("2026-12-08", "2026-12-08"))
        assertFalse(FreeCloudLoadDeferral.limitReachedOn("2026-12-07", "2026-12-08"))
        assertFalse(FreeCloudLoadDeferral.limitReachedOn("", "2026-12-08"))
    }

    @Test
    fun theRelaysLimitSentenceIsKept() {
        val error = RelayErrorClassifier.classify("HTTP 402: free_cloud_daily_limit: Você usou as 10 respostas grátis.")
        assertEquals(RelayErrorClassifier.Kind.FREE_CLOUD_DAILY_LIMIT, error.kind)
        assertEquals("Você usou as 10 respostas grátis.", error.argument)
    }

    @Test
    fun onlyFollowUpsCarryTheFollowUpToken() {
        val now = 1_000_000L
        FreeCloudFollowup.offer(RelayTicket("token-1", expiresAtMs = now + 210_000L))
        // A new question is counted: no token.
        assertTrue(FreeCloudFollowup.headers(continued = false, nowMs = now).isEmpty())
        // A follow-up in the open conversation is not.
        assertEquals(mapOf(FreeCloudFollowup.HEADER to "token-1"), FreeCloudFollowup.headers(continued = true, nowMs = now))
        // The [camera] answer of the same question: marked, used once.
        FreeCloudFollowup.markNextContinues(now)
        assertEquals("token-1", FreeCloudFollowup.headers(continued = false, nowMs = now + 1_000L)[FreeCloudFollowup.HEADER])
        assertTrue(FreeCloudFollowup.headers(continued = false, nowMs = now + 2_000L).isEmpty())
        // An expired token counts the request as a new question.
        assertTrue(FreeCloudFollowup.headers(continued = true, nowMs = now + 300_000L).isEmpty())
    }
}
