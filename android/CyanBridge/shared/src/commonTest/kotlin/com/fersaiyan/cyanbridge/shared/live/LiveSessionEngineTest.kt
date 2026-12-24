package com.fersaiyan.cyanbridge.shared.live

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@OptIn(ExperimentalEncodingApi::class)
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

    /** The PCM of every audio frame, in order. */
    fun audioPayloads(): List<ByteArray> = frames().mapNotNull { frame ->
        frame["realtimeInput"]?.jsonObject?.get("audio")?.jsonObject?.get("data")?.jsonPrimitive?.content?.let { Base64.decode(it) }
    }

    fun silentAudioFrames(): Int = audioPayloads().count { packet -> packet.all { it == 0.toByte() } }

    fun videoFrames(): Int = frames().count { it["realtimeInput"]?.jsonObject?.containsKey("video") == true }

    fun audioStreamEnds(): Int = frames().count { it["realtimeInput"]?.jsonObject?.containsKey("audioStreamEnd") == true }

    fun textTurns(): List<String> = frames().mapNotNull { frame ->
        frame["clientContent"]?.jsonObject?.get("turns")?.let {
            (it as JsonArray)[0].jsonObject["parts"]
                ?.let { parts -> (parts as JsonArray).last().jsonObject["text"]?.jsonPrimitive?.content }
        }
    }

    /** Labelled per-turn stills: open `clientContent` turns (text, then the image). */
    fun stillNotes(): List<String> = frames().mapNotNull { frame ->
        val content = frame["clientContent"]?.jsonObject ?: return@mapNotNull null
        if (content["turnComplete"]?.jsonPrimitive?.boolean != false) return@mapNotNull null
        content.getValue("turns").jsonArray[0].jsonObject.getValue("parts").jsonArray[0].jsonObject["text"]?.jsonPrimitive?.content
    }

    fun index(predicate: (JsonObject) -> Boolean): Int = frames().indexOfFirst(predicate)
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
    /** How long each spoken notice takes (the "Initializing Live" cue, for example). */
    val speakingMs = mutableMapOf<LiveAnnouncement, Long>()

    override suspend fun announce(kind: LiveAnnouncement) {
        announcements += kind
        speakingMs[kind]?.let { delay(it) }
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

/** Grants direct-token windows: call n gets token "t<n>"; [failures] makes call n throw instead. */
private class FakeTokens(private val window: (Int) -> LiveSessionConfig) : LiveTokenSource {
    val renewals = mutableListOf<LiveTokenRenewal?>()
    val failures = mutableMapOf<Int, Throwable>()

    override suspend fun requestSession(language: String, imagePrompt: String, tools: List<String>, renewal: LiveTokenRenewal?): LiveSessionConfig {
        renewals += renewal
        failures[renewals.size]?.let { throw it }
        return window(renewals.size)
    }
}

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalEncodingApi::class)
class LiveSessionEngineTest {
    private val sockets = FakeSockets()
    private val audio = FakeAudio()
    private val recorder = Recorder()
    private val relay = FakeRelay()

    /** The old server's Free proxy session (explicit restart, five-minute cap, ten images). */
    private fun TestScope.freeConfig() = LiveSessionConfig(
        token = "",
        model = LiveProtocol.PROXY_MODEL,
        websocketUrl = "wss://relay.example/api/pro/live/free?language=pt-BR",
        expiresAtMs = currentTime + 13 * 60_000L,
        reservationId = LiveSessionConfig.FREE_PROXY_RESERVATION,
        authorizationHeader = "Bearer account",
        freeTier = true,
    )

    /** An old server's Private token: direct, but not renewable (session resumption at nine minutes). */
    private fun TestScope.privateConfig() = LiveSessionConfig(
        token = "ephemeral",
        model = "models/live",
        websocketUrl = "wss://google.example/ws?access_token=ephemeral",
        expiresAtMs = currentTime + 30 * 60_000L,
        reservationId = "res-1",
    )

