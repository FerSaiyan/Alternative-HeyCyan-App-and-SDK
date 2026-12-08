package com.fersaiyan.cyanbridge.shared.ai

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** Owner 2026-12-08: follow-ups don't use up free cloud questions; the token goes out on continued turns only. */
class FreeCloudFollowupTest {
    @AfterTest
    fun reset() = FreeCloudFollowup.reset()

    private val header = FreeCloudFollowup.HEADER

    @Test
    fun theTokenGoesOutOnlyOnContinuedTurnsWhileItIsValid() {
        assertEquals(emptyMap(), FreeCloudFollowup.headers(continued = true, nowMs = 0L), "no free answer yet")
        FreeCloudFollowup.offer(RelayTicket("tok", expiresAtMs = 210_000L))
        assertEquals(emptyMap(), FreeCloudFollowup.headers(continued = false, nowMs = 1_000L), "a new question is counted")
        assertEquals(mapOf(header to "tok"), FreeCloudFollowup.headers(continued = true, nowMs = 1_000L))
        assertEquals(emptyMap(), FreeCloudFollowup.headers(continued = true, nowMs = 210_000L), "expired: counted again")
    }

    @Test
    fun aMarkMakesTheNextRequestAFollowUpOnce() {
        FreeCloudFollowup.offer(RelayTicket("tok", expiresAtMs = 1_000_000L))
        FreeCloudFollowup.markNextContinues(nowMs = 10_000L)
        assertEquals(mapOf(header to "tok"), FreeCloudFollowup.headers(continued = false, nowMs = 11_000L))
        assertEquals(emptyMap(), FreeCloudFollowup.headers(continued = false, nowMs = 12_000L), "the mark is used once")
        FreeCloudFollowup.markNextContinues(nowMs = 20_000L)
        assertEquals(emptyMap(), FreeCloudFollowup.headers(continued = false, nowMs = 20_000L + FreeCloudFollowup.MARK_VALID_MS), "a stale mark")
    }

    @Test
    fun aRenewedTokenReplacesTheOldOne() {
        FreeCloudFollowup.offer(RelayTicket("a", expiresAtMs = 100_000L))
        FreeCloudFollowup.offer(RelayTicket("b", expiresAtMs = 300_000L))
        assertEquals(mapOf(header to "b"), FreeCloudFollowup.headers(continued = true, nowMs = 200_000L))
    }
}
