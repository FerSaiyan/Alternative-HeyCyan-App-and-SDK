package com.fersaiyan.cyanbridge.shared.ai

import com.fersaiyan.cyanbridge.shared.platform.HttpRequest
import com.fersaiyan.cyanbridge.shared.platform.HttpResponse
import com.fersaiyan.cyanbridge.shared.platform.HttpTransport
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Pins the relay requests and replies the Android app has always sent and accepted. */
class RelayClientTest {
    private class FakeTransport(private val reply: (HttpRequest) -> HttpResponse) : HttpTransport {
        val requests = mutableListOf<HttpRequest>()
        override suspend fun execute(request: HttpRequest): HttpResponse {
            requests += request
            return reply(request)
        }
    }

    private fun ok(body: String) = HttpResponse(200, emptyMap(), body)

    private val settings = RelaySettingsSnapshot(
        baseUrl = "https://relay.test/",
        backend = CliRelayBackend.CODEX,
        systemPrompt = "Be brief.",
        headers = mapOf("Accept-Language" to "pt-BR", "Authorization" to "Bearer tok"),
    )

    private fun client(transport: HttpTransport, clock: () -> Long = { 0L }) =
        RelayClient(settings, transport, clock = clock, sleep = {})

    @Test
    fun chatSendsSystemMessageBackendAndTrimmedModel() = runTest {
        val transport = FakeTransport { ok("""{"reply":"Olá"}""") }
        val reply = client(transport).chat(
            chatId = "c1",
            prompt = "Hi",
            messages = listOf(mapOf("role" to "user", "content" to "Hi"), mapOf("content" to "no role")),
            modelOverride = " m1 ",
        )
        assertEquals("Olá", reply.getOrThrow())
        val request = transport.requests.single()
        assertEquals("POST", request.method)
        assertEquals("https://relay.test/chat", request.url)
        assertEquals(
            """{"backend":"codex","chatId":"c1","prompt":"Hi","messages":[{"role":"system","content":"Be brief."},""" +
                """{"role":"user","content":"Hi"},{"content":"no role"}],"system_prompt":"Be brief.","model":"m1"}""",
            request.body,
        )
        assertEquals(
            mapOf(
                "Content-Type" to "application/json; charset=utf-8",
                "Accept-Language" to "pt-BR",
                "Authorization" to "Bearer tok",
            ),
            request.headers,
        )
        assertEquals(7000, request.connectTimeoutMs)
        assertEquals(120000, request.readTimeoutMs)
    }

    @Test
    fun blankModelAndPromptAreLeftOut() = runTest {
        val transport = FakeTransport { ok("""{"reply":"x"}""") }
        client(transport).voiceQuery("Que horas são?", modelOverride = "  ").getOrThrow()
        client(transport).imageQuery(RelayMedia("a.jpg") { byteArrayOf(1, 2, 3) }, prompt = "  ").getOrThrow()
        client(transport).audioQuery(RelayMedia("a.wav") { byteArrayOf(4, 5) }, prompt = " say ", modelOverride = "m2")
            .getOrThrow()
        val bodies = transport.requests.map { it.url to it.body }
        assertEquals(
            listOf(
                "https://relay.test/voice-query" to
                    """{"backend":"codex","prompt":"Que horas são?","system_prompt":"Be brief."}""",
                "https://relay.test/image-query" to
                    """{"backend":"codex","filename":"a.jpg","imageBase64":"AQID","system_prompt":"Be brief."}""",
                "https://relay.test/audio-query" to
                    """{"filename":"a.wav","audioBase64":"BAU=","system_prompt":"Be brief.","prompt":"say","model":"m2"}""",
            ),
            bodies,
        )
    }

