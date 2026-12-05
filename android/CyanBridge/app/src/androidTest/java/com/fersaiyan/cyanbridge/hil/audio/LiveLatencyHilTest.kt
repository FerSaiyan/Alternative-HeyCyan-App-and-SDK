package com.fersaiyan.cyanbridge.hil.audio

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fersaiyan.cyanbridge.agent.ProSubscriptionServerPrefs
import com.fersaiyan.cyanbridge.agent.ProSubscriptionVerifier
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveClient
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveState
import com.fersaiyan.cyanbridge.shared.prefs.AssistantPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Paid latency probe of production Gemini Live (Economy by default, `-e proLiveMode private`):
 * real token route, real Google socket, audio from TestAudioAssets clips offered in real-time
 * 40 ms packets through [GeminiLiveClient.offerGlassesPcm] (the client opens no AudioRecord), and
 * photos of a printed number so every answer is checkable. Two new Live sessions per run (the
 * relay allows six per ten minutes per account; renewals do not count).
 *
 * Every timing goes out as an instrumentation status (`LiveLatencyHil=name=value`) and a logcat
 * line (tag `LiveLatencyHil`). Checks are collected and fail the test at the end, so one missed
 * answer does not hide the other numbers. Run with `tools/hil/run_pro_live_audio.sh <serial> latency`.
 */
