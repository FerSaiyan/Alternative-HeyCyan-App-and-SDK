package com.fersaiyan.cyanbridge.shared.live

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

@OptIn(ExperimentalEncodingApi::class)
class LiveProtocolTest {
    private val proxy = LiveSessionConfig(
        token = "",
        model = LiveProtocol.PROXY_MODEL,
        websocketUrl = "wss://relay.example/api/pro/live/free?language=pt-BR&image_prompt=Describe",
        expiresAtMs = 1L,
        reservationId = LiveSessionConfig.FREE_PROXY_RESERVATION,
        authorizationHeader = "Bearer account-token",
        freeTier = true,
    )

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun clientSetupMirrorsTheRelaySystemInstructionAndDeclaresTools() {
        val setup = LiveProtocol.buildSetup(
            config = proxy,
            sessionResumptionHandle = "handle-1",
            language = "pt-BR",
            imagePrompt = "  O que   tem na  frente? ",
            systemPrompt = "",
            tools = listOf(LiveTools.END_SESSION),
        )
        assertFalse(setup.serverProvided)
        val body = json(setup.json).getValue("setup").jsonObject
        assertEquals(LiveProtocol.PROXY_MODEL, body.getValue("model").jsonPrimitive.content)
        assertEquals("AUDIO", body.getValue("generationConfig").jsonObject.getValue("responseModalities").jsonArray[0].jsonPrimitive.content)
        val vad = body.getValue("realtimeInputConfig").jsonObject.getValue("automaticActivityDetection").jsonObject
        assertEquals(500, vad.getValue("silenceDurationMs").jsonPrimitive.int)
        assertEquals("START_OF_ACTIVITY_INTERRUPTS", body.getValue("realtimeInputConfig").jsonObject.getValue("activityHandling").jsonPrimitive.content)
        assertEquals("handle-1", body.getValue("sessionResumption").jsonObject.getValue("handle").jsonPrimitive.content)
        assertTrue("inputAudioTranscription" in body && "outputAudioTranscription" in body)
        val instruction = body.getValue("systemInstruction").jsonObject.getValue("parts").jsonArray[0].jsonObject.getValue("text").jsonPrimitive.content
        assertTrue(instruction.startsWith(LiveProtocol.DEFAULT_ASSISTANT_PROMPT))
        assertTrue("defaulting to pt-BR only when unclear" in instruction)
        assertTrue(instruction.endsWith("fresh glasses image: O que tem na frente?"))
        val functions = body.getValue("tools").jsonArray[0].jsonObject.getValue("functionDeclarations").jsonArray
        assertEquals(listOf("end_session"), functions.map { it.jsonObject.getValue("name").jsonPrimitive.content })
    }

