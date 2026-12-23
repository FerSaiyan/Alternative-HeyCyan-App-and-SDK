package com.fersaiyan.cyanbridge.shared.media.rtmp

import com.fersaiyan.cyanbridge.shared.media.rtsp.H264AccessUnit
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Size
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The phone's receiver against glasses that publish, reconnect, stall or are someone else. */
@OptIn(ExperimentalCoroutinesApi::class)
class RtmpVideoReceiverTest {
    private class Glasses : IncomingConnection {
        val toPhone = Channel<ByteArray>(Channel.UNLIMITED)
        val answered = CompletableDeferred<Unit>()
        var closed = false
        private val encoder = RtmpChunkEncoder()

        override suspend fun read(): ByteArray? = toPhone.receiveCatching().getOrNull()
        override suspend fun write(bytes: ByteArray) { answered.complete(Unit) }
        override fun close() {
            closed = true
            toPhone.close()
        }

        fun publish(key: String) {
            toPhone.trySend(ByteArray(RtmpHandshake.C0C1_SIZE) { if (it == 0) 3 else 0 } + ByteArray(RtmpHandshake.SIGNATURE_SIZE))
            command("connect", 1.0, linkedMapOf("app" to "live"))
            command("createStream", 2.0, null)
            command("publish", 3.0, null, key, "live")
        }

        private fun command(vararg values: Any?) =
            toPhone.trySend(encoder.encode(3, RtmpMessage(RtmpMessage.COMMAND_AMF0, 1, 0, Amf0.encode(values.toList()))))

        fun video(body: ByteArray, atMs: Long = 0) = toPhone.trySend(encoder.encode(6, RtmpMessage(RtmpMessage.VIDEO, 1, atMs, body)))

        fun parameters() = video(
            byteArrayOf(0x17, 0, 0, 0, 0, 1, 0x42, 0, 0x1F, 0xFF.toByte(), 0xE1.toByte()) + sized(H264Samples.SPS_640x360) + 1 + sized(H264Samples.PPS),
        )

        fun picture(keyframe: Boolean, atMs: Long = 0) {
            val nal = H264Samples.slice(keyframe)
            video(byteArrayOf(if (keyframe) 0x17 else 0x27, 1, 0, 0, 0, 0, 0) + sized(nal), atMs)
        }

        private fun sized(nal: ByteArray) = byteArrayOf((nal.size shr 8).toByte(), nal.size.toByte()) + nal
    }

    private class Port : IncomingServer {
        val arriving = Channel<Glasses>(Channel.UNLIMITED)
        var closed = false
        override suspend fun accept(): IncomingConnection = arriving.receive()
        override fun close() { closed = true }
    }

    private class Rig(test: TestScope) {
        val port = Port()
        val receiver = RtmpVideoReceiver(port, "secret", test.backgroundScope, clock = { test.currentTime }).also { it.start() }
        val pictures = mutableListOf<H264AccessUnit>()
        val playing = test.async { runCatching { receiver.play { pictures += it } }.exceptionOrNull() }
        fun connect() = Glasses().also { port.arriving.trySend(it) }
    }

    @Test
    fun itAnswersBeforeAnyonePlaysAndStartsWithTheKeyframe() = runTest {
        val port = Port()
        val receiver = RtmpVideoReceiver(port, "secret", backgroundScope, clock = { currentTime }).also { it.start() }
        val glasses = Glasses().also { port.arriving.trySend(it) }
        glasses.publish("secret")
        glasses.answered.await()
        glasses.parameters()
        glasses.picture(keyframe = false)
        glasses.picture(keyframe = true, atMs = 100)
        glasses.picture(keyframe = false, atMs = 166)
        runCurrent()
        val pictures = mutableListOf<H264AccessUnit>()
        val playing = async { assertFailsWith<IllegalStateException> { receiver.play { pictures += it } } }
        advanceTimeBy(100)
        assertEquals(listOf(true, false), pictures.map { it.keyframe })
        assertEquals(H264Size(640, 360), pictures.first().parameterSets.size)
        assertEquals(66L * 90, pictures[1].rtpTimestamp - pictures[0].rtpTimestamp)
        // Silence ends it, so a frozen picture never looks like live video.
        advanceTimeBy(10_001)
        assertTrue("stopped arriving" in playing.await().message.orEmpty())
        receiver.close()
        assertTrue(port.closed)
    }

    @Test
    fun probesAndStrangersDoNotDisturbAndAReconnectTakesOver() = runTest {
        val rig = Rig(this)
        val first = rig.connect().apply { publish("secret"); parameters(); picture(keyframe = true) }
        runCurrent()
        rig.connect().close()
        val stranger = rig.connect().apply { publish("guess"); parameters(); picture(keyframe = true) }
        val silent = rig.connect()
        runCurrent()
        assertTrue(stranger.closed)
        assertEquals(1, rig.pictures.size)
        val second = rig.connect().apply { publish("secret"); parameters(); picture(keyframe = false); picture(keyframe = true) }
        runCurrent()
        assertTrue(first.closed)
        assertEquals(listOf(true, true), rig.pictures.map { it.keyframe })
        repeat(20) {
            second.picture(keyframe = false)
            advanceTimeBy(1_000)
        }
        assertTrue(silent.closed)
        assertEquals(22, rig.pictures.size)
        rig.receiver.close()
        assertTrue(rig.playing.await() != null)
    }

    @Test
    fun itSaysWhyNoPictureCame() = runTest {
        val nobody = Rig(this)
        advanceTimeBy(20_001)
        assertTrue("never connected" in nobody.playing.await()?.message.orEmpty())
        val hevc = Rig(this)
        hevc.connect().apply { publish("secret"); video(byteArrayOf(0x1C, 0, 0, 0, 0)) }
        advanceTimeBy(20_001)
        assertTrue("codec" in hevc.playing.await()?.message.orEmpty(), hevc.playing.await()?.message)
    }

    @Test
    fun aSlowDecoderSkipsToAKeyframeInsteadOfFallingBehind() = runTest {
        val port = Port()
        val receiver = RtmpVideoReceiver(port, "secret", backgroundScope, clock = { currentTime }).also { it.start() }
        val glasses = Glasses().also { port.arriving.trySend(it) }
        glasses.publish("secret")
        glasses.parameters()
        repeat(200) { glasses.picture(keyframe = it % 15 == 0, atMs = it * 66L) }
        runCurrent()
        val pictures = mutableListOf<H264AccessUnit>()
        val playing = async { runCatching { receiver.play { pictures += it } } }
        runCurrent()
        assertTrue(pictures.first().keyframe)
        assertTrue(pictures.first().rtpTimestamp >= 120 * 66L * 90, "starts at ${pictures.first().rtpTimestamp / 90} ms")
        assertEquals(199 * 66L * 90, pictures.last().rtpTimestamp)
        receiver.close()
        playing.await()
    }
}
