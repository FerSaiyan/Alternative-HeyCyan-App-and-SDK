package com.fersaiyan.cyanbridge.ai.speaker

import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Gemini Live hold-then-burst gate, fed 40 ms chunks as the Live microphone sends them. */
class LiveSpeakerGateTest {
    private var now = 0L
    private val gate = LiveSpeakerGate()

    private fun chunk(voiced: Boolean, tag: Int = 0): ByteArray {
        val samples = ShortArray(640) { i ->
            if (voiced) (4_000 * sin(2 * PI * 220 * i / 16_000.0)).toInt().toShort() else (tag % 50).toShort()
        }
        return ByteArray(samples.size * 2).also { out ->
            samples.forEachIndexed { i, s ->
                out[2 * i] = (s.toInt() and 0xff).toByte()
                out[2 * i + 1] = ((s.toInt() shr 8) and 0xff).toByte()
            }
        }
    }

    private val sent = mutableListOf<ByteArray>()
    private val events = mutableListOf<LiveSpeakerGate.Event>()
    private val checks = mutableListOf<LiveSpeakerGate.CheckRequest>()

    private fun apply(out: LiveSpeakerGate.Output): LiveSpeakerGate.Output {
        sent += out.send
        out.event?.let(events::add)
        out.check?.let(checks::add)
        return out
    }

    /** Offers [count] chunks, 40 ms apart on the clock. */
    private fun feed(count: Int, voiced: Boolean): List<LiveSpeakerGate.Output> = (1..count).map {
        now += 40
        apply(gate.offer(chunk(voiced, sent.size + it), now))
    }

    @Test fun silencePassesThroughUnchanged() {
        val outs = feed(10, voiced = false)
        assertTrue(outs.all { it.send.size == 1 && it.check == null })
        assertEquals(LiveSpeakerGate.State.IDLE, gate.state)
        assertEquals(10, sent.size)
    }

    @Test fun onsetHoldsAndAsksForOneCheckOnceScorable() {
        feed(5, voiced = false)
        val held = feed(25, voiced = true)
        assertEquals(LiveSpeakerGate.State.HOLDING, gate.state)
        assertEquals(5, sent.size, "nothing after the onset is sent while held")
        assertEquals(1, checks.size, "one check per utterance")
        val first = held.indexOfFirst { it.check != null }
        // 0.8 s of trimmed speech: 16 chunks of speech plus the pre-roll padding; never before 500 ms voiced.
        assertTrue(first in 12..20, "check asked at chunk $first")
        // The scored audio starts with the pre-roll (the last 200 ms already sent).
        assertTrue(checks.single().pcm.size >= 12_800)
    }

    @Test fun wearerFlushesHeldAudioInOneBurstThenStreamsLive() {
        feed(3, voiced = false)
        feed(20, voiced = true)
        val request = assertNotNull(checks.singleOrNull())
        val before = sent.size
        now += 300
        val out = apply(gate.onCheckResult(request.id, answer = true, now))
        assertEquals(20, out.send.size, "the whole held utterance goes out at once")
        assertEquals(LiveSpeakerGate.Decision.PASS, out.event?.decision)
        assertEquals(800L, out.event?.holdMs)
        assertEquals(20 * 1_280, out.event?.burstBytes)
        assertEquals(before + 20, sent.size)
        // No lasting delay: every later chunk goes out as it arrives.
        val next = chunk(voiced = true, tag = 7)
        assertContentEquals(next, gate.offer(next, now + 40).send.single())
        assertEquals(LiveSpeakerGate.State.PASSING, gate.state)
    }

    @Test fun heldAudioIsSentInOrderAndUnchanged() {
        val audio = (1..20).map { chunk(voiced = true, tag = it) }
        audio.forEach { now += 40; apply(gate.offer(it, now)) }
        val out = gate.onCheckResult(checks.single().id, answer = true, now)
        assertEquals(audio.size, out.send.size)
        audio.zip(out.send).forEach { (a, b) -> assertContentEquals(a, b) }
    }

    @Test fun otherVoiceIsReplacedBySilenceUntilAGapEndsTheUtterance() {
        feed(3, voiced = false)
        feed(20, voiced = true)
        val out = apply(gate.onCheckResult(checks.single().id, answer = false, now))
        assertEquals(LiveSpeakerGate.Decision.BLOCK, out.event?.decision)
        assertEquals(20, out.send.size, "same length as the held audio")
        assertTrue(out.send.all { bytes -> bytes.all { it == 0.toByte() } })
        assertEquals(LiveSpeakerGate.State.BLOCKING, gate.state)
        // The rest of the utterance is silenced, chunk for chunk.
        val during = feed(10, voiced = true)
        assertTrue(during.all { o -> o.send.single().all { it == 0.toByte() } })
        // 640 ms of silence ends it: idle again, and silence passes through unchanged.
        feed(16, voiced = false)
        assertEquals(LiveSpeakerGate.State.IDLE, gate.state)
        val quiet = chunk(voiced = false, tag = 3)
        assertContentEquals(quiet, gate.offer(quiet, now + 40).send.single())
    }

