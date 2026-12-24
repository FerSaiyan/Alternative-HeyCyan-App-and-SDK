package com.fersaiyan.cyanbridge.shared.media.video

import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.media.rtsp.FakeRtspGlasses
import com.fersaiyan.cyanbridge.shared.media.rtsp.FakeVideoControl
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264AccessUnit
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoNegotiator
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoProfile
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoRule
import com.fersaiyan.cyanbridge.shared.media.rtsp.interleaved
import com.fersaiyan.cyanbridge.shared.media.rtsp.rtp
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Which video HeyCyan glasses are asked for, against glasses with CyanBridge's camera firmware and others. */
@OptIn(ExperimentalCoroutinesApi::class)
class GlassesLiveVideoProfileTest {
    private val stock = LiveVideoProfile(1600, 1200, fps = 15, bitrateBps = 1_500_000)
    private val connections = mutableListOf<FakeRtspGlasses>()
    private var version: String? = null
    private val events = mutableListOf<String>()

    /** False: the glasses send no picture at the profile that was asked for. */
    private var playsAsked = true

    private val glasses = object : GlassesLiveVideoSource {
        override suspend fun open(onStep: (LiveVideoStep) -> Unit) = LiveVideoEndpoint(listOf("rtsp://h/live"), LiveVideoStreamProfile.HEYCYAN)
        override suspend fun close() {
            events += "live mode off"
        }
        override fun asksVideoFor(user: LiveVideoUser) = LiveVideoRule.asksGlasses(user, version, debugBuild = false)
    }
    private val sink = object : LiveVideoSink {
        override fun onOpened(endpoint: LiveVideoEndpoint) = Unit
        override fun onPicture(picture: H264AccessUnit) = Unit
        override fun onClosed() = Unit
    }

    @BeforeTest
    @AfterTest
    fun freeGlasses() = GlassesSessionCoordinator.clearForDisconnectedDevice()

    private fun TestScope.controller(control: FakeVideoControl?): GlassesLiveVideoController {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return GlassesLiveVideoController(
            scope = this, glassesDispatcher = dispatcher, worker = dispatcher, sink = sink, clock = { currentTime },
            openSocket = {
                FakeRtspGlasses(
                    sdp = "v=0\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=control:t\r\n",
                    trackUrl = "rtsp://h/live/t",
                    onPlay = if (!playsAsked && control?.stream != stock) emptyList() else listOf(H264Samples.SPS_640x360, H264Samples.PPS, H264Samples.slice(keyframe = true))
                        .mapIndexed { i, nal -> interleaved(0, rtp(i, 0, nal, marker = i == 2)) },
                    video = control,
                ).also { connections += it }
            },
        )
    }

    private fun count(method: String) = connections.sumOf { connection -> connection.requests.count { it.firstLine.startsWith("$method *") } }

    @Test
    fun ourFirmwareStreamsWhatEachFeatureNeeds() = runTest {
        for ((user, wanted) in listOf(LiveVideoUser.GEMINI_LIVE to LiveVideoProfile.GEMINI_LIVE, LiveVideoUser.WALKING_AID to LiveVideoProfile.WALKING_AID)) {
            for (known in listOf("WIFIAM01G1_1.00.91_2612231200", null)) {
                version = known
                val control = FakeVideoControl(stock, busy = 2) // The encoder has not started yet: 503 twice.
                val video = controller(control)
                video.start(user, glasses)
                assertTrue(video.awaitPlaying(5_000))
                assertEquals(wanted, control.stream)
                video.stopAll("test")
                advanceTimeBy(1_000)
            }
        }
    }

    @Test
    fun aStopWaitsForTheReplyToAChangedVideo() = runTest {
        val control = FakeVideoControl(stock, setTakesMs = 900)
        val video = controller(control)
        video.start(LiveVideoUser.GEMINI_LIVE, glasses)
        while (count("SET_PARAMETER") == 0) advanceTimeBy(10)
        video.stop(LiveVideoUser.GEMINI_LIVE)
        assertEquals(LiveVideoState.Stopping, video.state.value)
        advanceTimeBy(700)
        // The encoder is being set up: neither the connection nor live mode ends now.
        assertEquals(false, connections.single().closed)
        assertTrue(events.isEmpty())
        advanceTimeBy(500)
        assertTrue(connections.single().closed)
        assertEquals(listOf("live mode off"), events)
        assertEquals(LiveVideoState.Idle, video.state.value)

        // Glasses that never reply do not hold the stop for longer than the limit.
        connections.clear()
        events.clear()
        val stuck = controller(FakeVideoControl(stock, setTakesMs = 60_000))
        stuck.start(LiveVideoUser.GEMINI_LIVE, glasses)
        while (count("SET_PARAMETER") == 0) advanceTimeBy(10)
        stuck.stop(LiveVideoUser.GEMINI_LIVE)
        advanceTimeBy(LiveVideoNegotiator.SET_REPLY_LIMIT_MS + 100)
        assertEquals(listOf("live mode off"), events)
        assertEquals(LiveVideoState.Idle, stuck.state.value)
    }

