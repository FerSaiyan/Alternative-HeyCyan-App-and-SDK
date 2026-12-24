package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.platform.HttpRequest
import com.fersaiyan.cyanbridge.shared.platform.HttpResponse
import com.fersaiyan.cyanbridge.shared.platform.HttpTransport
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.ExperimentalTime
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Each reply is an [HttpResponse], or a [Throwable] the transport throws (no connection). */
private class RecordingTransport(private vararg val replies: Any) : HttpTransport {
    val requests = mutableListOf<HttpRequest>()

    override suspend fun execute(request: HttpRequest): HttpResponse {
        requests += request
        return when (val reply = replies[requests.size - 1]) {
            is Throwable -> throw reply
            else -> reply as HttpResponse
        }
    }

    fun body(index: Int): JsonObject = Json.parseToJsonElement(requests[index].body!!).jsonObject
}

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class LiveTokenClientTest {
    /** A current server's direct-token response (contract section 4). */
    private val issued = """{"token":"auth_tokens/t1","reservation_id":"res-1","model":"models/live",
        "expire_time":"2026-11-28T12:05:00Z","websocket_url":"wss://g/ws?access_token=t1","setup_json":"{}",
        "mode":"private","fallback_from":"economy","fallback_reason":"queue_full","renewed":false,
        "window_ms":300000,"max_images_per_session":20,"billing_factor":1}"""

    private fun issued(mode: String, fallbackFrom: String? = null) = HttpResponse(
        200,
        emptyMap(),
        """{"token":"t-$mode","reservation_id":"res-$mode","model":"models/live","expire_time":"2026-11-28T12:05:00Z",
           "websocket_url":"wss://g/ws?access_token=t-$mode","mode":"$mode"${fallbackFrom?.let { ""","fallback_from":"$it"""" } ?: ""},
           "window_ms":300000,"max_images_per_session":20}""",
    )

    private var accountFetches = 0

    private fun client(
        transport: HttpTransport,
        plan: String,
        economy: Boolean,
        token: String = "acct",
        base: String = "https://relay.example/",
        stored: LiveAccount? = null,
        language: String = "",
    ) = LiveTokenClient(
        transport = transport,
        relayBaseUrl = { base },
        account = {
            accountFetches++
            LiveAccount(token, plan)
        },
        economyPreferred = { economy },
        systemPrompt = { "Be brief." },
        clock = { 1_000L },
        storedAccount = { stored },
        languageTag = { language },
    )

    @Test
    fun freeAccountsAskTheRelayForADirectToken() = runTest {
        val transport = RecordingTransport(issued("free"))
        val config = client(transport, plan = "free", economy = true, language = "pt-BR")
            .requestSession("pt-BR", "Descreva a imagem", listOf(LiveTools.END_SESSION), null)
        val request = transport.requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://relay.example/api/pro/live/token", request.url)
        assertEquals("Bearer acct", request.headers["Authorization"])
        assertEquals("pt-BR", request.headers["Accept-Language"])
        assertEquals("free", transport.body(0).getValue("mode").jsonPrimitive.content)
        assertFalse("reservation_id" in transport.body(0))
        assertEquals(LiveConnectionRoute.FREE, config.route)
        assertTrue(config.renewable)
        assertFalse(config.viaProxy)
        assertTrue(config.hasBilledReservation, "every direct mode's reservation is reported and released")
        assertEquals(20, config.maxImagesPerSession)
        assertNull(config.authorizationHeader)
    }

    @Test
    fun paidPlansDefaultToEconomyAndAFullEconomyIsServedPrivate() = runTest {
        val transport = RecordingTransport(issued("private", fallbackFrom = "economy"))
        val config = client(transport, plan = "standard", economy = true).requestSession("en", "x".repeat(500), emptyList(), null)
        assertEquals("economy", transport.body(0).getValue("mode").jsonPrimitive.content)
        assertEquals(LiveConnectionRoute.PRIVATE, config.route)
        assertEquals(LiveTokenModes.PRIVATE, config.mode)
        assertEquals(LiveTokenModes.ECONOMY, config.fallbackFrom)
        assertTrue(config.renewable)
    }

    @Test
    fun olderServersFallBackToTheProxy() = runTest {
        val notFound = RecordingTransport(HttpResponse(404, emptyMap(), ""))
        val free = client(notFound, plan = "free", economy = true).requestSession("pt-BR", "Descreva a imagem", listOf(LiveTools.END_SESSION), null)
        assertEquals(
            "wss://relay.example/api/pro/live/free?language=pt-BR&image_prompt=Descreva%20a%20imagem&tools=end_session",
            free.websocketUrl,
        )
        assertEquals("Bearer acct", free.authorizationHeader)
        assertEquals(LiveConnectionRoute.FREE, free.route)
        assertTrue(free.viaProxy)
        assertFalse(free.renewable)
        assertFalse(free.hasBilledReservation)
        assertEquals(1_000L + LiveTokenClient.PROXY_SESSION_LIFETIME_MS, free.expiresAtMs)
        assertEquals(LiveProtocol.PROXY_MODEL, free.model)

        // An old server ignored mode=economy and reserved a Private session: released unused, then the proxy.
        val ignored = RecordingTransport(
            HttpResponse(200, emptyMap(), """{"token":"t","model":"m","websocket_url":"wss://g","expire_time":"2026-11-28T12:05:00Z","reservation_id":"res-old"}"""),
            HttpResponse(200, emptyMap(), "{}"),
        )
        val economy = client(ignored, plan = "max", economy = true).requestSession("en", "x".repeat(500), emptyList(), null)
        assertEquals("https://relay.example/api/pro/live/end", ignored.requests[1].url)
        assertEquals("res-old", ignored.body(1).getValue("reservation_id").jsonPrimitive.content)
        assertEquals(LiveConnectionRoute.ECONOMY, economy.route)
        assertTrue(economy.viaProxy)
        assertTrue(economy.websocketUrl.endsWith("&mode=economy"))
        assertTrue("image_prompt=${"x".repeat(400)}&" in economy.websocketUrl)
    }

    @Test
    fun olderServersAreRecognisedLikeAndroid() {
        val withMode = Json.parseToJsonElement(issued).jsonObject
        val noMode = JsonObject(withMode - "mode")
        // (mode, HTTP status, body) to old server?
        listOf(
            Triple("economy", 404, JsonObject(emptyMap())) to true,
            Triple("free", 403, Json.parseToJsonElement("""{"error":"pro_required"}""").jsonObject) to true,
            Triple("economy", 200, noMode) to true,
            Triple("private", 200, noMode) to false,
            Triple("economy", 200, withMode) to false,
            Triple("economy", 403, Json.parseToJsonElement("""{"error":"live_subscription_inactive"}""").jsonObject) to false,
            Triple("free", 429, Json.parseToJsonElement("""{"error":"live_free_queued"}""").jsonObject) to false,
        ).forEach { (case, expected) ->
            assertEquals(expected, LiveTokenResponses.isOldServer(case.first, case.second, case.third), case.toString())
        }
    }

    @Test
    fun responsesParseTheServedModeTheEconomyFallbackAndTheImageCap() {
        val config = LiveTokenResponses.parse(Json.parseToJsonElement(issued).jsonObject, requestedMode = "economy")
        assertEquals("private", config.mode)
        assertEquals("economy", config.fallbackFrom)
        assertTrue(config.renewable)
        assertFalse(config.viaProxy)
        assertFalse(config.economy)
        assertEquals(20, config.maxImagesPerSession)
        assertEquals(20, LiveSessionPolicy.imageLimit(config))
        assertEquals(Instant.parse("2026-11-28T12:05:00Z").toEpochMilliseconds(), config.expiresAtMs)
        assertEquals("{}", config.setupJson)

        // An old Private response (no mode): not renewable, no fallback, the app's default cap.
        val old = JsonObject(Json.parseToJsonElement(issued).jsonObject - setOf("mode", "window_ms", "fallback_from", "max_images_per_session"))
        val legacy = LiveTokenResponses.parse(old, requestedMode = "private")
        assertFalse(legacy.renewable)
        assertNull(legacy.fallbackFrom)
        assertEquals("private", legacy.mode)
        assertEquals(20, LiveSessionPolicy.imageLimit(legacy))
        assertEquals(10, LiveSessionPolicy.imageLimit(LiveSessionConfig("", "m", "wss://p", 0L, LiveSessionConfig.FREE_PROXY_RESERVATION, freeTier = true)))

        val missing = assertFailsWith<IllegalStateException> {
            LiveTokenResponses.parse(JsonObject(Json.parseToJsonElement(issued).jsonObject - "token"), requestedMode = "free")
        }
        assertEquals("Live token response is missing token", missing.message)
    }

    @Test
    fun tokenRequestsCarryTheModeAndRenewalsTheReservationAndConnectError() {
        val first = Json.parseToJsonElement(LiveTokenResponses.requestBody("en", "What is this?", "Be brief.", emptyList(), "free", null)).jsonObject
        assertEquals("free", first.getValue("mode").jsonPrimitive.content)
        assertFalse("reservation_id" in first)
        assertFalse(LiveTools.REQUEST_FIELD in first)
        val renewal = Json.parseToJsonElement(
            LiveTokenResponses.requestBody(
                "en", "", "", listOf(LiveTools.END_SESSION), "economy",
                LiveTokenRenewal("res-1", "economy", "close 1011: prepayment credits are depleted"),
            ),
        ).jsonObject
        assertEquals("economy", renewal.getValue("mode").jsonPrimitive.content)
        assertEquals("res-1", renewal.getValue("reservation_id").jsonPrimitive.content)
        assertEquals("close 1011: prepayment credits are depleted", renewal.getValue("connect_error").jsonPrimitive.content)
        assertEquals(1, renewal.getValue(LiveTools.REQUEST_FIELD).jsonArray.size)
        val long = Json.parseToJsonElement(LiveTokenResponses.requestBody("en", "", "", emptyList(), "free", LiveTokenRenewal("r", "free", "x".repeat(400)))).jsonObject
        assertEquals(160, long.getValue("connect_error").jsonPrimitive.content.length)
    }

    @Test
    fun aRenewalKeepsItsModeUsesTheStoredTokenAndNeverFallsBackToTheProxy() = runTest {
        val transport = RecordingTransport(issued("free"), HttpResponse(404, emptyMap(), ""))
        val renewing = client(transport, plan = "standard", economy = true, stored = LiveAccount("stored", "none"))
        val next = renewing.requestSession("en", "", emptyList(), LiveTokenRenewal("res-free", "free", "close 1011: boom"))
        assertEquals(0, accountFetches, "a renewal needs only the stored token")
        assertEquals("Bearer stored", transport.requests[0].headers["Authorization"])
        val body = transport.body(0)
        assertEquals("free", body.getValue("mode").jsonPrimitive.content, "the session's mode, not the plan's")
        assertEquals("res-free", body.getValue("reservation_id").jsonPrimitive.content)
        assertEquals("close 1011: boom", body.getValue("connect_error").jsonPrimitive.content)
        assertTrue(next.renewable)
        val refused = assertFailsWith<LiveTokenRejection> { renewing.requestSession("en", "", emptyList(), LiveTokenRenewal("res-free", "free")) }
        assertEquals(404, refused.httpStatus)
    }

    @Test
    fun theStoredAccountSkipsTheAccountFetchOnlyForALocallyActivePaidPlan() = runTest {
        val fast = RecordingTransport(issued("economy"))
        client(fast, plan = "standard", economy = true, stored = LiveAccount("stored", "standard", activeLocally = true))
            .requestSession("en", "", emptyList(), null)
        assertEquals(0, accountFetches)
        assertEquals("Bearer stored", fast.requests.single().headers["Authorization"])

        // A stale stored token: 401, one account refresh, then the request again with the fresh token.
        val stale = RecordingTransport(HttpResponse(401, emptyMap(), """{"error":"unauthorized"}"""), issued("economy"))
        client(stale, plan = "standard", economy = true, token = "fresh", stored = LiveAccount("old", "standard", activeLocally = true))
            .requestSession("en", "", emptyList(), null)
        assertEquals(1, accountFetches)
        assertEquals(listOf("Bearer old", "Bearer fresh"), stale.requests.map { it.headers["Authorization"] })

        // A free (or lapsed) stored plan may be stale: fetch the account so a paid account is not downgraded.
        val free = RecordingTransport(issued("economy"))
        client(free, plan = "max", economy = true, stored = LiveAccount("stored", "none", activeLocally = true))
            .requestSession("en", "", emptyList(), null)
        assertEquals(2, accountFetches)
        assertEquals("economy", free.body(0).getValue("mode").jsonPrimitive.content)

        assertTrue(LiveTokenResponses.canUseStoredAccount("tok", "standard", planActiveLocally = true, renewing = false))
        assertFalse(LiveTokenResponses.canUseStoredAccount("tok", "standard", planActiveLocally = false, renewing = false))
        assertFalse(LiveTokenResponses.canUseStoredAccount("tok", "none", planActiveLocally = true, renewing = false))
        assertTrue(LiveTokenResponses.canUseStoredAccount("tok", "none", planActiveLocally = false, renewing = true))
        assertFalse(LiveTokenResponses.canUseStoredAccount(" ", "max", planActiveLocally = true, renewing = true))
    }

    @Test
    fun relayRejectionsKeepTheirCodes() = runTest {
        val busy = RecordingTransport(HttpResponse(409, emptyMap(), """{"error":"live_concurrent_session","retry_after_ms":4500,"active_mode":"Economy"}"""))
        val rejection = assertFailsWith<LiveTokenRejection> { client(busy, "max", economy = false).requestSession("en", "", emptyList(), null) }
        assertEquals("live_concurrent_session", rejection.errorCode)
        assertEquals(LiveAnnouncement.PRIVATE_SESSION_BUSY, rejection.announcement)
        assertEquals("Another Economy session is still active. End it and try again (reservation expires in approximately 5 seconds).", rejection.message)

        val quota = RecordingTransport(HttpResponse(402, emptyMap(), """{"error":"live_quota_exhausted","quota":{"plan":"standard","remaining":3},"required_reference_tokens":10}"""))
        val exhausted = assertFailsWith<LiveTokenRejection> { client(quota, "standard", economy = false).requestSession("en", "", emptyList(), null) }
        assertEquals("Live quota exhausted. Plan standard. Remaining 3. Required 10.", exhausted.message)
        assertEquals(LiveAnnouncement.QUOTA_EXHAUSTED, exhausted.announcement)
        assertEquals("Your cloud models usage quota has run out. Please consider upgrading.", LiveTokenFailures.detail(exhausted, "en"))
        val top = RecordingTransport(HttpResponse(402, emptyMap(), """{"error":"live_quota_exhausted"}"""))
        val topPlan = assertFailsWith<LiveTokenRejection> { client(top, "max", economy = false).requestSession("en", "", emptyList(), null) }
        assertEquals(LiveAnnouncement.QUOTA_EXHAUSTED_TOP_PLAN, topPlan.announcement)

        val broken = RecordingTransport(HttpResponse(200, emptyMap(), """{"token":"t"}"""))
        assertFailsWith<IllegalStateException> { client(broken, "max", economy = false).requestSession("en", "", emptyList(), null) }
    }

    @Test
    fun refusalsMapToTheirNoticeAndRenewalsRetryOnlyTransientOnes() = runTest {
        val queued = LiveTokenResponses.failure(429, Json.parseToJsonElement("""{"error":"live_free_queued","message":"Fila cheia","retry_after_ms":4000}""").jsonObject)
        assertEquals("Fila cheia", queued.message)
        assertEquals(4_000L, queued.retryAfterMs)
        assertEquals(LiveAnnouncement.FREE_BUSY, LiveTokenFailures.announcement(queued.errorCode))
        assertEquals(LiveAnnouncement.FREE_DAILY_LIMIT_REACHED, LiveTokenFailures.announcement("live_free_daily_limit"))
        assertEquals(LiveAnnouncement.GENERIC_FAILURE, LiveTokenFailures.announcement(null))
        // A queued start without the relay's own message gets the localized queue text.
        val bare = LiveTokenRejection("live_free_queued", 429)
        assertEquals(LiveSocketFailurePolicy.freeQueueMessage("pt-BR"), LiveTokenFailures.detail(bare, "pt-BR"))
        assertEquals("Fila cheia", LiveTokenFailures.detail(queued, "pt-BR"))

        val busy = LiveTokenRejection("live_usage_busy", 409, retryAfterMs = 1_000)
        assertEquals(LiveTokenFailures.Renewal.Retry, LiveTokenFailures.renewal(busy, attempt = 0))
        val offline = assertFailsWith<LiveTokenNetworkException> {
            client(RecordingTransport(IllegalStateException("offline")), "max", economy = false).requestSession("en", "", emptyList(), null)
        }
        assertEquals(LiveTokenFailures.Renewal.Retry, LiveTokenFailures.renewal(offline, attempt = 1))
        assertEquals(LiveTokenFailures.Renewal.Retry, LiveTokenFailures.renewal(LiveTokenRejection("x", 503), attempt = 2))
        assertEquals(
            LiveTokenFailures.Renewal.End(LiveAnnouncement.SESSION_ENDED),
            LiveTokenFailures.renewal(busy, attempt = LiveTokenFailures.MAX_RENEWAL_ATTEMPTS),
        )
        val quota = LiveTokenResponses.failure(402, Json.parseToJsonElement("""{"error":"live_quota_exhausted","quota":{"remaining":0}}""").jsonObject)
        assertEquals(LiveTokenFailures.Renewal.End(LiveAnnouncement.QUOTA_EXHAUSTED), LiveTokenFailures.renewal(quota, attempt = 0))
        assertEquals(
            LiveTokenFailures.Renewal.End(LiveAnnouncement.FREE_DAILY_LIMIT_REACHED),
            LiveTokenFailures.renewal(LiveTokenRejection("live_free_daily_limit", 429), attempt = 0),
        )
    }

    @Test
    fun signInAndHttpsAreRequired() = runTest {
        val noToken = assertFailsWith<IllegalStateException> { client(RecordingTransport(), "free", true, token = " ").requestSession("en", "", emptyList(), null) }
        assertEquals(LiveTokenClient.SIGN_IN_REQUIRED, noToken.message)
        assertFailsWith<IllegalStateException> { client(RecordingTransport(), "free", true, base = "http://relay").requestSession("en", "", emptyList(), null) }
    }

    @Test
    fun relayReporterPostsWithTheAccountTokenAndReadsQuotaExhaustion() = runTest {
        val transport = RecordingTransport(
            HttpResponse(200, emptyMap(), "{}"),
            HttpResponse(402, emptyMap(), """{"error":"live_quota_exhausted"}"""),
            HttpResponse(500, emptyMap(), "oops"),
        )
        val reporter = LiveRelayClient(transport, { "https://relay.example" }, { "acct" })
        reporter.releaseReservation("res-1", 100, 200, 1)
        assertEquals(LiveUsageResult.QUOTA_EXHAUSTED, reporter.reportUsage("res-1", null, 1, 2, 0))
        assertEquals(LiveUsageResult.FAILED, reporter.reportUsage("res-1", null, 1, 2, 0))
        assertEquals(listOf("https://relay.example/api/pro/live/end", "https://relay.example/api/pro/live/usage", "https://relay.example/api/pro/live/usage"), transport.requests.map { it.url })
        assertTrue(transport.requests.all { it.headers["Authorization"] == "Bearer acct" })
        val signedOut = LiveRelayClient(RecordingTransport(), { "https://relay.example" }, { "" })
        assertEquals(LiveUsageResult.FAILED, signedOut.reportUsage("res", null, 0, 0, 0))
    }

    @Test
    fun glassesPhotosAreRequestedThenAwaited() = runTest {
        var requests = 0
        val source = LiveGlassesPhotoSource(requestAiPhoto = { ++requests >= 3 })
        assertFalse(source.offerPhoto(byteArrayOf(1)), "nothing waits yet")
        val capture = async { source.capture("opening") }
        runCurrent()
        advanceTimeBy(3_100L)
        runCurrent()
        assertEquals(3, requests, "two busy refusals, then accepted")
        assertTrue(source.isWaiting)
        assertTrue(source.offerPhoto(byteArrayOf(9, 9)))
        assertContentEquals(byteArrayOf(9, 9), capture.await())
        assertFalse(source.isWaiting)

        val lost = async { source.capture("speech") }
        runCurrent()
        advanceTimeBy(10_100L)
        assertNull(lost.await())

        val refused = LiveGlassesPhotoSource(requestAiPhoto = { false })
        val none = async { refused.capture("opening") }
        advanceTimeBy(5_000L)
        assertNull(none.await())
    }
}
