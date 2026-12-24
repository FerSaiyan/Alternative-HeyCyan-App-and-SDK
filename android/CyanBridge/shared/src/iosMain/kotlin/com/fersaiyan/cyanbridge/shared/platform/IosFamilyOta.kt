package com.fersaiyan.cyanbridge.shared.platform

import com.fersaiyan.cyanbridge.customization.CustomFirmwareBundle
import com.fersaiyan.cyanbridge.customization.CustomFirmwareBundleFormat
import com.fersaiyan.cyanbridge.shared.ble.BleConnectionState
import com.fersaiyan.cyanbridge.shared.ble.IosBleManager
import com.fersaiyan.cyanbridge.shared.ble.IosTuneBudsSession
import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.customization.PickedDocument
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import com.fersaiyan.cyanbridge.shared.devices.UnitMac
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyFirmwareRules
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCandidate
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCheck
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsFota
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsProtocol
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsSession
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsTransport
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaEvent
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaStage
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesDashboardUiState
import com.fersaiyan.cyanbridge.shared.ota.FirmwareInstallOutcome
import com.fersaiyan.cyanbridge.shared.ota.FirmwareInstaller
import com.fersaiyan.cyanbridge.shared.ota.FirmwareUpdateHost
import com.fersaiyan.cyanbridge.shared.ota.FirmwareUpdater
import com.fersaiyan.cyanbridge.shared.ota.FoundFirmware
import com.fersaiyan.cyanbridge.shared.ota.IosFirmwareUpdates
import com.fersaiyan.cyanbridge.shared.ota.toHexText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import platform.Foundation.NSProcessInfo
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationState
import kotlin.experimental.ExperimentalNativeApi

/** What an update must not disturb, from the app controller. */
internal interface IosFamilyOtaApp {
    val dashboard: GlassesDashboardUiState

    fun updateDashboard(transform: (GlassesDashboardUiState) -> GlassesDashboardUiState)

    /** A question or Gemini Live is running. */
    val assistantBusy: Boolean
}