    @Test
    fun serverSetupIsEchoedWithTheTokenModelAndHandle() {
        val serverSetup = """{"model":"models/other","generationConfig":{"responseModalities":["AUDIO"]},"systemInstruction":{"parts":[{"text":"x"}]}}"""
        val config = proxy.copy(freeTier = false, reservationId = "res-1", model = "models/token-model", setupJson = serverSetup)
        val setup = LiveProtocol.buildSetup(config, null, "en", "", "", emptyList())
        assertTrue(setup.serverProvided)
        val body = json(setup.json).getValue("setup").jsonObject
        assertEquals("models/token-model", body.getValue("model").jsonPrimitive.content)
        assertEquals(JsonObject(emptyMap()), body.getValue("sessionResumption"))
        assertEquals("x", body.getValue("systemInstruction").jsonObject.getValue("parts").jsonArray[0].jsonObject.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun noToolsMeansNoToolsField() {
        val body = json(LiveProtocol.buildSetup(proxy, null, "en", "", "", emptyList()).json).getValue("setup").jsonObject
        assertFalse("tools" in body)
        assertNull(LiveTools.declarations(listOf("unknown")))
        val both = LiveTools.declarations(listOf(LiveTools.END_SESSION, LiveTools.PHONE_TASK))!!
        val phone = both[0].jsonObject.getValue("functionDeclarations").jsonArray[1].jsonObject
        assertEquals("task", phone.getValue("parameters").jsonObject.getValue("required").jsonArray[0].jsonPrimitive.content)
    }

    @Test
    fun realtimeFramesTurnsAndToolResponsesHaveTheLiveShapes() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val audio = json(LiveProtocol.buildRealtimeBlob(LiveProtocol.REALTIME_AUDIO_FIELD, LiveProtocol.INPUT_AUDIO_MIME_TYPE, pcm))
            .getValue("realtimeInput").jsonObject.getValue("audio").jsonObject
        assertEquals("audio/pcm;rate=16000", audio.getValue("mimeType").jsonPrimitive.content)
        assertContentEquals(pcm, Base64.decode(audio.getValue("data").jsonPrimitive.content))

        assertTrue(json(LiveProtocol.buildAudioStreamEnd()).getValue("realtimeInput").jsonObject.getValue("audioStreamEnd").jsonPrimitive.boolean)

        val text = json(LiveProtocol.buildClientTextTurn("a".repeat(2_500))).getValue("clientContent").jsonObject
        assertTrue(text.getValue("turnComplete").jsonPrimitive.boolean)
        val turn = text.getValue("turns").jsonArray[0].jsonObject
        assertEquals("user", turn.getValue("role").jsonPrimitive.content)
        assertEquals(2_000, turn.getValue("parts").jsonArray[0].jsonObject.getValue("text").jsonPrimitive.content.length)

        val imageTurn = json(LiveProtocol.buildClientImageTurn("image/jpeg", byteArrayOf(9), "What is this?"))
            .getValue("clientContent").jsonObject.getValue("turns").jsonArray[0].jsonObject.getValue("parts").jsonArray
        assertEquals("image/jpeg", imageTurn[0].jsonObject.getValue("inlineData").jsonObject.getValue("mimeType").jsonPrimitive.content)
        assertEquals("What is this?", imageTurn[1].jsonObject.getValue("text").jsonPrimitive.content)

        val response = json(LiveProtocol.buildToolResponse("call-1", "end_session", LiveTools.endingResponse()))
            .getValue("toolResponse").jsonObject.getValue("functionResponses").jsonArray[0].jsonObject
        assertEquals("call-1", response.getValue("id").jsonPrimitive.content)
        assertEquals("ending", response.getValue("response").jsonObject.getValue("result").jsonPrimitive.content)
    }

    @Test
    fun proxyConnectionAddsVisionSessionAndCapabilityQueryWithBearer() {
        val request = LiveProtocol.buildConnectRequest(proxy, "vision-1", requestImageTurns = true) { "pt-BR" }
        assertEquals(
            "wss://relay.example/api/pro/live/free?language=pt-BR&image_prompt=Describe&vision_session_id=vision-1&client_turns=image",
            request.url,
        )
        assertEquals("Bearer account-token", request.headers["Authorization"])
        assertEquals("pt-BR", request.headers["Accept-Language"])
        assertFalse("x-goog-api-key" in request.headers)
        // A failing language lookup only drops the header.
        assertFalse("Accept-Language" in LiveProtocol.buildConnectRequest(proxy, "v", false) { error("no locale") }.headers)
    }

    @Test
    fun privateConstrainedUrlNeverRepeatsItsTokenInAHeader() {
        val private = LiveSessionConfig(
            token = "ephemeral",
            model = "models/live",
            websocketUrl = "wss://generativelanguage.googleapis.com/ws/Constrained?access_token=ephemeral",
            expiresAtMs = 1L,
            reservationId = "res-9",
        )
        val request = LiveProtocol.buildConnectRequest(private, "vision-1", requestImageTurns = true) { "" }
        assertEquals(private.websocketUrl, request.url)
        assertTrue(request.headers.isEmpty())
        val withoutQueryToken = LiveProtocol.buildConnectRequest(private.copy(websocketUrl = "wss://g.example/ws"), "v", false) { "" }
        assertEquals("Token ephemeral", withoutQueryToken.headers["Authorization"])
        assertFalse("ephemeral" in private.toString())
    }

    @Test
    fun serverMessagesDecodeInHandlingOrder() {
        val audio = Base64.encode(byteArrayOf(10, 20, 30, 40))
        val events = LiveProtocol.parseServerMessage(
            """{"usageMetadata":{"totalTokenCount":12},"serverContent":{"inputTranscription":{"text":"oi"},
               "outputTranscription":{"text":"Olá"},"interrupted":true,
               "modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$audio"}},{"text":"ignored"}]},
               "turnComplete":true}}""",
        )!!
        assertTrue(events[0] is LiveServerEvent.UsageMetadata)
        assertEquals(LiveServerEvent.Transcription(true, "oi"), events[1])
        assertEquals(LiveServerEvent.Transcription(false, "Olá"), events[2])
        assertEquals(LiveServerEvent.Interrupted, events[3])
        assertContentEquals(byteArrayOf(10, 20, 30, 40), (events[4] as LiveServerEvent.ModelAudio).pcm)
        assertEquals(LiveServerEvent.TurnComplete, events[5])
        assertEquals(6, events.size)
    }

    @Test
    fun setupToolsErrorsAndProxyCapabilitiesDecode() {
        assertEquals(
            listOf(LiveServerEvent.SetupComplete, LiveServerEvent.SessionResumptionUpdate("h2"), LiveServerEvent.GoAway("30s")),
            LiveProtocol.parseServerMessage("""{"setupComplete":{},"sessionResumptionUpdate":{"newHandle":"h2"},"goAway":{"timeLeft":"30s"}}"""),
        )
        val calls = LiveProtocol.parseServerMessage(
            """{"toolCall":{"functionCalls":[{"id":"c1","name":"end_session"},{"id":"c2"},{"id":"c3","name":"phone_task","args":{"task":"x"}}]},
               "toolCallCancellation":{"ids":["c1",""]}}""",
        )!!
        assertEquals(listOf("end_session", "phone_task"), calls.filterIsInstance<LiveServerEvent.ToolCall>().map { it.name })
        assertEquals("x", calls.filterIsInstance<LiveServerEvent.ToolCall>()[1].args.getValue("task").jsonPrimitive.content)
        assertEquals(LiveServerEvent.ToolCallCancellation(listOf("c1")), calls.last())

        assertEquals(listOf(LiveServerEvent.Error(quotaExhausted = true)), LiveProtocol.parseServerMessage("""{"error":{"message":"live_quota_exhausted"},"setupComplete":{}}"""))
        assertEquals(listOf(LiveServerEvent.Error(quotaExhausted = false)), LiveProtocol.parseServerMessage("""{"error":{"message":"boom"}}"""))
        assertEquals(
            listOf(LiveServerEvent.ProxyCapabilities(true, 900_000, 1)),
            LiveProtocol.parseServerMessage("""{"cyanbridgeProxy":{"clientImageTurns":true,"maxImageBytes":900000,"maxImagesPerTurn":1}}"""),
        )
        assertNull(LiveProtocol.parseServerMessage("not json"))
        assertNull(LiveProtocol.parseServerMessage("[1,2]"))
        assertEquals(emptyList(), LiveProtocol.parseServerMessage("{}"))
        assertEquals("setupComplete", LiveProtocol.describeServerMessage("""{"setupComplete":{}}"""))
    }

    @Test
    fun queryValuesArePercentEncoded() {
        assertEquals("https://x/y?q=a%20b%26c%2Fd%C3%A9", LiveProtocol.appendQuery("https://x/y", "q", "a b&c/dé"))
        assertEquals("https://x/y?a=1&b=2", LiveProtocol.appendQuery("https://x/y?a=1", "b", "2"))
        assertEquals("end_session%2Cphone_task", LiveProtocol.encodeQueryComponent("end_session,phone_task"))
    }

    @Test
    fun sessionConfigRoutesAndBilling() {
        assertEquals(LiveConnectionRoute.FREE, proxy.route)
        assertTrue(proxy.viaProxy)
        assertFalse(proxy.hasBilledReservation)
        assertEquals(LiveTokenModes.FREE, proxy.mode)
        val economy = proxy.copy(freeTier = false, economy = true)
        assertEquals(LiveConnectionRoute.ECONOMY, economy.route)
        val private = proxy.copy(freeTier = false, reservationId = "res")
        assertEquals(LiveConnectionRoute.PRIVATE, private.route)
        assertTrue(private.hasBilledReservation)
        assertFalse(private.viaProxy)
        // A direct Free token (current servers): billed and released like every direct mode, no proxy query.
        val directFree = proxy.copy(reservationId = "res-free", token = "t", authorizationHeader = null, renewable = true)
        assertFalse(directFree.viaProxy)
        assertTrue(directFree.hasBilledReservation)
        assertEquals("wss://g.example/ws", LiveProtocol.buildConnectRequest(directFree.copy(websocketUrl = "wss://g.example/ws"), "v", true) { "" }.url)
        assertFalse(LiveSessionConfig("t", "m", "wss://x", 0L, LiveSessionConfig.DIRECT_RESERVATION).hasBilledReservation)
    }

    @Test
    fun aLabelledStillIsAnOpenTurnWithTextThenTheImage() {
        val note = json(LiveProtocol.buildClientImageNote(LiveProtocol.IMAGE_MIME_TYPE, byteArrayOf(1, 2, 3), LiveProtocol.STILL_NOTE_TEXT))
        val content = note.getValue("clientContent").jsonObject
        assertFalse(content.getValue("turnComplete").jsonPrimitive.boolean)
        val parts = content.getValue("turns").jsonArray[0].jsonObject.getValue("parts").jsonArray
        assertEquals(LiveProtocol.STILL_NOTE_TEXT, parts[0].jsonObject.getValue("text").jsonPrimitive.content)
        val inline = parts[1].jsonObject.getValue("inlineData").jsonObject
        assertEquals(LiveProtocol.IMAGE_MIME_TYPE, inline.getValue("mimeType").jsonPrimitive.content)
        assertEquals(Base64.encode(byteArrayOf(1, 2, 3)), inline.getValue("data").jsonPrimitive.content)
    }

    @Test
    fun usagePayloadsMatchTheRelay() {
        val withUsage = json(LiveRelayClient.usagePayload("r1", buildJsonObject { put("totalTokenCount", 5) }, 0, 0, 0))
        assertEquals(5, withUsage.getValue("usage_metadata").jsonObject.getValue("totalTokenCount").jsonPrimitive.int)
        assertFalse("delta_input_audio_ms" in withUsage)
        val deltas = json(LiveRelayClient.usagePayload("r1", null, 400, 800, 1))
        assertEquals(400, deltas.getValue("delta_input_audio_ms").jsonPrimitive.int)
        assertEquals(800, deltas.getValue("output_audio_ms").jsonPrimitive.int)
        assertEquals(1, deltas.getValue("delta_image_count").jsonPrimitive.int)
        val end = json(LiveRelayClient.reservationEndPayload("r1", 1, 2, 3))
        assertEquals(listOf("reservation_id", "input_audio_ms", "output_audio_ms", "image_count"), end.keys.toList())
        assertTrue(JsonArray(emptyList()).isEmpty())
    }
}
