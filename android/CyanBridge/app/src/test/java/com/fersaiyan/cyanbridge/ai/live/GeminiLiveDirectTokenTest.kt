package com.fersaiyan.cyanbridge.ai.live

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Direct-token Live for every mode (contract section 4): token requests, responses and window renewal. */
@RunWith(RobolectricTestRunner::class)
class GeminiLiveDirectTokenTest {
    private val issued = """{"token":"auth_tokens/t1","reservation_id":"res-1","model":"models/live",
        "expire_time":"2026-11-28T12:05:00Z","websocket_url":"wss://g/ws?access_token=t1","setup_json":"{}",
        "mode":"private","fallback_from":"economy","fallback_reason":"queue_full","renewed":false,
        "window_ms":300000,"max_images_per_session":20,"billing_factor":1}"""

    @Test
    fun `token requests carry the mode and renewals the reservation and connect error`() {
        val first = JSONObject(LiveTokenResponses.requestBody("en", "What is this?", "Be brief.", emptyList(), "free", null))
        assertEquals("free", first.getString("mode"))
        assertFalse(first.has("reservation_id"))
        assertFalse(first.has("tools"))
        val renewal = JSONObject(
            LiveTokenResponses.requestBody(
                "en", "", "", listOf(GeminiLiveTools.END_SESSION), "economy",
                LiveTokenRenewal("res-1", "economy", "close 1011: prepayment credits are depleted"),
            ),
        )
        assertEquals("economy", renewal.getString("mode"))
        assertEquals("res-1", renewal.getString("reservation_id"))
        assertEquals("close 1011: prepayment credits are depleted", renewal.getString("connect_error"))
        assertEquals(1, renewal.getJSONArray(GeminiLiveTools.REQUEST_FIELD).length())
    }

    @Test
    fun `responses parse the served mode, the economy fallback and the image cap`() {
        val config = LiveTokenResponses.parse(JSONObject(issued), requestedMode = "economy")
        assertEquals("private", config.mode)
        assertEquals("economy", config.fallbackFrom)
        assertTrue(config.renewable)
        assertFalse(config.viaProxy)
        assertFalse(config.economy)
        assertEquals(20, config.maxImagesPerSession)
        assertEquals(20, GeminiLiveSessionPolicy.imageLimit(config))
        assertEquals(java.time.Instant.parse("2026-11-28T12:05:00Z").toEpochMilli(), config.expiresAtMs)

        // An old Private response (no mode): not renewable, no fallback, the app's default cap.
        val old = JSONObject(issued).apply { remove("mode"); remove("window_ms"); remove("fallback_from"); remove("max_images_per_session") }
        val legacy = LiveTokenResponses.parse(old, requestedMode = "private")
        assertFalse(legacy.renewable)
        assertNull(legacy.fallbackFrom)
        assertEquals("private", legacy.mode)
        assertEquals(20, GeminiLiveSessionPolicy.imageLimit(legacy))
        assertEquals(10, GeminiLiveSessionPolicy.imageLimit(LiveTokenConfig("", "m", "wss://p", 0L, "free-proxy", freeTier = true)))
    }

    @Test
    fun `older servers fall back to the proxy`() {
        val noMode = JSONObject(issued).apply { remove("mode") }
        // (mode, HTTP status, body, old server?)
        listOf(
            Triple("economy", 404, JSONObject()) to true,
            Triple("free", 403, JSONObject("""{"error":"pro_required"}""")) to true,
            Triple("economy", 200, noMode) to true,
            Triple("private", 200, noMode) to false,
            Triple("economy", 200, JSONObject(issued)) to false,
            Triple("economy", 403, JSONObject("""{"error":"live_subscription_inactive"}""")) to false,
            Triple("free", 429, JSONObject("""{"error":"live_free_queued"}""")) to false,
        ).forEach { (case, expected) ->
            assertEquals(case.toString(), expected, LiveTokenResponses.isOldServer(case.first, case.second, case.third))
        }
    }