    /** A current server's direct token for one five-minute window (every mode). */
    private fun TestScope.directConfig(
        n: Int,
        mode: String = LiveTokenModes.FREE,
        fallbackFrom: String? = null,
        maxImages: Int = 20,
    ) = LiveSessionConfig(
        token = "t$n",
        model = "models/live",
        websocketUrl = "wss://google.example/ws?access_token=t$n",
        expiresAtMs = currentTime + 5 * 60_000L,
        reservationId = "res-1",
        economy = mode == LiveTokenModes.ECONOMY,
        freeTier = mode == LiveTokenModes.FREE,
        mode = mode,
        fallbackFrom = fallbackFrom,
        renewable = true,
        maxImagesPerSession = maxImages,
    )

    private fun TestScope.directTokens(mode: String = LiveTokenModes.FREE, fallbackFrom: String? = null, maxImages: Int = 20) =
        FakeTokens { n -> directConfig(n, mode, fallbackFrom, maxImages) }

    private fun TestScope.engine(
        settings: LiveEngineSettings = LiveEngineSettings(),
        images: LiveImageSource? = null,
        tokens: LiveTokenSource = LiveTokenSource { _, _, _, _ -> freeConfig() },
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

    /** Quiet 40 ms packets (digital silence). */
    private fun TestScope.speak(packets: Int) {
        repeat(packets) { audio.pcm!!(ByteArray(LiveProtocol.INPUT_CHUNK_BYTES)) }
        runCurrent()
    }

    private val loud = LivePcm.toLittleEndianBytes(ShortArray(640) { if (it % 2 == 0) 3_000 else -3_000 })

    /** Voiced 40 ms packets. */
    private fun TestScope.speakLoud(packets: Int) {
        repeat(packets) { audio.pcm!!(loud) }
        runCurrent()
    }

    private val openingOnly = LiveEngineSettings(vision = LiveVisionSettings(LiveVisionMode.OPENING))
    private val modelAudio = """{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQIDBA=="}}]}}}"""
    private val turnComplete = """{"serverContent":{"turnComplete":true}}"""

    private fun isAudio(frame: JsonObject) = frame["realtimeInput"]?.jsonObject?.containsKey("audio") == true

    private fun isVideo(frame: JsonObject) = frame["realtimeInput"]?.jsonObject?.containsKey("video") == true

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

        // No delay line any more (Android 2.6.0): every packet streams as captured.
        speak(20)
        assertEquals(20, sockets.socket.audioFrames())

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
        speakLoud(3)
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
        val live = engine(settings = openingOnly, images = LiveImageSource { reason -> photo.takeIf { reason == "opening" } })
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
    fun aDirectSessionSendsThePhotoQuestionAsOneOrderedTurn() = runTest {
        val photo = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9)
        val live = engine(settings = openingOnly, images = LiveImageSource { photo }, tokens = directTokens())
        live.start(LiveStartRequest("en", "Describe", openingPrompt = "What is in front of me?"))
        runCurrent()
        openAndSetUp()
        assertEquals(0, sockets.socket.videoFrames(), "direct Google sessions take the image inside the turn")
        assertEquals(listOf("What is in front of me?"), sockets.socket.textTurns())
        assertEquals(1, live.ui.value.imagesSent)
    }

    @Test
    fun aLateOpeningPhotoHoldsTheFirstTurnUntilItArrives() = runTest {
        val live = engine(
            settings = openingOnly.copy(visualHoldAfterSpeechMs = LiveSessionPolicy.HEYCYAN_VISUAL_HOLD_TIMEOUT_MS),
            images = LiveImageSource {
                delay(3_000L)
                byteArrayOf(1, 2, 3)
            },
        )
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        speakLoud(10)
        speak(30)
        assertEquals(10, sockets.socket.audioFrames(), "speech streams at once, the silent tail is held")
        advanceTimeBy(3_100L)
        runCurrent()
        assertEquals(1, sockets.socket.videoFrames())
        assertEquals(10, sockets.socket.audioFrames(), "the tail waits until Gemini took the frame in")
        advanceTimeBy(LiveSessionPolicy.IMAGE_INGEST_WAIT_MS)
        runCurrent()
        assertEquals(40, sockets.socket.audioFrames())
        val frames = sockets.socket.frames()
        val videoIndex = frames.indexOfFirst(::isVideo)
        assertEquals(30, frames.drop(videoIndex + 1).count(::isAudio), "held audio follows the photo")
    }

