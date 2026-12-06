package com.fersaiyan.cyanbridge.shared.live

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private class FakeSocket : LiveSocket {
    val sent = mutableListOf<String>()
    var closedWith: Pair<Int, String>? = null
    var cancelled = false

    override fun send(text: String): Boolean {
        if (closedWith != null || cancelled) return false
        sent += text
        return true
    }

    override fun close(code: Int, reason: String) {
        closedWith = code to reason
    }

    override fun cancel() {
        cancelled = true
    }

    fun frames(): List<JsonObject> = sent.map { Json.parseToJsonElement(it).jsonObject }

    fun audioFrames(): Int = frames().count { it["realtimeInput"]?.jsonObject?.containsKey("audio") == true }

    fun videoFrames(): Int = frames().count { it["realtimeInput"]?.jsonObject?.containsKey("video") == true }

    fun textTurns(): List<String> = frames().mapNotNull { frame ->
        frame["clientContent"]?.jsonObject?.get("turns")?.let {
            (it as kotlinx.serialization.json.JsonArray)[0].jsonObject["parts"]
                ?.let { parts -> (parts as kotlinx.serialization.json.JsonArray).last().jsonObject["text"]?.jsonPrimitive?.content }
        }
    }
}

private class FakeSockets : LiveSocketFactory {
    val requests = mutableListOf<LiveConnectRequest>()
    val listeners = mutableListOf<LiveSocketListener>()
    val sockets = mutableListOf<FakeSocket>()

    override fun connect(request: LiveConnectRequest, listener: LiveSocketListener): LiveSocket {
        requests += request
        listeners += listener
        return FakeSocket().also { sockets += it }
    }

    val listener get() = listeners.last()
    val socket get() = sockets.last()
}

private class FakeAudio : LiveAudioPort {
    var beginResult: String? = null
    var begun = 0
    var ended = 0
    var interrupted = 0
    val played = mutableListOf<ByteArray>()
    var playing = false
    var pcm: ((ByteArray) -> Unit)? = null
    var events: LiveAudioEvents? = null

    override suspend fun begin(onPcm16k: (ByteArray) -> Unit, events: LiveAudioEvents): String? {
        begun++
        pcm = onPcm16k
        this.events = events
        return beginResult
    }

    override fun play(pcm24k: ByteArray) {
        played += pcm24k
    }

    override fun interruptPlayback() {
        interrupted++
    }

    override val isPlaying: Boolean get() = playing

    override fun end() {
        ended++
    }

    override fun describeRoute(): String = "in=[Glasses (HFP)] out=[Glasses (HFP)]"

    var statsCalls = 0

    override fun takeInputStats(): LiveInputStats? {
        statsCalls++
        return null
    }
}

private class Recorder : LiveEngineListener {
    val announcements = mutableListOf<LiveAnnouncement>()
    val ended = mutableListOf<Pair<GeminiLiveState, String>>()

    override suspend fun announce(kind: LiveAnnouncement) {
        announcements += kind
    }

    override fun onEnded(state: GeminiLiveState, detail: String) {
        ended += state to detail
    }
}

private class FakeRelay : LiveRelayReporter {
    val released = mutableListOf<String>()
    val usage = mutableListOf<Triple<JsonObject?, Long, Long>>()
    var result = LiveUsageResult.OK

    override suspend fun releaseReservation(reservationId: String, inputAudioMs: Long, outputAudioMs: Long, imageCount: Int) {
        released += reservationId
    }

