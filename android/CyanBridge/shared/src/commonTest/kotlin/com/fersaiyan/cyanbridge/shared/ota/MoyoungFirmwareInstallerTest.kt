package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCandidate
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareOrigin
import com.fersaiyan.cyanbridge.shared.devices.firmware.MoyoungOfficialFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.MoyoungOtaOffer
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungVersions
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungWifiRefusal
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** MoYoung's updates as Android and the iPhone share them: server, camera chip over the hotspot, confirmation. */
@OptIn(ExperimentalCoroutinesApi::class)
class MoyoungFirmwareInstallerTest {
    private val image = ByteArray(1_000) { it.toByte() }

    private object Digests : FirmwareDigests {
        override fun md5(bytes: ByteArray) = ByteArray(16) { bytes.sum().toByte() }
        override fun sha256(bytes: ByteArray) = ByteArray(32) { bytes.sum().toByte() }
    }

    // ── Server ──

    private val offer = MoyoungOtaOffer(
        "MOY-A253-0.0.9", "https://qcdn.moyoung.com/files/fw.bin", Digests.md5(image).toHexText(), image.size.toLong(), cameraChip = true,
    )

    private fun server(status: Int = 200, body: ByteArray = image, reply: String = "{}", asked: (String, String) -> Unit = { _, _ -> }) =
        MoyoungUpdateServer(
            http = { _, _, _, _ -> FirmwareHttpReply(status, emptyMap(), body) },
            post = { url, sent, _ ->
                asked(url, sent)
                FirmwareHttpReply(status, emptyMap(), reply.encodeToByteArray())
            },
            digests = Digests,
        )

    @Test
    fun theServerIsAskedWithBothVersionsAndItsErrorsAreReadable() = runTest {
        var request = "" to ""
        val error = assertFailsWith<FirmwareUpdateException> {
            server(reply = "no json") { url, body -> request = url to body }.check("AA:BB:CC:DD:EE:FF", "MOY-A253-0.0.8", "MOY-A253-0.0.7")
        }
        assertTrue("unexpected answer" in error.message.orEmpty())
        assertEquals(MoyoungOfficialFirmware.CHECK_URL, request.first)
        assertEquals(MoyoungOfficialFirmware.requestBody("AA:BB:CC:DD:EE:FF", "MOY-A253-0.0.8", "MOY-A253-0.0.7"), request.second)
        assertTrue("HTTP 503" in assertFailsWith<FirmwareUpdateException> { server(status = 503).check("a", "b", null) }.message.orEmpty())
    }

    @Test
    fun onlyTheAnnouncedImageFromMoyoungIsAccepted() = runTest {
        assertContentEquals(image, server().download(offer) {})
        assertFailsWith<FirmwareUpdateException> { server(body = image.copyOf(999)).download(offer) {} }
        assertFailsWith<FirmwareUpdateException> { server(body = image.copyOf().also { it[0] = 9 }).download(offer) {} }
        assertFailsWith<FirmwareUpdateException> { server().download(offer.copy(url = "http://qcdn.moyoung.com/fw.bin")) {} }
        assertFailsWith<FirmwareUpdateException> { server().download(offer.copy(size = 1L shl 40)) {} }
        assertFailsWith<FirmwareUpdateException> { server(status = 404).download(offer) {} }
    }

    // ── Camera chip ──

    private class Glasses(private val test: TestScope) : MoyoungCameraUpdatePort {
        val calls = mutableListOf<String>()
        var file = ServedFirmware("http://192.168.1.2:8080/fw.bin")
        var joins = mutableListOf<String?>(null)
        var onMode: suspend Glasses.() -> Unit = { say(MoyoungCameraEvent.Address("http://192.168.1.1:80/files")) }
        var onAddress: suspend Glasses.() -> Unit = {}
        var address: String? = "192.168.1.2"
        var serveError: String? = null
        override var isConnected = true
        override var joinDeclined = false
        override var onEvent: ((MoyoungCameraEvent) -> Unit)? = null
        override suspend fun enterUpdateMode(): Boolean {
            calls += "mode"
            test.backgroundScope.launch { onMode() }
            return true
        }
        override suspend fun join(): String? {
            calls += "join"
            return if (joins.size > 1) joins.removeAt(0) else joins.first()
        }
        override suspend fun phoneAddress(glassesHost: String?): String? = address.also { calls += "address of $glassesHost" }
        override suspend fun serve(address: String, fileName: String, image: ByteArray): () -> ServedFirmware {
            serveError?.let { error(it) }
            calls += "serve $fileName"
            return { file }
        }
        override suspend fun sendAddress(url: String, size: Int): Boolean {
            calls += "send $url $size"
            test.backgroundScope.launch { onAddress() }
            return true
        }
        override suspend fun leaveUpdateMode() { calls += "leave" }
        override suspend fun close() { calls += "close" }