    @Test
    fun anOpeningPhotoAfterTheSixSecondWaitStillGoesInAsVisualContext() = runTest {
        val live = engine(
            settings = openingOnly,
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
    fun aHandedOverPhotoOpensTheSessionWithItsOwnPromptAndNoSecondShutter() = runTest {
        var captures = 0
        val live = engine(settings = openingOnly, images = LiveImageSource { captures++; byteArrayOf(7) }, tokens = directTokens())
        live.start(
            LiveStartRequest(
                "en",
                "Describe",
                openingPrompt = "Greet the user",
                openingPhoto = LiveOpeningPhoto(waitMs = 7_000L, promptWithPhoto = "What is this?", promptWithoutPhoto = "Greet the user") {
                    delay(2_000L)
                    byteArrayOf(1, 2, 3)
                },
            ),
        )
        runCurrent()
        openAndSetUp()
        assertTrue(sockets.socket.textTurns().isEmpty(), "the opening turn waits for its photo")
        advanceTimeBy(2_100L)
        runCurrent()
        assertEquals(listOf("What is this?"), sockets.socket.textTurns())
        assertEquals(1, live.ui.value.imagesSent)
        assertEquals(0, captures, "the question's photo is the opening photo")
    }

    @Test
    fun aHandedOverPhotoThatNeverComesLeavesThePlainPrompt() = runTest {
        val live = engine(tokens = directTokens())
        live.start(
            LiveStartRequest(
                "en",
                "Describe",
                openingPhoto = LiveOpeningPhoto(waitMs = 7_000L, promptWithPhoto = "What is this?", promptWithoutPhoto = "Greet the user") {
                    delay(60_000L)
                    null
                },
            ),
        )
        runCurrent()
        openAndSetUp()
        advanceTimeBy(7_100L)
        runCurrent()
        assertEquals(listOf("Greet the user"), sockets.socket.textTurns())
        assertEquals(0, live.ui.value.imagesSent)
    }

    @Test
    fun aHandedOverPhotoIsAddedToARunningSessionWhenItArrives() = runTest {
        val live = engine(tokens = directTokens())
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        live.start(
            LiveStartRequest(
                "en",
                "Describe",
                openingPrompt = "Greet the user",
                openingPhoto = LiveOpeningPhoto(waitMs = 7_000L, promptWithPhoto = "And this?", promptWithoutPhoto = "Greet the user") {
                    delay(1_000L)
                    byteArrayOf(5)
                },
            ),
        )
        runCurrent()
        assertEquals(1, sockets.requests.size)
        advanceTimeBy(1_100L)
        runCurrent()
        assertEquals(listOf("And this?"), sockets.socket.textTurns())
    }

    @Test
    fun losingEchoCancellationGatesTheMicrophoneWhileGeminiSpeaks() = runTest {
        val live = engine()
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        audio.events!!.onEchoCancellation(false)
        audio.events!!.onInputNotice("Using the iPhone microphone: the glasses microphone sent no audio")
        runCurrent()
        assertEquals("Using the iPhone microphone: the glasses microphone sent no audio", live.ui.value.detail)
        audio.playing = true
        speakLoud(40)
        // The stream stays continuous for Gemini's VAD: silence of the same length, never Gemini's own voice.
        assertEquals(40, sockets.socket.audioFrames())
        assertEquals(40, sockets.socket.silentAudioFrames())
        audio.playing = false
        speakLoud(20)
        assertEquals(60, sockets.socket.audioFrames())
        assertEquals(40, sockets.socket.silentAudioFrames())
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
        assertEquals(40, sockets.socket.audioFrames(), "packets_sent grows once buffers flow")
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
        val live = engine(settings = openingOnly, images = LiveImageSource { null })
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
        speakLoud(4)
        assertEquals(1, captures)
        speakLoud(4)
        assertEquals(1, captures, "one capture at a time")
        advanceTimeBy(1_100L)
        runCurrent()
        // The old proxy never announced client images: a realtime frame.
        assertEquals(1, sockets.socket.videoFrames())
        assertTrue(sockets.socket.stillNotes().isEmpty())
    }

    @Test
    fun everyTurnStillsGoAsLabelledNotesOnDirectSessionsAndReleaseTheHeldTail() = runTest {
        val live = engine(
            settings = LiveEngineSettings(vision = LiveVisionSettings(LiveVisionMode.EVERY_TURN)),
            images = LiveImageSource {
                delay(1_000L)
                byteArrayOf(7, 7)
            },
            tokens = directTokens(),
        )
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        speakLoud(4)
        speak(20)
        assertEquals(4, sockets.socket.audioFrames(), "the turn's silent tail waits for its still")
        advanceTimeBy(1_100L)
        runCurrent()
        assertEquals(listOf(LiveProtocol.STILL_NOTE_TEXT), sockets.socket.stillNotes())
        assertEquals(0, sockets.socket.videoFrames())
        assertEquals(4, sockets.socket.audioFrames())
        advanceTimeBy(LiveSessionPolicy.IMAGE_INGEST_WAIT_MS)
        runCurrent()
        assertEquals(24, sockets.socket.audioFrames(), "released once Gemini had the still for 800 ms")
        val noteIndex = sockets.socket.index { it["clientContent"] != null }
        assertEquals(20, sockets.socket.frames().drop(noteIndex + 1).count(::isAudio))
    }

    @Test
    fun aStillThatNeverComesReleasesTheTurnSoonAfterSpeechEnds() = runTest {
        val live = engine(
            settings = LiveEngineSettings(vision = LiveVisionSettings(LiveVisionMode.EVERY_TURN)),
            images = LiveImageSource {
                delay(60_000L)
                null
            },
        )
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        speakLoud(4)
        // 15 quiet packets end the local speech window: the turn then waits at most 3 s for its still.
        speak(20)
        assertEquals(4, sockets.socket.audioFrames())
        advanceTimeBy(LiveSessionPolicy.VISUAL_HOLD_TIMEOUT_MS - 100)
        runCurrent()
        assertEquals(4, sockets.socket.audioFrames())
        advanceTimeBy(200L)
        runCurrent()
        assertEquals(24, sockets.socket.audioFrames())
    }

    @Test
    fun afterSpeechModeTakesThePhotoWhenTheUserStopsAndHoldsTheTurnForIt() = runTest {
        var captures = 0
        val live = engine(
            settings = LiveEngineSettings(vision = LiveVisionSettings(LiveVisionMode.AFTER_SPEECH), idleTimeoutFromSetup = false),
            images = LiveImageSource {
                captures++
                delay(4_000L)
                byteArrayOf(9)
            },
        )
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        assertEquals(0, captures, "no opening photo: the wake word's photo opens the session when there is one")
        speakLoud(4)
        assertEquals(0, captures, "speech is not cut for a photo")
        // 15 quiet packets end the local speech window: the rest of the turn's tail is held.
        speak(20)
        val sentBeforePhoto = sockets.socket.audioFrames()
        assertTrue(sentBeforePhoto in 4 until 24, "the tail after the end of speech is held ($sentBeforePhoto sent)")
        advanceTimeBy(LiveVisionPolicy.SPEECH_END_PHOTO_DEBOUNCE_MS - 50)
        runCurrent()
        assertEquals(0, captures, "a short pause is not the end of the question")
        advanceTimeBy(100L)
        runCurrent()
        assertEquals(1, captures, "the photo once the user stopped speaking")
        advanceTimeBy(4_000L)
        runCurrent()
        assertEquals(1, sockets.socket.videoFrames())
        assertEquals(sentBeforePhoto, sockets.socket.audioFrames(), "the turn waits for Gemini to take the photo in")
        advanceTimeBy(LiveSessionPolicy.IMAGE_INGEST_WAIT_MS)
        runCurrent()
        assertEquals(24, sockets.socket.audioFrames())
        val photoIndex = sockets.socket.index(::isVideo)
        assertEquals(24 - sentBeforePhoto, sockets.socket.frames().drop(photoIndex + 1).count(::isAudio), "the photo goes before the turn ends")
    }

    @Test
    fun afterSpeechModeSkipsThePhotoWhenSpeechResumesAndLetsTheHeldAudioGo() = runTest {
        var captures = 0
        val live = engine(
            settings = LiveEngineSettings(vision = LiveVisionSettings(LiveVisionMode.AFTER_SPEECH), idleTimeoutFromSetup = false),
            images = LiveImageSource {
                captures++
                byteArrayOf(9)
            },
        )
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        speakLoud(4)
        speak(20)
        assertTrue(sockets.socket.audioFrames() < 24)
        advanceTimeBy(200L)
        runCurrent()
        speakLoud(4)
        assertEquals(0, captures, "the user went on speaking")
        assertEquals(28, sockets.socket.audioFrames(), "the held pause went to Gemini with the speech after it")
        speak(20)
        advanceTimeBy(LiveVisionPolicy.SPEECH_END_PHOTO_DEBOUNCE_MS + 50)
        runCurrent()
        assertEquals(1, captures, "the photo at the real end of the question")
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
        assertEquals(1, recorder.announcements.count { it == LiveAnnouncement.IMAGE_LIMIT_REACHED })
    }

    @Test
    fun theImageCapIsAnnouncedOnceAndTheSessionGoesOn() = runTest {
        val live = engine(tokens = directTokens(maxImages = 2), settings = LiveEngineSettings(idleTimeoutFromSetup = false))
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        repeat(4) {
            live.offerManualPhoto(byteArrayOf(1))
            runCurrent()
        }
        assertEquals(2, sockets.socket.videoFrames(), "the token's max_images_per_session")
        assertEquals(1, recorder.announcements.count { it == LiveAnnouncement.IMAGE_LIMIT_REACHED })
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
        // Past the button photos' ingestion margin, audio goes on.
        advanceTimeBy(LiveSessionPolicy.IMAGE_INGEST_WAIT_MS + 100)
        runCurrent()
        speak(5)
        assertEquals(5, sockets.socket.audioFrames(), "audio goes on")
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
    fun aProxySessionIsNeverReconnected() = runTest {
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
    fun proxySessionsStopAtFiveMinutes() = runTest {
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
    fun aWindowWhoseResumedSessionGeminiDoesNotKnowStartsANewSessionInsteadOfEnding() = runTest {
        val tokens = directTokens()
        val live = engine(tokens = tokens, settings = LiveEngineSettings(idleTimeoutFromSetup = false))
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onMessage("""{"sessionResumptionUpdate":{"newHandle":"h1"}}""")
        runCurrent()
        advanceTimeBy(285_100L)
        runCurrent()
        assertEquals(2, sockets.requests.size, "the window rotated")
        sockets.listener.onOpen()
        runCurrent()
        assertEquals("h1", sockets.socket.frames().first().getValue("setup").jsonObject.getValue("sessionResumption").jsonObject["handle"]?.jsonPrimitive?.content)
        // The renewed window is on another project (Economy renewed as Private): Gemini does not know the session.
        sockets.listener.onClosed(1008, "BidiGenerateContent session not found")
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(3, sockets.requests.size, "a new window")
        sockets.listener.onOpen()
        runCurrent()
        val setup = sockets.socket.frames().first().getValue("setup").jsonObject
        assertEquals(null, setup["sessionResumption"]?.jsonObject?.get("handle"), "a new session, not the old one resumed")
        sockets.listener.onMessage("""{"setupComplete":{}}""")
        runCurrent()
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
    }

    @Test
    fun aDirectSessionRotatesItsWindowWithThePrefetchedTokenAndKeepsTheMicrophone() = runTest {
        val tokens = directTokens()
        val live = engine(tokens = tokens, settings = LiveEngineSettings(idleTimeoutFromSetup = false))
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        assertFalse("vision_session_id" in sockets.requests.single().url, "a direct URL stays as issued")
        openAndSetUp()
        sockets.listener.onMessage("""{"sessionResumptionUpdate":{"newHandle":"h1"}}""")
        runCurrent()
        // Past the five-minute cap of the old proxy: a direct window has none.
        advanceTimeBy(275_100L)
        runCurrent()
        assertEquals(listOf(null, LiveTokenRenewal("res-1", LiveTokenModes.FREE, null)), tokens.renewals, "next window fetched 25 s ahead")
        assertEquals(1, sockets.requests.size)
        speakLoud(2)
        advanceTimeBy(10_000L)
        runCurrent()
        // 15 s before the expiry: the old socket gets the stream end and is retired.
        val retired = sockets.sockets[0]
        assertEquals(1000 to "window_renewal", retired.closedWith)
        assertEquals(1, retired.audioStreamEnds())
        assertEquals(2, sockets.requests.size)
        assertEquals(2, tokens.renewals.size, "the prefetched token was used")
        assertTrue("access_token=t2" in sockets.requests[1].url)
        assertEquals(LiveWindowDiagnostics(rotations = 1, prefetchedRenewals = 1, fetchedRenewals = 0, lastRotationAtMs = 285_000L), live.windowDiagnostics)
        // What is said while the next window connects is kept and sent right after its setup.
        speakLoud(3)
        sockets.listener.onOpen()
        runCurrent()
        val setup = sockets.socket.frames().first().getValue("setup").jsonObject
        assertEquals("h1", setup.getValue("sessionResumption").jsonObject.getValue("handle").jsonPrimitive.content)
        sockets.listener.onMessage("""{"setupComplete":{}}""")
        runCurrent()
        assertEquals(3, sockets.socket.audioFrames())
        assertEquals(0, sockets.socket.silentAudioFrames())
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
        assertEquals(1, audio.begun)
        assertEquals(0, audio.ended, "the audio engine keeps running across the rotation")
    }

    @Test
    fun goAwayWhileGeminiSpeaksRotatesAfterTheTurnAndARetiredSocketOnlyReportsUsage() = runTest {
        val tokens = directTokens(mode = LiveTokenModes.PRIVATE)
        val live = engine(tokens = tokens)
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        assertEquals(LiveConnectionRoute.PRIVATE, live.ui.value.route)
        openAndSetUp()
        sockets.listener.onMessage(modelAudio)
        sockets.listener.onMessage("""{"goAway":{"timeLeft":"10s"}}""")
        runCurrent()
        assertEquals(1, sockets.requests.size, "Gemini is still speaking")
        sockets.listener.onMessage(turnComplete)
        runCurrent()
        assertEquals(2, sockets.requests.size)
        assertEquals(LiveTokenRenewal("res-1", LiveTokenModes.PRIVATE, null), tokens.renewals.last())
        assertEquals(1, live.windowDiagnostics.fetchedRenewals)

        val played = audio.played.size
        val reports = relay.usage.size
        sockets.listeners[0].onMessage(modelAudio)
        sockets.listeners[0].onMessage("""{"usageMetadata":{"totalTokenCount":77}}""")
        runCurrent()
        assertEquals(played, audio.played.size, "the retired window's audio is ignored")
        assertEquals(reports + 1, relay.usage.size)
        assertEquals(77, relay.usage.last().first?.get("totalTokenCount")?.jsonPrimitive?.content?.toInt())
    }

    @Test
    fun aDroppedDirectSocketRenewsWithItsConnectError() = runTest {
        val tokens = directTokens()
        val live = engine(tokens = tokens)
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onClosed(1011, "prepayment credits are depleted")
        runCurrent()
        assertEquals(GeminiLiveState.RECONNECTING, live.ui.value.state)
        advanceTimeBy(1_100L)
        runCurrent()
        assertEquals(LiveTokenRenewal("res-1", LiveTokenModes.FREE, "close 1011: prepayment credits are depleted"), tokens.renewals.last())
        assertEquals(2, sockets.requests.size)
        openAndSetUp()
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
        assertTrue(recorder.announcements.none { it == LiveAnnouncement.FREE_SESSION_RESTARTING }, "no proxy restart notice")
    }

    @Test
    fun anExpiredWindowRenewsAtOnce() = runTest {
        val tokens = directTokens()
        val live = engine(tokens = tokens)
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onClosed(1011, "The auth token has expired.")
        runCurrent()
        assertEquals(2, sockets.requests.size, "no backoff")
        assertNull(tokens.renewals.last()?.connectError)
        assertEquals(GeminiLiveState.CONNECTING, live.ui.value.state)
    }

    @Test
    fun directSocketsThatKeepFailingBeforeSetupEndTheSession() = runTest {
        val live = engine(tokens = directTokens())
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        sockets.listener.onFailure(null, "timed out", null)
        runCurrent()
        advanceTimeBy(1_100L)
        runCurrent()
        assertEquals(2, sockets.requests.size)
        sockets.listener.onFailure(null, "timed out", null)
        runCurrent()
        advanceTimeBy(2_100L)
        runCurrent()
        assertEquals(3, sockets.requests.size)
        sockets.listener.onFailure(null, "timed out", null)
        runCurrent()
        assertEquals(GeminiLiveState.ERROR, live.ui.value.state)
        assertEquals(LiveAnnouncement.GENERIC_FAILURE, recorder.announcements.last())
        assertEquals(listOf("res-1"), relay.released)
    }

    @Test
    fun aBusyRenewalIsRetriedAndARefusedOneEndsTheSessionWithItsNotice() = runTest {
        val tokens = directTokens().apply {
            failures[2] = LiveTokenRejection("live_usage_busy", 409)
            failures[3] = LiveTokenRejection("live_free_daily_limit", 429)
        }
        val live = engine(tokens = tokens)
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onClosed(1006, "")
        runCurrent()
        advanceTimeBy(1_100L)
        runCurrent()
        assertEquals(2, tokens.renewals.size)
        assertEquals(GeminiLiveState.RECONNECTING, live.ui.value.state)
        advanceTimeBy(2_100L)
        runCurrent()
        assertEquals(3, tokens.renewals.size)
        assertEquals(GeminiLiveState.ERROR, live.ui.value.state)
        assertEquals(LiveAnnouncement.FREE_DAILY_LIMIT_REACHED, recorder.announcements.last())
        assertTrue(live.ui.value.detail.startsWith("Your free Live usage for today has ended"))
        assertEquals(1, sockets.requests.size)
    }

    @Test
    fun anEconomyFallbackIsAnnouncedOncePerSession() = runTest {
        val live = engine(tokens = directTokens(mode = LiveTokenModes.PRIVATE, fallbackFrom = LiveTokenModes.ECONOMY))
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        assertEquals(listOf(LiveAnnouncement.INITIALIZING, LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE), recorder.announcements)
        sockets.listener.onMessage("""{"goAway":{"timeLeft":"10s"}}""")
        runCurrent()
        assertEquals(2, sockets.requests.size)
        openAndSetUp()
        assertEquals(1, recorder.announcements.count { it == LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE })
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
    }

    @Test
    fun theMicrophoneBeforeSetupIsSentRightAfterItButNeverTheInitializingCue() = runTest {
        recorder.speakingMs[LiveAnnouncement.INITIALIZING] = 1_500L
        engine().start(LiveStartRequest("en", "Describe"))
        runCurrent()
        speakLoud(10) // the cue playing through the glasses: its echo must not become the first question
        advanceTimeBy(1_500L)
        runCurrent()
        speakLoud(10) // the cue's echo tail
        advanceTimeBy(1_100L)
        runCurrent()
        speakLoud(5) // the wearer asks while Live still connects
        openAndSetUp()
        assertEquals(5, sockets.socket.audioFrames())
        assertEquals(0, sockets.socket.silentAudioFrames())
    }

    @Test
    fun theMicrophoneBeforeSetupKeepsOnlyTheNewestFiveSeconds() = runTest {
        engine().start(LiveStartRequest("en", "Describe"))
        runCurrent()
        speakLoud(200) // 8 s before setup
        openAndSetUp()
        assertEquals(125, sockets.socket.audioFrames())
    }

    @Test
    fun theEchoGateKeepsSilencingForItsTailAfterTheReply() = runTest {
        val live = engine(settings = LiveEngineSettings(echo = LiveEchoMode.HALF_DUPLEX, idleTimeoutFromSetup = false))
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        // 100 ms of reply audio at 24 kHz.
        val reply = Base64.encode(ByteArray(4_800))
        sockets.listener.onMessage("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"$reply"}}]}}}""")
        sockets.listener.onMessage(turnComplete)
        runCurrent()
        speakLoud(5)
        assertEquals(5, sockets.socket.silentAudioFrames(), "the reply plus its 1 s tail")
        advanceTimeBy(1_200L)
        runCurrent()
        speakLoud(5)
        assertEquals(10, sockets.socket.audioFrames())
        assertEquals(5, sockets.socket.silentAudioFrames())
        assertEquals(GeminiLiveState.LISTENING, live.ui.value.state)
    }

    @Test
    fun privateSessionReconnectsWithItsResumptionHandleAndReportsUsage() = runTest {
        val live = engine(tokens = { _, _, _, _ -> privateConfig() })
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
        assertEquals(800L, relay.usage[0].second, "20 packets of 40 ms reached Gemini")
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
    fun usageMetadataReplacesTheAudioEstimateForItsTurn() = runTest {
        val live = engine(tokens = directTokens())
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        speak(10)
        sockets.listener.onMessage(modelAudio)
        sockets.listener.onMessage("""{"usageMetadata":{"totalTokenCount":9}}""")
        sockets.listener.onMessage(turnComplete)
        runCurrent()
        assertEquals(1, relay.usage.size, "no audio-ms estimate on top of Google's usage")
        assertEquals(9, relay.usage.single().first?.get("totalTokenCount")?.jsonPrimitive?.content?.toInt())
        speak(10)
        sockets.listener.onMessage(modelAudio)
        sockets.listener.onMessage(turnComplete)
        runCurrent()
        assertEquals(2, relay.usage.size)
        assertEquals(400L, relay.usage.last().second, "the next turn without usage is estimated from its own audio only")
        live.stop()
        runCurrent()
        assertEquals(listOf("res-1"), relay.released, "a direct Free reservation is released too")
    }

    @Test
    fun privateSessionRenewsItsSocketAtNineMinutes() = runTest {
        val live = engine(tokens = { _, _, _, _ -> privateConfig() }, settings = LiveEngineSettings(idleTimeoutFromSetup = false))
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
        val live = engine(tokens = { _, _, _, _ -> privateConfig() })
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
        val live = engine(tokens = { _, _, _, _ -> privateConfig() })
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        sockets.listener.onMessage("""{"usageMetadata":{"totalTokenCount":5}}""")
        runCurrent()
        assertEquals(GeminiLiveState.ERROR, live.ui.value.state)
        assertTrue("quota" in live.ui.value.detail)
        assertEquals(LiveAnnouncement.QUOTA_EXHAUSTED, recorder.announcements.last())
    }

    @Test
    fun tokenRejectionsAreSpokenAndEndTheSession() = runTest {
        val live = engine(tokens = { _, _, _, _ -> throw LiveTokenRejection("live_concurrent_session", 409, retryAfterMs = 30_000L, activeMode = "Economy") })
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        assertEquals(GeminiLiveState.ERROR, live.ui.value.state)
        assertTrue(live.ui.value.detail.startsWith("Another Economy session is still active"))
        assertEquals(LiveAnnouncement.PRIVATE_SESSION_BUSY, recorder.announcements.last())
        assertTrue(sockets.requests.isEmpty())
        assertEquals(1, audio.ended)
    }

    @Test
    fun aQueuedFreeStartWithoutAMessageIsLocalized() = runTest {
        val live = engine(tokens = { _, _, _, _ -> throw LiveTokenRejection("live_free_queued", 429) })
        live.start(LiveStartRequest("pt-BR", "Describe"))
        runCurrent()
        assertEquals(LiveSocketFailurePolicy.freeQueueMessage("pt-BR"), live.ui.value.detail)
        assertEquals(LiveAnnouncement.FREE_BUSY, recorder.announcements.last())
    }

    @Test
    fun signInIsRequired() = runTest {
        val live = engine(tokens = { _, _, _, _ -> error(LiveTokenClient.SIGN_IN_REQUIRED) })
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
    fun halfDuplexSilencesTheMicrophoneWhileGeminiPlays() = runTest {
        val live = engine(settings = LiveEngineSettings(echo = LiveEchoMode.HALF_DUPLEX))
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        openAndSetUp()
        audio.playing = true
        speakLoud(40)
        assertEquals(40, sockets.socket.silentAudioFrames(), "silence of the same length instead of drops")
        audio.playing = false
        speakLoud(40)
        assertEquals(80, sockets.socket.audioFrames())
        assertEquals(40, sockets.socket.silentAudioFrames())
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
        assertEquals(1, sockets.socket.audioStreamEnds(), "Gemini flushes its cached audio")
        audio.events!!.onInterruption(began = false)
        runCurrent()
        speak(20)
        assertEquals(20, sockets.socket.audioFrames())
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
        assertEquals("Your cloud models usage quota has run out. Please consider upgrading.", live.ui.value.detail)
        assertEquals(LiveAnnouncement.QUOTA_EXHAUSTED, recorder.announcements.last())
    }

    @Test
    fun anExpiredGrantIsNotConnected() = runTest {
        val live = engine(tokens = { _, _, _, _ -> freeConfig().copy(expiresAtMs = 0L) })
        live.start(LiveStartRequest("en", "Describe"))
        runCurrent()
        assertTrue(sockets.requests.isEmpty())
        assertEquals(GeminiLiveState.ERROR, live.ui.value.state)
        assertEquals("Live session expired. Start a new session.", live.ui.value.detail)
    }
}
