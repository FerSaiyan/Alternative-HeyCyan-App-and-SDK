package com.fersaiyan.cyanbridge.shared.audio

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class PacketMicrophoneStreamTest {
    private class FakeGlasses(var accepts: Boolean = true) : PacketMicrophone {
        var starts = 0
        var stops = 0
        var listener: ((ByteArray) -> Unit)? = null
        override val isAvailable = true

        override suspend fun startBleMicrophone(onPacket: (ByteArray) -> Unit): Boolean {
            starts++
            listener = onPacket
            return accepts
        }

        override suspend fun stopBleMicrophone() {
            stops++
        }
    }

    /** One PCM byte pair per packet, holding the packet's first byte. */
    private class FakeDecoder : OpusPacketDecoder {
        var released = 0
        override val sampleRateHz = 16_000
        override fun start() = Unit
        override fun decode(packet: ByteArray): ByteArray {
            check(released == 0) { "decoded after release" }
            return byteArrayOf(packet[0], packet.size.toByte())
        }

        override fun release() {
            released++
        }
    }

    private fun TestScope.stream(glasses: FakeGlasses, decoder: FakeDecoder = FakeDecoder(), heard: MutableList<ByteArray> = mutableListOf()) =
        PacketMicrophoneStream(glasses, decoder, backgroundScope, { heard += it }, clock = { currentTime })

    private fun frame(vararg first: Int) = first.map { value -> ByteArray(40) { value.toByte() } }.reduce { a, b -> a + b }

    @Test
    fun openWaitsForTheFirstAudioAndSplitsNotificationsIntoPackets() = runTest {
        val glasses = FakeGlasses()
        val heard = mutableListOf<ByteArray>()
        val stream = stream(glasses, heard = heard)
        val opened = async { stream.open() }
        advanceTimeBy(200)
        assertFalse(opened.isCompleted)
        // A ragged tail is dropped, as the vendor app does.
        glasses.listener!!(frame(1, 2) + ByteArray(7))
        assertTrue(opened.await())
        assertEquals(listOf(1, 2), heard.map { it[0].toInt() })
        assertEquals(2, stream.packets)
    }

    @Test
    fun noAudioEndsTheWaitAndStopsTheGlasses() = runTest {
        val glasses = FakeGlasses()
        assertFalse(stream(glasses).open())
        assertEquals(PacketMicrophoneStream.FIRST_FRAME_TIMEOUT_MS, currentTime)
        runCurrent()
        assertEquals(1, glasses.stops)
    }

    @Test
    fun aRefusedStartReturnsAtOnce() = runTest {
        assertFalse(stream(FakeGlasses(accepts = false)).open())
        assertEquals(0L, currentTime)
    }

    @Test
    fun aQuietStreamIsStartedAgainAndNotTooOften() = runTest {
        val glasses = FakeGlasses()
        val stream = stream(glasses)
        val opened = async { stream.open() }
        runCurrent()
        glasses.listener!!(frame(1))
        assertTrue(opened.await())
        advanceTimeBy(1_400)
        assertEquals(1, glasses.starts)
        advanceTimeBy(200)
        assertEquals(2, glasses.starts)
        advanceTimeBy(2_800)
        assertEquals(2, glasses.starts)
        advanceTimeBy(300)
        assertEquals(3, glasses.starts)
    }

    @Test
    fun afterCloseNothingIsDecodedAndTheStreamStaysClosed() = runTest {
        val glasses = FakeGlasses()
        val decoder = FakeDecoder()
        val heard = mutableListOf<ByteArray>()
        val stream = stream(glasses, decoder, heard)
        val opened = async { stream.open() }
        runCurrent()
        glasses.listener!!(frame(1))
        opened.await()
        stream.close()
        stream.close()
        glasses.listener!!(frame(2))
        advanceTimeBy(10_000)
        assertEquals(1, heard.size)
        assertEquals(1, decoder.released)
        assertEquals(1, glasses.starts)
        assertEquals(1, glasses.stops)
    }
}
