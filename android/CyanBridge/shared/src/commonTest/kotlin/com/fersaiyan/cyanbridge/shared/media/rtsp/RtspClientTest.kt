package com.fersaiyan.cyanbridge.shared.media.rtsp

import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples.PPS
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples.SPS_1600x1200_BASELINE
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples.SPS_640x360
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples.fuA
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples.slice
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalEncodingApi::class)
class RtspClientTest {
    private fun sdp(control: String?, vararg extra: String, videoFirst: Boolean = true): String {
        val video = listOfNotNull("m=video 0 RTP/AVP 96", "a=rtpmap:96 H264/90000", *extra, control?.let { "a=control:$it" })
        val audio = listOf("m=audio 0 RTP/AVP 97", "a=rtpmap:97 MPEG4-GENERIC/16000", "a=control:audioTrack")
        val media = if (videoFirst) video + audio else audio + video
        return (listOf("v=0", "o=- 1 1 IN IP4 0.0.0.0", "s=live", "t=0 0", "a=control:*") + media).joinToString("\r\n", postfix = "\r\n")
    }

    private fun TestScope.client(glasses: FakeRtspGlasses, url: String, options: RtspClientOptions = RtspClientOptions()) =
        RtspClient(glasses, url, options, clock = { currentTime })

    /** Plays until the fake glasses hang up. */
    private suspend fun RtspClient.pictures(): List<H264AccessUnit> = buildList { play { add(it) } }

    /** EyeVue: zero-based range, RTCP and the first keyframe before the PLAY reply, sprop in the SDP, audio track. */
    @Test
    fun eyevuePlaysWithMediaBeforeThePlayReply() = runTest {
        val sprop = "a=fmtp:96 packetization-mode=1;profile-level-id=64001E;sprop-parameter-sets=" +
            "${Base64.encode(SPS_640x360)},${Base64.encode(PPS)}"
        for (chunk in listOf(1, 7, Int.MAX_VALUE)) {
            val key = slice(keyframe = true, size = 3_000)
            val glasses = FakeRtspGlasses(
                sdp = sdp("track1", sprop),
                contentBase = "rtsp://192.168.1.254/xxx.mov/",
                trackUrl = "rtsp://192.168.1.254/xxx.mov/track1",
                requiredRange = "npt=0.000-",
                mediaBeforePlayReply = listOf(interleaved(1, ByteArray(28))) +
                    fuA(key, 3).mapIndexed { i, part -> interleaved(0, rtp(i, 100, part, marker = i == 2)) },
                onPlay = listOf(interleaved(0, rtp(3, 3_100, slice(keyframe = false), marker = true))),
                chunk = chunk,
            )
            val client = client(glasses, "rtsp://192.168.1.254/xxx.mov", RtspClientOptions(playRange = "npt=0.000-"))
            client.open()
            glasses.hangUp()
            val pictures = client.pictures()

            assertEquals("192.168.1.254" to 554, glasses.connectedTo)
            assertEquals(listOf(true, false), pictures.map { it.keyframe })
            assertContentEquals(key, pictures[0].nalUnits.single())
            assertEquals(H264Size(640, 360), pictures[0].parameterSets.size)
            // The sound track is never asked for.
            assertEquals(listOf("OPTIONS", "DESCRIBE", "SETUP", "PLAY"), glasses.methods)
        }
    }

    /** HeyCyan: port 8554, no fmtp line, parameter sets in the stream, packets of 8 KB, no Range. */
    @Test
    fun heycyanPlaysWithLargePacketsAndInBandParameterSets() = runTest {
        val key = slice(keyframe = true, size = 60_000)
        val parts = fuA(key, 8)
        val glasses = FakeRtspGlasses(
            sdp = sdp("track1"),
            public = "OPTIONS, DESCRIBE, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER",
            contentBase = "rtsp://192.168.31.1:8554/ch0/",
            trackUrl = "rtsp://192.168.31.1:8554/ch0/track1",
            onPlay = listOf(interleaved(0, rtp(0, 0, SPS_1600x1200_BASELINE)), interleaved(0, rtp(1, 0, PPS))) +
                parts.mapIndexed { i, part -> interleaved(0, rtp(2 + i, 0, part, marker = i == parts.lastIndex)) },
            chunk = 1_400,
        )
        val client = client(glasses, "rtsp://192.168.31.1:8554/ch0")
        client.open()
        glasses.hangUp()
        assertEquals("192.168.31.1" to 8554, glasses.connectedTo)
        assertContentEquals(key, client.pictures().single().nalUnits.single())
        assertEquals(null, glasses.requests.last().header("Range"))
    }

    /** TuneBuds: no Content-Base, tracks under the stream path, and 501 to the keep-alive it advertises. */
    @Test
    fun tunebudsTracksAreUnderTheStreamPathAndKeepAliveFallsBackToOptions() = runTest {
        val glasses = FakeRtspGlasses(
            sdp = sdp("track0", videoFirst = false),
            public = "OPTIONS, DESCRIBE, SETUP, PLAY, GET_PARAMETER",
            trackUrl = "rtsp://192.168.10.1:554/h264/track0",
            knowsGetParameter = false,
        )
        val client = client(glasses, "rtsp://192.168.10.1:554/h264", RtspClientOptions(appendTrackControl = true, stallTimeoutMs = 60_000))
        client.open()
        val playing = launch { client.play { } }
        advanceTimeBy(16_000)
        assertEquals(listOf("GET_PARAMETER", "OPTIONS", "OPTIONS"), glasses.methods.drop(4))
        assertEquals("7A", glasses.requests.last().header("Session"))
        playing.cancel()
        client.teardown()
        assertEquals("TEARDOWN", glasses.methods.last())
    }