        fun say(event: MoyoungCameraEvent) { onEvent?.invoke(event) }
        fun fetched(all: Boolean = true) {
            file = file.copy(requested = true, sentBytes = if (all) 1_000 else 400, complete = all)
        }
    }

    private suspend fun TestScope.update(glasses: Glasses, cancel: () -> Boolean = { false }): MoyoungCameraUpdate.Result =
        MoyoungCameraUpdate(glasses) { currentTime }.install("fw.bin", image, cancel) { _, _, _ -> }

    @Test
    fun theGlassesFetchTheImageOverTheirHotspot() = runTest {
        val glasses = Glasses(this).apply {
            onAddress = {
                delay(2_000)
                fetched()
                repeat(5) {
                    delay(60_000)
                    say(MoyoungCameraEvent.Progress(it * 20))
                }
                say(MoyoungCameraEvent.Installed)
            }
        }
        assertEquals(MoyoungCameraUpdate.Result.Sent(confirmed = true), update(glasses))
        assertEquals(
            listOf("mode", "join", "address of 192.168.1.1", "serve fw.bin", "send http://192.168.1.2:8080/fw.bin 1000", "leave", "close"),
            glasses.calls,
        )
        assertNull(glasses.onEvent)
    }

    /** MoYoung's iPhone SDK may never report the glasses' address, and its sample app does not wait for it. */
    @Test
    fun theUpdateGoesOnWithoutTheGlassesAddress() = runTest {
        val glasses = Glasses(this).apply {
            onMode = {}
            onAddress = { fetched(); say(MoyoungCameraEvent.Installed) }
        }
        assertEquals(MoyoungCameraUpdate.Result.Sent(confirmed = true), update(glasses))
        assertTrue("address of null" in glasses.calls)
    }

    @Test
    fun problemsBeforeTheAddressIsSentWriteNothingAndCleanUp() = runTest {
        suspend fun fails(expected: String, change: Glasses.() -> Unit): Glasses {
            val glasses = Glasses(this).apply(change)
            val message = assertIs<MoyoungCameraUpdate.Result.Failed>(update(glasses)).message
            assertTrue(expected in message && "Nothing was written" in message, message)
            assertTrue(glasses.calls.none { it.startsWith("send") })
            return glasses
        }
        val refused = fails("battery is too low") { onMode = { say(MoyoungCameraEvent.Refused(MoyoungWifiRefusal.LOW_BATTERY)) } }
        assertEquals(listOf("mode", "leave", "close"), refused.calls)
        assertEquals(3, fails("no answer") { joins = mutableListOf("no answer") }.calls.count { it == "join" })
        assertEquals(1, fails("denied") { joins = mutableListOf("denied"); joinDeclined = true }.calls.count { it == "join" })
        fails("no address") { address = null }
        fails("port in use") { serveError = "port in use" }

        val cancelled = Glasses(this)
        assertEquals(MoyoungCameraUpdate.Result.Cancelled, update(cancelled) { "join" in cancelled.calls })
        assertEquals(listOf("leave", "close"), cancelled.calls.takeLast(2))
    }

