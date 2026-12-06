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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private class RecordingTransport(private vararg val replies: HttpResponse) : HttpTransport {
    val requests = mutableListOf<HttpRequest>()

    override suspend fun execute(request: HttpRequest): HttpResponse {
        requests += request
        return replies[requests.size - 1]
    }
}

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalTime::class)
class LiveTokenClientTest {
    private fun client(transport: HttpTransport, plan: String, economy: Boolean, token: String = "acct", base: String = "https://relay.example/") =
        LiveTokenClient(
            transport = transport,
            relayBaseUrl = { base },
            account = { LiveAccount(token, plan) },
            economyPreferred = { economy },
            systemPrompt = { "Be brief." },
            clock = { 1_000L },
        )

    @Test
    fun freeAccountsGetTheProxyWithoutAnHttpCall() = runTest {
        val transport = RecordingTransport()
        val config = client(transport, plan = "free", economy = true)
            .requestSession("pt-BR", "Descreva a imagem", listOf(LiveTools.END_SESSION))
        assertTrue(transport.requests.isEmpty())
        assertEquals(
            "wss://relay.example/api/pro/live/free?language=pt-BR&image_prompt=Descreva%20a%20imagem&tools=end_session",
            config.websocketUrl,
        )
        assertEquals("Bearer acct", config.authorizationHeader)
        assertEquals(LiveConnectionRoute.FREE, config.route)
        assertEquals(1_000L + 13 * 60_000L, config.expiresAtMs)
        assertEquals(LiveProtocol.PROXY_MODEL, config.model)
        assertFalse(config.hasBilledReservation)
    }

    @Test
    fun paidPlansDefaultToEconomy() = runTest {
        val config = client(RecordingTransport(), plan = "standard", economy = true).requestSession("en", "x".repeat(500), emptyList())
        assertEquals(LiveConnectionRoute.ECONOMY, config.route)
        assertTrue(config.websocketUrl.endsWith("&mode=economy"))
        assertTrue("image_prompt=${"x".repeat(400)}&" in config.websocketUrl)
    }

    @Test
    fun privateAsksTheRelayForAnEphemeralToken() = runTest {
        val transport = RecordingTransport(
            HttpResponse(
                200,
                emptyMap(),
                """{"token":"eph","model":"models/live-x","websocket_url":"wss://g/ws?access_token=eph",
                   "expire_time":"2026-11-25T12:30:00Z","reservation_id":"res-5","setup_json":"{\"model\":\"m\"}"}""",
            ),
        )
        val config = client(transport, plan = "max", economy = false).requestSession("en", "Describe", listOf(LiveTools.END_SESSION))
        val request = transport.requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://relay.example/api/pro/live/token", request.url)
        assertEquals("Bearer acct", request.headers["Authorization"])
        val body = Json.parseToJsonElement(request.body!!).jsonObject
        assertEquals("Be brief.", body.getValue("system_prompt").jsonPrimitive.content)
        assertEquals("end_session", body.getValue("tools").jsonArray.single().jsonPrimitive.content)
        assertEquals(LiveConnectionRoute.PRIVATE, config.route)
        assertEquals("res-5", config.reservationId)
        assertEquals(Instant.parse("2026-11-25T12:30:00Z").toEpochMilliseconds(), config.expiresAtMs)
        assertEquals("""{"model":"m"}""", config.setupJson)
        assertNull(config.authorizationHeader)
        assertTrue(config.hasBilledReservation)
    }

    @Test
    fun relayRejectionsKeepTheirCodes() = runTest {
        val busy = RecordingTransport(HttpResponse(409, emptyMap(), """{"error":"live_concurrent_session","retry_after_ms":4500,"active_mode":"Economy"}"""))
        val rejection = assertFailsWith<LiveTokenRejection> { client(busy, "max", economy = false).requestSession("en", "", emptyList()) }
        assertEquals("live_concurrent_session", rejection.errorCode)
        assertEquals(LiveAnnouncement.PRIVATE_SESSION_BUSY, rejection.announcement)
        assertEquals("Another Economy session is still active. End it and try again (reservation expires in approximately 5 seconds).", rejection.message)

        val quota = RecordingTransport(HttpResponse(402, emptyMap(), """{"error":"live_quota_exhausted","quota":{"plan":"standard","remaining":3},"required_reference_tokens":10}"""))
        val exhausted = assertFailsWith<LiveTokenRejection> { client(quota, "standard", economy = false).requestSession("en", "", emptyList()) }
        assertEquals("live_quota_exhausted plan standard remaining 3 required 10", exhausted.message)

        val broken = RecordingTransport(HttpResponse(200, emptyMap(), """{"token":"t"}"""))
        assertFailsWith<IllegalStateException> { client(broken, "max", economy = false).requestSession("en", "", emptyList()) }
    }

    @Test
    fun signInAndHttpsAreRequired() = runTest {
        val noToken = assertFailsWith<IllegalStateException> { client(RecordingTransport(), "free", true, token = " ").requestSession("en", "", emptyList()) }
        assertEquals(LiveTokenClient.SIGN_IN_REQUIRED, noToken.message)
        assertFailsWith<IllegalStateException> { client(RecordingTransport(), "free", true, base = "http://relay").requestSession("en", "", emptyList()) }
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