    @Test
    fun backendOverrideWinsAndHealthReportsStatus() = runTest {
        val transport = FakeTransport { request ->
            if (request.url.endsWith("/health")) ok("""{"status":"ok"}""") else ok("""{"reply":"r"}""")
        }
        assertEquals("ok (unknown)", client(transport).healthCheck().getOrThrow())
        client(transport).voiceQuery("p", backendOverride = CliRelayBackend.GEMINI).getOrThrow()
        assertEquals("""{"backend":"codex"}""", transport.requests[0].body)
        assertTrue(transport.requests[1].body!!.startsWith("""{"backend":"gemini","""))
    }

    @Test
    fun httpErrorsCarryTheRelayErrorAndMessage() {
        assertEquals(
            "quota_exhausted: Monthly quota exhausted for plan cheap",
            RelayClient.relayHttpErrorMessage(402, """{"error":"quota_exhausted","message":"Monthly quota exhausted for plan cheap"}"""),
        )
        assertEquals("boom (HTTP 500)", RelayClient.relayHttpErrorMessage(500, """{"error":" boom "}"""))
        assertEquals("only message", RelayClient.relayHttpErrorMessage(500, """{"message":"only message"}"""))
        assertEquals("Relay HTTP 503", RelayClient.relayHttpErrorMessage(503, "<html>down</html>"))
        assertEquals("""{"code":7} (HTTP 400)""", RelayClient.relayHttpErrorMessage(400, """{"error":{"code":7}}"""))
        assertEquals("null (HTTP 400)", RelayClient.relayHttpErrorMessage(400, """{"error":null}"""))
    }

    @Test
    fun imageErrorsAreNotRetriedButChatErrorsAre() = runTest {
        val transport = FakeTransport { HttpResponse(500, emptyMap(), """{"error":"boom"}""") }
        val image = client(transport).imageQuery(RelayMedia("a.jpg") { byteArrayOf(1) })
        assertEquals("boom (HTTP 500)", image.exceptionOrNull()?.message)
        assertEquals(1, transport.requests.size)

        val chat = client(transport).chat("c", "p", emptyList())
        assertEquals("boom (HTTP 500)", chat.exceptionOrNull()?.message)
        assertEquals(4, transport.requests.size)
    }

    @Test
    fun emptyRepliesFail() = runTest {
        val transport = FakeTransport { ok("""{"response":"elsewhere"}""") }
        assertEquals("Relay returned empty chat reply", client(transport).chat("c", "p", emptyList()).exceptionOrNull()?.message)
        assertEquals("Relay returned empty voice reply", client(transport).voiceQuery("p").exceptionOrNull()?.message)
        assertEquals(
            "Relay returned empty image reply",
            client(transport).imageQuery(RelayMedia("a") { byteArrayOf() }).exceptionOrNull()?.message,
        )
    }

