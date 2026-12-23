package com.fersaiyan.cyanbridge.shared.devices.tunebuds

import com.fersaiyan.cyanbridge.shared.glasses.GlassesHttpReply
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Glasses that accept every command, or answer with [statuses]; [onRequest] sends what follows the reply. */
internal class ScriptedTuneBuds(private val statuses: Map<Int, Int> = emptyMap()) : TuneBudsTransport {
    val session = TuneBudsSession(this)
    val requests = mutableListOf<TuneBudsFrame>()
    var silent = emptySet<Int>()
    var onRequest: (Int) -> Unit = {}
    private val decoder = TuneBudsFrameDecoder()
    private var sequence = 0

    override var isConnected = true
    override val maxWriteLength = 20
    val commands get() = requests.map { it.command }

    override suspend fun write(packet: ByteArray) {
        decoder.append(packet).forEach { request ->
            requests += request
            if (request.command in silent) return@forEach
            val payload = if (request.command == TuneBudsProtocol.CMD_DEVICE_INFO) byteArrayOf() else byteArrayOf((statuses[request.command] ?: 0).toByte())
            send(request.command, TuneBudsFrameType.RESPONSE, payload)
            onRequest(request.command)
        }
    }

    fun notify(command: Int, payload: ByteArray) = send(command, TuneBudsFrameType.NOTIFICATION, payload)

