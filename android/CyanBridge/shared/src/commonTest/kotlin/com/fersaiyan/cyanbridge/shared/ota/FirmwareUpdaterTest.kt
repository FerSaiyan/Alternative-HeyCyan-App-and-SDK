package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.customization.CustomFirmwareBundle
import com.fersaiyan.cyanbridge.customization.CustomFirmwareBundleFormat
import com.fersaiyan.cyanbridge.ota.FirmwareIdentity
import com.fersaiyan.cyanbridge.shared.backup.BackupZipWriter
import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.customization.PickedDocument
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import com.fersaiyan.cyanbridge.shared.devices.firmware.EyevueOtaOffer
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCandidate
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCheck
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareOrigin
import com.fersaiyan.cyanbridge.shared.devices.memomind.webplugin.RawInflater
import com.fersaiyan.cyanbridge.shared.glasses.FamilyFirmwareCommand
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaEvent
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaStage
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateProblem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateStep
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateUiState
import com.fersaiyan.cyanbridge.shared.glasses.updateCard
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class FirmwareUpdaterTest {
    @BeforeTest
    @AfterTest
    fun freeTheGlasses() = GlassesSessionCoordinator.clearForDisconnectedDevice()

    private class Host : FirmwareUpdateHost {
        override var section: FamilyOtaUiState? = FamilyOtaUiState(CustomizationFamily.HEYCYAN)
        override var audioBusy = false
        override var isInForeground = true
        override var interruptedUpdate: CustomizationFamily? = null
        val notices = mutableListOf<String>()
        var awake = 0
        var document: PickedDocument? = null

        override fun holdAwake(on: Boolean) { awake += if (on) 1 else -1 }
        override fun notice(message: String) { notices += message }
        override suspend fun pickDocument() = document
        override fun readBundle(document: PickedDocument): CustomFirmwareBundle = CustomFirmwareBundleFormat.read(
            document.name, document.bytes,
            unzip = { bytes -> CustomFirmwareBundleFormat.unzip(bytes, RawInflater { _, _ -> error("stored") }) },
            sha256Hex = ::sha256Hex,
        )
        override fun sha256Hex(bytes: ByteArray) = bytes.sumOf { it.toInt() and 0xFF }.toString(16).padStart(64, '0')
        override fun log(event: String, fields: Map<String, String>) = Unit
    }

    private class Installer : FirmwareInstaller {
        override val family = CustomizationFamily.HEYCYAN
        override val findsUpdates = true
        var connected = true
        var glasses = FamilyGlassesFirmware(
            CustomizationFamily.HEYCYAN, "A02S_V2.0", "A02S_1", 80, GlassesIdentity(deviceModelCode = "A02S_V2.0", cameraVersion = "W1"),
        )
        var offered: String? = "A02S_2"
        var installs = 0
        val order = mutableListOf<String>()
        var wifiOutcome: WifiPartOutcome = WifiPartOutcome.Installed
        override val wifiPart = object : WifiPartInstaller {
            override suspend fun install(
                part: WifiFirmwarePart, glasses: FamilyGlassesFirmware, cancelRequested: () -> Boolean, onEvent: (FamilyOtaEvent) -> Unit,
            ): WifiPartOutcome = wifiOutcome.also { order += "wifi ${part.fileName}" }
        }
        var onDownload: () -> Unit = {}
        var outcome: suspend (() -> Boolean) -> FirmwareInstallOutcome = { FirmwareInstallOutcome.Installed("A02S_2") }

        override fun isConnected() = connected
        override fun knownGlasses() = glasses
        override suspend fun readGlasses() = glasses.takeIf { connected }
        override suspend fun findUpdate(glasses: FamilyGlassesFirmware) = offered?.let { FoundFirmware(it, glasses, offer = it) }
        override suspend fun download(found: FoundFirmware, onProgress: (Int?) -> Unit): FirmwareCandidate {
            onDownload()
            return FirmwareCandidate(family, "fw.bin", ByteArray(10), "", FirmwareOrigin.OFFICIAL, found.glasses.firmwareVersion, found.version)
        }
        override fun check(candidate: FirmwareCandidate, glasses: FamilyGlassesFirmware): FirmwareCheck = HeyCyanBluetoothUpdate.check(candidate, glasses)
        override suspend fun install(
            candidate: FirmwareCandidate,
            targetVersion: String?,
            glasses: FamilyGlassesFirmware,
            cancelRequested: () -> Boolean,
            onEvent: (FamilyOtaEvent) -> Unit,
        ): FirmwareInstallOutcome {
            installs++
            order += "ble"
            assertEquals(GlassesSession.OTA, GlassesSessionCoordinator.currentSession(), "the reconnect stays off")
            return outcome(cancelRequested)
        }
    }

    private val host = Host()
    private val installer = Installer()

    private fun TestScope.updater(allowed: Boolean = true, wifi: Boolean = false) =
        FirmwareUpdater(host, CoroutineScope(UnconfinedTestDispatcher(testScheduler)), listOf(installer), { wifi }) { allowed }

    private val stage get() = host.section!!.stage

    @Test
    fun withTheGateOffUpdatesAreFoundButNeverInstalled() = runTest {
        val updater = updater(allowed = false)
        installer.glasses = installer.glasses.copy(batteryPercent = 10) // looking up needs no battery
        updater.onCommand(FamilyFirmwareCommand.CHECK_OFFICIAL)
        assertEquals(FamilyOtaStage.UPDATE_AVAILABLE, stage)
        assertEquals("A02S_2", host.section?.offer?.version)
        assertTrue(host.section!!.canStart)

        updater.onCommand(FamilyFirmwareCommand.INSTALL_OFFICIAL)
        host.document = PickedDocument("fw.zip", null, zip())
        updater.onCommand(FamilyFirmwareCommand.INSTALL_FILE)
        assertEquals(FirmwareUpdater.NOT_ON_IPHONE, updater.installPicked(host.document!!))
        assertEquals(0, installer.installs)
        assertEquals(listOf(FirmwareUpdater.NOT_ON_IPHONE, FirmwareUpdater.NOT_ON_IPHONE), host.notices)
    }

    /** MoYoung versions such as "1.0.2" name no model; the same exact version still means the same glasses. */
    @Test
    fun glassesWithoutAModelNameAreKnownByTheirVersion() = runTest {
        installer.glasses = installer.glasses.copy(modelCode = null)
        val updater = updater()
        updater.onCommand(FamilyFirmwareCommand.CHECK_OFFICIAL)
        updater.onCommand(FamilyFirmwareCommand.INSTALL_OFFICIAL)
        assertFalse("Other glasses" in host.section!!.detail, host.section!!.detail)

        installer.glasses = installer.glasses.copy(firmwareVersion = "A02S_1")
        updater.onCommand(FamilyFirmwareCommand.CHECK_OFFICIAL)
        installer.glasses = installer.glasses.copy(firmwareVersion = "A02S_1b")
        updater.onCommand(FamilyFirmwareCommand.INSTALL_OFFICIAL)
        assertTrue("Other glasses" in host.section!!.detail, host.section!!.detail)
    }

    @Test
    fun theIphoneInstallsEveryFamilyAndTheWifiPartsOverTheirHotspot() {
        assertTrue(CustomizationFamily.entries.all(IosFirmwareUpdates::canInstall))
        assertEquals(
            setOf(CustomizationFamily.HEYCYAN, CustomizationFamily.EYEVUE),
            CustomizationFamily.entries.filter(IosFirmwareUpdates::canInstallWifi).toSet(),
        )
    }

    /** iPhone, HeyCyan: CyanBridge's own update installs after the user accepted it; files still do not. */
    @Test
    fun anAcceptedOfferInstallsWhereOnlyOffersAreAllowed() = runTest {
        assertEquals(setOf(CustomizationFamily.HEYCYAN), IosFirmwareUpdates.OFFERED)
        val updater = FirmwareUpdater(
            host, CoroutineScope(UnconfinedTestDispatcher(testScheduler)), listOf(installer), canInstallOffer = IosFirmwareUpdates::canInstallOffer,
        ) { false }
        val finished = mutableListOf<FamilyOtaStage?>()
        val offer = FoundFirmware("A02S_2", installer.glasses, offer = "A02S_2")

        installer.glasses = installer.glasses.copy(batteryPercent = 10)
        assertFalse(updater.installOffered(offer) { finished += it?.stage }, "never with a low battery")
        installer.glasses = installer.glasses.copy(batteryPercent = 80)
        val gate = CompletableDeferred<Unit>()
        installer.outcome = { gate.await(); FirmwareInstallOutcome.Installed("A02S_2") }
        assertTrue(updater.installOffered(offer) { finished += it?.stage })
        assertFalse(updater.installOffered(offer) { finished += it?.stage }, "one at a time")
        gate.complete(Unit)
        assertEquals(listOf<FamilyOtaStage?>(FamilyOtaStage.SUCCEEDED), finished)
        assertEquals(1, installer.installs)

        host.document = PickedDocument("fw.zip", null, zip())
        assertEquals(FirmwareUpdater.NOT_ON_IPHONE, updater.installPicked(host.document!!))
        assertEquals(1, installer.installs)
    }

    private fun TestScope.found(): FirmwareUpdater = updater().also { it.onCommand(FamilyFirmwareCommand.CHECK_OFFICIAL) }

    @Test
    fun anUpdateHoldsTheGlassesAndGivesThemBack() = runTest {
        val updater = found()
        installer.outcome = {
            assertEquals(CustomizationFamily.HEYCYAN, host.interruptedUpdate)
            FirmwareInstallOutcome.Installed("A02S_2")
        }
        updater.onCommand(FamilyFirmwareCommand.INSTALL_OFFICIAL)
        assertEquals(FamilyOtaStage.SUCCEEDED, stage)
        assertNull(GlassesSessionCoordinator.currentSession())
        assertNull(host.interruptedUpdate)
        assertEquals(0, host.awake)
    }

    @Test
    fun nothingStartsWhileTheGlassesAreNotFreeAndCharged() = runTest {
        val updater = found()
        fun refused(words: String, setUp: () -> Unit, undo: () -> Unit) {
            setUp()
            updater.onCommand(FamilyFirmwareCommand.INSTALL_OFFICIAL)
            undo()
            assertTrue(host.notices.lastOrNull().orEmpty().contains(words) || host.section!!.detail.contains(words), words)
            assertEquals(0, installer.installs, words)
        }
        val full = installer.glasses
        refused("at least 50%", { installer.glasses = full.copy(batteryPercent = 49) }) { installer.glasses = full }
        refused("recording ends", { host.audioBusy = true }) { host.audioBusy = false }
        refused("media sync", { GlassesSessionCoordinator.tryAcquire(GlassesSession.MEDIA_SYNC) }) { GlassesSessionCoordinator.release(GlassesSession.MEDIA_SYNC) }
        refused("open on the screen", { host.isInForeground = false }) { host.isInForeground = true }
        refused("Connect the glasses", { installer.connected = false }) { installer.connected = true }
        assertEquals(FamilyOtaStage.UPDATE_AVAILABLE, stage, "the offer survives")
        refused("did not report their battery", { installer.glasses = full.copy(batteryPercent = null) }) { installer.glasses = full }
    }

    @Test
    fun aRecordingOrOtherGlassesDuringTheDownloadStopTheUpdate() = runTest {
        installer.onDownload = { host.audioBusy = true }
        found().onCommand(FamilyFirmwareCommand.INSTALL_OFFICIAL)
        assertEquals(FamilyOtaStage.FAILED, stage)

        host.audioBusy = false
        installer.onDownload = {}
        val updater = found()
        installer.glasses = installer.glasses.copy(firmwareVersion = "A02S_9")
        updater.onCommand(FamilyFirmwareCommand.INSTALL_OFFICIAL)
        assertTrue(host.section!!.detail.contains("Other glasses are connected now"))
        assertEquals(0, installer.installs)
    }

    @Test
    fun unconfirmedAndFailedUpdatesNeverLookLikeSuccessAndAreNotRepeated() = runTest {
        installer.outcome = { FirmwareInstallOutcome.Unconfirmed }
        found().onCommand(FamilyFirmwareCommand.INSTALL_OFFICIAL)
        assertEquals(FamilyOtaStage.FAILED, stage)
        assertTrue(host.section!!.detail.contains("Do not send it again"))
        assertEquals("A02S_1", host.section!!.currentVersion)
        installer.outcome = { throw IllegalStateException("link lost") }
        found().onCommand(FamilyFirmwareCommand.INSTALL_OFFICIAL)
        assertEquals("link lost", host.section!!.detail)
        assertEquals(2, installer.installs)
        assertNull(GlassesSessionCoordinator.currentSession())
    }

    @Test
    fun cancelAsksTheTransferInsteadOfCuttingItOff() = runTest {
        val started = CompletableDeferred<Unit>()
        var asked = false
        installer.outcome = { cancelRequested ->
            started.await()
            asked = cancelRequested()
            FirmwareInstallOutcome.Cancelled
        }
        val updater = found()
        updater.onCommand(FamilyFirmwareCommand.INSTALL_OFFICIAL)
        assertTrue(updater.cancel())
        assertTrue(updater.isActive, "still running until the installer stops")
        started.complete(Unit)
        assertTrue(asked)
        assertEquals(FamilyOtaStage.CANCELLED, stage)
        assertFalse(updater.cancel())
    }

    @Test
    fun anUpdateCutOffByTheEndOfTheAppIsTold() = runTest {
        host.interruptedUpdate = CustomizationFamily.HEYCYAN
        val updater = updater()
        updater.refresh()
        assertEquals(FamilyOtaStage.FAILED, stage)
        assertTrue(host.section!!.detail.contains("closed during the update"))
        assertNull(host.interruptedUpdate)
        updater.onCommand(FamilyFirmwareCommand.DISMISS)
        updater.refresh()
        assertEquals(FamilyOtaStage.IDLE, stage)
    }

    private fun zip(base: String = "A02S_1", extra: String = "", family: String = "heycyan", sha: String? = null): ByteArray {
        val image = ByteArray(100) { 3 }
        val out = mutableListOf<Byte>()
        val writer = BackupZipWriter({ bytes, offset, length -> out += bytes.copyOfRange(offset, offset + length).toList() }, 0L)
        writer.putText(
            CustomFirmwareBundleFormat.MANIFEST,
            """{"format":"cyanbridge-custom-firmware","device_family":"$family","base_ble_firmware_version":"$base",$extra
                "files":[{"role":"ble","name":"fw.bin","sha256":"${sha ?: host.sha256Hex(image)}"}]}""",
        )
        writer.putEntry("fw.bin", image)
        writer.finish()
        return out.toByteArray()
    }

    @Test
    fun aBuildThatChangesTheWifiChipGoesPartByPartAndOnlyBehindItsOwnGate() = runTest {
        installer.glasses = installer.glasses.copy(wifiHardwareVersion = "V")
        val swu = ByteArray(50) { 7 }
        fun build(version: String = "W1") = PickedDocument(
            "fw.zip", null,
            zip(extra = """"wifi":{"channel":"led","wifi_hardware_version":"V","wifi_firmware_version":"$version","sha256":"${host.sha256Hex(swu)}","size":50},"""),
        )
        fun install(updater: FirmwareUpdater, build: PickedDocument = build()): FamilyOtaStage {
            installer.order.clear()
            assertNull(updater.installPicked(build))
            return stage
        }
        host.document = PickedDocument("w.swu", null, swu)
        assertEquals(FamilyOtaStage.FAILED, install(updater(wifi = false)))
        assertTrue(installer.order.isEmpty())

        val updater = updater(wifi = true)
        assertEquals(FamilyOtaStage.FAILED, install(updater, build(version = "W0")))
        host.document = PickedDocument("w.swu", null, ByteArray(50))
        assertEquals(FamilyOtaStage.FAILED, install(updater))
        assertTrue("Nothing was sent" in host.section!!.detail, host.section!!.detail)
        assertTrue(installer.order.isEmpty())

        host.document = PickedDocument("w.swu", null, swu)
        assertEquals(FamilyOtaStage.SUCCEEDED, install(updater))
        assertEquals(listOf("wifi w.swu", "ble"), installer.order)
        // The Bluetooth part never follows a Wi-Fi part that did not finish.
        installer.wifiOutcome = WifiPartOutcome.Failed("no answer")
        assertEquals(FamilyOtaStage.FAILED, install(updater))
        assertEquals(listOf("wifi w.swu"), installer.order)
        assertNull(host.interruptedUpdate)
        assertNull(GlassesSessionCoordinator.currentSession())
    }

    @Test
    fun onlyACustomBuildForExactlyTheseGlassesIsInstalled() = runTest {
        val updater = updater()
        fun install(name: String, bytes: ByteArray): String {
            assertNull(updater.installPicked(PickedDocument(name, null, bytes)))
            return host.section!!.detail
        }
        assertTrue(install("fw.zip", zip(base = "A02S_0")).contains("was built for Bluetooth firmware A02S_0"))
        assertTrue(install("fw.zip", zip(extra = """"base_model_code":"M02S_V2.0",""")).contains("for model M02S_V2.0"))
        assertTrue(install("fw.zip", zip(sha = "f".repeat(64))).contains("damaged"))
        assertTrue(install("fw.zip", zip(family = "tunebuds")).contains("TuneBuds"))
        assertTrue(install("fw.zip", zip().copyOf(150)).contains("damaged"))
        assertTrue(install("fw.bin", ByteArray(100)).contains("Pick the .zip"))
        val wifi = """"wifi":{"channel":"led","wifi_hardware_version":"V","wifi_firmware_version":"W1","sha256":"${"a".repeat(64)}","size":5},"""
        assertTrue(install("fw.zip", zip(extra = wifi)).contains("Android phone"))
        assertEquals(0, installer.installs)

        install("fw.zip", zip(extra = """"base_model_code":"A02S_V2.0","firmware_version":"A02S_1c","base_wifi_firmware_version":"W1","""))
        assertEquals(FamilyOtaStage.SUCCEEDED, stage)
        assertEquals(1, installer.installs)
    }

    private object Digests : FirmwareDigests {
        override fun md5(bytes: ByteArray) = ByteArray(16) { bytes.size.toByte() }
        override fun sha256(bytes: ByteArray) = ByteArray(32) { bytes.size.toByte() }
    }

    @Test
    fun downloadsMustMatchWhatTheServersAnnounced() = runTest {
        val offer = EyevueOtaOffer("S3XX", "9.0.0", "https://x.oss.aliyuncs.com/a.ufw", "p", false)
        suspend fun eyevue(vararg headers: Pair<String, String>, status: Int = 200) =
            EyevueUpdateServer({ _, _, _, _ -> FirmwareHttpReply(status, headers.toMap(), ByteArray(5)) }, Digests).download(offer) {}
        val etag = "etag" to "\"" + "05".repeat(16) + "\""
        assertEquals(5, eyevue("content-length" to "5", etag).size)
        assertFailsWith<FirmwareUpdateException> { eyevue("content-length" to "6", etag) }
        assertFailsWith<FirmwareUpdateException> { eyevue("content-length" to "5") }
        assertFailsWith<FirmwareUpdateException> { eyevue("content-length" to "5", "etag" to "06".repeat(16)) }
        assertFailsWith<FirmwareUpdateException> { eyevue(etag, status = 302) }

        val installed = FirmwareIdentity("A02S_V2.0", "A02S_1")
        fun reply(size: Int, target: String = "A02S_2") = """{"available":true,"ble_hardware_version":"A02S_V2.0","base_ble_firmware_version":"A02S_1",
            "target_ble_firmware_version":"$target","filename":"a.bin","sha256":"${"05".repeat(32)}","size_bytes":$size,"download_url":"https://s.example/a.bin"}"""
        var json = reply(5)
        var imageSize = 5
        val urls = mutableListOf<Pair<String, Map<String, String>>>()
        val line = CyanBridgeLineServer(
            { url, headers, _, _ ->
                urls += url to headers
                FirmwareHttpReply(200, emptyMap(), if (url.startsWith("https://s.example")) ByteArray(imageSize) else json.encodeToByteArray())
            },
            Digests, { "https://relay.example/" }, { "token" },
        )
        val found = line.check(installed)!!
        assertEquals("https://relay.example/api/firmware/cyanbridge-line?bleHardwareVersion=A02S_V2.0&bleFirmwareVersion=A02S_1", urls.single().first)
        assertEquals(5, line.download(installed, found) {}.size)
        assertFalse("Authorization" in urls.last().second, "the storage server never gets the account token")
        imageSize = 4
        assertFailsWith<FirmwareUpdateException> { line.download(installed, found) {} }
        json = reply(5, target = "A02S_3")
        assertFailsWith<FirmwareUpdateException> { line.download(installed, found) {} }
    }

    /** The battery drops, or stops being known, while the image downloads: nothing is sent. */
    @Test
    fun theBatteryIsCheckedAgainRightBeforeSending() = runTest {
        for ((percent, sent) in listOf(49 to 0, 50 to 1)) {
            installer.installs = 0
            installer.glasses = installer.glasses.copy(batteryPercent = 80)
            installer.onDownload = { installer.glasses = installer.glasses.copy(batteryPercent = percent) }
            val updater = updater()
            updater.onCommand(FamilyFirmwareCommand.CHECK_OFFICIAL)
            updater.onCommand(FamilyFirmwareCommand.INSTALL_OFFICIAL)
            assertEquals(sent, installer.installs, "at $percent%")
        }

        val updater = updater()
        installer.glasses = installer.glasses.copy(batteryPercent = null)
        installer.onDownload = {}
        updater.onCommand(FamilyFirmwareCommand.CHECK_OFFICIAL)
        updater.onCommand(FamilyFirmwareCommand.INSTALL_OFFICIAL)
        assertEquals(1, installer.installs)
        assertEquals(GlassesUpdateUiState(GlassesUpdateStep.FAILED, problem = GlassesUpdateProblem.BATTERY), host.section!!.updateCard())
    }
}