/** The iPhone side of [FirmwareUpdater]: the dashboard's firmware section and custom builds. Main thread only. */
@OptIn(ExperimentalNativeApi::class)
internal class IosFamilyOta(
    private val scope: CoroutineScope,
    private val bleManager: IosBleManager,
    private val app: IosFamilyOtaApp,
    val eyevue: IosEyevueOta,
    val heyCyan: IosHeyCyanOta,
    val tuneBuds: IosTuneBudsOta,
) : FirmwareUpdateHost {
    private val preferences = createPlatformPreferences("cyanbridge_firmware")

    override var interruptedUpdate: CustomizationFamily?
        get() = CustomizationFamily.fromWire(preferences.getString(KEY_RUNNING, ""))
        set(value) = if (value == null) preferences.remove(KEY_RUNNING) else preferences.putString(KEY_RUNNING, value.wire)

    val updater = FirmwareUpdater(this, scope, listOf(eyevue, heyCyan, tuneBuds), ::canInstallWifi, IosFirmwareUpdates::canInstallOffer, ::canInstall)

    /** The popup that offers CyanBridge's own HeyCyan update. */
    val offer = IosFirmwareOffer(
        scope = scope,
        heyCyan = heyCyan,
        updater = updater,
        identifier = { bleManager.connectedDeviceMac.value },
        isQuiet = { isInForeground && !audioBusy && !app.dashboard.transfer.isVisible },
    )

    init {
        current = this
        scope.launch {
            bleManager.connectionState.collect { state ->
                if (state != BleConnectionState.DISCONNECTED) return@collect
                // During an update the glasses restart; its own link is then the update's business.
                if (!updater.isActive) eyevue.release()
                updater.onGlassesChanged()
            }
        }
        scope.launch {
            while (true) {
                if (section != null && !IosBackgroundExecution.isInBackground) updater.refresh()
                delay(REFRESH_MS)
            }
        }
    }

    override var section: FamilyOtaUiState?
        get() = app.dashboard.familyOta
        set(value) {
            app.updateDashboard { it.copy(familyOta = value) }
            showStatus(value)
        }

    /** The transfer or the restart after it is on the lock screen and, away from the app, in a notification. */
    private fun showStatus(section: FamilyOtaUiState?) {
        when (section?.stage) {
            FamilyOtaStage.INSTALLING, FamilyOtaStage.RECONNECTING -> IosStatusPresence.updateProgress(section.progress)
            FamilyOtaStage.SUCCEEDED -> IosStatusPresence.updateEnded(IosStatusPresence.UpdateEnd.INSTALLED)
            FamilyOtaStage.FAILED -> IosStatusPresence.updateEnded(
                if (section.detail == FirmwareUpdater.UNCONFIRMED) IosStatusPresence.UpdateEnd.SENT else IosStatusPresence.UpdateEnd.FAILED,
            )
            else -> IosStatusPresence.updateEnded(null)
        }
    }

    override val audioBusy: Boolean
        get() = app.assistantBusy || IosRecordingGuard.isRecording || IosGlassesVoiceStream.isCapturing ||
            app.dashboard.isVideoRecording || app.dashboard.isAudioRecording

    override val isInForeground: Boolean
        get() = UIApplication.sharedApplication.applicationState == UIApplicationState.UIApplicationStateActive

    private var background: IosBackgroundExecution.Task? = null
    private var keptAwake = false

    override fun holdAwake(on: Boolean) {
        val application = UIApplication.sharedApplication
        if (on) {
            keptAwake = application.idleTimerDisabled
            application.idleTimerDisabled = true
            background = IosBackgroundExecution.begin("Firmware update")
        } else {
            application.idleTimerDisabled = keptAwake
            background?.let { IosBackgroundExecution.end(it, "finished") }
            background = null
        }
    }

    override fun notice(message: String) = app.updateDashboard { it.copy(agentLastError = message) }

    override suspend fun pickDocument(): PickedDocument? = IosCustomizationFiles.pick()?.let(IosCustomizationFiles::read)

    override fun readBundle(document: PickedDocument): CustomFirmwareBundle = CustomFirmwareBundleFormat.read(
        document.name,
        document.bytes,
        unzip = { CustomFirmwareBundleFormat.unzip(it, IosZlibInflater) },
        sha256Hex = ::sha256Hex,
    )

    override fun sha256Hex(bytes: ByteArray): String = IosFamilyOtaDigests.sha256(bytes).toHexText()

    override fun log(event: String, fields: Map<String, String>) {
        PlatformLogger.i(TAG, "$event: $fields")
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, event, fields)
    }

    companion object {
        private const val TAG = "IosFamilyOta"
        private const val KEY_RUNNING = "running_update"
        private const val REFRESH_MS = 2_000L

        /** The app's updater, for the customization card. */
        var current: IosFamilyOta? = null
            private set

        private val testFamily by lazy {
            IosFirmwareUpdates.testFamily(Platform.isDebugBinary, NSProcessInfo.processInfo.arguments.map { it.toString() })
        }

        private val wifiTestFamily by lazy {
            IosFirmwareUpdates.wifiTestFamily(Platform.isDebugBinary, NSProcessInfo.processInfo.arguments.map { it.toString() })
        }

        fun canInstallWifi(family: CustomizationFamily): Boolean = IosFirmwareUpdates.canInstallWifi(family, wifiTestFamily)

        fun canInstall(family: CustomizationFamily): Boolean = IosFirmwareUpdates.canInstall(family, testFamily)
    }
}

/**
 * TuneBuds firmware: Android's shared [TuneBudsFota] on a session of its own over [IosFamilyOtaLink], because image data
 * is sent without confirmations and would be lost on a link that does not wait for room. Only a customer's build can be
 * installed, as on Android; there is no update server.
 */