    @Test
    fun theEndWaitsForTheGlassesAnswerButNotForLong() = runTest {
        for ((answers, waitedMs) in listOf(true to 0L, false to 250L)) {
            val glasses = FakeRtspGlasses(sdp = sdp("track0"), trackUrl = "rtsp://h/live/track0", answersTeardown = answers)
            val client = client(glasses, "rtsp://h/live")
            client.open()
            // Video still on its way is read past.
            repeat(3) { glasses.sendRtp(rtp(it, 0, H264Samples.slice(keyframe = false))) }
            val before = testScheduler.currentTime
            client.teardown()
            assertEquals("TEARDOWN", glasses.methods.last())
            assertEquals(waitedMs, testScheduler.currentTime - before, "answers=$answers")
        }
    }

    @Test
    fun aTrackThatIsNotWhereItShouldBeIsTriedAtItsOtherAddress() = runTest {
        for ((track, append) in listOf("rtsp://h/live/t1" to false, "rtsp://h/t1" to true)) {
            val glasses = FakeRtspGlasses(sdp = sdp("t1"), trackUrl = track)
            client(glasses, "rtsp://h/live", RtspClientOptions(appendTrackControl = append)).open()
            assertEquals(2, glasses.methods.count { it == "SETUP" })
        }
        // No control line at all: the stream's own address.
        client(FakeRtspGlasses(sdp = sdp(null), trackUrl = "rtsp://h/live"), "rtsp://h/live").open()
        // An absolute one is used as it is.
        client(FakeRtspGlasses(sdp = sdp("rtsp://h/other/t"), trackUrl = "rtsp://h/other/t"), "rtsp://h/live").open()
    }

    @Test
    fun refusalsAndUnusableStreamsFailWithTheReason() = runTest {
        val wrongRange = FakeRtspGlasses(sdp = sdp("t1"), trackUrl = "rtsp://h/live/t1", requiredRange = "npt=0.000-")
        assertEquals(457, assertFailsWith<RtspException> { client(wrongRange, "rtsp://h/live").open() }.status)
        val audioOnly = FakeRtspGlasses(sdp = "v=0\r\nm=audio 0 RTP/AVP 97\r\na=control:a\r\n", trackUrl = "")
        assertFailsWith<RtspFormatException> { client(audioOnly, "rtsp://h/live").open() }
        val hevc = FakeRtspGlasses(sdp = sdp("t1").replace("H264", "H265"), trackUrl = "")
        assertFailsWith<RtspFormatException> { client(hevc, "rtsp://h/live").open() }
        assertFailsWith<RtspFormatException> { client(hevc, "http://h/live") }
    }

    @Test
    fun silenceEndsWithATimeLimit() = runTest {
        val mute = object : RtspSocket {
            override suspend fun connect(host: String, port: Int) = Unit
            override suspend fun read(): ByteArray? = kotlinx.coroutines.awaitCancellation()
            override suspend fun write(bytes: ByteArray) = Unit
            override fun close() = Unit
        }
        assertFailsWith<RtspException> { RtspClient(mute, "rtsp://h/live", clock = { currentTime }).open() }
        assertEquals(10_000, currentTime)

        // Sound or RTCP alone does not count as video.
        val glasses = FakeRtspGlasses(sdp = sdp("t1"), trackUrl = "rtsp://h/live/t1")
        val client = client(glasses, "rtsp://h/live")
        client.open()
        val startedAt = currentTime
        val chatter = launch {
            while (true) {
                kotlinx.coroutines.delay(1_000)
                glasses.sendRtp(ByteArray(28), channel = 1)
            }
        }
        val failure = assertFailsWith<RtspException> { client.play { } }
        chatter.cancel()
        assertTrue(failure.message.orEmpty().startsWith("No video for 15 s"))
        assertEquals(15_000, currentTime - startedAt)
    }

    @Test
    fun requestsFromTheGlassesAreAnsweredAndNotTakenForReplies() = runTest {
        val glasses = FakeRtspGlasses(
            sdp = sdp("t1"),
            trackUrl = "rtsp://h/live/t1",
            mediaBeforePlayReply = listOf("OPTIONS rtsp://phone RTSP/1.0\r\nCSeq: 77\r\n\r\n".encodeToByteArray()),
        )
        client(glasses, "rtsp://h/live").open()
        runCurrent()
        val answer = glasses.requests.last()
        assertEquals("RTSP/1.0 200 OK", answer.firstLine)
        assertEquals("77", answer.header("CSeq"))
        assertFalse(glasses.closed)
    }

    @Test
    fun trackAddressesFollowBothConventions() {
        assertEquals("rtsp://h:8554/ch0/track1", RtspTrackUrls.resolve("rtsp://h:8554/ch0/", "track1"))
        assertEquals("rtsp://h/track1", RtspTrackUrls.resolve("rtsp://h/ch0", "track1"))
        assertEquals("rtsp://h/track1", RtspTrackUrls.resolve("rtsp://h", "track1"))
        assertEquals("rtsp://h/t", RtspTrackUrls.resolve("rtsp://h/a/b?x=/y", "/t"))
        assertEquals("rtsp://h/a/b/t", RtspTrackUrls.append("rtsp://h/a/b?x=/y", "/t"))
        assertEquals(RtspEndpoint("h", 554, "rtsp://u:p@h/x"), RtspEndpoint.parse("rtsp://u:p@h/x"))
    }
}
