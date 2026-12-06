package com.fersaiyan.cyanbridge.ai.speaker

import com.fersaiyan.cyanbridge.ai.speaker.HoldThenBurstGate.Event
import com.fersaiyan.cyanbridge.ai.speaker.HoldThenBurstGate.State
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HoldThenBurstGateTest {
    private val loud = ShortArray(320) { if (it % 2 == 0) 3_000 else -3_000 } // 20 ms, voiced
    private val quiet = ShortArray(320) // 20 ms of silence

    private class Run(val gate: HoldThenBurstGate) {
        val sent = mutableListOf<Short>()
        val events = mutableListOf<Event>()
        var pendingCheck: Event.Check? = null

        fun feed(frame: ShortArray, times: Int = 1) = repeat(times) { handle(gate.onFrame(frame)) }

        fun answer(answer: Boolean, reason: String) {
            val check = checkNotNull(pendingCheck) { "no check requested" }
            pendingCheck = null
            handle(gate.onCheckResult(check.id, answer, reason))
        }

        fun handle(out: List<Event>) = out.forEach { event ->
            events += event
            when (event) {
                is Event.Send -> sent += event.pcm.toList()
                is Event.Check -> pendingCheck = event
                else -> Unit
            }
        }
    }

    @Test fun wearerUtteranceIsHeldCheckedThenFlushedInOneBurstAndStreamed() {
        val run = Run(HoldThenBurstGate())
        run.feed(quiet, 50) // 1 s of silence: nothing sent
        assertTrue(run.sent.isEmpty())
        run.feed(loud, 70) // 1.4 s of speech: the check is requested after 1.2 s voiced
        val check = checkNotNull(run.pendingCheck)
        assertEquals(State.CHECKING, run.gate.state)
        assertTrue(run.sent.isEmpty(), "nothing leaves the phone before the check")
        // Held = pre-roll (300 ms) + speech up to the check.
        assertTrue(check.pcm.size in 16 * 1_400..16 * 1_600, "held ${check.pcm.size}")
        run.answer(true, "wearer")
        assertEquals(State.OPEN, run.gate.state)
        val burst = run.events.filterIsInstance<Event.Send>().single()
        assertTrue(burst.burst)
        // The burst holds everything heard while checking, too; then audio streams live.
        val afterBurst = run.sent.size
        run.feed(loud, 10)
        assertEquals(afterBurst + 10 * 320, run.sent.size)
        assertTrue(run.events.filterIsInstance<Event.Send>().drop(1).none { it.burst })
        // 700 ms of silence ends the utterance; the next one is checked again.
        run.feed(quiet, 40)
        assertEquals(State.IDLE, run.gate.state)
        run.feed(loud, 10)
        assertEquals(State.HOLDING, run.gate.state)
    }

    @Test fun anotherVoiceIsNeverSentAndTheGateReopensAfterTheUtterance() {
        val run = Run(HoldThenBurstGate())
        run.feed(quiet, 20)
        run.feed(loud, 65)
        run.feed(loud, 5) // arrives while the check runs
        run.answer(false, "not_wearer")
        assertEquals(State.BLOCKED, run.gate.state)
        run.feed(loud, 50) // the other voice keeps talking
        assertTrue(run.sent.isEmpty())
        assertEquals(Event.Blocked("not_wearer"), run.events.filterIsInstance<Event.Blocked>().single())
        run.feed(quiet, 35)
        assertEquals(State.IDLE, run.gate.state)
        // The wearer answers next: a new check, and this time it passes.
        run.feed(loud, 70)
        run.answer(true, "wearer")
        assertTrue(run.sent.isNotEmpty())
    }

    @Test fun shortUtteranceIsCheckedAtItsEndAndSlowChecksFailOpen() {
        val short = Run(HoldThenBurstGate())
        short.feed(loud, 20) // 400 ms "yes"
        short.feed(quiet, 35)
        val check = checkNotNull(short.pendingCheck)
        assertTrue(check.pcm.size >= 16 * 400)
        short.answer(true, "too_short")
        // It had already ended: burst, back to idle.
        assertEquals(State.IDLE, short.gate.state)
        assertEquals(check.pcm.size, short.sent.size)

        val slow = Run(HoldThenBurstGate())
        slow.feed(loud, 70)
        val late = checkNotNull(slow.pendingCheck)
        slow.feed(loud, 75) // 1.5 s without an answer
        assertEquals("timeout", slow.events.filterIsInstance<Event.Passed>().single().reason)
        assertEquals(State.OPEN, slow.gate.state)
        // The late answer is ignored.
        assertTrue(slow.gate.onCheckResult(late.id, false, "not_wearer").isEmpty())
        assertEquals(State.OPEN, slow.gate.state)
    }

    @Test fun longHoldIsCheckedAtTheCapAndResetDropsEverything() {
        val gappy = Run(HoldThenBurstGate())
        // Speech with short gaps: under 1.2 s voiced after 2.5 s, so the hold cap triggers the check.
        repeat(10) { gappy.feed(loud, 4); gappy.feed(quiet, 10) }
        assertTrue(checkNotNull(gappy.pendingCheck).pcm.size >= 16 * 2_500)
        assertEquals(State.CHECKING, gappy.gate.state)
        gappy.gate.reset()
        assertEquals(State.IDLE, gappy.gate.state)
        assertTrue(gappy.gate.onCheckResult(checkNotNull(gappy.pendingCheck).id, true, "wearer").isEmpty())
        assertTrue(gappy.sent.isEmpty())
    }
}
