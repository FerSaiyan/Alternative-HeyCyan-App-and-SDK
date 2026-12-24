package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.eyevue.UploadOutcome
import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol.HotspotCredentials
import com.fersaiyan.cyanbridge.shared.media.rtmp.IncomingConnection
import com.fersaiyan.cyanbridge.shared.media.rtmp.IncomingServer
import com.fersaiyan.cyanbridge.shared.media.rtsp.RtspSocket
import com.fersaiyan.cyanbridge.shared.network.GlassesWifiNotify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Wi-Fi chip's update against glasses that refuse, vanish, fail or never answer. */
@OptIn(ExperimentalCoroutinesApi::class)
class WifiFirmwareUpdateTest {
    private val image = "070702".encodeToByteArray() + ByteArray(100_000)

    private class Glasses(private val test: TestScope) : HeyCyanWifiUpdatePort {
        val calls = mutableListOf<String>()
        var file = ServedFirmware("http://10.0.0.2:8080/a.swu")
        var mode: HeyCyanUpdateMode = HeyCyanUpdateMode.Ready(HotspotCredentials("GLASSES_1", "123456789"))
        var joinError: String? = null
        var address: String? = "10.0.0.2"
        var onLink: suspend Glasses.() -> Unit = {}

        /** What each join does; the last one also for later joins. */
        var joins: List<suspend Glasses.() -> String?> = listOf({ onNotify!!(GlassesWifiNotify.GlassesIp("10.0.0.1", intArrayOf(10, 0, 0, 1))); joinError })
        override var joinDeclined = false
        override var isConnected = true
        override var onNotify: ((GlassesWifiNotify) -> Unit)? = null
        override suspend fun enterUpdateMode() = mode.also { calls += "mode" }
        override suspend fun join(hotspot: HotspotCredentials): String? {
            calls += "join ${hotspot.ssid}"
            val number = calls.count { it.startsWith("join") }
            return (joins.getOrNull(number - 1) ?: joins.last())()
        }
        override suspend fun phoneAddress(glassesIp: String) = address.takeIf { glassesIp == "10.0.0.1" }
        override suspend fun leaveNetwork() { calls += "leave Wi-Fi" }
        override suspend fun serve(address: String, fileName: String, image: ByteArray): () -> ServedFirmware {
            calls += "serve"
            return { file }
        }
        override suspend fun sendLink(url: String): Boolean {
            calls += "link"
            test.backgroundScope.launch { onLink() }
            return true
        }
        override suspend fun leaveUpdateMode() { calls += "leave mode" }
        override suspend fun close() { calls += "close" }

        fun fetched(all: Boolean = true) {
            file = file.copy(requested = true, sentBytes = if (all) 100_006 else 50_000, complete = all)
        }
        fun report(result: Int) = onNotify!!(GlassesWifiNotify.OtaResult(result))
    }

    private suspend fun TestScope.run(glasses: Glasses, cancel: () -> Boolean = { false }): WifiPartOutcome =
        HeyCyanWifiUpdate(glasses) { currentTime }.install("A02W93.swu", image, cancel) { _, _, _ -> }

    @Test
    fun installedNeedsTheWholeFileAndResultOne() = runTest {
        val glasses = Glasses(this).apply {
            onLink = {
                kotlinx.coroutines.delay(2_000)
                fetched()
                kotlinx.coroutines.delay(60_000)
                report(1)
            }
        }
        assertEquals(WifiPartOutcome.Installed, run(glasses))
        assertEquals(listOf("mode", "join GLASSES_1", "serve", "link", "close"), glasses.calls)
        assertNull(glasses.onNotify)

        val early = Glasses(this).apply { onLink = { report(1) } }
        assertTrue("before they had the whole file" in assertIs<WifiPartOutcome.Failed>(run(early)).message)
        val broken = Glasses(this).apply { onLink = { fetched(); report(0) } }
        assertTrue("did not install" in assertIs<WifiPartOutcome.Failed>(run(broken)).message)
    }