internal class IosTuneBudsOta(
    private val bleManager: IosBleManager,
    private val glasses: IosTuneBudsSession,
    private val isLinked: () -> Boolean,
) : FirmwareInstaller {
    override val family = CustomizationFamily.TUNEBUDS
    override val findsUpdates = false

    override fun isConnected(): Boolean = isLinked()

    /** Null for glasses paired before the app kept it: they must be paired again. */
    fun classicAddress(): String? = bleManager.connectedDeviceMac.value?.let(IosTuneBudsAdvert::classicAddress)

    override fun knownGlasses(): FamilyGlassesFirmware {
        val state = glasses.state.value
        return FamilyGlassesFirmware(
            family = family,
            modelCode = state.model,
            firmwareVersion = state.firmwareVersion,
            batteryPercent = state.batteryPercent,
            identity = GlassesIdentity(
                deviceModelCode = bleManager.connectedDeviceMac.value?.let(IosTuneBudsAdvert::projectId),
                modelString = GlassesIdentity.modelString(state.model),
                cameraVersion = GlassesIdentity.version(state.coprocessorVersion),
                coprocessor = GlassesIdentity.tuneBudsCoprocessor(state.cameraCoprocessorType),
            ),
        )
    }

    override suspend fun readGlasses(): FamilyGlassesFirmware? {
        if (!isConnected()) return null
        val problem = glasses.run("TuneBuds firmware version") {
            requestVersion()
            requestBattery()
        }
        return if (problem == null) knownGlasses() else null
    }

    override suspend fun findUpdate(glasses: FamilyGlassesFirmware): FoundFirmware? = null

    override suspend fun download(found: FoundFirmware, onProgress: (Int?) -> Unit): FirmwareCandidate =
        error("TuneBuds have no update server")

    override fun check(candidate: FirmwareCandidate, glasses: FamilyGlassesFirmware): FirmwareCheck = when {
        candidate.baseFirmwareVersion == null -> FirmwareCheck.Refused("The firmware file does not say which firmware it was built for.")
        else -> FamilyFirmwareRules.check(candidate, glasses)
    }

    override suspend fun install(
        candidate: FirmwareCandidate,
        targetVersion: String?,
        glasses: FamilyGlassesFirmware,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): FirmwareInstallOutcome {
        val identifier = bleManager.connectedDeviceMac.value ?: return FirmwareInstallOutcome.Failed("The glasses are not connected.")
        val link = IosFamilyOtaLink(SERVICE_UUID, IosTuneBudsSession.WRITE_UUID, IosTuneBudsSession.NOTIFY_UUID)
        if (!link.open(identifier, OPEN_TIMEOUT_MS)) return FirmwareInstallOutcome.Failed("The glasses did not open their update channel.")
        val session = TuneBudsSession(object : TuneBudsTransport {
            override val isConnected: Boolean get() = link.isOpen
            override val maxWriteLength: Int get() = link.maxWriteLength
            override suspend fun write(packet: ByteArray) = check(link.write(packet)) { "The Bluetooth link was lost" }
        })
        link.onBytes = session::onBytesReceived
        val outcome = try {
            // Agrees the packet size; the rest of the status read may fail.
            runCatching { session.initialize() }.onFailure { if (it is CancellationException) throw it }
            if (session.state.value.firmwareVersion != glasses.firmwareVersion) {
                return FirmwareInstallOutcome.Failed("The glasses did not confirm their firmware version. Nothing was sent.")
            }
            send(session, candidate.image, targetVersion ?: glasses.firmwareVersion ?: "0", cancelRequested, onEvent)
        } finally {
            link.close()
        }
        return when (outcome) {
            null -> FirmwareInstallOutcome.Cancelled
            is TuneBudsFota.Outcome.Failed -> FirmwareInstallOutcome.Failed("The update failed: ${outcome.message}")
            TuneBudsFota.Outcome.Finished -> {
                onEvent(FamilyOtaEvent.Reconnecting("The glasses verified the firmware and restart with it…"))
                confirm(identifier, targetVersion)
            }
        }
    }

    /** Null when the user stopped it: the glasses keep the received blocks and their old firmware. */
    private suspend fun send(
        session: TuneBudsSession,
        image: ByteArray,
        version: String,
        cancelRequested: () -> Boolean,
        onEvent: (FamilyOtaEvent) -> Unit,
    ): TuneBudsFota.Outcome? = coroutineScope {
        var lastPercent = -1
        val push = async {
            runCatching {
                TuneBudsFota(session).push(image, IosFamilyOtaDigests.md5(image).copyOf(4), TuneBudsFota.versionCode(version)) { sent, total ->
                    val percent = (sent * 100 / total.coerceAtLeast(1)).toInt()
                    if (percent != lastPercent) {
                        lastPercent = percent
                        onEvent(FamilyOtaEvent.Installing(percent, cancelable = true, detail = "Sending the firmware to the glasses…"))
                    }
                }
            }.getOrElse { error ->
                if (error is CancellationException) throw error
                TuneBudsFota.Outcome.Failed(error.message ?: "the link was lost")
            }
        }
        val watcher = launch {
            while (!cancelRequested()) delay(CANCEL_POLL_MS)
            push.cancel()
        }
        try {
            push.await()
        } catch (cancelled: CancellationException) {
            if (!cancelRequested()) throw cancelled
            null
        } finally {
            watcher.cancel()
        }
    }

    private suspend fun confirm(identifier: String, targetVersion: String?): FirmwareInstallOutcome {
        withTimeoutOrNull(RESTART_TIMEOUT_MS) { while (bleManager.isConnected()) delay(500L) }
        val reported = withTimeoutOrNull(RECONNECT_TIMEOUT_MS) {
            while (!bleManager.isConnected()) {
                runCatching { withTimeoutOrNull(CONNECT_TIMEOUT_MS) { bleManager.connect(identifier) } }
                delay(1_000L)
            }
            var version: String? = null
            while (version == null) {
                delay(2_000L)
                version = readGlasses()?.firmwareVersion
            }
            version
        }
        if (!bleManager.isConnected()) bleManager.keepConnected(identifier)
        return when {
            reported == null -> FirmwareInstallOutcome.Unconfirmed
            targetVersion == null || FamilyFirmwareRules.compareVersions(reported, targetVersion) == 0 -> FirmwareInstallOutcome.Installed(reported)
            else -> FirmwareInstallOutcome.Failed("The glasses still report firmware $reported, not $targetVersion.")
        }
    }

    private companion object {
        /** AB Mate's Bluetooth LE service. */
        const val SERVICE_UUID = "FDB3"
        const val OPEN_TIMEOUT_MS = 12_000L
        const val CANCEL_POLL_MS = 300L
        const val RESTART_TIMEOUT_MS = 15_000L
        const val RECONNECT_TIMEOUT_MS = 90_000L
        const val CONNECT_TIMEOUT_MS = 20_000L
    }
}

