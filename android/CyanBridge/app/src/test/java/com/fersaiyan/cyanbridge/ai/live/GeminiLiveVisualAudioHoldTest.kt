package com.fersaiyan.cyanbridge.ai.live

import org.junit.Assert.assertEquals
import org.junit.Test

class GeminiLiveVisualAudioHoldTest {
    private val hold = GeminiLiveVisualAudioHold(ingestMarginMs = 800)
    private val sent = mutableListOf<Int>()
    private var live = true

    private fun offer(id: Int, voiced: Boolean, nowMs: Long = 0) =
        hold.offer(byteArrayOf(id.toByte()), voiced = voiced, nowMs = nowMs, send = { sent += it[0].toInt() })

    private fun release(nowMs: Long): Long = hold.release(isLive = { live }, nowMs = nowMs, send = { sent += it[0].toInt() })

    @Test
    fun `without a hold every chunk streams at once`() {
        offer(1, voiced = false)
        offer(2, voiced = true)
        assertEquals(listOf(1, 2), sent)
    }

    @Test
    fun `while deferred voiced chunks stream at once and quiet ones wait for the next voiced chunk`() {
        hold.defer(isLive = { live }) {}
        offer(1, voiced = true)
        assertEquals(listOf(1), sent)
        offer(2, voiced = false) // a pause inside the sentence
        offer(3, voiced = false)
        assertEquals(listOf(1), sent)
        offer(4, voiced = true) // speech returns: the pause goes first, then the voice
        assertEquals(listOf(1, 2, 3, 4), sent)
        offer(5, voiced = false) // trailing silence stays held
        assertEquals(listOf(1, 2, 3, 4), sent)
    }

    @Test
    fun `after the frame is queued the quiet tail is held until the ingest margin`() {
        var armed = 0
        hold.defer(isLive = { live }) { armed++ }
        hold.defer(isLive = { live }) { armed++ }
        assertEquals(1, armed)
        offer(1, voiced = false, nowMs = 0)
        hold.onFrameQueued(nowMs = 1_000)
        assertEquals(800L, release(nowMs = 1_000))
        offer(2, voiced = false, nowMs = 1_400)
        assertEquals(emptyList<Int>(), sent)
        // A chunk past the deadline ends the hold (the timer would too).
        offer(3, voiced = false, nowMs = 1_800)
        assertEquals(listOf(1, 2, 3), sent)
        offer(4, voiced = false, nowMs = 1_840)
        assertEquals(listOf(1, 2, 3, 4), sent)
    }

    @Test
    fun `without a queued frame the release (also the timeout) is immediate and the timer path releases at the deadline`() {
        hold.defer(isLive = { live }) {}
        offer(1, voiced = false)
        assertEquals(0L, release(nowMs = 6_000)) // capture failed or timed out: no frame
        assertEquals(listOf(1), sent)

        hold.defer(isLive = { live }) {}
        offer(2, voiced = false)
        hold.onFrameQueued(nowMs = 100)
        assertEquals(500L, release(nowMs = 400))
        assertEquals(0L, release(nowMs = 900))
        assertEquals(listOf(1, 2), sent)
    }

    @Test
    fun `offered packets are copied, and not live or cleared discards the held tail`() {
        hold.defer(isLive = { live }) {}
        val packet = byteArrayOf(5)
        hold.offer(packet, voiced = false, nowMs = 0, send = {})
        packet[0] = 6
        hold.flush(isLive = { true }, send = { sent += it[0].toInt() })
        assertEquals(listOf(5), sent)

        hold.defer(isLive = { false }) {}
        offer(7, voiced = false) // not armed while not live: streams
        hold.defer(isLive = { true }) {}
        offer(8, voiced = false)
        live = false
        assertEquals(0L, release(nowMs = 0))
        hold.defer(isLive = { true }) {}
        offer(9, voiced = false)
        hold.clear()
        hold.flush(isLive = { true }, send = { sent += it[0].toInt() })
        assertEquals(listOf(5, 7), sent)
    }
}
