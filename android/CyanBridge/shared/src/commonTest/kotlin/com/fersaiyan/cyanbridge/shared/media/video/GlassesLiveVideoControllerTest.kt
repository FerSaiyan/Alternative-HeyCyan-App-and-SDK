package com.fersaiyan.cyanbridge.shared.media.video

import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.live.LiveVideoStills
import com.fersaiyan.cyanbridge.shared.media.rtsp.FakeRtspGlasses
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264AccessUnit
import com.fersaiyan.cyanbridge.shared.media.rtsp.H264Samples
import com.fersaiyan.cyanbridge.shared.media.rtsp.interleaved
import com.fersaiyan.cyanbridge.shared.media.rtsp.rtp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class GlassesLiveVideoControllerTest {
    private val events = mutableListOf<String>()
    private val streams = mutableListOf<FakeRtspGlasses>()
    private val sink = object : LiveVideoSink {
        override fun onOpened(endpoint: LiveVideoEndpoint) { events += "opened" }
        override fun onPicture(picture: H264AccessUnit) { events += "picture" }
        override fun onClosed() { events += "closed" }
    }

    private open inner class Glasses(private val urls: List<String> = listOf("rtsp://h/live")) : GlassesLiveVideoSource {
        val broken = CompletableDeferred<LiveVideoException>()
        override suspend fun open(onStep: (LiveVideoStep) -> Unit): LiveVideoEndpoint {
            events += "live on"
            onStep(LiveVideoStep.JOINING_WIFI)
            return LiveVideoEndpoint(urls, LiveVideoStreamProfile(), heartbeatIntervalMs = 5_000)
        }
        override suspend fun close() { events += "live off" }
        override suspend fun heartbeat() { events += "beat" }
        override suspend fun awaitFailure(): LiveVideoException = broken.await()
    }

    @BeforeTest
    @AfterTest
    fun freeGlasses() = GlassesSessionCoordinator.clearForDisconnectedDevice()

    private fun stream(plays: Boolean = true) = FakeRtspGlasses(
        sdp = "v=0\r\nm=video 0 RTP/AVP 96\r\na=rtpmap:96 H264/90000\r\na=control:t\r\n",
        trackUrl = if (plays) "rtsp://h/live/t" else "nowhere",
        onPlay = listOf(H264Samples.SPS_640x360, H264Samples.PPS, H264Samples.slice(keyframe = true))
            .mapIndexed { i, nal -> interleaved(0, rtp(i, 0, nal, marker = i == 2)) },
    )

    private fun TestScope.controller(open: () -> FakeRtspGlasses = { stream() }): GlassesLiveVideoController {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return GlassesLiveVideoController(
            scope = this,
            glassesDispatcher = dispatcher,
            worker = dispatcher,
            openSocket = { open().also { streams += it } },
            sink = sink,
            clock = { currentTime },
        )
    }

    @Test
    fun oneSessionServesEveryUserAndEndsWithTheLast() = runTest {
        val video = controller()
        val glasses = Glasses()
        video.start(LiveVideoUser.PREVIEW, glasses)
        assertTrue(video.awaitPlaying(5_000))
        assertEquals(LiveVideoState.Playing(640, 360, LiveVideoStreamProfile()), video.state.value)
        video.start(LiveVideoUser.GEMINI_LIVE, glasses)
        assertEquals(GlassesSession.LIVE_PREVIEW, GlassesSessionCoordinator.currentSession())
        video.stop(LiveVideoUser.PREVIEW)
        advanceTimeBy(6_000)
        assertIs<LiveVideoState.Playing>(video.state.value)
        video.stop(LiveVideoUser.GEMINI_LIVE)
        advanceTimeBy(1_000)
        // Live mode ends after the stream does.
        assertEquals(listOf("live on", "opened", "picture", "beat", "closed", "live off"), events)
        assertEquals("TEARDOWN", streams.single().methods.last())
        assertTrue(streams.single().closed)
        assertEquals(LiveVideoState.Idle, video.state.value)
        assertNull(GlassesSessionCoordinator.currentSession())
    }

    @Test
    fun aBrokenStreamIsReopenedAndThenGivenUp() = runTest {
        var good = 2
        val video = controller { stream(plays = good-- > 0) }
        video.start(LiveVideoUser.PREVIEW, Glasses())
        assertTrue(video.awaitPlaying(5_000))
        streams[0].hangUp()
        runCurrent()
        assertEquals(LiveVideoState.Reconnecting, video.state.value)
        assertTrue(video.awaitPlaying(5_000))
        streams[1].hangUp()
        advanceTimeBy(10_000)
        assertEquals(LiveVideoState.Failed(LiveVideoProblem.NO_VIDEO), video.state.value)
        assertEquals(4, streams.size)
        assertEquals("live off", events.last())
        assertTrue(video.users.value.isEmpty())
        // Start works again after the failure.
        good = 1
        video.start(LiveVideoUser.PREVIEW, Glasses())
        assertTrue(video.awaitPlaying(5_000))
        video.stopAll("test")
    }

    @Test
    fun theFirstAddressThatPlaysIsKept() = runTest {
        val video = controller()
        video.start(LiveVideoUser.PREVIEW, Glasses(listOf("rtsp://h/old", "rtsp://h/live")))
        assertTrue(video.awaitPlaying(5_000))
        streams.last().hangUp()
        advanceTimeBy(2_000)
        assertEquals(listOf("rtsp://h/old", "rtsp://h/live", "rtsp://h/live"), streams.map { it.requests.first().firstLine.split(' ')[1] })
        video.stopAll("test")
    }

    @Test
    fun aFailedOrEndlessStartStillLeavesLiveMode() = runTest {
        val video = controller()
        video.start(LiveVideoUser.PREVIEW, object : Glasses() {
            override suspend fun open(onStep: (LiveVideoStep) -> Unit): LiveVideoEndpoint = throw LiveVideoException("Battery low")
        })
        runCurrent()
        assertEquals(LiveVideoState.Failed(LiveVideoProblem.GLASSES, "Battery low"), video.state.value)
        video.start(LiveVideoUser.PREVIEW, object : Glasses() {
            override suspend fun open(onStep: (LiveVideoStep) -> Unit): LiveVideoEndpoint = awaitCancellation()
        })
        advanceTimeBy(201_000)
        assertEquals(LiveVideoState.Failed(LiveVideoProblem.START_TIMEOUT), video.state.value)
        assertEquals(listOf("closed", "live off", "closed", "live off"), events)
    }

    @Test
    fun aTimeLimitInsideTheFamilysCodeIsAFailure() = runTest {
        val video = controller()
        video.start(LiveVideoUser.PREVIEW, object : Glasses() {
            override suspend fun open(onStep: (LiveVideoStep) -> Unit): LiveVideoEndpoint =
                kotlinx.coroutines.withTimeout(1_000) { awaitCancellation() }
        })
        advanceTimeBy(2_000)
        assertIs<LiveVideoState.Failed>(video.state.value)
    }

    @Test
    fun stopDuringTheStartAndStartDuringTheStopKeepTheOrder() = runTest {
        val video = controller()
        val glasses = Glasses()
        video.start(LiveVideoUser.PREVIEW, glasses)
        video.stop(LiveVideoUser.PREVIEW) // Before anything ran.
        video.start(LiveVideoUser.PREVIEW, glasses)
        assertTrue(video.awaitPlaying(5_000))
        video.stop(LiveVideoUser.PREVIEW)
        video.start(LiveVideoUser.PREVIEW, glasses)
        assertTrue(video.awaitPlaying(5_000))
        assertEquals(listOf("live on", "opened", "picture", "closed", "live off", "live on", "opened", "picture"), events)
        video.stopAll("test")
        advanceTimeBy(1_000)
        assertEquals(LiveVideoState.Idle, video.state.value)
    }

    @Test
    fun leavingTheScreenReleasesTheGlassesAndComingBackStartsAgain() = runTest {
        val video = controller()
        video.start(LiveVideoUser.PREVIEW, Glasses())
        assertTrue(video.awaitPlaying(5_000))
        video.pause()
        assertEquals("live off", events.last())
        assertEquals(LiveVideoState.Paused, video.state.value)
        video.resume()
        assertTrue(video.awaitPlaying(5_000))
        // Disconnected while away: nothing comes back by itself.
        video.pause()
        video.stopAll("disconnected")
        video.resume()
        advanceTimeBy(5_000)
        assertEquals(LiveVideoState.Idle, video.state.value)
        assertEquals("live off", events.last())
    }

    @Test
    fun otherFeaturesKeepTheGlassesAndADisconnectEndsTheVideo() = runTest {
        val sync = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.MEDIA_SYNC)!!
        val video = controller()
        video.start(LiveVideoUser.PREVIEW, Glasses())
        runCurrent()
        assertEquals(LiveVideoState.Failed(LiveVideoProblem.BUSY), video.state.value)
        assertTrue(events.isEmpty())
        GlassesSessionCoordinator.release(sync)

        val glasses = Glasses()
        video.start(LiveVideoUser.PREVIEW, glasses)
        assertTrue(video.awaitPlaying(5_000))
        GlassesSessionCoordinator.clearForDisconnectedDevice()
        advanceTimeBy(2_000)
        assertEquals(LiveVideoState.Failed(LiveVideoProblem.INTERRUPTED), video.state.value)

        video.start(LiveVideoUser.PREVIEW, glasses)
        assertTrue(video.awaitPlaying(5_000))
        glasses.broken.complete(LiveVideoException("Overheated"))
        advanceTimeBy(1_000)
        assertEquals(LiveVideoState.Failed(LiveVideoProblem.GLASSES, "Overheated"), video.state.value)
    }

    @Test
    fun geminiLiveTakesFramesWhileTheVideoHoldsTheGlassesAndPhotosOtherwise() = runTest {
        var state: LiveVideoState = LiveVideoState.Playing(640, 360, LiveVideoStreamProfile())
        var frame: ByteArray? = byteArrayOf(1)
        var photos = 0
        val stills = LiveVideoStills({ state }, { frame }, photo = { photos++; byteArrayOf(2) })
        assertContentEquals(byteArrayOf(1), stills.capture("speech"))
        frame = null
        assertNull(stills.capture("speech"))
        state = LiveVideoState.Reconnecting
        assertNull(stills.capture("speech"))
        assertEquals(0, photos)
        state = LiveVideoState.Failed(LiveVideoProblem.NO_VIDEO)
        assertContentEquals(byteArrayOf(2), stills.capture("speech"))
    }
}