    @Test
    fun aKnownOtherVersionIsNotAsked() = runTest {
        version = "WIFIAM01G1_1.00.28_260601"
        val video = controller(FakeVideoControl(stock))
        video.start(LiveVideoUser.GEMINI_LIVE, glasses)
        assertTrue(video.awaitPlaying(1_000))
        assertEquals(1, connections.size)
        assertEquals(0, count("GET_PARAMETER"))
        video.stopAll("test")
    }

    @Test
    fun stockSilentAndRefusingGlassesPlayInTheSameStart() = runTest {
        val cases = listOf(null, FakeVideoControl(stock, silent = true), FakeVideoControl(stock, refuses = true), FakeVideoControl(stock, busy = 100))
        for (control in cases) {
            connections.clear()
            val video = controller(control)
            val startedAt = currentTime
            video.start(LiveVideoUser.GEMINI_LIVE, glasses)
            assertTrue(video.awaitPlaying(5_000))
            assertTrue(currentTime - startedAt <= 4_100, "took ${currentTime - startedAt} ms")
            assertEquals(2, connections.size, "one question, one stream")
            assertTrue(connections.first().closed)
            assertEquals(stock, control?.stream ?: stock)
            video.stopAll("test")
            advanceTimeBy(1_000)
        }
    }

    @Test
    fun withoutAPictureTheGlassesOwnVideoComesBack() = runTest {
        playsAsked = false
        val control = FakeVideoControl(stock)
        val video = controller(control)
        video.start(LiveVideoUser.GEMINI_LIVE, glasses)
        assertTrue(video.awaitPlaying(12_000))
        assertEquals(stock, control.stream)
        assertEquals(setOf(LiveVideoUser.GEMINI_LIVE), video.users.value)
        video.stopAll("test")
    }

    @Test
    fun aPreviewKeepsTheGlassesVideoUntilLiveJoins() = runTest {
        val control = FakeVideoControl(stock)
        val video = controller(control)
        video.start(LiveVideoUser.PREVIEW, glasses)
        assertTrue(video.awaitPlaying(5_000))
        assertEquals(stock, control.stream)
        assertEquals(1, connections.size)
        video.start(LiveVideoUser.GEMINI_LIVE, glasses)
        advanceTimeBy(2_000)
        assertEquals(LiveVideoProfile.GEMINI_LIVE, control.stream)
        assertIs<LiveVideoState.Playing>(video.state.value)
        val opened = connections.size
        // Live leaves: the preview goes on without another interruption.
        video.stop(LiveVideoUser.GEMINI_LIVE)
        advanceTimeBy(2_000)
        assertEquals(opened, connections.size)
        assertIs<LiveVideoState.Playing>(video.state.value)
        video.stopAll("test")
    }

    @Test
    fun quietTimesCloseOnlyTheStreamAndDoNotAskAgain() = runTest {
        val control = FakeVideoControl(stock)
        val video = controller(control)
        video.start(LiveVideoUser.GEMINI_LIVE, glasses)
        assertTrue(video.awaitPlaying(5_000))
        val asked = count("GET_PARAMETER")
        repeat(4) {
            video.setQuiet(true)
            advanceTimeBy(20_000) // A long answer.
            assertTrue(connections.last().closed)
            assertTrue(video.closedForVoice.value)
            assertIs<LiveVideoState.Playing>(video.state.value)
            val before = connections.size
            video.setQuiet(false)
            video.closedForVoice.first { !it }
            assertEquals(currentTime, video.quietEndedAtMs)
            advanceTimeBy(500)
            assertEquals(before + 1, connections.size)
            assertEquals(false, connections.last().closed)
        }
        assertEquals(asked, count("GET_PARAMETER"))
        assertEquals(LiveVideoProfile.GEMINI_LIVE, control.stream)

        // Someone else watches: the stream stays open.
        video.start(LiveVideoUser.PREVIEW, glasses)
        video.setQuiet(true)
        advanceTimeBy(5_000)
        assertEquals(false, connections.last().closed)
        video.stopAll("test")
        advanceTimeBy(1_000)
        assertEquals(LiveVideoState.Idle, video.state.value)
    }

    @Test
    fun stoppingDuringAQuietTimeEndsTheVideo() = runTest {
        val video = controller(FakeVideoControl(stock))
        video.start(LiveVideoUser.GEMINI_LIVE, glasses)
        assertTrue(video.awaitPlaying(5_000))
        video.setQuiet(true)
        advanceTimeBy(1_000)
        video.stop(LiveVideoUser.GEMINI_LIVE)
        advanceTimeBy(1_000)
        assertEquals(LiveVideoState.Idle, video.state.value)
        // The next session does not start quiet.
        video.start(LiveVideoUser.GEMINI_LIVE, glasses)
        assertTrue(video.awaitPlaying(5_000))
        video.stopAll("test")
    }
}