    override suspend fun reportUsage(
        reservationId: String,
        usageMetadata: JsonObject?,
        deltaInputMs: Long,
        deltaOutputMs: Long,
        deltaImages: Int,
    ): LiveUsageResult {
        usage += Triple(usageMetadata, deltaInputMs, deltaOutputMs)
        return result
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LiveSessionEngineTest {
    private val sockets = FakeSockets()
    private val audio = FakeAudio()
    private val recorder = Recorder()
    private val relay = FakeRelay()

    private fun TestScope.freeConfig() = LiveSessionConfig(
        token = "",
        model = LiveProtocol.PROXY_MODEL,
        websocketUrl = "wss://relay.example/api/pro/live/free?language=pt-BR",
        expiresAtMs = currentTime + 13 * 60_000L,
        reservationId = LiveSessionConfig.FREE_PROXY_RESERVATION,
        authorizationHeader = "Bearer account",
        freeTier = true,
    )

    private fun TestScope.privateConfig() = LiveSessionConfig(
        token = "ephemeral",
        model = "models/live",
        websocketUrl = "wss://google.example/ws?access_token=ephemeral",
        expiresAtMs = currentTime + 30 * 60_000L,
        reservationId = "res-1",
    )

    private fun TestScope.engine(
        settings: LiveEngineSettings = LiveEngineSettings(),
        images: LiveImageSource? = null,
        tokens: LiveTokenSource = LiveTokenSource { _, _, _ -> freeConfig() },
    ) = LiveSessionEngine(
        scope = backgroundScope,
        tokens = tokens,
        sockets = sockets,
        audio = audio,
        images = images,
        relay = relay,
        settings = settings,
        listener = recorder,
        clock = { currentTime },
        newSessionId = { "vision-1" },
        imageTurns = LiveImageTurns(LiveImageTurns.Rejection()),
        languageTag = { "pt-BR" },
    )

    private fun TestScope.openAndSetUp() {
        sockets.listener.onOpen()
        runCurrent()
        sockets.listener.onMessage("""{"setupComplete":{}}""")
        runCurrent()
    }

    private fun TestScope.speak(packets: Int) {
        repeat(packets) { audio.pcm!!(ByteArray(LiveProtocol.INPUT_CHUNK_BYTES)) }
        runCurrent()
    }

    private val modelAudio = """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQIDBA=="}}]}}}"""
    private val turnComplete = """{"serverContent":{"turnComplete":true}}"""

    @Test
    fun freeSessionListensStreamsSpeaksAndClosesAfterSixtyIdleSeconds() = runTest {
        val live = engine()
        live.start(LiveStartRequest(language = "pt-BR", imagePrompt = "Describe"))
        runCurrent()
        assertEquals(GeminiLiveState.CONNECTING, live.ui.value.state)
        assertEquals(LiveConnectionRoute.FREE, live.ui.value.route)
        assertEquals(1, audio.begun)
        assertEquals(listOf(LiveAnnouncement.INITIALIZING), recorder.announcements)
        assertTrue("vision_session_id=vision-1" in sockets.requests.single().url)
        assertEquals("Bearer account", sockets.requests.single().headers["Authorization"])

        sockets.listener.onOpen()
        runCurrent()
        assertTrue(sockets.socket.frames().single().containsKey("setup"))
        sockets.listener.onMessage("""{"setupComplete":{}}""")
        runCurrent()
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
        assertEquals(LivePhase.LISTENING, live.ui.value.phase)
        assertEquals("in=[Glasses (HFP)] out=[Glasses (HFP)]", live.ui.value.audioRoute)

        // A 16-packet delay line (Android's visual hold) sits between the microphone and Gemini.
        speak(20)
        assertEquals(4, sockets.socket.audioFrames())

        sockets.listener.onMessage("""{"serverContent":{"inputTranscription":{"text":"o que "}}}""")
        sockets.listener.onMessage("""{"serverContent":{"inputTranscription":{"text":"é isso"}}}""")
        sockets.listener.onMessage(modelAudio)
        sockets.listener.onMessage("""{"serverContent":{"outputTranscription":{"text":"Uma caneca."}}}""")
        runCurrent()
        assertContentEquals(byteArrayOf(1, 2, 3, 4), audio.played.single())
        assertEquals(LivePhase.SPEAKING, live.ui.value.phase)
        assertEquals("o que é isso", live.ui.value.userText)
        assertEquals("Uma caneca.", live.ui.value.modelText)

        sockets.listener.onMessage(turnComplete)
        runCurrent()
        assertEquals(LivePhase.LISTENING, live.ui.value.phase)
        advanceTimeBy(59_000L)
        runCurrent()
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
        advanceTimeBy(1_500L)
        runCurrent()
        assertEquals(GeminiLiveState.STOPPED, live.ui.value.state)
        assertEquals(LivePhase.ENDED, live.ui.value.phase)
        assertEquals(1, audio.ended)
        assertEquals(LiveAnnouncement.ENDED, recorder.announcements.last())
        assertEquals(1000, sockets.socket.closedWith?.first)
        assertEquals(GeminiLiveState.STOPPED, recorder.ended.single().first)
        assertTrue(relay.released.isEmpty(), "the free proxy has no reservation to release")
    }

    @Test
    fun aSessionWithNoQuestionClosesSixtySecondsAfterItIsReady() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        advanceTimeBy(60_500L)
        runCurrent()
        assertEquals(GeminiLiveState.STOPPED, live.ui.value.state)
        assertTrue(recorder.ended.single().second.startsWith("Closed after 60 s"))
    }

    @Test
    fun speechKeepsTheSessionOpen() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        advanceTimeBy(50_000L)
        val loud = LivePcm.toLittleEndianBytes(ShortArray(640) { if (it % 2 == 0) 3_000 else -3_000 })
        repeat(3) { audio.pcm!!(loud) }
        runCurrent()
        assertTrue(live.ui.value.userSpeaking)
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
    }