    private fun send(command: Int, type: TuneBudsFrameType, payload: ByteArray) {
        val encoded = TuneBudsProtocol.encode(command, payload, type, maxPacketSize = 200, initialSequence = sequence)
        sequence = encoded.nextSequence
        encoded.frames.forEach(session::onBytesReceived)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TuneBudsHotspotTest {
    private val files = "http://192.168.31.1:80/files/"
    private val rtsp = "rtsp://192.168.31.1:554/h264"

    private class Phone(private val glasses: ScriptedTuneBuds, val refusal: String? = null) : TuneBudsHotspotPort {
        val log = mutableListOf<String>()
        var answers = true
        override val isBluetoothConnected get() = glasses.isConnected
        override suspend fun join(ssid: String, password: String): String? { log += "join $ssid $password"; return refusal }
        override suspend fun askUserToJoin(ssid: String, password: String) { log += "ask" }
        override fun isOnNetworkOf(host: String) = answers
        override suspend fun get(url: String) = if (answers) GlassesHttpReply(200, "1.jpg") else null
        override suspend fun leave() { log += "leave after ${glasses.commands.last().toString(16)}" }
    }

    private fun TestScope.hotspot(glasses: ScriptedTuneBuds, phone: Phone, live: Boolean = false) =
        TuneBudsHotspot(glasses.session, phone, TuneBudsHotspot.ssidFor("8c1f-0A1B2C3D4E5F"), live) { testScheduler.currentTime }

    @Test fun filesComeOverTheGlassesHotspotAndTheCameraIsClosedBeforeLeaving() = runTest {
        val glasses = ScriptedTuneBuds()
        glasses.onRequest = { command ->
            if (command == TuneBudsProtocol.CMD_FILE_MANAGER) {
                glasses.notify(TuneBudsProtocol.CMD_FILE_MANAGER, files.encodeToByteArray())
                glasses.notify(TuneBudsProtocol.CMD_WIFI_STATE, byteArrayOf(1))
            }
        }
        val phone = Phone(glasses)
        val hotspot = hotspot(glasses, phone)
        assertEquals(files, hotspot.openFiles())
        assertContentEquals(
            byteArrayOf(1, 1, 1, 2, 19) + "AiGlass0A1B2C3D4E5F".encodeToByteArray() + byteArrayOf(3, 8) + "12345678".encodeToByteArray() +
                byteArrayOf(4, 1, 0),
            glasses.requests.first { it.command == TuneBudsProtocol.CMD_CONFIGURE_WIFI }.payload,
        )
        assertTrue(hotspot.close())
        assertFalse(hotspot.close())
        assertEquals(listOf("join AiGlass0A1B2C3D4E5F 12345678", "leave after e2"), phone.log)
    }

    @Test fun liveVideoJoinsOnlyOnceTheHotspotIsUpAndTakesTheReportedAddress() = runTest {
        val glasses = ScriptedTuneBuds()
        val phone = Phone(glasses)
        val hotspot = hotspot(glasses, phone, live = true)
        var url: String? = null
        val job = launch { url = hotspot.openLive() }
        advanceTimeBy(5_000)
        assertTrue(phone.log.isEmpty())
        glasses.notify(TuneBudsProtocol.CMD_WIFI_STATE, byteArrayOf(1))
        runCurrent()
        assertEquals(1, phone.log.size)
        glasses.notify(TuneBudsProtocol.CMD_START_RTSP, rtsp.encodeToByteArray())
        job.join()
        assertEquals(rtsp, url)
        assertContentEquals(byteArrayOf(0, 0, 0), glasses.requests.last().payload)
    }

    @Test fun everyFailureEndsInTimeWithItsReasonAndStillClosesTheCamera() = runTest {
        suspend fun problem(glasses: ScriptedTuneBuds, phone: Phone = Phone(glasses), live: Boolean = false): TuneBudsWifiProblem {
            val hotspot = hotspot(glasses, phone, live)
            val error = assertFailsWith<TuneBudsWifiException> { if (live) hotspot.openLive() else hotspot.openFiles() }
            hotspot.close()
            if (TuneBudsProtocol.CMD_CONFIGURE_WIFI in glasses.commands) assertEquals(TuneBudsProtocol.CMD_CAMERA_CLOSE, glasses.commands.last())
            return error.problem
        }
        val e8 = TuneBudsProtocol.CMD_START_RTSP
        assertEquals(TuneBudsWifiProblem.NO_LIVE_VIDEO, problem(ScriptedTuneBuds(mapOf(e8 to 6)), live = true))
        assertEquals(TuneBudsWifiProblem.NO_LIVE_VIDEO, problem(ScriptedTuneBuds(mapOf(e8 to 0xFE)), live = true))
        assertEquals(TuneBudsWifiProblem.LOW_BATTERY, problem(ScriptedTuneBuds(mapOf(TuneBudsProtocol.CMD_FILE_MANAGER to 4))))
        assertEquals(TuneBudsWifiProblem.BUSY, problem(ScriptedTuneBuds(mapOf(TuneBudsProtocol.CMD_CONFIGURE_WIFI to 1))))

        var startedAt = testScheduler.currentTime
        assertEquals(TuneBudsWifiProblem.WIFI_FAILED, problem(ScriptedTuneBuds()))
        assertEquals(30_000L, testScheduler.currentTime - startedAt)

        // The hotspot opens, no address follows.
        startedAt = testScheduler.currentTime
        fun openOnly() = ScriptedTuneBuds().also { glasses ->
            glasses.onRequest = { if (it == TuneBudsProtocol.CMD_FILE_MANAGER) glasses.notify(TuneBudsProtocol.CMD_WIFI_STATE, byteArrayOf(1)) }
        }
        assertEquals(TuneBudsWifiProblem.NO_ADDRESS, problem(openOnly()))
        assertEquals(30_000L, testScheduler.currentTime - startedAt)

        // The phone refuses to join: the user gets longer, and the glasses never answer.
        val glasses = openOnly()
        val before = glasses.onRequest
        glasses.onRequest = { before(it); if (it == TuneBudsProtocol.CMD_FILE_MANAGER) glasses.notify(it, files.encodeToByteArray()) }
        val phone = Phone(glasses, refusal = "denied").also { it.answers = false }
        startedAt = testScheduler.currentTime
        assertEquals(TuneBudsWifiProblem.UNREACHABLE, problem(glasses, phone))
        assertEquals(120_000L, testScheduler.currentTime - startedAt)
        assertEquals(listOf("ask", "leave after e2"), phone.log.drop(1))
    }

    @Test fun nothingIsSentWhileRecordingOrToGlassesWithoutAHotspot() = runTest {
        val glasses = ScriptedTuneBuds()
        glasses.session.toggleVideo()
        assertEquals(TuneBudsWifiProblem.RECORDING, assertFailsWith<TuneBudsWifiException> { hotspot(glasses, Phone(glasses)).openFiles() }.problem)
        assertEquals(listOf(TuneBudsProtocol.CMD_START_VIDEO), glasses.commands)
        assertTrue(TuneBudsSessionState().canOpenHotspot)
        assertTrue(TuneBudsSessionState(wifiSupportMask = 6).canOpenHotspot)
        assertFalse(TuneBudsSessionState(wifiSupportMask = 5).canOpenHotspot)
    }

    // ── Photos ──

    private val start = byteArrayOf(1, 0xFF.toByte(), 0xD8.toByte())
    private val end = byteArrayOf(0, 0xFF.toByte(), 0xD9.toByte())

    private inner class Photos(scope: TestScope, val glasses: ScriptedTuneBuds) {
        val pushed = mutableListOf<Int>()
        var pushedFailures = 0
        val capture = TuneBudsPhotoCapture(
            glasses.session, { glasses.isConnected }, { pushed += it.size }, { pushedFailures++ }, { scope.testScheduler.currentTime },
        )

        fun chunk(bytes: ByteArray) = glasses.notify(TuneBudsProtocol.CMD_AI_PICTURE, bytes)
    }

    @Test fun aRequestedPhotoReachesOnlyItsRequesterAndAPushedOneTheOther() = runTest {
        val photos = Photos(this, ScriptedTuneBuds())
        photos.glasses.onRequest = { photos.chunk(start); photos.chunk(end) }
        assertEquals(4, photos.capture.capture().jpeg?.size)
        assertTrue(photos.pushed.isEmpty())
        photos.chunk(start)
        photos.chunk(end)
        assertEquals(listOf(4), photos.pushed)
    }

    @Test fun aFailureStatusEndsAtOnceAfterOneRetry() = runTest {
        val photos = Photos(this, ScriptedTuneBuds())
        photos.glasses.onRequest = { photos.chunk(start); photos.chunk(byteArrayOf(0xFF.toByte())) }
        val result = photos.capture.capture()
        assertNull(result.jpeg)
        assertEquals(TuneBudsPhotoProblem.INCOMPLETE, result.problem)
        assertEquals(2, photos.glasses.commands.size)
        assertTrue(testScheduler.currentTime <= 2_000L)
        assertEquals(0, photos.pushedFailures)
    }

    @Test fun aPhotoThatNeverComesOrStopsHasATimeLimitAndItsRestStartsNoQuestion() = runTest {
        val photos = Photos(this, ScriptedTuneBuds())
        assertEquals(TuneBudsPhotoProblem.NO_ANSWER, photos.capture.capture().problem)
        assertEquals(TuneBudsPhotoCapture.START_TIMEOUT_MS, testScheduler.currentTime)
        photos.chunk(start)
        photos.chunk(end)
        assertTrue(photos.pushed.isEmpty())

        photos.glasses.onRequest = { photos.chunk(start) }
        val startedAt = testScheduler.currentTime
        assertEquals(TuneBudsPhotoProblem.INCOMPLETE, photos.capture.capture(attempts = 1).problem)
        assertEquals(TuneBudsPhotoCapture.STALL_TIMEOUT_MS, testScheduler.currentTime - startedAt)
        photos.glasses.isConnected = false
        assertEquals(TuneBudsPhotoProblem.NOT_CONNECTED, photos.capture.capture().problem)
    }

    @Test fun refusalsSayWhy() = runTest {
        for ((status, problem) in listOf(1 to TuneBudsPhotoProblem.BUSY, 3 to TuneBudsPhotoProblem.STORAGE_FULL, 2 to TuneBudsPhotoProblem.REFUSED)) {
            val photos = Photos(this, ScriptedTuneBuds(mapOf(TuneBudsProtocol.CMD_CAMERA_ON to status)))
            assertEquals(problem, photos.capture.capture().problem)
        }
    }

    @Test fun aSavedPhotoAlwaysClosesTheCameraButARefusedOneDoesNot() = runTest {
        val glasses = ScriptedTuneBuds()
        glasses.session.takeSavedPhoto()
        assertEquals(listOf(TuneBudsProtocol.CMD_CAMERA_ON, TuneBudsProtocol.CMD_CAMERA_CLOSE), glasses.commands)
        assertContentEquals(byteArrayOf(0), glasses.requests.first().payload)

        val cancelled = ScriptedTuneBuds()
        val job = launch { cancelled.session.takeSavedPhoto() }
        advanceTimeBy(100)
        job.cancel()
        job.join()
        assertEquals(TuneBudsProtocol.CMD_CAMERA_CLOSE, cancelled.commands.last())

        val busy = ScriptedTuneBuds(mapOf(TuneBudsProtocol.CMD_CAMERA_ON to 1))
        assertFailsWith<TuneBudsRefusedException> { busy.session.takeSavedPhoto() }
        assertEquals(listOf(TuneBudsProtocol.CMD_CAMERA_ON), busy.commands)
    }

    @Test fun oneRefusedStatusQueryDoesNotStopTheSetup() = runTest {
        val glasses = ScriptedTuneBuds(mapOf(TuneBudsProtocol.CMD_STORAGE to 2))
        val failed = glasses.session.setUp()
        assertEquals(1, failed.size)
        assertTrue(failed.single().startsWith("storage"))
        assertTrue(TuneBudsProtocol.CMD_SET_TIME in glasses.commands)
        assertEquals(TuneBudsProtocol.CMD_MEDIA_COUNTS, glasses.commands.last())
    }
}
