package com.fersaiyan.cyanbridge.media.rtsp

import com.fersaiyan.cyanbridge.ota.HeyCyanLive
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanControlReply
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanLiveMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoControl
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoProfile
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspDescription
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspMessage
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class GlassesRtspRelayTest {
    @Test(timeout = 15_000)
    fun fixedEndpointCanSwitchGlassesAndReportsPortConflicts() {
        for (path in listOf("/xxx.mov", "/ch0", "/testH264VideoStreamer")) {
            FakeGlasses(heycyan = path != "/xxx.mov").use { glasses ->
                val relay = GlassesRtspRelay("127.0.0.1", glasses.port, streamPath = path,
                    upstreamPlayRange = if (path != "/xxx.mov") null else "npt=0.000-")
                assertEquals(8554, relay.start())
                try {
                    val conflicting = GlassesRtspRelay("127.0.0.1", glasses.port)
                    try {
                        conflicting.start()
                        fail("Must not silently change the public port")
                    } catch (expected: IOException) {
                        assertTrue(expected.message.orEmpty().contains("8554"))
                    } finally { conflicting.stop() }
                    TestViewer(8554).use { first ->
                        TestViewer(8554).use { second ->
                            first.describe()
                            first.setup(1, "RTP/AVP/TCP;unicast;interleaved=0-1")
                            first.play()
                            second.describe()
                            second.setup(1, "RTP/AVP/TCP;unicast;interleaved=2-3")
                            second.play()
                            assertEquals(1, glasses.connections.get())
                            val sourcePlay = glasses.requests.single { it.firstLine.startsWith("PLAY ") }
                            assertEquals(if (path != "/xxx.mov") null else "npt=0.000-", sourcePlay.header("Range"))
                            glasses.emit(0, FIRST_FRAME)
                            assertFrame(first, 0, FIRST_FRAME)
                            assertFrame(second, 2, FIRST_FRAME)
                            first.command("TEARDOWN")
                            glasses.emit(0, FIRST_FRAME)
                            assertFrame(second, 2, FIRST_FRAME)
                            assertFalse(glasses.requests.any { it.firstLine.startsWith("TEARDOWN ") })
                            assertTrue(glasses.requests.any { it.firstLine == "DESCRIBE rtsp://127.0.0.1:${glasses.port}$path RTSP/1.0" })
                        }
                    }
                } finally { relay.stop() }
            }
        }
    }

    @Test(timeout = 15_000)
    fun startWhenPortFreeWaitsForAClosingListenerButNotForever() = runBlocking {
        java.net.ServerSocket().use { held ->
            held.reuseAddress = true
            held.bind(java.net.InetSocketAddress("127.0.0.1", 8554))
            val blocked = GlassesRtspRelay("127.0.0.1", 9)
            try {
                blocked.startWhenPortFree(timeoutMs = 200)
                fail("A port that stays taken must still be reported")
            } catch (expected: java.io.IOException) {
                assertTrue(expected.message.orEmpty().contains("8554"))
            } finally { blocked.stop() }
        }

        // Stands in for the previous probe's listener whose close is still pending.
        val closing = java.net.ServerSocket().apply {
            reuseAddress = true
            bind(java.net.InetSocketAddress("127.0.0.1", 8554))
        }
        Thread { Thread.sleep(300); closing.close() }.start()
        val relay = GlassesRtspRelay("127.0.0.1", 9)
        try { assertEquals(8554, relay.startWhenPortFree()) } finally { relay.stop() }
    }

    @Test
    fun allwinnerSdpWithoutVideoFmtpKeepsInBandParameterSetsAndLocalTrackUrls() {
        val source = "rtsp://192.168.49.40:8554/ch0"
        val sdp = SDP.replace("s=Nvt RTSP", "s=testH264VideoStreamer")
            .replace("MPEG4-GENERIC/16000", "MPEG4-GENERIC/8000")
            .replace("t=0 0", "c=IN IP4 192.168.49.40\r\nt=0 0")
        val parsed = RtspDescription.from(RtspMessage(
            listOf("RTSP/1.0 200 OK", "Content-Base: $source/"), sdp.toByteArray(),
        ), source)
        assertEquals("$source/track1", parsed.tracks[0].controlUrl)
        assertEquals("$source/track2", parsed.tracks[1].controlUrl)
        val localSdp = String(parsed.localSdp)
        assertTrue(localSdp.contains("c=IN IP4 127.0.0.1"))
        assertTrue(localSdp.contains("MPEG4-GENERIC/8000"))
        assertFalse(localSdp.contains("sprop-parameter-sets"))
        assertFalse(localSdp.contains("192.168.49.40"))
    }

    @Test
    fun describeBodyIsConsumedOnceAndLeavesNextResponseIntact() {
        val bytes = RtspMessage(listOf("RTSP/1.0 200 OK", "Content-Length: ${SDP.length}"), SDP.toByteArray()).bytes() +
            RtspMessage(listOf("RTSP/1.0 200 OK", "CSeq: 3")).bytes()
        val input = object : ByteArrayInputStream(bytes) {
            override fun read(target: ByteArray, offset: Int, length: Int): Int =
                super.read(target, offset, minOf(length, 3)) // TCP may split a body anywhere.
        }
        val describe = readRtspMessage(input)!!
        assertEquals(SDP, String(describe.body))
        assertEquals("3", readRtspMessage(input)!!.header("CSeq"))
        assertEquals(-1, input.read())
    }

    @Test(expected = EOFException::class)
    fun incompleteBodyDoesNotBecomeACachedSdp() {
        readRtspMessage(ByteArrayInputStream("RTSP/1.0 200 OK\r\nContent-Length: 10\r\n\r\nshort".toByteArray()))
    }

    @Test
    fun sdpKeepsAudioConfigurationAndResolvesPortAndAggregate() {
        val parsed = RtspDescription.from(RtspMessage(
            listOf("RTSP/1.0 200 OK", "Content-Base: rtsp://127.0.0.1:1234/00000005/"), SDP.toByteArray(),
        ), "rtsp://127.0.0.1:1234/xxx.mov")
        assertEquals("rtsp://127.0.0.1:1234/00000005/", parsed.aggregateUrl)
        assertEquals("rtsp://127.0.0.1:1234/00000005/track2", parsed.tracks[1].controlUrl)
        assertTrue(String(parsed.localSdp).contains("MPEG4-GENERIC/16000"))
        assertTrue(String(parsed.localSdp).contains("config=1408"))
    }

    @Test(timeout = 10_000)
    fun twoViewersReceiveVideoAudioAndClosingOneDoesNotTouchGlassesSession() {
        FakeGlasses().use { glasses ->
            val relay = GlassesRtspRelay("127.0.0.1", glasses.port, listenPort = 0)
            val port = relay.start()
            try {
                TestViewer(port).use { first ->
                    TestViewer(port).use { second ->
                        first.describe()
                        second.describe()
                        first.setup(1, "RTP/AVP/TCP;unicast;interleaved=4-5")
                        first.setup(2, "RTP/AVP/TCP;unicast;interleaved=6-7")
                        second.setup(1, "RTP/AVP/TCP;unicast;interleaved=0-1")
                        second.setup(2, "RTP/AVP/TCP;unicast;interleaved=2-3")
                        assertFalse("Source PLAY must wait for local subscriptions", glasses.requests.any { it.firstLine.startsWith("PLAY ") })
                        first.play()
                        second.play()
                        assertEquals(1, glasses.connections.get())
                        assertEquals(1, glasses.requests.count { it.firstLine.startsWith("DESCRIBE ") })
                        assertEquals(2, glasses.requests.count { it.firstLine.startsWith("SETUP ") })
                        val play = glasses.requests.single { it.firstLine.startsWith("PLAY ") }
                        assertEquals("PLAY rtsp://127.0.0.1:${glasses.port}/00000005/ RTSP/1.0", play.firstLine)
                        assertNotEquals(first.session, second.session)

                        for (channel in 0..3) {
                            val payload = byteArrayOf(0x80.toByte(), (96 + channel / 2).toByte(), 0, 5, 0, 0, 0, 20)
                            glasses.emit(channel, payload)
                            assertFrame(first, channel + 4, payload)
                            assertFrame(second, channel, payload)
                        }
                        first.command("TEARDOWN", headers = listOf("Session: ${first.session}"))
                        first.close()
                        val payload = byteArrayOf(0x80.toByte(), 97, 1, 2)
                        glasses.emit(2, payload)
                        assertFrame(second, 2, payload)
                        assertFalse(glasses.requests.any { it.firstLine.startsWith("TEARDOWN ") })
                        assertEquals(1, glasses.connections.get())
                    }
                }
            } finally { relay.stop() }
        }
    }

    @Test(timeout = 10_000)
    fun udpVideoAndAudioComeFromTheAdvertisedRtpAndRtcpPorts() {
        FakeGlasses().use { glasses ->
            val relay = GlassesRtspRelay("127.0.0.1", glasses.port, listenPort = 0)
            val port = relay.start()
            try {
                TestViewer(port).use { viewer ->
                    DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { rtp ->
                        DatagramSocket(InetSocketAddress("127.0.0.1", 0)).use { rtcp ->
                            rtp.soTimeout = 2_000
                            rtcp.soTimeout = 2_000
                            viewer.describe()
                            val response = viewer.setup(2, "RTP/AVP;unicast;client_port=${rtp.localPort}-${rtcp.localPort}")
                            val ports = Regex("server_port=(\\d+)-(\\d+)").find(response.header("Transport")!!)!!
                            val serverRtp = ports.groupValues[1].toInt()
                            val serverRtcp = ports.groupValues[2].toInt()
                            assertEquals(serverRtp + 1, serverRtcp)
                            viewer.play()
                            val payload = byteArrayOf(0x80.toByte(), 97, 1, 2)
                            glasses.emit(2, payload)
                            glasses.emit(3, payload)
                            for ((socket, source) in listOf(rtp to serverRtp, rtcp to serverRtcp)) {
                                val packet = DatagramPacket(ByteArray(1024), 1024)
                                socket.receive(packet)
                                assertEquals(source, packet.port)
                                assertArrayEquals(payload, packet.data.copyOf(packet.length))
                            }
                        }
                    }
                }
            } finally { relay.stop() }
        }
    }

    @Test(timeout = 10_000)
    fun stopCancelsBlockedDescribeWithoutWaitingForHandshakeLock() {
        FakeGlasses(blockDescribe = true).use { glasses ->
            val relay = GlassesRtspRelay("127.0.0.1", glasses.port, listenPort = 0)
            val port = relay.start()
            TestViewer(port).use { viewer ->
                viewer.socket.getOutputStream().write(RtspMessage(listOf(
                    "DESCRIBE rtsp://127.0.0.1:$port/live/ RTSP/1.0", "CSeq: 1",
                )).bytes())
                assertTrue(glasses.describeReceived.await(2, TimeUnit.SECONDS))
                val start = System.nanoTime()
                relay.stop()
                assertTrue("Stop waited for a socket read", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 500)
                assertEquals(-1, viewer.socket.getInputStream().read())
            }
        }
    }

    @Test(timeout = 10_000)
    fun mediaWaitsForPlayResponseAndSlowViewerCannotBlockOtherViewer() {
        FakeGlasses().use { glasses ->
            val prePlayPacketProcessed = CountDownLatch(1)
            val relay = GlassesRtspRelay("127.0.0.1", glasses.port, listenPort = 0, log = {
                if (it.startsWith("first upstream packet")) prePlayPacketProcessed.countDown()
            })
            val port = relay.start()
            try {
                TestViewer(port).use { slow ->
                    TestViewer(port).use { fast ->
                        slow.socket.receiveBufferSize = 1024
                        slow.describe()
                        slow.setup(1, "RTP/AVP/TCP;unicast;interleaved=0-1")
                        fast.describe()
                        fast.setup(1, "RTP/AVP/TCP;unicast;interleaved=4-5")
                        slow.play()
                        // The source is playing for slow, but fast has not sent PLAY.
                        glasses.emit(0, byteArrayOf(1, 2, 3))
                        assertTrue(prePlayPacketProcessed.await(2, TimeUnit.SECONDS))
                        fast.play() // Must still be a complete RTSP reply, not early RTP.
                        val largePacket = ByteArray(60_000) { 42 }
                        repeat(180) {
                            glasses.emit(0, largePacket)
                            assertFrame(fast, 4, largePacket)
                        }
                        assertEquals(1, glasses.connections.get())
                    }
                }
            } finally { relay.stop() }
        }
    }

    private fun assertFrame(viewer: TestViewer, channel: Int, payload: ByteArray) {
        val (actualChannel, actual) = viewer.packet()
        assertEquals(channel, actualChannel)
        assertArrayEquals(payload, actual)
    }

    @Test(timeout = 10_000)
    fun firstFrameImmediatelyAfterSourcePlayIsNotDiscarded() {
        FakeGlasses(emitOnPlay = true).use { glasses ->
            val relay = GlassesRtspRelay("127.0.0.1", glasses.port, listenPort = 0)
            val port = relay.start()
            try {
                TestViewer(port).use { viewer ->
                    viewer.describe()
                    viewer.setup(1, "RTP/AVP/TCP;unicast;interleaved=0-1")
                    viewer.play()
                    assertFrame(viewer, 0, FIRST_FRAME)
                }
            } finally { relay.stop() }
        }
    }

    @Test(timeout = 10_000)
    fun mediaSentBeforeThePlayReplyIsNotReadAsTheReply() {
        // EyeVue (Novatek nvtrtspd) sends RTCP and RTP before "RTSP/1.0 200 OK" for PLAY.
        FakeGlasses(mediaBeforePlayReply = true).use { glasses ->
            val logs = CopyOnWriteArrayList<String>()
            val relay = GlassesRtspRelay("127.0.0.1", glasses.port, listenPort = 0, log = { logs.add(it) })
            val port = relay.start()
            try {
                TestViewer(port).use { viewer ->
                    viewer.describe()
                    viewer.setup(1, "RTP/AVP/TCP;unicast;interleaved=0-1")
                    viewer.play() // Must be a complete RTSP reply.
                    assertFrame(viewer, 1, RTCP_SR)
                    assertFrame(viewer, 0, FIRST_FRAME)
                    glasses.emit(0, FIRST_FRAME)
                    assertFrame(viewer, 0, FIRST_FRAME)
                    assertEquals(1, glasses.connections.get())
                    assertTrue(logs.any { it.startsWith("glasses PLAY: RTSP/1.0 200 OK") })
                }
            } finally { relay.stop() }
        }
    }

    @Test(timeout = 10_000)
    fun aCutOffPacketDoesNotEndTheStream() {
        // HeyCyan's server, 2026-12-23: after a Wi-Fi stall it cut a packet short and the relay read video bytes as headers.
        fun rtp(sequence: Int, size: Int) = ByteArray(size) { (it * 7 + sequence).toByte() }.also {
            byteArrayOf(0x80.toByte(), 96, 0, sequence.toByte(), 0, 0, 0, 1, 0x12, 0x34, 0x56, 0x78).copyInto(it)
        }
        FakeGlasses().use { glasses ->
            val logs = CopyOnWriteArrayList<String>()
            val relay = GlassesRtspRelay("127.0.0.1", glasses.port, listenPort = 0, videoOnly = true, log = { logs.add(it) })
            val port = relay.start()
            try {
                TestViewer(port).use { viewer ->
                    viewer.command("DESCRIBE")
                    viewer.setup(1, "RTP/AVP/TCP;unicast;interleaved=0-1")
                    viewer.play()
                    glasses.emit(0, rtp(1, 900))
                    assertFrame(viewer, 0, rtp(1, 900))
                    glasses.emitCutOff(0, rtp(2, 6_000), sent = 2_000)
                    (3..12).forEach { glasses.emit(0, rtp(it, 1_500)) }
                    val input = viewer.socket.getInputStream()
                    var sequence = 0
                    while (sequence != 12) {
                        assertEquals('$'.code, input.read())
                        val header = readRtspBytes(input, 3)
                        val payload = readRtspBytes(input, ((header[1].toInt() and 255) shl 8) or (header[2].toInt() and 255))
                        sequence = payload[3].toInt()
                        if (sequence > 6) assertArrayEquals(rtp(sequence, 1_500), payload)
                    }
                    assertEquals(1, glasses.connections.get())
                    assertTrue(logs.any { it.startsWith("glasses sent a cut-off packet") })
                }
            } finally { relay.stop() }
        }
    }

    @Test(timeout = 10_000)
    fun videoOnlyNeverSetsUpTheGlassesAudioTrack() {
        FakeGlasses().use { glasses ->
            val relay = GlassesRtspRelay("127.0.0.1", glasses.port, listenPort = 0, videoOnly = true)
            val port = relay.start()
            try {
                TestViewer(port).use { viewer ->
                    val sdp = String(viewer.command("DESCRIBE").body)
                    assertTrue(sdp.contains("m=video"))
                    assertFalse(sdp.contains("m=audio"))
                    assertFalse(sdp.contains("track2"))
                    viewer.setup(1, "RTP/AVP/TCP;unicast;interleaved=0-1")
                    viewer.play()
                    glasses.emit(0, FIRST_FRAME)
                    assertFrame(viewer, 0, FIRST_FRAME)
                    val setups = glasses.requests.filter { it.firstLine.startsWith("SETUP ") }
                    assertEquals(1, setups.size)
                    assertTrue(setups.single().firstLine.contains("track1"))
                }
            } finally { relay.stop() }
        }
    }

    @Test(timeout = 10_000)
    fun udpUpstreamIsRelayedToInterleavedViewers() {
        FakeGlasses().use { glasses ->
            val logs = CopyOnWriteArrayList<String>()
            val relay = GlassesRtspRelay("127.0.0.1", glasses.port, listenPort = 0, videoOnly = true,
                preferUdp = true, log = { logs.add(it) })
            val port = relay.start()
            try {
                TestViewer(port).use { viewer ->
                    viewer.command("DESCRIBE")
                    viewer.setup(1, "RTP/AVP/TCP;unicast;interleaved=0-1")
                    viewer.play()
                    val setup = glasses.requests.single { it.firstLine.startsWith("SETUP ") }
                    val transport = setup.header("Transport").orEmpty()
                    assertTrue(transport, transport.startsWith("RTP/AVP;unicast;client_port="))
                    val rtpPort = Regex("client_port=(\\d+)-(\\d+)").find(transport)!!.groupValues[1].toInt()
                    DatagramSocket().use { glassesUdp ->
                        glassesUdp.send(DatagramPacket(FIRST_FRAME, FIRST_FRAME.size, InetAddress.getByName("127.0.0.1"), rtpPort))
                    }
                    assertFrame(viewer, 0, FIRST_FRAME)
                    assertTrue(logs.any { it.startsWith("glasses video over UDP") })
                }
            } finally { relay.stop() }
        }
    }

    /** One viewer on a video-only relay whose glasses can close and reopen their stream. */
    private fun quietVideo(glasses: FakeGlasses, test: (GlassesRtspRelay, TestViewer) -> Unit) {
        val relay = GlassesRtspRelay("127.0.0.1", glasses.port, streamPath = "/ch0", upstreamPlayRange = null, listenPort = 0, videoOnly = true)
        val port = relay.start()
        try {
            TestViewer(port).use { viewer ->
                viewer.command("DESCRIBE", headers = listOf("Accept: application/sdp"))
                viewer.setup(1, "RTP/AVP/TCP;unicast;interleaved=0-1")
                viewer.play()
                glasses.emit(0, rtp(100, 9_000, 1, 0x65))
                assertArrayEquals(rtp(100, 9_000, 1, 0x65), viewer.packet().second)
                test(relay, viewer)
            }
        } finally { relay.stop() }
    }

    private fun rtp(sequence: Int, timestamp: Int, source: Int, nal: Int): ByteArray =
        ByteBuffer.allocate(16).put(0x80.toByte()).put(96).putShort(sequence.toShort()).putInt(timestamp).putInt(source)
            .put(nal.toByte()).put(byteArrayOf(1, 2, 3)).array()

    private fun methods(glasses: FakeGlasses) = glasses.requests.map { it.firstLine.substringBefore(' ') }

    @Test(timeout = 15_000)
    fun quietVideoReopensOnTheSameConnectionAsOneContinuousStream() = FakeGlasses(heycyan = true).use { glasses ->
        quietVideo(glasses) { relay, viewer ->
            assertTrue(relay.closeVideo())
            assertTrue(relay.videoClosed)
            assertFalse("already closed", relay.closeVideo())
            val filler = viewer.packet().second
            assertEquals(101, ByteBuffer.wrap(filler).getShort(2).toInt())
            assertEquals("an access unit delimiter", 9, filler[12].toInt() and 0x1F)

            glasses.onPlay = {
                glasses.emit(1, RTCP_SR) // the new session's own clock: not for the viewers
                glasses.emit(0, rtp(7, 5, 2, 0x41)) // needs a picture the viewers never got
                glasses.emit(0, rtp(8, 50, 2, 0x67))
                glasses.emit(0, rtp(9, 140, 2, 0x41))
            }
            relay.reopenVideo()
            assertFalse(relay.videoClosed)
            var previous = ByteBuffer.wrap(filler)
            var next = ByteBuffer.wrap(viewer.packet().second)
            while (next.get(12).toInt() and 0x1F == 9) { previous = next; next = ByteBuffer.wrap(viewer.packet().second) }
            assertEquals("the parameter sets come first", 0x67, next.get(12).toInt())
            assertEquals(previous.getShort(2) + 1, next.getShort(2).toInt())
            assertTrue("time went on", next.getInt(4) - previous.getInt(4) in 0..90_000)
            assertEquals("same source", 1, next.getInt(8))
            val after = ByteBuffer.wrap(viewer.packet().second)
            assertEquals(next.getShort(2) + 1, after.getShort(2).toInt())
            assertEquals(90, after.getInt(4) - next.getInt(4))

            assertEquals(1, glasses.connections.get())
            assertEquals(listOf("OPTIONS", "DESCRIBE", "SETUP", "PLAY", "TEARDOWN", "DESCRIBE", "SETUP", "PLAY"), methods(glasses))
            assertTrue("and again", relay.closeVideo())
            relay.reopenVideo()
        }
    }

    @Test(timeout = 15_000)
    fun quietVideoUsesANewConnectionWhenTheGlassesCloseTheirs() = FakeGlasses(heycyan = true).use { glasses ->
        quietVideo(glasses) { relay, viewer ->
            glasses.disconnectOnTeardown = true
            assertTrue(relay.closeVideo())
            assertEquals(9, viewer.packet().second[12].toInt() and 0x1F)
            glasses.onPlay = { glasses.emit(0, rtp(1, 1, 2, 0x65)) }
            relay.reopenVideo()
            assertEquals(2, glasses.connections.get())
            var packet = viewer.packet().second
            while (packet[12].toInt() and 0x1F == 9) packet = viewer.packet().second
            assertEquals(0x65, packet[12].toInt())
        }
    }

    /** Servers that keep the connection open after TEARDOWN but serve nothing more on it. */
    @Test(timeout = 15_000)
    fun quietVideoUsesANewConnectionWhenTheOldOneIsNoUse() {
        for (behaviour in listOf("reject", "silent")) FakeGlasses(heycyan = true).use { glasses ->
            glasses.afterTeardown = behaviour
            quietVideo(glasses) { relay, _ ->
                assertTrue(relay.closeVideo())
                glasses.onPlay = { glasses.emit(0, rtp(1, 1, 2, 0x65)) }
                relay.reopenVideo()
                assertEquals(behaviour, 2, glasses.connections.get())
            }
        }
    }

    /** EyeVue sends RTCP and the first picture before its PLAY reply, also when the video reopens. */
    @Test(timeout = 15_000)
    fun quietVideoKeepsAPictureSentBeforeThePlayReply() = FakeGlasses().use { glasses ->
        quietVideo(glasses) { relay, viewer ->
            assertTrue(relay.closeVideo())
            glasses.mediaBeforePlayReply = true
            relay.reopenVideo()
            var packet = viewer.packet()
            while (packet.second[12].toInt() and 0x1F == 9) packet = viewer.packet()
            assertEquals("no RTCP of the new session", 0, packet.first)
            assertEquals(0x65, packet.second[12].toInt())
        }
    }

    @Test(timeout = 15_000)
    fun quietVideoSurvivesFailuresAndGivesUpAfterThreeInARow() {
        FakeGlasses(heycyan = true).use { glasses ->
            val log = CopyOnWriteArrayList<String>()
            val quiet = QuietVideo("tunebuds", clockMs = { System.nanoTime() / 1_000_000 }, log = { log += it })
            suspend fun until(condition: () -> Boolean) { while (!condition()) kotlinx.coroutines.delay(10) }
            quietVideo(glasses) { relay, viewer ->
                runBlocking {
                    val following = async(Dispatchers.Default) { runCatching { quiet.follow(relay) } }
                    glasses.onPlay = { glasses.emit(0, rtp(1, 1, 2, 0x65)) }
                    assertTrue(quiet.onPicture())
                    quiet.set(true)
                    assertFalse("the player still shows older pictures", quiet.onPicture())
                    until { log.size == 1 }
                    assertTrue(log[0], Regex("quiet video: closed in \\d+ ms \\(tunebuds\\)").matches(log[0]))
                    quiet.set(false)
                    until { log.size == 2 }
                    assertFalse("the player held one back", quiet.onPicture())
                    assertTrue(quiet.onPicture())
                    assertTrue(quiet.onPicture())
                    assertTrue(log[2], Regex("quiet video: first picture after \\d+ ms \\(tunebuds\\)").matches(log[2]))

                    var current = following
                    for (failure in 1..QuietVideo.MAX_FAILURES) {
                        quiet.set(true)
                        until { relay.videoClosed && glasses.requests.last().firstLine.startsWith("TEARDOWN") }
                        glasses.refuse = "PLAY"
                        quiet.set(false)
                        assertTrue(current.await().exceptionOrNull() is IOException)
                        assertTrue(quiet.isBroken)
                        assertEquals("failure $failure", failure == QuietVideo.MAX_FAILURES, quiet.gaveUp)
                        assertFalse(relay.videoClosed)

                        // The family's restart: a new player on the same relay opens the stream itself.
                        glasses.refuse = ""
                        val next = TestViewer(viewer.socket.port)
                        next.command("DESCRIBE")
                        next.setup(1, "RTP/AVP/TCP;unicast;interleaved=0-1")
                        next.play()
                        assertArrayEquals(rtp(1, 1, 2, 0x65), next.packet().second)
                        assertTrue(quiet.onPicture())
                        assertFalse(quiet.isBroken)
                        if (!quiet.gaveUp) current = async(Dispatchers.Default) { runCatching { quiet.follow(relay) } }
                    }
                    quiet.set(true)
                    assertFalse("the video stays open from now on", quiet.isQuiet)
                }
            }
        }
    }

    /** A slow link: data at once, the first whole picture later than the limit. */
    @Test(timeout = 15_000)
    fun quietVideoWaitsForALatePictureWhileDataFlows() = FakeGlasses(heycyan = true).use { glasses ->
        val log = CopyOnWriteArrayList<String>()
        val quiet = QuietVideo("heycyan", clockMs = { System.nanoTime() / 1_000_000 }, log = { log += it })
        quietVideo(glasses) { relay, viewer ->
            runBlocking {
                val following = async(Dispatchers.Default) { quiet.follow(relay) }
                quiet.set(true)
                while (log.size < 1) kotlinx.coroutines.delay(10)
                glasses.onPlay = { glasses.emit(0, rtp(1, 1, 2, 0x41)) }
                quiet.set(false)
                while (log.size < 2) kotlinx.coroutines.delay(10)
                assertTrue(log[1], log[1].startsWith("quiet video: glasses stream again"))
                for (sequence in 2..8) {
                    kotlinx.coroutines.delay(500)
                    glasses.emit(0, rtp(sequence, sequence, 2, 0x41))
                    assertFalse("only older pictures so far", quiet.onPicture())
                }
                glasses.emit(0, rtp(9, 9, 2, 0x65))
                var packet = viewer.packet().second
                while (packet[12].toInt() and 0x1F == 9) packet = viewer.packet().second
                assertEquals(0x65, packet[12].toInt())
                assertFalse("the player held one back", quiet.onPicture())
                assertTrue(quiet.onPicture())
                assertFalse(quiet.isPaused || quiet.isBroken || quiet.gaveUp)
                quiet.set(true)
                while (!relay.videoClosed) kotlinx.coroutines.delay(10)
                following.cancel()
            }
        }
    }

    @Test
    fun quietVideoDebugSwitchTakesFamilies() {
        for (all in listOf("", "1\n", "on")) assertTrue(QuietVideo.enabledFor("eyevue", all))
        for (none in listOf("0", "off\n", "heycyan,tunebuds")) assertFalse(QuietVideo.enabledFor("eyevue", none))
        assertTrue(QuietVideo.enabledFor("eyevue", "heycyan, EyeVue\n"))
    }

    @Test(timeout = 20_000)
    fun quietVideoReportsGlassesThatDoNotStreamAgain() {
        FakeGlasses(heycyan = true).use { glasses ->
            quietVideo(glasses) { relay, viewer ->
                assertTrue(relay.closeVideo())
                glasses.refuse = "DESCRIBE"
                assertThrows(IOException::class.java) { relay.reopenVideo() }
                assertEquals("tried a new connection too", 2, glasses.connections.get())
                assertEquals("the viewer was held, not cut off", 9, viewer.packet().second[12].toInt() and 0x1F)
            }
        }
        FakeGlasses(heycyan = true).use { glasses ->
            quietVideo(glasses) { relay, _ ->
                assertTrue(relay.closeVideo())
                val started = System.nanoTime()
                assertThrows("PLAY accepted, no picture", IOException::class.java) { relay.reopenVideo() }
                assertTrue("in about 3 s", (System.nanoTime() - started) / 1_000_000 in 2_900..4_000)
            }
        }
    }

    @Test(timeout = 15_000)
    fun quietVideoIsOnlyForVideoOnlyRelays() = FakeGlasses().use { glasses ->
        val relay = GlassesRtspRelay("127.0.0.1", glasses.port, listenPort = 0)
        val port = relay.start()
        try {
            TestViewer(port).use { viewer ->
                assertFalse("nothing open", relay.closeVideo())
                viewer.describe()
                viewer.setup(1, "RTP/AVP/TCP;unicast;interleaved=0-1")
                viewer.play()
                assertFalse(relay.closeVideo())
            }
        } finally { relay.stop() }
    }

    private class TestViewer(port: Int) : AutoCloseable {
        val socket = Socket("127.0.0.1", port).apply { soTimeout = 3_000 }
        private val url = "rtsp://127.0.0.1:$port/live/"
        var session: String? = null
        private var seq = 1
        fun command(method: String, target: String = url, headers: List<String> = emptyList()): RtspMessage {
            val request = RtspMessage(listOf("$method $target RTSP/1.0", "CSeq: ${seq++}") + headers)
            socket.getOutputStream().apply { write(request.bytes()); flush() }
            return readRtspMessage(socket.getInputStream())!!.requireOk()
        }
        fun describe() {
            val response = command("DESCRIBE")
            assertEquals(url, response.header("Content-Base"))
            assertTrue(String(response.body).contains("m=audio"))
        }
        fun setup(track: Int, transport: String): RtspMessage {
            val response = command("SETUP", "${url}track$track", listOf("Transport: $transport"))
            session = response.header("Session")!!.substringBefore(';')
            return response
        }
        fun play() { command("PLAY", headers = listOf("Session: $session")) }
        /** The next interleaved packet: its channel and content. */
        fun packet(): Pair<Int, ByteArray> {
            val input = socket.getInputStream()
            assertEquals('$'.code, input.read())
            val header = readRtspBytes(input, 3)
            return header[0].toInt() to readRtspBytes(input, ((header[1].toInt() and 255) shl 8) or (header[2].toInt() and 255))
        }
        override fun close() { socket.close() }
    }

    private class RecordingControl(var selected: LiveVideoProfile?) : GlassesVideoControl {
        val events = CopyOnWriteArrayList<String>()
        override fun wanted(current: LiveVideoProfile) = selected.takeUnless { current.sameStreamAs(it) }
        override fun onUnsupported() { events += "unsupported" }
        override fun onNoAnswer() { events += "no answer" }
        override fun onStreaming(profile: LiveVideoProfile, refused: Boolean) { events += "${profile.encode()} refused=$refused" }
        override fun onMeasured(kbps: Int) = Unit
    }

    /** Patched glasses get the chosen quality before DESCRIBE, waiting for the encoder; stock glasses still stream. */
    @Test(timeout = 15_000)
    fun asksForTheVideoQualityBeforeOpeningTheStream() {
        val stock = LiveVideoProfile(1600, 1200, 30, 1_500_000)
        listOf(
            Triple(stock, LiveVideoProfile.STEADY, "640x480@5/300000 refused=false"),
            Triple(stock, null, "1600x1200@30/1500000 refused=false"),
            Triple(null, LiveVideoProfile.STEADY, "unsupported"),
        ).forEach { (glassesProfile, selected, expected) ->
            FakeGlasses(heycyan = true, videoProfile = glassesProfile).use { glasses ->
                glasses.encoderStarting = 2
                val control = RecordingControl(selected)
                val relay = GlassesRtspRelay("127.0.0.1", glasses.port, streamPath = "/ch0", upstreamPlayRange = null,
                    listenPort = 0, videoControl = control)
                try {
                    TestViewer(relay.start()).use { it.describe() }
                    assertEquals(listOf(expected), control.events.toList())
                    val methods = glasses.requests.map { it.firstLine.substringBefore(' ') }
                    assertEquals("DESCRIBE", methods.last { it != "SETUP" })
                    val sets = glasses.requests.filter { it.firstLine.startsWith("SET_PARAMETER * ") }
                    assertEquals(if (glassesProfile != null && selected != null) 3 else 0, sets.size)
                    sets.forEach { assertEquals("fps: 5\r\nbitrate: 300000\r\ngop: 5\r\nresolution: 640x480\r\n", String(it.body)) }
                } finally { relay.stop() }
            }
        }
    }

    /** Any camera firmware that is not ours: one viewer request, one stream, whatever happens to the question. */
    @Test(timeout = 20_000)
    fun aQuestionTheGlassesDoNotKnowNeverCostsTheStream() {
        for (behaviour in listOf("silent", "hangup", "garbage", "refused")) {
            FakeGlasses(heycyan = true, videoProfile = LiveVideoProfile(1600, 1200, 30, 1_500_000).takeIf { behaviour == "refused" }).use { glasses ->
                glasses.control = behaviour
                val control = RecordingControl(LiveVideoProfile.GEMINI_LIVE)
                val relay = GlassesRtspRelay("127.0.0.1", glasses.port, streamPath = "/ch0", upstreamPlayRange = null,
                    listenPort = 0, videoOnly = true, videoControl = control)
                val port = relay.start()
                try {
                    TestViewer(port).use { viewer ->
                        val started = System.nanoTime()
                        viewer.command("DESCRIBE")
                        val ms = (System.nanoTime() - started) / 1_000_000
                        assertTrue("$behaviour took $ms ms", ms < if (behaviour == "silent") 2_500 else 1_000)
                        viewer.setup(1, "RTP/AVP/TCP;unicast;interleaved=0-1")
                        glasses.onPlay = { glasses.emit(0, FIRST_FRAME) }
                        viewer.play()
                        assertArrayEquals(FIRST_FRAME, viewer.packet().second)
                    }
                    val expected = if (behaviour == "refused") "1600x1200@30/1500000 refused=true" else "no answer"
                    assertEquals(behaviour, listOf(expected), control.events.toList())
                } finally { relay.stop() }
            }
        }
    }

    /** Live mode as the relay's owner uses it; every command and every video change in one list. */
    private class LiveRig(glasses: FakeGlasses, val events: MutableList<String> = CopyOnWriteArrayList()) {
        val mode: HeyCyanLiveMode = HeyCyanLiveMode(
            clockMs = { System.nanoTime() / 1_000_000 }, isConnected = { true },
            sendStart = { reply(0x14) }, sendStop = { events += "live stop"; reply(0x15) },
        )
        private fun reply(workType: Int): Unit = mode.onReply(HeyCyanControlReply.WORK_MODE, workType)
        init {
            glasses.onRequest = { events += it }
            glasses.onSetReply = { events += "set answered" }
        }
        suspend fun end(relay: GlassesRtspRelay) = HeyCyanLive.end(relay, mode) { events += "wifi off" }
    }

    /** The glasses' camera stays on when a stop reaches them while they change their video. */
    @Test(timeout = 20_000)
    fun aStopWaitsForTheReplyToAVideoChange() = runBlocking {
        for (moment in listOf("during", "after")) FakeGlasses(heycyan = true, videoProfile = LiveVideoProfile(1600, 1200, 30, 1_500_000)).use { glasses ->
            val rig = LiveRig(glasses)
            rig.mode.start()
            val setArrived = CountDownLatch(1)
            val answer = CountDownLatch(1)
            glasses.beforeSetReply = { setArrived.countDown(); answer.await() }
            val relay = GlassesRtspRelay("127.0.0.1", glasses.port, streamPath = "/ch0", upstreamPlayRange = null,
                listenPort = 0, videoOnly = true, videoControl = RecordingControl(LiveVideoProfile.GEMINI_LIVE))
            val viewer = Socket("127.0.0.1", relay.start())
            viewer.getOutputStream().write("DESCRIBE rtsp://127.0.0.1/live/ RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
            setArrived.await()
            if (moment == "after") {
                answer.countDown()
                while ("set answered" !in rig.events) Thread.sleep(1)
            }
            val started = System.nanoTime()
            relay.stop()
            assertTrue("the caller is not held up", System.nanoTime() - started < 500_000_000)
            val end = launch(Dispatchers.IO) { rig.end(relay) }
            if (moment == "during") {
                Thread.sleep(300)
                assertFalse(rig.events.toString(), "live stop" in rig.events)
                answer.countDown()
            }
            end.join()
            viewer.close()
            Thread.sleep(100)
            val events = rig.events.toList()
            assertEquals(moment, 1, events.count { it == "SET_PARAMETER" })
            assertTrue(events.toString(), events.indexOf("set answered") < events.indexOf("live stop"))
            assertEquals(listOf("live stop", "wifi off"), events.takeLast(2))
        }
    }

    /** Glasses that never answer the change hold the stop for three seconds. */
    @Test(timeout = 20_000)
    fun aStopDoesNotWaitForeverForAVideoChange() = runBlocking {
        FakeGlasses(heycyan = true, videoProfile = LiveVideoProfile(1600, 1200, 30, 1_500_000)).use { glasses ->
            val rig = LiveRig(glasses)
            rig.mode.start()
            val setArrived = CountDownLatch(1)
            val never = CountDownLatch(1)
            glasses.beforeSetReply = { setArrived.countDown(); never.await() }
            val relay = GlassesRtspRelay("127.0.0.1", glasses.port, streamPath = "/ch0", upstreamPlayRange = null,
                listenPort = 0, videoOnly = true, videoControl = RecordingControl(LiveVideoProfile.GEMINI_LIVE))
            Socket("127.0.0.1", relay.start()).use { viewer ->
                viewer.getOutputStream().write("DESCRIBE rtsp://127.0.0.1/live/ RTSP/1.0\r\nCSeq: 1\r\n\r\n".toByteArray())
                setArrived.await()
                relay.stop()
                val started = System.nanoTime()
                rig.end(relay)
                val ms = (System.nanoTime() - started) / 1_000_000
                assertTrue("$ms ms", ms in 2_000..4_000)
            }
            never.countDown()
        }
    }

    /** A stop while quiet video has the stream closed, while it reopens, and while it plays. */
    @Test(timeout = 20_000)
    fun aStopEndsTheRtspSessionBeforeLiveMode() = runBlocking {
        for (moment in listOf("playing", "closed", "reopening")) FakeGlasses(heycyan = true).use { glasses ->
            val rig = LiveRig(glasses)
            rig.mode.start()
            quietVideo(glasses) { relay, _ ->
                if (moment != "playing") assertTrue(relay.closeVideo())
                val reopening = if (moment != "reopening") null else {
                    // No picture comes, so it is still busy when the stop arrives.
                    glasses.onPlay = { }
                    Thread { runCatching { relay.reopenVideo(timeoutMs = 2_000) } }.apply { start() }
                        .also { while (rig.events.count { event -> event == "PLAY" } < 2) Thread.sleep(5) }
                }
                relay.stop()
                runBlocking { rig.end(relay) }
                reopening?.join()
                Thread.sleep(100)
            }
            val events = rig.events.toList()
            assertEquals("$moment: $events", if (moment == "reopening") 2 else 1, events.count { it == "TEARDOWN" })
            assertEquals("$moment: $events", listOf("live stop", "wifi off"), events.takeLast(2))
        }
    }

    private class FakeGlasses(
        private val blockDescribe: Boolean = false,
        private val emitOnPlay: Boolean = false,
        private val heycyan: Boolean = false,
        @Volatile var mediaBeforePlayReply: Boolean = false,
        /** Patched HeyCyan camera firmware: the profile it streams now. Null = stock firmware. */
        @Volatile var videoProfile: LiveVideoProfile? = null,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        @Volatile var encoderStarting = 0
        /** Sent right after the PLAY reply. */
        @Volatile var onPlay: () -> Unit = {}
        @Volatile var disconnectOnTeardown = false
        /** After TEARDOWN the connection only gets errors ("reject") or no answers at all ("silent"). */
        @Volatile var afterTeardown = ""
        /** How the video control question goes: "" as [videoProfile] says, else "silent", "hangup", "garbage" or "refused". */
        @Volatile var control = ""
        /** The method answered with an error. */
        @Volatile var refuse = ""
        @Volatile var onRequest: (String) -> Unit = {}
        /** Runs between a SET_PARAMETER and its answer, as the glasses set up their encoder. */
        @Volatile var beforeSetReply: () -> Unit = {}
        @Volatile var onSetReply: () -> Unit = {}
        val port = server.localPort
        val connections = AtomicInteger()
        val requests = CopyOnWriteArrayList<RtspMessage>()
        val describeReceived = CountDownLatch(1)
        @Volatile private var peer: Socket? = null
        private val outputLock = Any()
        private val thread = Thread {
            try {
                while (true) serve(server.accept())
            } catch (_: Exception) { }
        }.apply { isDaemon = true; start() }

        private fun serve(socket: Socket) {
            try {
                peer = socket
                connections.incrementAndGet()
                var tornDown = false
                while (!socket.isClosed) {
                    val request = readRtspMessage(socket.getInputStream()) ?: break
                    requests.add(request)
                    val method = request.firstLine.substringBefore(' ')
                    onRequest(method)
                    if (method == "SET_PARAMETER") beforeSetReply()
                    var headers = listOf("CSeq: ${request.header("CSeq")}")
                    var body = byteArrayOf()
                    var status = "200 OK"
                    when (method) {
                        "OPTIONS" -> headers += "Public: OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER"
                        "DESCRIBE" -> {
                            describeReceived.countDown()
                            if (blockDescribe) continue
                            headers += listOf("Content-Base: rtsp://127.0.0.1:$port/${if (heycyan) "ch0" else "00000005"}/", "Content-Type: application/sdp")
                            body = (if (heycyan) SDP.replace("MPEG4-GENERIC/16000", "MPEG4-GENERIC/8000") else SDP).toByteArray()
                        }
                        "SETUP" -> headers += listOf("Session: glasses;timeout=60", "Transport: ${request.header("Transport")}")
                        "PLAY" -> headers += "Session: glasses"
                        "GET_PARAMETER", "SET_PARAMETER" -> {
                            if (request.header("Session") != null) headers += "Session: glasses"
                            if (method == "SET_PARAMETER") {
                                val asked = String(request.body)
                                if (encoderStarting > 0) { encoderStarting--; status = "503 Service Unavailable" }
                                else if (control != "refused") videoProfile = LiveVideoControl.parseProfile("cb-livectl: 1\r\n$asked".toByteArray())
                            }
                            body = (videoProfile?.let { "cb-livectl: 1\r\n" + String(LiveVideoControl.requestBody(it)) + "state: 2\r\n" }
                                ?: "20170726").toByteArray()
                        }
                    }
                    if (method == refuse || tornDown && afterTeardown == "reject") status = "454 Session Not Found"
                    if (tornDown && afterTeardown == "silent") continue
                    if (method == "TEARDOWN") tornDown = true
                    if (request.header("Session") == null && method == "GET_PARAMETER") when (control) {
                        "silent" -> continue
                        "hangup" -> { socket.close(); break }
                        "garbage" -> { socket.getOutputStream().apply { write("\r\n\r\n".toByteArray()); flush() }; continue }
                    }
                    if (method == "SET_PARAMETER" && control == "refused") {
                        socket.getOutputStream().apply { write("RTSP/1.0 451 Invalid Parameter\r\nCSeq: ${request.header("CSeq")}\r\n\r\n".toByteArray()); flush() }
                        continue
                    }
                    if (method == "TEARDOWN" && disconnectOnTeardown) { socket.close(); break }
                    if (method == "PLAY" && mediaBeforePlayReply) { emit(1, RTCP_SR); emit(0, FIRST_FRAME) }
                    val response = RtspMessage(listOf("RTSP/1.0 $status") + headers + "Content-Length: ${body.size}", body)
                    if (method == "SET_PARAMETER") onSetReply()
                    synchronized(outputLock) { socket.getOutputStream().apply { write(response.bytes()); flush() } }
                    if (method == "PLAY" && emitOnPlay) emit(0, FIRST_FRAME)
                    if (method == "PLAY") onPlay()
                }
            } catch (_: Exception) { }
        }

        fun emit(channel: Int, payload: ByteArray) = synchronized(outputLock) {
            peer!!.getOutputStream().apply {
                write(byteArrayOf('$'.code.toByte(), channel.toByte(), (payload.size shr 8).toByte(), payload.size.toByte()) + payload)
                flush()
            }
        }
        /** Announces the whole packet but sends only its first [sent] bytes. */
        fun emitCutOff(channel: Int, payload: ByteArray, sent: Int) = synchronized(outputLock) {
            peer!!.getOutputStream().apply {
                write(byteArrayOf('$'.code.toByte(), channel.toByte(), (payload.size shr 8).toByte(), payload.size.toByte()) + payload.copyOf(sent))
                flush()
            }
        }
        override fun close() { server.close(); peer?.close(); thread.join(1_000) }
    }

    companion object {
        // RTCP sender report + SDES CNAME "unknown host", as seen from real EyeVue glasses.
        private val RTCP_SR = byteArrayOf(0x80.toByte(), 200.toByte(), 0, 6, 0, 0, 0x26, 0xFE.toByte()) +
            ByteArray(20) + "unknown host".toByteArray()
        private val FIRST_FRAME = byteArrayOf(0x80.toByte(), 96, 0, 1, 0, 0, 0, 20, 0, 0, 0, 1, 0x65)
        private val SDP = listOf(
            "v=0", "o=- 1 1 IN IP4 0.0.0.0", "s=Nvt RTSP", "t=0 0", "a=control:*",
            "m=video 0 RTP/AVP 96", "a=rtpmap:96 H264/90000", "a=control:track1",
            "m=audio 0 RTP/AVP 97", "a=rtpmap:97 MPEG4-GENERIC/16000",
            "a=fmtp:97 streamtype=5;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=1408", "a=control:track2",
        ).joinToString("\r\n", postfix = "\r\n")
    }
}