    @Test
    fun endSessionToolEndsAfterTheGoodbyeWasHeard() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onMessage("""{"toolCall":{"functionCalls":[{"id":"call-1","name":"end_session","args":{}}]}}""")
        runCurrent()
        val response = sockets.socket.frames().last().getValue("toolResponse").jsonObject
        assertTrue("call-1" in response.toString() && "ending" in response.toString())
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)

        audio.playing = true
        sockets.listener.onMessage(modelAudio)
        sockets.listener.onMessage(turnComplete)
        runCurrent()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state, "waits while the goodbye still plays")
        audio.playing = false
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(GeminiLiveState.STOPPED, live.ui.value.state)
        assertEquals("Ended by voice", recorder.ended.single().second)
    }

    @Test
    fun endSessionWithoutAReplyEndsAfterEightSeconds() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onMessage("""{"toolCall":{"functionCalls":[{"id":"c","name":"end_session"}]}}""")
        runCurrent()
        advanceTimeBy(7_900L)
        runCurrent()
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(GeminiLiveState.STOPPED, live.ui.value.state)
    }

    @Test
    fun phoneTaskIsUnavailableAndLiveContinues() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onMessage("""{"toolCall":{"functionCalls":[{"id":"p","name":"phone_task","args":{"task":"call mom"}}]}}""")
        sockets.listener.onMessage("""{"toolCall":{"functionCalls":[{"id":"q","name":"mystery"}]}}""")
        runCurrent()
        val responses = sockets.socket.frames().mapNotNull { it["toolResponse"]?.toString() }
        assertTrue("unavailable" in responses[0])
        assertTrue("Unknown tool" in responses[1])
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
    }

    @Test
    fun openingPhotoGoesInAsAVideoFrameOnceSetUp() = runTest {
        val photo = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2)
        val live = engine(images = LiveImageSource { reason -> photo.takeIf { reason == "opening" } })
        live.start(LiveStartRequest("en", "Describe", openingPrompt = "What is in front of me?"))
        runCurrent()
        assertEquals(0, sockets.socket.videoFrames())
        openAndSetUp()
        assertEquals(1, sockets.socket.videoFrames())
        assertEquals(1, live.ui.value.imagesSent)
        // Not a proxy that announced single turns: frame, wait for ingestion, then the question.
        assertTrue(sockets.socket.textTurns().isEmpty())
        advanceTimeBy(LiveSessionPolicy.IMAGE_INGEST_WAIT_MS + 10)
        runCurrent()
        assertEquals(listOf("What is in front of me?"), sockets.socket.textTurns())
    }

    @Test
    fun aLateOpeningPhotoHoldsTheFirstTurnUntilItArrives() = runTest {
        val live = engine(
            images = LiveImageSource {
                delay(3_000L)
                byteArrayOf(1, 2, 3)
            },
        )
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        val loud = LivePcm.toLittleEndianBytes(ShortArray(640) { if (it % 2 == 0) 3_000 else -3_000 })
        repeat(10) { audio.pcm!!(loud) }
        speak(30)
        assertEquals(7, sockets.socket.audioFrames(), "speech streams, the silent tail is held")
        advanceTimeBy(3_100L)
        runCurrent()
        assertEquals(1, sockets.socket.videoFrames())
        val frames = sockets.socket.frames()
        val videoIndex = frames.indexOfFirst { it["realtimeInput"]?.jsonObject?.containsKey("video") == true }
        assertTrue(frames.drop(videoIndex + 1).any { it["realtimeInput"]?.jsonObject?.containsKey("audio") == true }, "held audio follows the photo")
    }

    @Test
    fun anOpeningPhotoAfterTheSixSecondWaitStillGoesInAsVisualContext() = runTest {
        val live = engine(
            images = LiveImageSource {
                delay(9_000L)
                byteArrayOf(4, 4, 4)
            },
        )
        live.start(LiveStartRequest("en", "Describe", openingPrompt = "Hi"))
        runCurrent()
        openAndSetUp()
        advanceTimeBy(6_100L)
        runCurrent()
        assertEquals(listOf("Hi"), sockets.socket.textTurns(), "the prompt does not wait for a late photo")
        assertEquals(0, sockets.socket.videoFrames())
        assertEquals("Glasses vision: opening photo still on its way", live.ui.value.vision)
        advanceTimeBy(3_000L)
        runCurrent()
        assertEquals(1, sockets.socket.videoFrames())
        assertEquals(1, live.ui.value.imagesSent)
        assertEquals("Glasses vision: late opening photo sent", live.ui.value.vision)
    }

    @Test
    fun losingEchoCancellationMutesTheMicrophoneWhileGeminiSpeaks() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        audio.events!!.onEchoCancellation(false)
        audio.events!!.onInputNotice("Using the iPhone microphone: the glasses microphone sent no audio")
        runCurrent()
        assertEquals("Using the iPhone microphone: the glasses microphone sent no audio", live.ui.value.detail)
        audio.playing = true
        speak(40)
        assertEquals(0, sockets.socket.audioFrames())
        audio.playing = false
        speak(20)
        assertEquals(4, sockets.socket.audioFrames())
    }

    @Test
    fun microphoneAudioThatOnlyStartsAfterACaptureRestartIsStillSent() = runTest {
        val live = engine(settings = LiveEngineSettings(echo = LiveEchoMode.HALF_DUPLEX))
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        // The platform is restarting its capture: nothing for a few seconds, the session keeps listening.
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(0, sockets.socket.audioFrames())
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
        speak(40)
        assertEquals(24, sockets.socket.audioFrames(), "packets_sent grows once buffers flow")
    }

    @Test
    fun microphoneLevelsAreReadEveryFiveSeconds() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        advanceTimeBy(10_100L)
        runCurrent()
        assertEquals(2, audio.statsCalls)
        live.stop()
        runCurrent()
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(2, audio.statsCalls, "no more reads after the end")
    }

    @Test
    fun aMissingOpeningPhotoStillSendsThePrompt() = runTest {
        val live = engine(images = LiveImageSource { null })
        live.start(LiveStartRequest("en", "Describe", openingPrompt = "Hello"))
        runCurrent()
        openAndSetUp()
        assertEquals(listOf("Hello"), sockets.socket.textTurns())
        assertEquals(0, sockets.socket.videoFrames())
        assertTrue("no opening photo" in live.ui.value.vision)
    }

    @Test
    fun buttonPhotosGoInOnlyWhileListening() = runTest {
        val live = engine()
        live.offerManualPhoto(byteArrayOf(1))
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        live.offerManualPhoto(byteArrayOf(1))
        runCurrent()
        assertEquals(0, sockets.socket.videoFrames())
        openAndSetUp()
        live.offerManualPhoto(byteArrayOf(1, 2))
        runCurrent()
        assertEquals(1, sockets.socket.videoFrames())
        assertEquals("Glasses vision: manual AI-photo queued", live.ui.value.vision)
    }

    @Test
    fun everyTurnModeTakesAStillWhenSpeechStarts() = runTest {
        var captures = 0
        val live = engine(
            settings = LiveEngineSettings(vision = LiveVisionSettings(LiveVisionMode.EVERY_TURN)),
            images = LiveImageSource {
                captures++
                delay(1_000L)
                byteArrayOf(7)
            },
        )
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        assertEquals(0, captures, "EVERY_TURN takes no opening photo")
        val loud = LivePcm.toLittleEndianBytes(ShortArray(640) { if (it % 2 == 0) 3_000 else -3_000 })
        repeat(4) { audio.pcm!!(loud) }
        runCurrent()
        assertEquals(1, captures)
        repeat(4) { audio.pcm!!(loud) }
        runCurrent()
        assertEquals(1, captures, "one capture at a time")
        advanceTimeBy(1_100L)
        runCurrent()
        assertEquals(1, sockets.socket.videoFrames())
    }

    @Test
    fun intervalModeTakesPhotosOnlyWhileGeminiIsQuiet() = runTest {
        var captures = 0
        val live = engine(
            settings = LiveEngineSettings(vision = LiveVisionSettings(LiveVisionMode.INTERVAL, intervalMs = 1_000L), idleTimeoutFromSetup = false),
            images = LiveImageSource {
                captures++
                byteArrayOf(5)
            },
        )
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        assertEquals(1, captures, "the opening photo")
        advanceTimeBy(20_100L)
        runCurrent()
        assertEquals(2, captures, "the interval is raised to 20 s")
        audio.playing = true
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(2, captures)
        audio.playing = false
        advanceTimeBy(20_000L)
        runCurrent()
        assertEquals(3, captures)
        assertEquals(3, sockets.socket.videoFrames())
    }

    @Test
    fun freeImageBudgetKeepsTwoForTheButton() = runTest {
        var captures = 0
        val live = engine(
            settings = LiveEngineSettings(vision = LiveVisionSettings(LiveVisionMode.INTERVAL, intervalMs = 20_000L), idleTimeoutFromSetup = false),
            images = LiveImageSource {
                captures++
                byteArrayOf(5)
            },
        )
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        advanceTimeBy(9 * 20_000L + 100L)
        runCurrent()
        assertEquals(8, sockets.socket.videoFrames(), "opening photo + 7 interval photos, then 2 are kept")
        assertTrue("budget" in live.ui.value.vision)
        repeat(3) { live.offerManualPhoto(byteArrayOf(1)) }
        runCurrent()
        assertEquals(10, sockets.socket.videoFrames(), "the proxy's ten-image limit")
    }

    @Test
    fun freeQueueRefusalEndsWithoutRetry() = runTest {
        val live = engine()
        live.start(LiveStartRequest("pt-BR", "Describe"))
        runCurrent()
        sockets.listener.onFailure(429, "bad server response", null)
        runCurrent()
        assertEquals(GeminiLiveState.ERROR, live.ui.value.state)
        assertTrue("HTTP 429" in live.ui.value.detail)
        assertEquals(LiveAnnouncement.FREE_BUSY, recorder.announcements.last())
        assertEquals(1, sockets.requests.size)
        assertEquals(1, audio.ended)
    }

    @Test
    fun aMeteredSessionIsNeverReconnected() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onClosed(1000, "session_rotation")
        runCurrent()
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(GeminiLiveState.STOPPED, live.ui.value.state)
        assertEquals(1, sockets.requests.size)
        assertEquals(LiveAnnouncement.SESSION_ENDED, recorder.announcements.last())
    }

    @Test
    fun meteredSessionsStopAtFiveMinutes() = runTest {
        val live = engine(settings = LiveEngineSettings(idleTimeoutFromSetup = false))
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        advanceTimeBy(5 * 60_000L - 1_000L)
        runCurrent()
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
        advanceTimeBy(2_000L)
        runCurrent()
        assertEquals(GeminiLiveState.STOPPED, live.ui.value.state)
        assertEquals(LiveAnnouncement.SESSION_ENDED, recorder.announcements.last())
    }

    @Test
    fun privateSessionReconnectsWithItsResumptionHandleAndReportsUsage() = runTest {
        val live = engine(tokens = { _, _, _ -> privateConfig() })
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        assertEquals(LiveConnectionRoute.PRIVATE, live.ui.value.route)
        assertFalse("Authorization" in sockets.requests.single().headers, "the constrained URL carries the token")
        assertEquals("pt-BR", sockets.requests.single().headers["Accept-Language"])
        openAndSetUp()
        sockets.listener.onMessage("""{"sessionResumptionUpdate":{"newHandle":"handle-7"}}""")
        speak(20)
        sockets.listener.onMessage(modelAudio)
        sockets.listener.onMessage(turnComplete)
        sockets.listener.onMessage("""{"usageMetadata":{"totalTokenCount":42}}""")
        runCurrent()
        assertEquals(2, relay.usage.size)
        assertEquals(160L, relay.usage[0].second, "4 packets of 40 ms reached Gemini")
        assertEquals(42, relay.usage[1].first?.get("totalTokenCount")?.jsonPrimitive?.content?.toInt())

        sockets.listener.onClosed(1011, "internal error")
        runCurrent()
        assertEquals(GeminiLiveState.RECONNECTING, live.ui.value.state)
        advanceTimeBy(1_100L)
        runCurrent()
        assertEquals(2, sockets.requests.size)
        sockets.listener.onOpen()
        runCurrent()
        val setup = sockets.socket.frames().single().getValue("setup").jsonObject
        assertEquals("handle-7", setup.getValue("sessionResumption").jsonObject.getValue("handle").jsonPrimitive.content)

        live.stop()
        runCurrent()
        assertEquals(listOf("res-1"), relay.released)
    }

    @Test
    fun privateSessionRenewsItsSocketAtNineMinutes() = runTest {
        val live = engine(tokens = { _, _, _ -> privateConfig() }, settings = LiveEngineSettings(idleTimeoutFromSetup = false))
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onMessage("""{"sessionResumptionUpdate":{"newHandle":"h"}}""")
        runCurrent()
        advanceTimeBy(9 * 60_000L + 100L)
        runCurrent()
        assertEquals(1000 to "session_resumption", sockets.sockets[0].closedWith)
        // The socket reports its own close: reconnect after 1 s.
        sockets.listeners[0].onClosed(1000, "session_resumption")
        runCurrent()
        advanceTimeBy(1_100L)
        runCurrent()
        assertEquals(2, sockets.requests.size)
        assertEquals(GeminiLiveState.RECONNECTING, live.ui.value.state)
    }

    @Test
    fun privateFailureBeforeSetupReleasesTheReservation() = runTest {
        val live = engine(tokens = { _, _, _ -> privateConfig() })
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        sockets.listener.onFailure(null, "timed out", null)
        runCurrent()
        assertEquals(GeminiLiveState.ERROR, live.ui.value.state)
        assertEquals(listOf("res-1"), relay.released)
        assertEquals(LiveAnnouncement.GENERIC_FAILURE, recorder.announcements.last())
    }

    @Test
    fun quotaExhaustedMidSessionStops() = runTest {
        relay.result = LiveUsageResult.QUOTA_EXHAUSTED
        val live = engine(tokens = { _, _, _ -> privateConfig() })
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onMessage("""{"usageMetadata":{"totalTokenCount":5}}""")
        runCurrent()
        assertEquals(GeminiLiveState.ERROR, live.ui.value.state)
        assertTrue("quota" in live.ui.value.detail)
    }

    @Test
    fun tokenRejectionsAreSpokenAndEndTheSession() = runTest {
        val live = engine(tokens = { _, _, _ -> throw LiveTokenRejection("live_concurrent_session", 409, retryAfterMs = 30_000L, activeMode = "Economy") })
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        assertEquals(GeminiLiveState.ERROR, live.ui.value.state)
        assertTrue(live.ui.value.detail.startsWith("Another Economy session is still active"))
        assertEquals(LiveAnnouncement.PRIVATE_SESSION_BUSY, recorder.announcements.last())
        assertTrue(sockets.requests.isEmpty())
        assertEquals(1, audio.ended)
    }

    @Test
    fun signInIsRequired() = runTest {
        val live = engine(tokens = { _, _, _ -> error(LiveTokenClient.SIGN_IN_REQUIRED) })
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        assertEquals(LiveTokenClient.SIGN_IN_REQUIRED, live.ui.value.detail)
        assertEquals(LiveAnnouncement.SIGN_IN_REQUIRED, recorder.announcements.last())
    }

    @Test
    fun microphoneFailureEndsTheStart() = runTest {
        audio.beginResult = "Microphone permission is required for Gemini Live"
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        assertEquals(GeminiLiveState.ERROR, live.ui.value.state)
        assertEquals("Microphone permission is required for Gemini Live", live.ui.value.detail)
        assertTrue(sockets.requests.isEmpty(), "no socket after the microphone failed")
    }

    @Test
    fun interruptionDropsQueuedSpeech() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onMessage(modelAudio)
        runCurrent()
        assertTrue(live.ui.value.modelSpeaking)
        sockets.listener.onMessage("""{"serverContent":{"interrupted":true}}""")
        runCurrent()
        assertEquals(1, audio.interrupted)
        assertFalse(live.ui.value.modelSpeaking)
        assertEquals("Gemini was interrupted. Listening for you.", live.ui.value.detail)
    }

    @Test
    fun halfDuplexDropsTheMicrophoneWhileGeminiPlays() = runTest {
        val live = engine(settings = LiveEngineSettings(echo = LiveEchoMode.HALF_DUPLEX))
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        audio.playing = true
        speak(40)
        assertEquals(0, sockets.socket.audioFrames())
        audio.playing = false
        speak(40)
        assertEquals(24, sockets.socket.audioFrames())
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
    }

    @Test
    fun audioInterruptionPausesTheStreamAndResumes() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        audio.events!!.onInterruption(began = true)
        runCurrent()
        speak(40)
        assertEquals(0, sockets.socket.audioFrames())
        assertEquals(1, sockets.socket.frames().count { it.toString().contains("audioStreamEnd") }, "Gemini flushes its cached audio")
        audio.events!!.onInterruption(began = false)
        runCurrent()
        speak(20)
        assertEquals(4, sockets.socket.audioFrames())
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
    }

    @Test
    fun aSecondStartAddsAPhotoQuestionOrIsIgnored() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        assertEquals(1, sockets.requests.size)
        live.start(LiveStartRequest("en", "Describe", openingPrompt = "And this?", openingImage = byteArrayOf(4, 2)))
        runCurrent()
        assertEquals(1, sockets.socket.videoFrames())
        advanceTimeBy(LiveSessionPolicy.IMAGE_INGEST_WAIT_MS + 10)
        runCurrent()
        assertEquals(listOf("And this?"), sockets.socket.textTurns())
    }

    @Test
    fun aStoppedEngineStartsAgain() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        live.stop()
        runCurrent()
        assertEquals(GeminiLiveState.STOPPED, live.ui.value.state)
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        assertEquals(2, sockets.requests.size)
        assertEquals(2, audio.begun)
        assertEquals(GeminiLiveState.CONNECTING, live.ui.value.state)
    }

    @Test
    fun serverErrorEndsTheSession() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onMessage("""{"error":{"message":"live_quota_exhausted"}}""")
        runCurrent()
        assertEquals(GeminiLiveState.ERROR, live.ui.value.state)
        assertEquals("Live quota exhausted. Please wait for quota reset or upgrade.", live.ui.value.detail)
    }

    @Test
    fun anExpiredGrantIsNotConnected() = runTest {
        val live = engine(tokens = { _, _, _ -> freeConfig().copy(expiresAtMs = 0L) })
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        assertTrue(sockets.requests.isEmpty())
        assertEquals(GeminiLiveState.ERROR, live.ui.value.state)
        assertEquals("Live session expired. Start a new session.", live.ui.value.detail)
    }
}
