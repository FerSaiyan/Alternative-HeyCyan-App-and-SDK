package com.fersaiyan.cyanbridge.shared.live

import kotlin.test.Test
import kotlin.test.assertContentEquals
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
            LiveSocketFailurePolicy.Outcome.FreeDailyLimit,
            LiveSocketFailurePolicy.classify(free, 429, """{"error":"live_free_daily_limit","message":"No more minutes"}""", null),
        )
        assertEquals(
            LiveSocketFailurePolicy.Outcome.QuotaExhausted,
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
        // The old proxy closes after its tenth image; every direct session takes 20 (or the token's cap).
        assertEquals(10, LiveSessionPolicy.imageLimit(free))
        assertEquals(10, LiveSessionPolicy.imageLimit(economy))
        assertEquals(20, LiveSessionPolicy.imageLimit(private))
        assertEquals(20, LiveSessionPolicy.imageLimit(null))
        assertEquals(12, LiveSessionPolicy.imageLimit(private.copy(maxImagesPerSession = 12)))
        assertEquals(20, LiveSessionPolicy.visualInputLimit(private))
        // Only the old proxy needs a new user action after it ends; direct tokens renew every window.
        assertTrue(LiveSessionPolicy.requiresExplicitRestart(free))
        assertTrue(LiveSessionPolicy.requiresExplicitRestart(economy))
        assertFalse(LiveSessionPolicy.requiresExplicitRestart(private))
        assertFalse(LiveSessionPolicy.requiresExplicitRestart(private.copy(freeTier = true, renewable = true)))
        assertEquals(800L, LiveSessionPolicy.IMAGE_INGEST_WAIT_MS)
    }

    @Test
    fun windowEndsRenewAtOnceAndOtherClosesReportAConnectError() {
        // GeminiLiveDirectTokenTest
        assertTrue(LiveSessionPolicy.closedForExpiry(1011, "The auth token has expired.", expiresAtMs = Long.MAX_VALUE, nowMs = 0L))
        assertTrue(LiveSessionPolicy.closedForExpiry(1000, "", expiresAtMs = 10_000L, nowMs = 9_000L))
        assertFalse(LiveSessionPolicy.closedForExpiry(1011, "prepayment credits are depleted", expiresAtMs = Long.MAX_VALUE, nowMs = 0L))
        assertEquals("close 1011: prepayment credits are depleted", LiveSessionPolicy.connectError(1011, "prepayment credits are depleted"))
        assertEquals("socket failed", LiveSessionPolicy.connectError(null, " "))
        assertEquals("close 1006", LiveSessionPolicy.connectError(1006, null))
    }

    @Test
    fun theNextWindowTokenIsPrefetched25sAheadAndUsedOnlyWhileItCanStillOpenASocket() {
        assertEquals(285_000L, LiveSessionPolicy.windowRotationDelayMs(expiresAtMs = 300_000L, nowMs = 0L))
        assertEquals(0L, LiveSessionPolicy.windowRotationDelayMs(expiresAtMs = 10_000L, nowMs = 0L))
        assertEquals(275_000L, LiveSessionPolicy.renewalPrefetchDelayMs(expiresAtMs = 300_000L, nowMs = 0L))
        assertEquals(0L, LiveSessionPolicy.renewalPrefetchDelayMs(expiresAtMs = 20_000L, nowMs = 0L))
        // Prefetched at expiry - 25 s, used at the rotation (expiry - 15 s): 10 s old; a rotation
        // delayed past 50 s (a long answer) fetches a fresh token.
        assertTrue(LiveSessionPolicy.prefetchedTokenUsable(requestedAtMs = 275_000L, nowMs = 285_000L))
        assertFalse(LiveSessionPolicy.prefetchedTokenUsable(requestedAtMs = 275_000L, nowMs = 325_001L))
    }

    @Test
    fun directTokenFailuresClassifyBeforeTheProxyRules() {
        val direct = private.copy(freeTier = true, renewable = true)
        // A direct Google handshake is never the proxy's queue or daily limit.
        assertEquals(LiveSocketFailurePolicy.Outcome.Retryable, LiveSocketFailurePolicy.classify(direct, 429, "live_free_daily_limit", null))
        assertEquals(LiveSocketFailurePolicy.Outcome.Retryable, LiveSocketFailurePolicy.classify(direct.copy(freeTier = false, economy = true), 403, "", null))
        assertFalse(LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE.terminal)
        assertTrue(LiveAnnouncementMessages.text(LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE, "pt-BR").startsWith("O Live Econômico está ocupado"))
        assertTrue(LiveAnnouncementMessages.text(LiveAnnouncement.ECONOMY_FALLBACK_PRIVATE, "en").startsWith("Economy Live is busy"))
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
        LiveAnnouncement.entries.filter { it.usageLimit }.forEach { kind ->
            val texts = listOf("en", "pt", "es", "de", "fr", "it", "zh", "ko", "ru").map { LiveAnnouncementMessages.text(kind, it) }
            assertEquals(texts.size, texts.toSet().size, "$kind")
            assertTrue(kind.terminal)
        }
        assertEquals("Your cloud models usage quota has run out. Please consider upgrading.", LiveAnnouncementMessages.text(LiveAnnouncement.quotaExhausted("Standard"), "en"))
        assertEquals("Your cloud models usage quota has run out.", LiveAnnouncementMessages.text(LiveAnnouncement.quotaExhausted("max"), "en"))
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

    // GeminiLiveVisualAudioHoldTest (Android 2.6.0)

    private class HoldHarness {
        val hold = LiveVisualAudioHold(ingestMarginMs = 800)
        val sent = mutableListOf<Int>()
        var live = true

        fun offer(id: Int, voiced: Boolean, nowMs: Long = 0) =
            hold.offer(byteArrayOf(id.toByte()), voiced = voiced, nowMs = nowMs, send = { sent += it[0].toInt() })

        fun release(nowMs: Long): Long = hold.release(isLive = { live }, nowMs = nowMs, send = { sent += it[0].toInt() })
    }

    @Test
    fun withoutAHoldEveryChunkStreamsAtOnce() {
        val h = HoldHarness()
        h.offer(1, voiced = false)
        h.offer(2, voiced = true)
        assertEquals(listOf(1, 2), h.sent)
    }

    @Test
    fun whileDeferredVoicedChunksStreamAtOnceAndQuietOnesWaitForTheNextVoicedChunk() {
        val h = HoldHarness()
        h.hold.defer(isLive = { h.live }) {}
        h.offer(1, voiced = true)
        assertEquals(listOf(1), h.sent)
        h.offer(2, voiced = false) // a pause inside the sentence
        h.offer(3, voiced = false)
        assertEquals(listOf(1), h.sent)
        h.offer(4, voiced = true) // speech returns: the pause goes first, then the voice
        assertEquals(listOf(1, 2, 3, 4), h.sent)
        h.offer(5, voiced = false) // trailing silence stays held
        assertEquals(listOf(1, 2, 3, 4), h.sent)
        assertEquals(1, h.hold.queuedChunks)
    }

    @Test
    fun afterTheFrameIsQueuedTheQuietTailIsHeldUntilTheIngestMargin() {
        val h = HoldHarness()
        var armed = 0
        h.hold.defer(isLive = { h.live }) { armed++ }
        h.hold.defer(isLive = { h.live }) { armed++ }
        assertEquals(1, armed)
        h.offer(1, voiced = false, nowMs = 0)
        h.hold.onFrameQueued(nowMs = 1_000)
        assertEquals(800L, h.release(nowMs = 1_000))
        h.offer(2, voiced = false, nowMs = 1_400)
        assertEquals(emptyList<Int>(), h.sent)
        // A chunk past the deadline ends the hold (the timer would too).
        h.offer(3, voiced = false, nowMs = 1_800)
        assertEquals(listOf(1, 2, 3), h.sent)
        h.offer(4, voiced = false, nowMs = 1_840)
        assertEquals(listOf(1, 2, 3, 4), h.sent)
        assertFalse(h.hold.isHolding)
    }

    @Test
    fun withoutAQueuedFrameTheReleaseIsImmediateAndTheTimerPathReleasesAtTheDeadline() {
        val h = HoldHarness()
        h.hold.defer(isLive = { h.live }) {}
        h.offer(1, voiced = false)
        assertEquals(0L, h.release(nowMs = 6_000)) // capture failed or timed out: no frame
        assertEquals(listOf(1), h.sent)

        h.hold.defer(isLive = { h.live }) {}
        h.offer(2, voiced = false)
        h.hold.onFrameQueued(nowMs = 100)
        assertEquals(500L, h.release(nowMs = 400))
        assertEquals(0L, h.release(nowMs = 900))
        assertEquals(listOf(1, 2), h.sent)
    }

    @Test
    fun offeredPacketsAreCopiedAndNotLiveOrClearedDiscardsTheHeldTail() {
        val h = HoldHarness()
        h.hold.defer(isLive = { h.live }) {}
        val packet = byteArrayOf(5)
        h.hold.offer(packet, voiced = false, nowMs = 0, send = {})
        packet[0] = 6
        h.hold.flush(isLive = { true }, send = { h.sent += it[0].toInt() })
        assertEquals(listOf(5), h.sent)

        h.hold.defer(isLive = { false }) {}
        h.offer(7, voiced = false) // not armed while not live: streams
        h.hold.defer(isLive = { true }) {}
        h.offer(8, voiced = false)
        h.live = false
        assertEquals(0L, h.release(nowMs = 0))
        h.hold.defer(isLive = { true }) {}
        h.offer(9, voiced = false)
        h.hold.clear()
        h.hold.flush(isLive = { true }, send = { h.sent += it[0].toInt() })
        assertEquals(listOf(5, 7), h.sent)
    }

    @Test
    fun speechDetectorNeedsTwoLoudChunksAndFifteenQuietOnes() {
        val changes = mutableListOf<Boolean>()
        val detector = LiveSpeechActivityDetector { changes += it }
        val loud = LivePcm.toLittleEndianBytes(ShortArray(640) { if (it % 2 == 0) 2_000 else -2_000 })
        val quiet = ByteArray(1_280)
        detector.offerPcm16Le(loud)
        assertTrue(changes.isEmpty())
        assertTrue(detector.lastChunkSpeechLike)
        detector.offerPcm16Le(loud)
        assertEquals(listOf(true), changes)
        repeat(14) { detector.offerPcm16Le(quiet) }
        assertFalse(detector.lastChunkSpeechLike)
        assertEquals(listOf(true), changes)
        detector.offerPcm16Le(quiet)
        assertEquals(listOf(true, false), changes)
        assertEquals(2_000, LiveSpeechActivityDetector.meanAbsPcm16Le(loud))
    }

    @Test
    fun speechDetectorThresholdFollowsTheBackgroundLevel() {
        val changes = mutableListOf<Boolean>()
        val detector = LiveSpeechActivityDetector { changes += it }
        fun tone(level: Int) = LivePcm.toLittleEndianBytes(ShortArray(640) { if (it % 2 == 0) level.toShort() else (-level).toShort() })
        // Until a background level is known the ceiling (900) applies.
        assertEquals(900, detector.currentThreshold)
        // A quiet HFP link (background 40): 4 x 40 = 160, raised to the 250 minimum.
        repeat(5) { detector.offerPcm16Le(tone(40)) }
        assertEquals(250, detector.currentThreshold)
        // Quiet speech at 400 counts there, though under Android's old fixed 900.
        detector.offerPcm16Le(tone(400))
        detector.offerPcm16Le(tone(400))
        assertEquals(listOf(true), changes)

        // A noisy input (background 300): 4 x 300 = 1200, capped at the 900 ceiling; 600 is not speech.
        val noisy = LiveSpeechActivityDetector { }
        repeat(40) { noisy.offerPcm16Le(tone(300)) }
        assertEquals(900, noisy.currentThreshold)
        noisy.offerPcm16Le(tone(600))
        assertFalse(noisy.lastChunkSpeechLike)
        assertFalse(noisy.isActive)
    }

    @Test
    fun echoGateSilencesTheRepliesEchoButLetsLouderSpeechThrough() {
        // GeminiLiveInputRouteTest
        var now = 0L
        val gate = PlaybackEchoGate(clock = { now })
        val echo = gateTone(1_000)
        assertContentEquals(echo, gate.filter(echo)) // Nothing playing.
        gate.onPlayback(durationMs = 1_000)
        assertContentEquals(ByteArray(echo.size), gate.filter(echo))
        val speech = gateTone(8_000)
        assertContentEquals(speech, gate.filter(speech))
        now = 1_000 + 500
        assertContentEquals(echo, gate.filter(echo)) // Played out plus the tail.
    }

    @Test
    fun theHeadsetEchoGateNeverLetsSpeechThroughAndHoldsOneSecondAfterTheReply() {
        var now = 0L
        val gate = PlaybackEchoGate(clock = { now }, tailMs = LiveSessionPolicy.HEADSET_ECHO_TAIL_MS, minBargeInRms = Double.MAX_VALUE)
        val echo = gateTone(1_000)
        val speech = gateTone(16_000)
        gate.onPlayback(durationMs = 400)
        gate.onPlayback(durationMs = 400) // queued back to back: plays out at 800 ms
        assertEquals(800L, gate.playbackEndsAt())
        assertContentEquals(ByteArray(echo.size), gate.filter(echo))
        assertContentEquals(ByteArray(speech.size), gate.filter(speech), "no barge-in over the headset")
        now = 1_700
        assertTrue(gate.gating())
        assertContentEquals(ByteArray(speech.size), gate.filter(speech))
        now = 1_800
        assertFalse(gate.gating())
        assertContentEquals(speech, gate.filter(speech))
        // The platform still plays (started late): gated whatever the clock says.
        assertContentEquals(ByteArray(echo.size), gate.filter(echo, playingNow = true))
        // An interruption drops the queued reply: only the tail is left.
        now = 2_000
        gate.onPlayback(durationMs = 5_000)
        gate.onPlaybackFlushed()
        now = 3_000
        assertFalse(gate.gating())
    }

    @Test
    fun audioBeforeSetupIsKeptInOrderCopiedAndCappedToTheNewestPackets() {
        // GeminiLiveAudioTest
        val buffer = LivePreSetupAudio(maxBytes = 4)
        val sent = mutableListOf<Int>()
        val reused = byteArrayOf(1, 1)
        buffer.add(reused)
        reused.fill(9) // capture buffers are reused
        buffer.add(byteArrayOf(3, 3))
        buffer.drain { sent += it[0].toInt() }
        assertEquals(listOf(1, 3), sent)

        sent.clear()
        listOf(5, 6, 7).forEach { buffer.add(byteArrayOf(it.toByte(), 0)) }
        assertEquals(2, buffer.size)
        buffer.drain { sent += it[0].toInt() }
        assertEquals(listOf(6, 7), sent)
        assertTrue(buffer.isEmpty)
        // The default keeps about 5 s of 16 kHz PCM16.
        assertEquals(160_000, LivePreSetupAudio.MAX_BYTES)
    }

    @Test
    fun directSessionsUseTheSingleTurnAtOnceUntilRefused() {
        // GeminiLiveImageTurnsTest
        val rejection = LiveImageTurns.Rejection()
        val turns = LiveImageTurns(rejection)
        turns.onConnecting(direct = true)
        assertTrue(turns.useSingleTurn(500, hasPrompt = true))
        assertTrue(turns.acceptsClientImage(500))
        assertFalse(turns.useSingleTurn(LiveImageTurns.DIRECT_MAX_IMAGE_BYTES + 1, hasPrompt = true))
        assertFalse(turns.useSingleTurn(500, hasPrompt = false))

        turns.onSingleTurnSent()
        assertTrue(turns.onSocketClosed(1007, "Request contains an invalid argument."), "Google invalid argument")
        turns.onConnecting(direct = true)
        assertFalse(turns.useSingleTurn(500, hasPrompt = true))
        assertFalse(turns.acceptsClientImage(500))

        // A proxy is unknown until it announces its capabilities.
        val proxy = LiveImageTurns(LiveImageTurns.Rejection())
        proxy.onConnecting(direct = false)
        assertFalse(proxy.acceptsClientImage(500))
    }

    private fun gateTone(amplitude: Int) =
        ByteArray(640) { i -> if (i % 4 < 2) (if (i % 2 == 0) amplitude and 0xFF else amplitude shr 8).toByte() else 0 }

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
