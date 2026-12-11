package com.fersaiyan.cyanbridge.audio

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MeetingPcmPumpTest {
    /** Samples written, with silence counted apart. */
    private class Sink : PcmSink {
        var audio = 0L
        var silence = 0L
        override fun write(samples: ShortArray, offset: Int, count: Int) { audio += count }
        override fun writeSilence(count: Long) { silence += count }
    }

    /** Delivers a 20 ms frame every 20 ms (of [clock]) while [live]; [opens] counts open() calls, [openFails] makes them throw. */
    private class Source(val clock: () -> Long, var live: Boolean = true, var openFails: Boolean = false) : MeetingPcmSource {
        var opens = 0
        var closed = false
        private var nextAt = 0L
        override suspend fun open() {
            opens++
            if (openFails) error("stream gone")
            closed = false
        }
        override fun read(into: ShortArray): Int {
            if (!live || closed || clock() < nextAt) return 0
            nextAt = clock() + 20
            return 320
        }
        override fun close() { closed = true }
    }

    private fun TestScope.source(live: Boolean = true, openFails: Boolean = false) = Source({ currentTime }, live, openFails)

    private fun TestScope.pump(sink: Sink, glasses: Source, phone: Source, onPhone: () -> Unit = {}) =
        MeetingPcmPump(sink, glasses, { phone }, clock = { currentTime }, onPhone = onPhone)

    @Test
    fun aDroppedStreamIsReopenedAndTheGapKeptAsSilence() = runTest {
        val sink = Sink()
        val glasses = source(live = false)
        val job = launch { pump(sink, glasses, source()).run() }
        runCurrent()
        // Silent (dropped) for 3 s: reopened, and the audio coming back ~3.1 s after the last is preceded by that silence.
        advanceTimeBy(3_100)
        assertEquals(1, glasses.opens)
        glasses.live = true
        advanceTimeBy(15)
        assertTrue("silence ${sink.silence}", sink.silence in 3_100L * 16..3_115L * 16)
        assertTrue(sink.audio > 0)
        job.cancel()
        runCurrent()
        assertTrue(glasses.closed)
    }

    @Test
    fun withoutTheStreamTheMeetingGoesOnFromThePhoneThenEndsWhenThatFailsToo() = runTest {
        val sink = Sink()
        val glasses = source(live = false, openFails = true)
        val phone = source()
        var phoneCalls = 0
        val pump = pump(sink, glasses, phone) { phoneCalls++ }
        val job = launch { pump.run() }
        advanceTimeBy(3_100)
        runCurrent()
        assertEquals(2, glasses.opens)
        assertEquals(1, phoneCalls)
        assertTrue(pump.onPhoneMicrophone)
        assertTrue(sink.audio > 0)
        job.cancel()
        runCurrent()
        assertTrue(phone.closed)

        // Neither the stream nor the phone microphone: run() returns and the meeting is finished.
        val ended = launch { pump(Sink(), source(live = false, openFails = true), source(openFails = true)).run() }
        advanceTimeBy(3_100)
        runCurrent()
        assertFalse(ended.isActive)
    }
}