@RunWith(AndroidJUnit4::class)
class LiveLatencyHilTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val failures = mutableListOf<String>()
    private var previousEconomy = false

    @Before
    fun requirePaidAccount() {
        val apiToken = ProSubscriptionServerPrefs.getApiToken(ctx).trim()
        assumeTrue("No Pro API token linked: run ProAccountSetupHilTest#linkApiToken first", apiToken.isNotBlank())
        val entitlement = ProSubscriptionVerifier.verifyNow(ctx, strictForTesting = true)
        assertTrue("An active paid plan is required: ${entitlement.plan}",
            entitlement.active && entitlement.plan in setOf("cheap", "standard", "max"))
        val mode = InstrumentationRegistry.getArguments().getString("proLiveMode") ?: "economy"
        require(mode in setOf("private", "economy")) { "proLiveMode must be private or economy" }
        previousEconomy = AssistantPrefs.GeminiLive.proEconomy[ctx]
        AssistantPrefs.GeminiLive.proEconomy[ctx] = mode == "economy"
    }

    @After
    fun restorePrefs() {
        AssistantPrefs.GeminiLive.proEconomy[ctx] = previousEconomy
    }

    /** Session A: start, a spoken turn, photo questions (one turn, every-turn hold, live frames), a window rotation. */
    @Test
    fun sessionA_turnsPhotosAndWindowRotation() {
        val probe = Probe()
        val client = GeminiLiveClient(ctx, probe, externalPcmInput = true)
        val mic = MicFeeder(client)
        try {
            val startAt = now()
            client.start(language = "en-US", imagePrompt = "Answer in one short sentence.")
            val listeningAt = probe.awaitState(GeminiLiveState.LISTENING, 60_000)
            check(listeningAt != null) { "Live did not reach LISTENING: ${probe.error}" }
            metric("A.start_to_listening_ms", listeningAt - startAt)
            probe.stateTimeline(startAt).forEach { (state, ms) -> metric("A.state.$state", ms) }
            mic.start()

            // (b) A spoken turn: end of speech -> first reply audio.
            spokenTurn(probe, mic, "A.spoken", "capital_france", expect = listOf("paris"))

            // (c) A photo question as one image+question turn.
            run {
                probe.newTurn()
                val sentAt = now()
                val queued = runBlocking {
                    client.sendImageQuestion(numberJpeg(47), "What number is in the image? Answer with just the number.")
                }
                expect(queued, "A.photo_question: image not queued")
                finishTurn(probe, "A.photo_question", from = sentAt, expect = listOf("47"))
            }

            // (d) The every-turn still path as the vision controller drives it, with a slow (BLE) still.
            run {
                probe.newTurn()
                val clip = clip("number_question")
                val speechEnd = mic.speak(clip, onStart = { client.deferAudioForVisualContext() })
                Thread.sleep(SLOW_STILL_MS)
                expect(client.sendVideoFrame(numberJpeg(83)), "A.every_turn_hold: frame not queued")
                val frameAt = now()
                client.releaseAudioAfterVisualContext()
                metric("A.every_turn_hold.frame_after_speech_end_ms", frameAt - speechEnd)
                finishTurn(probe, "A.every_turn_hold", from = speechEnd, expect = listOf("83"))
            }

            // (e) Live video: no hold, a frame about every second while speaking.
            run {
                probe.newTurn()
                val frames = Thread {
                    repeat(3) {
                        client.sendVideoFrame(numberJpeg(29))
                        Thread.sleep(1_000)
                    }
                }
                frames.start()
                val speechEnd = mic.speak(clip("number_question"))
                frames.join()
                finishTurn(probe, "A.live_frames", from = speechEnd, expect = listOf("29"))
            }

            // (f) Stay past the window: the client rotates with the prefetched token.
            val setupsBefore = probe.setupCompletes.size
            val rotated = waitUntil(ROTATION_WAIT_MS) {
                client.windowDiagnostics().rotations >= 1 && probe.setupCompletes.size > setupsBefore
            }
            val diagnostics = client.windowDiagnostics()
            metric("A.rotation.rotations", diagnostics.rotations.toLong())
            metric("A.rotation.prefetched_renewals", diagnostics.prefetchedRenewals.toLong())
            metric("A.rotation.fetched_renewals", diagnostics.fetchedRenewals.toLong())
            expect(rotated, "A.rotation: no rotation within ${ROTATION_WAIT_MS / 1000} s: $diagnostics error=${probe.error}")
            if (rotated) {
                val newSetup = probe.setupCompletes.last()
                metric("A.rotation.gap_old_socket_to_setup_ms", newSetup - diagnostics.lastRotationAtMs)
                expect(diagnostics.prefetchedRenewals >= 1, "A.rotation: the prefetched token was not used: $diagnostics")
                spokenTurn(probe, mic, "A.after_rotation", "two_plus_three", expect = listOf("5", "five"))
            }
        } finally {
            mic.stop()
            client.close()
        }
        assertTrue("Live latency checks failed:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    /** Session B: a question spoken right after start(), before LISTENING (the pre-setup buffer). */
    @Test
    fun sessionB_speechBeforeSetupIsAnswered() {
        val probe = Probe()
        val client = GeminiLiveClient(ctx, probe, externalPcmInput = true)
        val mic = MicFeeder(client)
        try {
            val startAt = now()
            client.start(language = "en-US", imagePrompt = "Answer in one short sentence.")
            mic.start()
            probe.newTurn()
            val speechEnd = mic.speak(clip("capital_japan"))
            val listeningAt = probe.awaitState(GeminiLiveState.LISTENING, 60_000)
            check(listeningAt != null) { "Live did not reach LISTENING: ${probe.error}" }
            metric("B.start_to_listening_ms", listeningAt - startAt)
            metric("B.speech_end_after_start_ms", speechEnd - startAt)
            val firstAudio = finishTurn(probe, "B.pre_setup_question", from = speechEnd, expect = listOf("tokyo"))
            if (firstAudio != null) metric("B.start_to_first_audio_ms", firstAudio - startAt)
        } finally {
            mic.stop()
            client.close()
        }
        assertTrue("Live latency checks failed:\n${failures.joinToString("\n")}", failures.isEmpty())
    }

    private fun spokenTurn(probe: Probe, mic: MicFeeder, name: String, clipName: String, expect: List<String>) {
        probe.newTurn()
        val speechEnd = mic.speak(clip(clipName))
        finishTurn(probe, name, from = speechEnd, expect = expect)
    }

    /** Waits for the reply to [from]'s turn; reports first audio and checks the transcript. */
    private fun finishTurn(probe: Probe, name: String, from: Long, expect: List<String>): Long? {
        val firstAudio = probe.awaitFirstAudioAfter(from, TURN_TIMEOUT_MS)
        if (firstAudio == null) {
            expect(false, "$name: no reply audio within ${TURN_TIMEOUT_MS / 1000} s (error=${probe.error})")
            return null
        }
        metric("$name.to_first_audio_ms", firstAudio - from)
        probe.awaitTurnComplete(TURN_TIMEOUT_MS)
        Thread.sleep(TRANSCRIPT_SETTLE_MS)
        val answer = probe.turnTranscript()
        report("$name.answer", answer.take(160))
        expect(expect.any { answer.contains(it, ignoreCase = true) }, "$name: expected one of $expect in \"$answer\"")
        return firstAudio
    }

    private fun expect(ok: Boolean, failure: String) {
        if (!ok) {
            failures += failure
            Log.w(TAG, "check failed: $failure")
        }
    }

    private fun metric(name: String, value: Long) = report(name, value.toString())

    private fun report(name: String, value: String) {
        Log.i(TAG, "$name=$value")
        InstrumentationRegistry.getInstrumentation().sendStatus(
            STATUS_IN_PROGRESS,
            Bundle().apply { putString(TAG, "$name=$value") },
        )
    }

    private fun clip(name: String): ShortArray {
        val bytes = TestAudioAssets.readPcm16("audio/live_latency/$name.pcm16")
        return ShortArray(bytes.size / 2) { i -> ((bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 0xff)).toShort() }
    }

    private fun numberJpeg(number: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(768, 768, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).apply {
            drawColor(Color.WHITE)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 420f
                textAlign = Paint.Align.CENTER
                isFakeBoldText = true
            }
            drawText(number.toString(), 384f, 384f - (paint.descent() + paint.ascent()) / 2, paint)
        }
        return ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = now() + timeoutMs
        while (now() < deadline) {
            if (condition()) return true
            Thread.sleep(500)
        }
        return condition()
    }

    /** Listener that timestamps states, reply audio, turn ends and the reply transcript. */
    private class Probe : GeminiLiveClient.Listener {
        val states = CopyOnWriteArrayList<Pair<String, Long>>()
        val outputStarts = CopyOnWriteArrayList<Long>()
        val turnCompletes = CopyOnWriteArrayList<Long>()
        val setupCompletes = CopyOnWriteArrayList<Long>()
        private val transcript = StringBuffer()
        @Volatile private var turnStartedAt = 0L
        @Volatile var error: String? = null

        override fun onStateChanged(state: GeminiLiveState, detail: String) {
            states += "$state:$detail" to now()
            if (state == GeminiLiveState.ERROR) error = detail
        }
        override fun onInterrupted() = Unit
        override fun onNetworkChanged(available: Boolean) = Unit
        override fun onSetupComplete() {
            setupCompletes += now()
        }
        override fun onModelOutputStarted() {
            outputStarts += now()
        }
        override fun onModelTurnComplete() {
            turnCompletes += now()
        }
        override fun onTranscription(input: Boolean, text: String) {
            if (!input) transcript.append(text)
        }

        fun newTurn() {
            turnStartedAt = now()
            transcript.setLength(0)
        }

        fun turnTranscript(): String = transcript.toString()

        fun stateTimeline(startAt: Long): List<Pair<String, Long>> =
            states.map { (state, at) -> state.substringBefore(':').lowercase() + "." + slug(state.substringAfter(':')) to at - startAt }

        private fun slug(text: String) = text.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_').take(40)

        fun awaitState(state: GeminiLiveState, timeoutMs: Long): Long? {
            val deadline = now() + timeoutMs
            while (now() < deadline) {
                states.firstOrNull { it.first.startsWith("$state:") }?.let { return it.second }
                if (error != null) return null
                Thread.sleep(20)
            }
            return null
        }

        fun awaitFirstAudioAfter(from: Long, timeoutMs: Long): Long? {
            val deadline = now() + timeoutMs
            while (now() < deadline) {
                outputStarts.firstOrNull { it >= minOf(from, turnStartedAt) }?.let { return it }
                Thread.sleep(10)
            }
            return null
        }

        fun awaitTurnComplete(timeoutMs: Long) {
            val deadline = now() + timeoutMs
            while (now() < deadline && turnCompletes.none { it >= turnStartedAt }) Thread.sleep(50)
        }
    }

    /**
     * A continuous microphone: 40 ms packets in real time, low noise between clips (a real
     * microphone never stops), a clip's packets when one is queued.
     */
    private class MicFeeder(private val client: GeminiLiveClient) {
        private val clips = LinkedBlockingQueue<Clip>()
        private val running = AtomicBoolean(false)
        private var thread: Thread? = null

        private class Clip(val pcm: ShortArray, val onStart: () -> Unit) {
            val done = java.util.concurrent.CountDownLatch(1)
            @Volatile var endedAt = 0L
        }

        fun start() {
            if (!running.compareAndSet(false, true)) return
            thread = Thread({ loop() }, "LiveLatencyMic").apply { start() }
        }

        fun stop() {
            running.set(false)
            thread?.join(2_000)
        }

        /** Plays [pcm] at the next packet; returns when its last packet went out (that time). */
        fun speak(pcm: ShortArray, onStart: () -> Unit = {}): Long {
            val clip = Clip(pcm, onStart)
            clips.put(clip)
            check(clip.done.await(30, java.util.concurrent.TimeUnit.SECONDS)) { "Mic clip was not played" }
            return clip.endedAt
        }

        private fun loop() {
            val random = java.util.Random(7)
            var next = System.nanoTime()
            fun packet(samples: ShortArray) {
                client.offerGlassesPcm(samples, 16_000)
                next += PACKET_NS
                val wait = next - System.nanoTime()
                if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
            }
            while (running.get()) {
                val clip = clips.poll()
                if (clip == null) {
                    packet(ShortArray(PACKET_SAMPLES) { (random.nextGaussian() * NOISE_SIGMA).toInt().toShort() })
                    continue
                }
                clip.onStart()
                for (offset in clip.pcm.indices step PACKET_SAMPLES) {
                    val chunk = clip.pcm.copyOfRange(offset, minOf(offset + PACKET_SAMPLES, clip.pcm.size))
                    packet(if (chunk.size == PACKET_SAMPLES) chunk else chunk.copyOf(PACKET_SAMPLES))
                }
                clip.endedAt = now()
                clip.done.countDown()
            }
        }
    }

    private companion object {
        const val TAG = "LiveLatencyHil"
        /** AndroidJUnitRunner's in-progress status code: an extra status, not a test result. */
        const val STATUS_IN_PROGRESS = 2
        const val PACKET_SAMPLES = 640
        const val PACKET_NS = 40_000_000L
        const val NOISE_SIGMA = 30.0
        const val TURN_TIMEOUT_MS = 30_000L
        const val TRANSCRIPT_SETTLE_MS = 1_500L
        /** A slow BLE still: the frame arrives this long after the end of the question. */
        const val SLOW_STILL_MS = 1_500L
        /** Direct windows are about 5 min; the rotation is due 15 s before the token expires. */
        const val ROTATION_WAIT_MS = 6L * 60_000L

        fun now(): Long = System.currentTimeMillis()
    }
}