    @Test
    fun relayUrlMustBeHttp() = runTest {
        val transport = FakeTransport { ok("{}") }
        val bad = RelayClient(settings.copy(baseUrl = "relay.test"), transport, sleep = {})
        val error = bad.imageQuery(RelayMedia("a") { byteArrayOf() }).exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertEquals("Relay URL must start with http:// or https://", error.message)
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun voiceTelemetryPrefersServerFigures() = runTest {
        val transport = FakeTransport {
            ok(
                """{"reply":"one two three","usage":{"prompt_tokens":"12","output_tokens":30},""" +
                    """"metrics":{"prompt_tps":40.5,"decode_ms":1500}}""",
            )
        }
        var tick = 0L
        val details = client(transport, clock = { tick.also { tick += 2000L } }).voiceQueryDetailed("p").getOrThrow()
        assertEquals(VoiceQueryTelemetry(12, 30, 40.5, 20.0, 2000L), details.telemetry)
    }

    @Test
    fun voiceTelemetryFallsBackToEstimates() {
        val telemetry = RelayClient.parseVoiceTelemetry(
            prompt = "one two three four",
            reply = "",
            response = kotlinx.serialization.json.JsonObject(emptyMap()),
            elapsedMs = 1000L,
        )
        // 4 words * 1.35 = 5 tokens over 35% of the time; a blank reply counts as 1 token.
        assertEquals(
            VoiceQueryTelemetry(5, 1, 5 / ((1000L * 0.35) / 1000.0), 1 / ((1000L * 0.65) / 1000.0), 1000L),
            telemetry,
        )
    }

    @Test
    fun severalMediaRepliesAreMergedByChat() = runTest {
        val transport = FakeTransport { request ->
            when {
                request.url.endsWith("/image-query") -> ok("""{"reply":"img${request.body!!.substringAfter("Image ").take(1)}"}""")
                request.url.endsWith("/audio-query") -> ok("""{"reply":"aud"}""")
                else -> ok("""{"reply":"merged"}""")
            }
        }
        val reply = client(transport).chatWithMedia(
            chatId = "c",
            userPrompt = "What?",
            messages = listOf(mapOf("role" to "user", "content" to "What?")),
            images = listOf(RelayMedia("1.jpg") { byteArrayOf(1) }, RelayMedia("2.jpg") { byteArrayOf(2) }),
            audio = RelayMedia("a.wav") { byteArrayOf(3) },
            textModel = "text",
            mediaModel = "media",
        )
        assertEquals("merged", reply.getOrThrow())
        assertTrue(transport.requests[0].body!!.contains(""""prompt":"Image 1 of 2. What?","model":"media""""))
        assertTrue(transport.requests[2].body!!.contains(""""prompt":"What?","model":"media""""))
        val synthesis = "What?\n\nAttached media analyses:\n1. img1\n2. img2\n3. aud\nGive one coherent answer using all attached media."
        val chatBody = transport.requests[3].body!!
        assertTrue(chatBody.contains(""""prompt":${quoted(synthesis)}"""))
        assertTrue(chatBody.endsWith(""""content":${quoted(synthesis)}}],"system_prompt":"Be brief.","model":"media"}"""))
    }

    @Test
    fun oneMediaReplyIsReturnedAndNoMediaIsAPlainChat() = runTest {
        val transport = FakeTransport { ok("""{"reply":"r"}""") }
        client(transport).chatWithMedia("c", "Q", emptyList(), listOf(RelayMedia("1.jpg") { byteArrayOf(1) }), null, "t", "m")
            .getOrThrow()
        assertEquals(1, transport.requests.size)
        client(transport).chatWithMedia("c", "Q", emptyList(), emptyList(), null, "t", "m").getOrThrow()
        assertTrue(transport.requests[1].body!!.endsWith(""""model":"t"}"""))
    }

    @Test
    fun failedMediaCallThrows() = runTest {
        val transport = FakeTransport { HttpResponse(500, emptyMap(), "") }
        assertFailsWith<IllegalStateException> {
            client(transport).chatWithMedia("c", "Q", emptyList(), listOf(RelayMedia("1") { byteArrayOf() }), null, null, null)
        }
    }

    private fun quoted(text: String) = kotlinx.serialization.json.JsonPrimitive(text).toString()

    @Test
    fun streamedRepliesSpeakDeltasAndStillReturnTheWholeReply() = runTest {
        val streaming = settings.copy(streamReplies = true)
        val sse = HttpResponse(
            200,
            mapOf("content-type" to listOf("text/event-stream; charset=utf-8")),
            ": ping\n\nevent: delta\ndata: {\"text\":\"Hello. \"}\n\nevent: delta\r\ndata: {\"text\":\"Bye.\"}\r\n\r\n" +
                "event: done\ndata: {\"reply\":\"Hello. Bye.\",\"model\":\"google/gemini-3.5-flash-lite\"}\n\n",
        )
        // (reply, expected deltas): a streaming server, an older one answering JSON, and a done without reply.
        val cases = listOf(
            sse to listOf("Hello. ", "Bye."),
            ok("""{"reply":"Plain JSON"}""") to emptyList(),
            HttpResponse(200, emptyMap(), "event: delta\ndata: {\"text\":\"Only deltas\"}\n\nevent: done\ndata: {}\n") to listOf("Only deltas"),
        )
        for ((reply, expected) in cases) {
            val transport = FakeTransport { reply }
            val deltas = mutableListOf<String>()
            val result = RelayClient(streaming, transport, sleep = {}).voiceQuery("Hi", onDelta = { deltas += it }).getOrThrow()
            assertEquals(expected, deltas)
            assertEquals(expected.joinToString("").ifEmpty { "Plain JSON" }, result)
            assertEquals("text/event-stream", transport.requests.single().headers["Accept"])
        }
    }

    @Test
    fun streamErrorsAfterSpokenTextAreNotRetried() = runTest {
        val streaming = settings.copy(streamReplies = true)
        val transport = FakeTransport {
            HttpResponse(
                200,
                mapOf("Content-Type" to listOf("text/event-stream")),
                "event: delta\ndata: {\"text\":\"Part one.\"}\n\nevent: error\ndata: {\"error\":\"upstream_failed\",\"message\":\"Model failed\"}\n\n",
            )
        }
        val failure = assertIs<RelayStreamException>(
            RelayClient(streaming, transport, sleep = {}).chat(chatId = null, prompt = "Hi", messages = emptyList()).exceptionOrNull(),
        )
        assertEquals("Part one.", failure.partialText)
        assertEquals("upstream_failed: Model failed", failure.message)
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun aDoneEventsChainedTicketIsOfferedForTheNextReply() = runTest {
        val offered = mutableListOf<RelayTicket>()
        val streaming = object : RelaySettings by settings.copy(streamReplies = true) {
            override fun offerReplyTicket(ticket: RelayTicket) {
                offered += ticket
            }
        }
        fun sse(done: String) = HttpResponse(200, mapOf("Content-Type" to listOf("text/event-stream")), "event: done\ndata: $done\n\n")
        val cases = listOf(
            """{"reply":"Hi","next_ticket":"t-2","next_ticket_expires_at_ms":1767225600000}""" to RelayTicket("t-2", 1_767_225_600_000L),
            """{"reply":"Hi"}""" to null, // older server
            """{"reply":"Hi","next_ticket":"t-3"}""" to null,
            """{"reply":"Hi","next_ticket":null,"next_ticket_expires_at_ms":1767225600000}""" to null,
        )
        for ((done, expected) in cases) {
            offered.clear()
            RelayClient(streaming, FakeTransport { sse(done) }, sleep = {}).chat(chatId = null, prompt = "Hi", messages = emptyList()).getOrThrow()
            assertEquals(listOfNotNull(expected), offered, done)
        }
    }

    @Test
    fun onlyAContinuedSpokenTurnSendsTheFreeCloudFollowUpTokenAndAReplyRenewsIt() = runTest {
        val offered = mutableListOf<RelayTicket>()
        val asked = mutableListOf<Boolean>()
        val streaming = object : RelaySettings by settings.copy(streamReplies = true) {
            override fun followUpHeaders(continued: Boolean): Map<String, String> {
                asked += continued
                return if (continued) mapOf(FreeCloudFollowup.HEADER to "f-1") else emptyMap()
            }
            override fun offerFollowUpToken(token: RelayTicket) {
                offered += token
            }
        }
        val transport = FakeTransport {
            HttpResponse(
                200,
                mapOf("Content-Type" to listOf("text/event-stream")),
                "event: done\ndata: {\"reply\":\"Hi\",\"free_cloud_followup\":\"f-2\",\"free_cloud_followup_expires_at_ms\":1767225600000}\n\n",
            )
        }
        val relay = RelayClient(streaming, transport, sleep = {})
        val audio = RelayMedia("q.m4a") { byteArrayOf(1, 2, 3) }
        // The first question of a conversation (no history) is counted: no token.
        relay.audioQuery(audio, spokenQuestion = true).getOrThrow()
        // A follow-up carries the earlier turns: it sends the token.
        relay.audioQuery(audio, spokenQuestion = true, history = listOf(RelayTurn(true, "q"), RelayTurn(false, "a"))).getOrThrow()
        assertEquals(listOf(false, true), asked)
        assertEquals(null, transport.requests[0].headers[FreeCloudFollowup.HEADER])
        assertEquals("f-1", transport.requests[1].headers[FreeCloudFollowup.HEADER])
        assertEquals(listOf(RelayTicket("f-2", 1_767_225_600_000L), RelayTicket("f-2", 1_767_225_600_000L)), offered)
    }

    @Test
    fun lineBreaksInStreamedDecisionsSurviveInDeltasAndReply() = runTest {
        // The relay's SSE as seen on production for a [search] decision (JSON-escaped line breaks).
        val sse = "event: delta\ndata: {\"text\":\"[search] current US federal minimum wage 2024\\n[heard] What\"}\n\n" +
            "event: delta\ndata: {\"text\":\" is the minimum wage?\"}\n\n" +
            "event: done\ndata: {\"reply\":\"[search] current US federal minimum wage 2024\\n[heard] What is the minimum wage?\"}\n\n"
        val deltas = StringBuilder()
        val reply = RelayClient(settings.copy(streamReplies = true), FakeTransport {
            HttpResponse(200, mapOf("Content-Type" to listOf("text/event-stream")), sse)
        }, sleep = {}).voiceQuery("Hi", onDelta = { deltas.append(it) }).getOrThrow()
        val expected = "[search] current US federal minimum wage 2024\n[heard] What is the minimum wage?"
        assertEquals(expected, deltas.toString())
        assertEquals(expected, reply)
    }

    @Test
    fun servedModelSummaryShowsModelFallbackAndUsageButNoTextOrTokens() {
        val done = com.fersaiyan.cyanbridge.shared.json.parseJsonObject(
            """{"reply":"Uma resposta longa","usage":{"prompt_tokens":812,"completion_tokens":40},""" +
                """"fallback":true,"model":"google/gemini-flash-latest","next_ticket":"secret-ticket",""" +
                """"next_ticket_expires_at_ms":123,"free_cloud_followup":"secret-followup","live_token":"t"}""",
        )
        val summary = RelayClient.servedModelSummary(done)
        assertEquals(
            "model=google/gemini-flash-latest usage.prompt_tokens=812 usage.completion_tokens=40 fallback=true",
            summary,
        )
        assertEquals("(no model fields)", RelayClient.servedModelSummary(
            com.fersaiyan.cyanbridge.shared.json.parseJsonObject("""{"reply":"Oi"}"""),
        ))
    }

    @Test
    fun transcribeSendsTheChosenModelAndAsksParakeetForNoSpeakers() = runTest {
        val transport = FakeTransport {
            ok("""{"text":"Olá","words":[{"word":"Olá","start_s":0.4}],"model":"nvidia/parakeet-tdt-0.6b-v3","fallback":false}""")
        }
        val audio = RelayMedia("u.wav") { byteArrayOf(1, 2) }
        val parakeet = com.fersaiyan.cyanbridge.shared.billing.ProTranscriptionModels.PARAKEET
        val result = client(transport).transcribe(audio, null, "pt", timestamps = true, model = parakeet)
        client(transport).transcribe(audio, null, null, timestamps = true)
        client(transport).transcribe(audio, null, null, timestamps = false, model = " ")

        assertEquals("https://relay.test/api/pro/transcribe", transport.requests[0].url)
        assertEquals(
            """{"filename":"u.wav","audioBase64":"AQI=","language":"pt","timestamps":true,"model":"$parakeet"}""",
            transport.requests[0].body,
        )
        // Gemini (no model: the relay's default) still gets speaker turns with the times, as before.
        assertEquals("""{"filename":"u.wav","audioBase64":"AQI=","diarize":true,"timestamps":true}""", transport.requests[1].body)
        assertEquals("""{"filename":"u.wav","audioBase64":"AQI="}""", transport.requests[2].body)
        assertEquals(parakeet, result.model)
        assertEquals(listOf(RelayTranscript.Word(0.4, "Olá")), result.words)
    }
}