    @Test
    fun everyProblemBeforeTheAddressIsSentWritesNothingAndCleansUp() = runTest {
        fun check(glasses: Glasses, outcome: WifiPartOutcome) {
            assertTrue("Nothing was written" in assertIs<WifiPartOutcome.Failed>(outcome).message, outcome.toString())
            assertFalse("link" in glasses.calls)
            assertEquals(listOf("leave mode", "close"), glasses.calls.takeLast(2))
        }
        Glasses(this).apply { mode = HeyCyanUpdateMode.NotReady("refused") }.let { check(it, run(it)) }
        Glasses(this).apply { joinError = "denied"; joinDeclined = true }.let {
            check(it, run(it))
            assertEquals(1, it.calls.count { call -> call == "mode" })
        }
        Glasses(this).apply { address = null }.let { check(it, run(it)) }
        val cancelled = Glasses(this)
        assertEquals(WifiPartOutcome.Cancelled, run(cancelled) { "join GLASSES_1" in cancelled.calls })
        assertFalse("link" in cancelled.calls)
        // Not even asked: a file that cannot be theirs.
        val glasses = Glasses(this)
        assertIs<WifiPartOutcome.Failed>(HeyCyanWifiUpdate(glasses).install("a.bin", image, { false }) { _, _, _ -> })
        assertIs<WifiPartOutcome.Failed>(HeyCyanWifiUpdate(glasses).install("a.swu", ByteArray(100_000), { false }) { _, _, _ -> })
        assertIs<WifiPartOutcome.Failed>(HeyCyanWifiUpdate(glasses).install("../a.swu", image, { false }) { _, _, _ -> })
        assertTrue(glasses.calls.isEmpty())
    }

    @Test
    fun aJoinThatTookTooLongStartsOverWhenTheGlassesEndedTheirHotspot() = runTest {
        val glasses = Glasses(this).apply {
            val seen = joins.single()
            joins = listOf(
                {
                    // The question stayed open too long: the hotspot is gone.
                    kotlinx.coroutines.delay(31_000)
                    onNotify!!(GlassesWifiNotify.WifiError(255, -1, 2))
                    "unable to join"
                },
                { null }, // iOS says joined, the glasses never see it.
                seen,
            )
            onLink = { fetched(); report(1) }
        }
        val startedAt = currentTime
        assertEquals(WifiPartOutcome.Installed, run(glasses))
        assertEquals(
            listOf("mode", "join GLASSES_1", "leave Wi-Fi", "mode", "join GLASSES_1", "leave Wi-Fi", "mode", "join GLASSES_1", "serve", "link", "close"),
            glasses.calls,
        )
        // The second try waited until the glasses had left the mode by themselves.
        assertTrue(currentTime - startedAt in 66_000L..72_000L, "${currentTime - startedAt}")

        val never = Glasses(this).apply { joins = listOf({ null }) }
        val outcome = assertIs<WifiPartOutcome.Failed>(run(never))
        assertTrue("did not see the iPhone" in outcome.message && "Nothing was written" in outcome.message)
        assertEquals(HeyCyanWifiUpdate.JOIN_TRIES, never.calls.count { it == "mode" })
        assertFalse("link" in never.calls)
    }

    @Test
    fun afterTheAddressItCannotBeStoppedAndSilenceIsNotSuccess() = runTest {
        val glasses = Glasses(this).apply { onLink = { fetched() } }
        val running = async { run(glasses) { "link" in glasses.calls } }
        advanceTimeBy(100_000)
        // The link is gone and Cancel was tapped, but the glasses may be writing: the file stays ready.
        glasses.isConnected = false
        advanceTimeBy(100_000)
        assertTrue(running.isActive)
        assertFalse("close" in glasses.calls)
        advanceTimeBy(101_000)
        assertTrue("did not confirm" in assertIs<WifiPartOutcome.Failed>(running.await()).message)
        assertFalse("leave mode" in glasses.calls)

        val deaf = Glasses(this)
        val outcome = async { run(deaf) }
        advanceTimeBy(61_000)
        assertTrue("never fetched" in assertIs<WifiPartOutcome.Failed>(outcome.await()).message)
    }