    @Test fun nextUtteranceAfterAGapIsCheckedAgain() {
        feed(20, voiced = true)
        apply(gate.onCheckResult(checks.single().id, answer = false, now))
        feed(16, voiced = false)
        assertEquals(LiveSpeakerGate.State.IDLE, gate.state)
        feed(20, voiced = true)
        assertEquals(2, checks.size)
        assertEquals(LiveSpeakerGate.State.HOLDING, gate.state)
        val out = apply(gate.onCheckResult(checks.last().id, answer = true, now))
        assertEquals(LiveSpeakerGate.Decision.PASS, out.event?.decision)
    }

    @Test fun pausesShorterThanTheGapStayInTheSameUtterance() {
        feed(20, voiced = true)
        apply(gate.onCheckResult(checks.single().id, answer = true, now))
        feed(10, voiced = false) // 400 ms
        feed(5, voiced = true)
        assertEquals(LiveSpeakerGate.State.PASSING, gate.state)
        assertEquals(1, checks.size)
    }

    @Test fun shortUtteranceFailsOpenWhenItEnds() {
        feed(3, voiced = false)
        feed(8, voiced = true) // "yes": 320 ms, too little to score
        assertTrue(checks.isEmpty())
        val outs = feed(16, voiced = false)
        val release = outs.last()
        assertEquals(LiveSpeakerGate.Decision.SHORT, release.event?.decision)
        assertEquals(8 + 16, release.send.size, "speech and the silence after it go out together")
        assertEquals(LiveSpeakerGate.State.IDLE, gate.state)
        assertEquals(3 + 24, sent.size)
    }

    @Test fun slowCheckFailsOpenAfterTheTimeout() {
        feed(20, voiced = true)
        val request = checks.single()
        // Audio keeps arriving: the timeout is checked on each chunk.
        val outs = feed(40, voiced = true)
        val release = outs.first { it.event != null }
        assertEquals(LiveSpeakerGate.Decision.TIMEOUT, release.event?.decision)
        assertTrue(release.event!!.checkMs!! in 1_500..1_540)
        assertEquals(LiveSpeakerGate.State.PASSING, gate.state)
        // The late answer is ignored.
        assertTrue(gate.onCheckResult(request.id, answer = false, now).send.isEmpty())
        assertEquals(LiveSpeakerGate.State.PASSING, gate.state)
    }

    @Test fun pollReleasesATimedOutCheckWithoutNewAudio() {
        feed(20, voiced = true)
        assertTrue(gate.poll(now + 1_000).send.isEmpty())
        val out = gate.poll(now + 1_500)
        assertEquals(LiveSpeakerGate.Decision.TIMEOUT, out.event?.decision)
        assertEquals(20, out.send.size)
    }

    @Test fun utteranceEndingWhileCheckingWaitsForTheAnswer() {
        feed(20, voiced = true)
        feed(16, voiced = false)
        assertEquals(LiveSpeakerGate.State.HOLDING, gate.state)
        val out = gate.onCheckResult(checks.single().id, answer = true, now)
        assertEquals(36, out.send.size)
        assertEquals(LiveSpeakerGate.State.IDLE, gate.state, "the gap already ended the utterance")
    }

    @Test fun blockedSpeechIsCheckedAgainAfterTwoSecondsWithoutAGap() {
        feed(20, voiced = true)
        apply(gate.onCheckResult(checks.single().id, answer = false, now))
        feed(49, voiced = true)
        assertEquals(LiveSpeakerGate.State.BLOCKING, gate.state)
        feed(1, voiced = true) // 2 s of blocked audio
        assertEquals(LiveSpeakerGate.State.HOLDING, gate.state)
        feed(20, voiced = true)
        assertEquals(2, checks.size)
        val out = gate.onCheckResult(checks.last().id, answer = true, now)
        assertEquals(LiveSpeakerGate.Decision.PASS, out.event?.decision)
    }

    @Test fun flushOnPauseReleasesHeldAudio() {
        feed(10, voiced = true)
        val out = gate.flush()
        assertEquals(LiveSpeakerGate.Decision.FLUSHED, out.event?.decision)
        assertEquals(10, out.send.size)
        assertEquals(LiveSpeakerGate.State.IDLE, gate.state)
        assertNull(gate.flush().event)
    }

    @Test fun sparseSpeechThatNeverScoresIsReleasedAfterTheHoldLimit() {
        // One voiced frame every 400 ms keeps the utterance open but never reaches 500 ms voiced.
        var release: LiveSpeakerGate.Output? = null
        repeat(80) { i ->
            now += 40
            val out = apply(gate.offer(chunk(voiced = i % 10 == 0, tag = i), now))
            if (out.event != null && release == null) release = out
        }
        assertEquals(LiveSpeakerGate.Decision.UNSCORED, release?.event?.decision)
        assertTrue(checks.isEmpty())
    }
}