    @Test
    fun `refusals map to their notice and renewals retry only transient ones`() {
        val queued = LiveTokenResponses.failure(429, JSONObject("""{"error":"live_free_queued","message":"Fila cheia","retry_after_ms":4000}"""))
            as LiveTokenRequestException
        assertEquals("Fila cheia", queued.message)
        assertEquals(4_000L, queued.retryAfterMs)
        assertEquals(GeminiLiveAnnouncement.FREE_BUSY, GeminiLiveTokenFailures.announcement(queued.errorCode))
        assertEquals(GeminiLiveAnnouncement.FREE_DAILY_LIMIT_REACHED, GeminiLiveTokenFailures.announcement("live_free_daily_limit"))

        assertEquals(GeminiLiveAnnouncement.QUOTA_EXHAUSTED, GeminiLiveTokenFailures.announcement("live_quota_exhausted", "cheap"))
        assertEquals(GeminiLiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN, GeminiLiveTokenFailures.announcement("live_quota_exhausted", "max"))

        val busy = LiveTokenRequestException("live_usage_busy", 409, retryAfterMs = 1_000)
        assertEquals(GeminiLiveTokenFailures.Renewal.Retry, GeminiLiveTokenFailures.renewal(busy, attempt = 0))
        assertEquals(GeminiLiveTokenFailures.Renewal.Retry, GeminiLiveTokenFailures.renewal(java.io.IOException("offline"), attempt = 1))
        assertEquals(
            GeminiLiveTokenFailures.Renewal.End(GeminiLiveAnnouncement.SESSION_ENDED),
            GeminiLiveTokenFailures.renewal(busy, attempt = GeminiLiveTokenFailures.MAX_RENEWAL_ATTEMPTS),
        )
        val quota = LiveTokenResponses.failure(402, JSONObject("""{"error":"live_quota_exhausted","quota":{"remaining":0}}"""))
        assertEquals(
            GeminiLiveTokenFailures.Renewal.End(GeminiLiveAnnouncement.QUOTA_EXHAUSTED),
            GeminiLiveTokenFailures.renewal(quota, attempt = 0, plan = "standard"),
        )
        assertEquals(
            GeminiLiveTokenFailures.Renewal.End(GeminiLiveAnnouncement.FREE_DAILY_LIMIT_REACHED),
            GeminiLiveTokenFailures.renewal(LiveTokenRequestException("live_free_daily_limit", 429), attempt = 0),
        )
    }

    @Test
    fun `window ends renew at once and other closes report a connect error`() {
        assertTrue(GeminiLiveSessionPolicy.closedForExpiry(1011, "The auth token has expired.", expiresAtMs = Long.MAX_VALUE, nowMs = 0L))
        assertTrue(GeminiLiveSessionPolicy.closedForExpiry(1000, "", expiresAtMs = 10_000L, nowMs = 9_000L))
        assertFalse(GeminiLiveSessionPolicy.closedForExpiry(1011, "prepayment credits are depleted", expiresAtMs = Long.MAX_VALUE, nowMs = 0L))
        assertEquals("close 1011: prepayment credits are depleted", GeminiLiveSessionPolicy.connectError(1011, "prepayment credits are depleted"))
        assertEquals("socket failed", GeminiLiveSessionPolicy.connectError(null, " "))
    }

    @Test
    fun `the next window token is prefetched 25 s ahead and used only while it can still open a socket`() {
        assertEquals(275_000L, GeminiLiveSessionPolicy.renewalPrefetchDelayMs(expiresAtMs = 300_000L, nowMs = 0L))
        assertEquals(0L, GeminiLiveSessionPolicy.renewalPrefetchDelayMs(expiresAtMs = 20_000L, nowMs = 0L))
        // Prefetched at expiry - 25 s, used at the rotation (expiry - 15 s): 10 s old; a rotation
        // delayed past 50 s (a long answer) fetches a fresh token.
        assertTrue(GeminiLiveSessionPolicy.prefetchedTokenUsable(requestedAtMs = 275_000L, nowMs = 285_000L))
        assertFalse(GeminiLiveSessionPolicy.prefetchedTokenUsable(requestedAtMs = 275_000L, nowMs = 325_001L))
    }

    @Test
    fun `stored account skips the account fetch only for a renewal or a locally active paid plan`() {
        assertTrue(LiveTokenResponses.canUseStoredAccount("tok", "standard", planActiveLocally = true, renewing = false))
        assertFalse(LiveTokenResponses.canUseStoredAccount("tok", "standard", planActiveLocally = false, renewing = false))
        assertFalse("a free plan may be stale: fetch so a paid account is not downgraded",
            LiveTokenResponses.canUseStoredAccount("tok", "none", planActiveLocally = true, renewing = false))
        assertTrue(LiveTokenResponses.canUseStoredAccount("tok", "none", planActiveLocally = false, renewing = true))
        assertFalse(LiveTokenResponses.canUseStoredAccount(" ", "max", planActiveLocally = true, renewing = true))
    }
}