/**
 * What TuneBuds say only in their advert: the project id (their model) and the unit's classic Bluetooth address, which
 * a custom build is tied to. Kept from the pairing scan (Android: TuneBudsManager.rememberAdvertisedProjectId).
 */
internal object IosTuneBudsAdvert {
    private val preferences = createPlatformPreferences("cyanbridge_tunebuds")
    private val scanned = mutableMapOf<String, ByteArray>()

    fun onScanned(identifier: String, manufacturerData: Map<Int, ByteArray>) {
        manufacturerData[TuneBudsProtocol.PROJECT_ADVERT_COMPANY_ID]?.let { scanned[identifier] = it }
    }

    /** The glasses [identifier] were paired as TuneBuds. */
    fun onPaired(identifier: String) {
        val advert = scanned[identifier] ?: return
        TuneBudsProtocol.projectIdFromAdvert(advert)?.let { preferences.putString("project_$identifier", it) }
        UnitMac.fromTuneBudsAdvert(advert)?.let { preferences.putString("address_$identifier", it) }
    }

    fun projectId(identifier: String): String? = GlassesIdentity.modelCode(preferences.getString("project_$identifier", ""))

    fun classicAddress(identifier: String): String? = UnitMac.normalize(preferences.getString("address_$identifier", ""))
}
