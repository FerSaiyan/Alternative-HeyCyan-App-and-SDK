package com.fersaiyan.cyanbridge.shared.live

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LivePoliciesTest {
    private val free = LiveSessionConfig("", LiveProtocol.PROXY_MODEL, "wss://r/api/pro/live/free", 0L, LiveSessionConfig.FREE_PROXY_RESERVATION, "Bearer t", freeTier = true)
    private val economy = free.copy(freeTier = false, economy = true)
    private val private = free.copy(freeTier = false, reservationId = "res-1", authorizationHeader = null, token = "e")

    @Test
    fun socketFailuresClassifyLikeAndroid() {
        assertEquals(
            LiveSocketFailurePolicy.Outcome.FreeDailyLimit("No more minutes"),
            LiveSocketFailurePolicy.classify(free, 429, """{"error":"live_free_daily_limit","message":"No more minutes"}""", null),
        )
        assertTrue(
            (LiveSocketFailurePolicy.classify(free, 429, "live_free_daily_limit", null) as LiveSocketFailurePolicy.Outcome.FreeDailyLimit)
                .detail.startsWith("You've used your 25 free Live minutes"),
        )
        assertEquals(
            LiveSocketFailurePolicy.Outcome.EconomyRejected("Live quota exhausted. Please wait for quota reset or upgrade."),
            LiveSocketFailurePolicy.classify(economy, 402, "", null),
        )
        assertTrue(LiveSocketFailurePolicy.classify(economy, 403, "", null) is LiveSocketFailurePolicy.Outcome.EconomyRejected)
        assertEquals(LiveSocketFailurePolicy.Outcome.FreeQueued("Fila cheia"), LiveSocketFailurePolicy.classify(free, 429, """{"error":"live_free_queued","message":"Fila cheia"}""", null))
        // iOS: no body for a refused upgrade, so any free 429 is the queue with the localized fallback.
        assertEquals(LiveSocketFailurePolicy.Outcome.FreeQueued(null), LiveSocketFailurePolicy.classify(free, 429, "", "bad response"))
        assertEquals(LiveSocketFailurePolicy.Outcome.Retryable, LiveSocketFailurePolicy.classify(private, 500, "", null))
        assertEquals(LiveSocketFailurePolicy.Outcome.Retryable, LiveSocketFailurePolicy.classify(free, null, "", "timed out"))
        assertTrue(LiveSocketFailurePolicy.shouldReadBody(429))
        assertFalse(LiveSocketFailurePolicy.shouldReadBody(500))
        assertTrue(LiveSocketFailurePolicy.freeQueueMessage("pt-BR").startsWith("Muitos usuários"))
        assertTrue(LiveSocketFailurePolicy.freeQueueMessage("xx").startsWith("Too many free users"))
    }

    @Test
    fun sessionLimitsAndBackoff() {
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 15_000L), (1..6).map(LiveSessionPolicy::reconnectDelayMs))
        assertEquals(60_000L, LiveSessionPolicy.POST_RESPONSE_IDLE_MS)
        assertEquals(10, LiveSessionPolicy.visualInputLimit(free))
        assertEquals(10, LiveSessionPolicy.visualInputLimit(economy))
        assertEquals(540, LiveSessionPolicy.visualInputLimit(private))
        assertTrue(LiveSessionPolicy.requiresExplicitRestart(freeTier = false, economy = true))
        assertFalse(LiveSessionPolicy.requiresExplicitRestart(freeTier = false, economy = false))
    }

    @Test
    fun reconnectAnnouncementsOnlyForProxySessionsAfterSetup() {
        assertNull(LiveReconnectAnnouncementPolicy.resolve(false, true, true, 400_000L, "image limit"))
        assertNull(LiveReconnectAnnouncementPolicy.resolve(true, true, false, 400_000L, ""))
        assertEquals(LiveAnnouncement.FREE_IMAGE_SESSION_RESTARTING, LiveReconnectAnnouncementPolicy.resolve(true, true, true, 0L, "Image limit reached"))
        assertEquals(LiveAnnouncement.SESSION_RESTARTING, LiveReconnectAnnouncementPolicy.resolve(true, false, true, 0L, "session_rotation"))
        assertEquals(LiveAnnouncement.FREE_SESSION_RESTARTING, LiveReconnectAnnouncementPolicy.resolve(true, true, true, 285_000L, ""))
        assertNull(LiveReconnectAnnouncementPolicy.resolve(true, true, true, 10_000L, "network"))
    }

    @Test
    fun announcementsAreLocalizedWithEnglishFallback() {
        assertEquals("Inicializando o Live.", LiveAnnouncementMessages.text(LiveAnnouncement.INITIALIZING, "pt-BR"))
        assertEquals("Live encerrado.", LiveAnnouncementMessages.text(LiveAnnouncement.ENDED, "pt"))
        // Spanish has no Private-only texts: English fallback.
        assertTrue(LiveAnnouncementMessages.text(LiveAnnouncement.PRIVATE_SESSION_BUSY, "es-ES").startsWith("Another Live session"))
        assertEquals("Initializing Live.", LiveAnnouncementMessages.text(LiveAnnouncement.INITIALIZING, "ja"))
        LiveAnnouncement.entries.forEach { kind -> assertTrue(LiveAnnouncementMessages.text(kind, "en").isNotBlank()) }
        assertTrue(LiveAnnouncement.SESSION_ENDED.terminal)
        assertFalse(LiveAnnouncement.SESSION_RESTARTING.terminal)
    }

    @Test
    fun routesFollowThePlanAndEconomyPreference() {
        assertEquals(LiveConnectionRoute.FREE, LiveRoutes.select("free", economyPreferred = true))
        assertEquals(LiveConnectionRoute.FREE, LiveRoutes.select("none", economyPreferred = false))
        assertEquals(LiveConnectionRoute.ECONOMY, LiveRoutes.select("Standard", economyPreferred = true))
        assertEquals(LiveConnectionRoute.PRIVATE, LiveRoutes.select("max", economyPreferred = false))
        assertEquals(LiveConnectionRoute.PRIVATE, LiveRoutes.select(" cheap ", economyPreferred = false))
    }

    @Test
    fun imageTurnsNeedAdvertisedCapabilitiesAndStopAfterARefusal() {
        val rejection = LiveImageTurns.Rejection()
        val turns = LiveImageTurns(rejection)
        assertTrue(turns.requestCapabilities)
        assertFalse(turns.useSingleTurn(1_000, hasPrompt = true))
        turns.onCapabilities(LiveServerEvent.ProxyCapabilities(clientImageTurns = true, maxImageBytes = 2_000, maxImagesPerTurn = 1))
        assertTrue(turns.useSingleTurn(1_000, hasPrompt = true))
        assertFalse(turns.useSingleTurn(1_000, hasPrompt = false))
        assertFalse(turns.useSingleTurn(3_000, hasPrompt = true))
        turns.onSingleTurnSent()
        assertTrue(turns.onSocketClosed(1008, "Unsupported Live message"))
        assertFalse(turns.requestCapabilities)
        turns.onCapabilities(LiveServerEvent.ProxyCapabilities(true, 2_000, 1))
        assertFalse(turns.useSingleTurn(1_000, hasPrompt = true))

        val answered = LiveImageTurns(LiveImageTurns.Rejection())
        answered.onCapabilities(LiveServerEvent.ProxyCapabilities(true, 2_000, 1))
        answered.onSingleTurnSent()
        answered.onModelResponse()
        assertFalse(answered.onSocketClosed(1008, "Unsupported Live message"))
    }

    @Test
    fun visualHoldKeepsTheTurnTailUntilReleased() {
        val hold = LiveVisualAudioHold()
        val sent = mutableListOf<Int>()
        var speaking = true
        // The delay line streams the oldest packet once more than 16 are queued.
        repeat(20) { i -> hold.offer(byteArrayOf(i.toByte()), { speaking }) { sent += it[0].toInt() } }
        assertEquals(listOf(0, 1, 2, 3), sent)
        hold.defer(isLive = { true }) {}
        assertTrue(hold.isHolding)
        speaking = false
        repeat(20) { i -> hold.offer(byteArrayOf((20 + i).toByte()), { speaking }) { sent += it[0].toInt() } }
        assertEquals(4, sent.size, "nothing streams while the silent tail is held")
        hold.release(isLive = { true }, send = { sent += it[0].toInt() }) {}
        assertEquals((0..20).toList(), sent.take(21))
        assertFalse(hold.isHolding)
        hold.offer(byteArrayOf(99), { true }) { sent += it[0].toInt() }
        hold.clear()
        assertEquals(0, hold.queuedChunks)
    }

    @Test
    fun speechDetectorNeedsTwoLoudChunksAndFifteenQuietOnes() {
        val changes = mutableListOf<Boolean>()
        val detector = LiveSpeechActivityDetector { changes += it }
        val loud = LivePcm.toLittleEndianBytes(ShortArray(640) { if (it % 2 == 0) 2_000 else -2_000 })
        val quiet = ByteArray(1_280)
        detector.offerPcm16Le(loud)
        assertTrue(changes.isEmpty())
        detector.offerPcm16Le(loud)
        assertEquals(listOf(true), changes)
        repeat(14) { detector.offerPcm16Le(quiet) }
        assertEquals(listOf(true), changes)
        detector.offerPcm16Le(quiet)
        assertEquals(listOf(true, false), changes)
        assertEquals(2_000, LiveSpeechActivityDetector.meanAbsPcm16Le(loud))
    }

    @Test
    fun resamplerKeepsTheRateAcrossBuffers() {
        val resampler = LiveInputResampler()
        val tone = FloatArray(4_800) { if ((it / 24) % 2 == 0) 0.5f else -0.5f }
        var total = 0
        repeat(10) { total += resampler.process(tone, tone.size, 48_000.0).size }
        // 0.1 s of 48 kHz per buffer, ten buffers: one second at 16 kHz.
        assertTrue(total in 15_990..16_010, "got $total samples")

        val passthrough = LiveInputResampler()
        val samples = FloatArray(160) { it / 160f }
        val out = passthrough.process(samples, samples.size, 16_000.0)
        assertTrue(out.size in 159..160)
        assertEquals(LiveInputResampler.floatToPcm16(samples[10]), out[10])

        val upsampled = LiveInputResampler().process(FloatArray(800) { 0.25f }, 800, 8_000.0)
        assertTrue(upsampled.size in 1_598..1_600)
        assertEquals(LiveInputResampler.floatToPcm16(0.25f), upsampled[800])
        assertEquals(Short.MAX_VALUE, LiveInputResampler.floatToPcm16(2f))
    }

    @Test
    fun chunkerEmitsFortyMillisecondPackets() {
        val chunker = LivePcmChunker()
        val packets = mutableListOf<ByteArray>()
        chunker.append(ByteArray(1_000) { 1 }) { packets += it }
        assertTrue(packets.isEmpty())
        chunker.append(ByteArray(2_000) { 2 }) { packets += it }
        assertEquals(2, packets.size)
        assertTrue(packets.all { it.size == LiveProtocol.INPUT_CHUNK_BYTES })
        assertEquals(1, packets[0][999].toInt())
        assertEquals(2, packets[0][1_000].toInt())
        assertEquals(40L, LivePcm.durationMs(LiveProtocol.INPUT_CHUNK_BYTES, LiveProtocol.INPUT_SAMPLE_RATE_HZ))
        assertEquals(-1f, LivePcm.toFloats(LivePcm.toLittleEndianBytes(shortArrayOf(Short.MIN_VALUE)))[0])
    }

    @Test
    fun visionBudgetKeepsPhotosForTheButton() {
        assertTrue(LiveVisionPolicy.automaticImageAllowed(nowMs = 10_000, lastManualImageMs = 0, remainingVisualInputs = 3))
        assertFalse(LiveVisionPolicy.automaticImageAllowed(nowMs = 10_000, lastManualImageMs = 0, remainingVisualInputs = 2))
        assertFalse(LiveVisionPolicy.automaticImageAllowed(nowMs = 10_000, lastManualImageMs = 7_000, remainingVisualInputs = 100))
        assertTrue(LiveVisionPolicy.shouldCaptureAutomaticStill(5_000, 0, false, 0L))
        assertFalse(LiveVisionPolicy.shouldCaptureAutomaticStill(5_000, 0, true, 0L))
        assertFalse(LiveVisionPolicy.shouldCaptureAutomaticStill(5_000, 0, false, null))
        assertEquals(0L, LiveVisionPolicy.speechRefreshIntervalMs(LiveVisionMode.EVERY_TURN))
        assertNull(LiveVisionPolicy.speechRefreshIntervalMs(LiveVisionMode.OPENING))
        assertEquals(LiveVisionSettings.MIN_INTERVAL_MS, LiveVisionSettings(LiveVisionMode.INTERVAL, intervalMs = 5_000).effectiveIntervalMs)
        assertFalse(LiveVisionSettings(LiveVisionMode.OFF).takesOpeningPhoto)
        assertFalse(LiveVisionSettings(LiveVisionMode.EVERY_TURN).takesOpeningPhoto)
        assertTrue(LiveVisionSettings(LiveVisionMode.INTERVAL).takesOpeningPhoto)
        assertTrue(LiveVisionPolicy.automaticImageAllowed(nowMs = 100, lastManualImageMs = 0, remainingVisualInputs = 9), "no button photo yet")
    }

    @Test
    fun questionTurnsWaitForTheFirstSetupOnly() {
        val queue = LiveQuestionTurnQueue()
        assertNull(queue.offer(LiveQuestionTurn(null, null)))
        assertNull(queue.offer(LiveQuestionTurn(byteArrayOf(1), "what is it?")))
        assertNull(queue.offer(LiveQuestionTurn(null, "and now?")))
        assertEquals(listOf("what is it?", "and now?"), queue.onSetupComplete().map { it.prompt })
        assertTrue(queue.onSetupComplete().isEmpty())
        assertEquals("later", queue.offer(LiveQuestionTurn(null, "later"))?.prompt)
    }

    @Test
    fun voiceCommandStartsLiveOnlyForShortCommands() {
        listOf(
            "modo live",
            "Hey Cyan, modo live",
            "Ei Cyan modo laive",
            "ativar o modo live",
            "inicia o live por favor",
            "abre o Gemini Live",
            "live mode",
            "Start live mode",
            "Gemini Live",
            "modo ao vivo",
            "modo en vivo",
            "Live-Modus starten",
            "mode live",
            "live.",
        ).forEach { assertTrue(LiveVoiceCommand.isStartLive(it), it) }
        listOf(
            null,
            "",
            "o que é o modo live?",
            "o que é o modo live",
            "what is live mode",
            "como funciona o gemini live",
            "eu assisti uma live ontem no instagram e foi muito legal mesmo",
            "qual é a capital da França",
            "abre o WhatsApp",
            "liveness",
        ).forEach { assertFalse(LiveVoiceCommand.isStartLive(it), it.toString()) }
        assertEquals(listOf("modo", "ao", "vivo", "ola"), LiveVoiceCommand.normalize("Modo ao-vivo, olá!"))
    }
}