    @Test
    fun theWifiPartHasItsOwnGate() {
        assertTrue(CustomizationFamily.entries.none { IosFirmwareUpdates.canInstallWifi(it, wifiTestFamily = null) })
        val bluetoothOnly = listOf("app", IosFirmwareUpdates.TEST_ARGUMENT, "heycyan")
        assertNull(IosFirmwareUpdates.wifiTestFamily(true, bluetoothOnly))
        val arguments = listOf("app", IosFirmwareUpdates.WIFI_TEST_ARGUMENT, "heycyan")
        assertEquals(CustomizationFamily.HEYCYAN, IosFirmwareUpdates.wifiTestFamily(true, arguments))
        assertNull(IosFirmwareUpdates.wifiTestFamily(false, arguments))
    }

    private class Downloader(private val request: String) : IncomingConnection {
        private var asked = false
        var received = ByteArray(0)
        override suspend fun read(): ByteArray? = if (asked) null else request.encodeToByteArray().also { asked = true }
        override suspend fun write(bytes: ByteArray) { received += bytes }
        override fun close() = Unit
    }

    @Test
    fun theFileServerGivesTheWholeFileToTheRightAddressOnly() = runTest {
        val arriving = Channel<IncomingConnection>(Channel.UNLIMITED)
        val port = object : IncomingServer {
            override suspend fun accept() = arriving.receive()
            override fun close() = Unit
        }
        val server = SingleFileServer(port, "http://10.0.0.2:8080/a.swu", image, backgroundScope).also { it.start() }
        val stranger = Downloader("GET /other HTTP/1.1\r\n\r\n").also { arriving.send(it) }
        runCurrent()
        assertTrue(stranger.received.decodeToString().startsWith("HTTP/1.1 404"))
        assertFalse(server.state.requested)
        val glasses = Downloader("GET /a.swu HTTP/1.1\r\nHost: x\r\n\r\n").also { arriving.send(it) }
        runCurrent()
        assertTrue(server.state.complete)
        assertContentEquals(image, glasses.received.copyOfRange(glasses.received.size - image.size, glasses.received.size))
        server.close()
    }

    private class Camera(private val stopAfter: Int = Int.MAX_VALUE, private val answers: Boolean = true) : RtspSocket {
        var body = 0
        private var headerSeen = false
        override suspend fun connect(host: String, port: Int) = Unit
        override suspend fun read(): ByteArray? = if (answers) "HTTP/1.1 200 OK\r\n\r\n".encodeToByteArray() else awaitCancellation()
        override suspend fun write(bytes: ByteArray) {
            if (!headerSeen) { headerSeen = true; return }
            check(body + bytes.size <= stopAfter) { "connection reset" }
            body += bytes.size
        }
        override fun close() = Unit
    }

    private suspend fun upload(camera: Camera, cancel: () -> Boolean = { false }) =
        RawHttpUpload.post(camera, "192.168.1.254", "/x", "multipart/form-data", image, cancel) { _, _ -> }

    @Test
    fun anUploadKnowsWhetherEverythingWasSent() = runTest {
        assertEquals(UploadOutcome.Answered, upload(Camera()))
        assertEquals(UploadOutcome.SentNoReply, upload(Camera(answers = false)))
        assertIs<UploadOutcome.Failed>(upload(Camera(stopAfter = 50_000)))
        // Broken in the last block: the glasses may have it all.
        assertEquals(UploadOutcome.SentNoReply, upload(Camera(stopAfter = image.size - 1)))
        val camera = Camera()
        assertEquals(UploadOutcome.Cancelled, upload(camera) { camera.body > 40_000 })
        assertTrue(camera.body < image.size)
    }
}