    @Test
    fun afterTheAddressOnlyTheGlassesEndIt() = runTest {
        val deaf = Glasses(this)
        assertTrue("never fetched" in assertIs<MoyoungCameraUpdate.Result.Failed>(update(deaf)).message)

        val broken = Glasses(this).apply { onAddress = { fetched(); say(MoyoungCameraEvent.Failed("crc")) } }
        assertTrue("crc" in assertIs<MoyoungCameraUpdate.Result.Failed>(update(broken)).message)

        // They have everything but fall silent: maybe still writing, so their hotspot stays and the version decides.
        val silent = Glasses(this).apply { onAddress = { fetched() } }
        assertEquals(MoyoungCameraUpdate.Result.Sent(confirmed = false), update(silent) { silent.calls.any { it.startsWith("send") } })
        assertFalse("leave" in silent.calls)

        val halfway = Glasses(this).apply { onAddress = { fetched(all = false) } }
        assertTrue("stopped fetching" in assertIs<MoyoungCameraUpdate.Result.Failed>(update(halfway)).message)
    }

    @Test
    fun theIphoneBridgesWordsAreUnderstood() {
        assertEquals(MoyoungCameraEvent.Address("http://192.168.1.1:80/a b"), MoyoungCameraEvent.parse("address http://192.168.1.1:80/a b"))
        assertEquals(MoyoungCameraEvent.Refused(MoyoungWifiRefusal.LOW_BATTERY), MoyoungCameraEvent.parse("refused low battery"))
        assertEquals(MoyoungCameraEvent.Progress(42), MoyoungCameraEvent.parse("progress 42"))
        assertEquals(MoyoungCameraEvent.Installed, MoyoungCameraEvent.parse("installed"))
        assertEquals(MoyoungCameraEvent.Failed(""), MoyoungCameraEvent.parse("failed "))
        assertNull(MoyoungCameraEvent.parse("progress ?"))
        assertNull(MoyoungCameraEvent.parse("something else"))
        assertEquals("192.168.1.1", MoyoungCameraUpdate.hostOf("http://192.168.1.1:80/files"))
        assertNull(MoyoungCameraUpdate.hostOf("rtsp://192.168.1.1/live"))
    }

    // ── Installer ──

    private class Phone(private val camera: MoyoungCameraUpdate.Result, private val after: MoyoungVersions?) : MoyoungFirmwarePort {
        var reconnects = 0
        override var isConnected = true
        override val knownVersions = MoyoungVersions("1.0.2", "MOY-A253-0.0.8")
        override val knownBattery: Int? = 80
        override suspend fun readVersions() = after.takeIf { isConnected }
        override suspend fun readBattery() = knownBattery
        override suspend fun bluetoothAddress() = "AA:BB:CC:DD:EE:FF"
        override suspend fun identifier() = "glasses"
        override suspend fun openUpdateLink(identifier: String): RcspLink? = null
        override fun closeUpdateLink() = Unit
        override suspend fun updateCamera(run: suspend (MoyoungCameraUpdatePort) -> MoyoungCameraUpdate.Result) = camera.also { isConnected = false }
        override suspend fun reconnect(identifier: String) {
            assertEquals("glasses", identifier)
            if (++reconnects == 2) isConnected = after != null
        }
    }

    private suspend fun install(phone: Phone, cameraChip: Boolean = true): FirmwareInstallOutcome {
        val installer = MoyoungFirmwareInstaller(phone, server(), Digests)
        val candidate = FirmwareCandidate(
            CustomizationFamily.MOYOUNG, "fw.bin", image, "", FirmwareOrigin.OFFICIAL, targetVersion = offer.version, cameraChip = cameraChip,
        )
        return installer.install(candidate, offer.version, installer.knownGlasses(), { false }) {}
    }

    @Test
    fun onlyTheReportedVersionProvesTheUpdate() = runTest {
        val sent = MoyoungCameraUpdate.Result.Sent(confirmed = true)
        val updated = Phone(sent, MoyoungVersions("1.0.2", "MOY-A253-0.0.9"))
        assertEquals(FirmwareInstallOutcome.Installed("MOY-A253-0.0.9"), install(updated))
        assertEquals(2, updated.reconnects)

        assertTrue("still report firmware MOY-A253-0.0.8" in assertIs<FirmwareInstallOutcome.Failed>(install(Phone(sent, updated.knownVersions))).detail)
        assertEquals(FirmwareInstallOutcome.Unconfirmed, install(Phone(sent, null)))
        assertEquals(FirmwareInstallOutcome.Cancelled, install(Phone(MoyoungCameraUpdate.Result.Cancelled, null)))
        assertIs<FirmwareInstallOutcome.Failed>(install(Phone(sent, null), cameraChip = false))
    }
}
