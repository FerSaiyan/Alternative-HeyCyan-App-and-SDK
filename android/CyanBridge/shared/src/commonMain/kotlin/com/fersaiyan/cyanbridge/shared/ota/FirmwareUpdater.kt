package com.fersaiyan.cyanbridge.shared.ota

import com.fersaiyan.cyanbridge.customization.CustomFirmwareBundle
import com.fersaiyan.cyanbridge.customization.CustomFirmwareBundleFormat
import com.fersaiyan.cyanbridge.ota.isExactFirmwareBaseMatch
import com.fersaiyan.cyanbridge.shared.customization.CustomizationFamily
import com.fersaiyan.cyanbridge.shared.customization.GlassesFirmwareInfo
import com.fersaiyan.cyanbridge.shared.customization.PickedDocument
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueBundlePart
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueBundleSequence
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevuePartOutcome
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyFirmwareRules
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyGlassesFirmware
import com.fersaiyan.cyanbridge.shared.devices.firmware.FamilyOtaBlocker
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareBatteryRule
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCandidate
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareCheck
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareOrigin
import com.fersaiyan.cyanbridge.shared.glasses.FamilyFirmwareCommand
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaEvent
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaMachine
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaOffer
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaStage
import com.fersaiyan.cyanbridge.shared.glasses.FamilyOtaUiState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionLease
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateProblem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** What [FirmwareUpdater] needs from the iPhone app. Main thread only, like the updater. */
interface FirmwareUpdateHost {
    var section: FamilyOtaUiState?

    /** A question, Gemini Live, or a recording on the phone or the glasses is running. */
    val audioBusy: Boolean

    /** The app is in front: an update is never started from the background. */
    val isInForeground: Boolean

    /** Keeps the screen on and asks iOS for background time while an update runs. */
    fun holdAwake(on: Boolean)
    fun notice(message: String)
    suspend fun pickDocument(): PickedDocument?
    fun readBundle(document: PickedDocument): CustomFirmwareBundle
    fun sha256Hex(bytes: ByteArray): String

    /** Survives the app being ended: the family whose transfer is running, or null. */
    var interruptedUpdate: CustomizationFamily?
    fun log(event: String, fields: Map<String, String>)
}

/**
 * The firmware section on the iPhone (Android: FamilyOtaCoordinator and OtaCoordinator), for every family. It holds the
 * [GlassesSession.OTA] lease while it works, which also keeps the automatic reconnect off, and refuses to start while
 * anything else uses the glasses. [canInstall] is the per-family gate ([IosFirmwareUpdates]); with it off, updates are
 * only looked up and nothing is ever sent, except a found update where [canInstallOffer] allows it.
 */
class FirmwareUpdater(
    private val host: FirmwareUpdateHost,
    private val scope: CoroutineScope,
    installers: List<FirmwareInstaller>,
    /** The gate of the Wi-Fi chip's part ([IosFirmwareUpdates.canInstallWifi]). */
    private val canInstallWifi: (CustomizationFamily) -> Boolean = { false },
    /** The gate of an update [FirmwareInstaller.findUpdate] found ([IosFirmwareUpdates.canInstallOffer]). */
    private val canInstallOffer: (CustomizationFamily) -> Boolean = { false },
    private val canInstall: (CustomizationFamily) -> Boolean,
) {
    private val installers = installers.associateBy { it.family }
    private var job: Job? = null
    private var lease: GlassesSessionLease? = null
    private var cancelRequested = false
    private var found: FoundFirmware? = null

    /** Family whose transfer was cut off by the end of the app; told once its section shows. */
    private var interrupted: CustomizationFamily? = host.interruptedUpdate.also { host.interruptedUpdate = null }

    val isActive: Boolean get() = job?.isActive == true

    private fun installer(): FirmwareInstaller? = host.section?.let { installers[it.family] }

    fun onCommand(command: FamilyFirmwareCommand) {
        val installer = installer() ?: return
        when (command) {
            FamilyFirmwareCommand.CHECK_OFFICIAL -> check(installer)
            FamilyFirmwareCommand.INSTALL_OFFICIAL -> installFound(installer)
            FamilyFirmwareCommand.INSTALL_FILE -> pickAndInstall(installer)
            FamilyFirmwareCommand.DISMISS -> dispatch(installer.family, FamilyOtaEvent.Dismissed)
        }
    }

    /** Before the transfer the work just stops; during it, only where that keeps the installed firmware. */
    fun cancel(): Boolean {
        if (!isActive) return false
        val section = host.section
        when (section?.stage) {
            FamilyOtaStage.INSTALLING, FamilyOtaStage.RECONNECTING -> {
                cancelRequested = true
                if (!section.installCancelable) {
                    host.notice("This update cannot be stopped safely now. Keep the glasses on until it finishes.")
                }
            }
            else -> job?.cancel()
        }
        return true
    }

    /** The glasses disconnected or others were chosen: an offer for them is void. */
    fun onGlassesChanged() {
        if (isActive) return
        found = null
        val section = host.section ?: return
        if (section.stage == FamilyOtaStage.UPDATE_AVAILABLE || section.stage == FamilyOtaStage.UP_TO_DATE) {
            dispatch(section.family, FamilyOtaEvent.Dismissed)
        }
        refresh()
    }

    /** Current facts and blockers; asks the glasses nothing. */
    fun refresh() {
        val installer = installer() ?: return
        val known = installer.knownGlasses()
        publish(known, blockersFor(installer, install = canInstall(installer.family)))
        if (interrupted == installer.family && !isActive) {
            interrupted = null
            dispatch(installer.family, FamilyOtaEvent.Preparing(""))
            dispatch(
                installer.family,
                FamilyOtaEvent.Failed("CyanBridge was closed during the update. Reconnect the glasses and check their firmware version before anything else."),
            )
        }
    }

    /** A custom build picked on the customization card. Returns why it cannot start, or null once it runs. */
    fun installPicked(document: PickedDocument): String? {
        val installer = installer() ?: return "Connect the glasses to update their firmware."
        if (!canInstall(installer.family)) return NOT_ON_IPHONE
        refusal(installer, install = true)?.let { return it }
        installDocument(installer, document)
        return null
    }

    private fun check(installer: FirmwareInstaller) {
        if (!installer.findsUpdates || !begin(installer, install = false)) return
        found = null
        dispatch(installer.family, FamilyOtaEvent.CheckStarted)
        run(installer) {
            val glasses = read(installer)
            val update = installer.findUpdate(glasses)
            found = update
            dispatch(
                installer.family,
                FamilyOtaEvent.CheckFinished(
                    update?.let { FamilyOtaOffer(it.version, it.includesWifiPart) },
                    detail = update?.detail ?: "Checked for ${glasses.modelCode ?: installer.family.label}, firmware ${glasses.firmwareVersion}.",
                ),
            )
        }
    }

    /**
     * Installs [update], which the user just accepted. False when it cannot start (the reason was shown); else
     * [onFinished] gets the section as the work left it.
     */
    fun installOffered(update: FoundFirmware, onFinished: (FamilyOtaUiState?) -> Unit): Boolean {
        val installer = installer()?.takeIf { it.family == update.glasses.family } ?: return false
        if (isActive) return false
        found = update
        installFound(installer)
        val work = job?.takeIf { isActive } ?: return false
        work.invokeOnCompletion { onFinished(host.section) }
        return true
    }

    private fun installFound(installer: FirmwareInstaller) {
        val update = found?.takeIf { it.glasses.family == installer.family } ?: return
        if (!begin(installer, install = true, offer = true)) return
        dispatch(installer.family, FamilyOtaEvent.Preparing("Reading the glasses…"))
        run(installer) {
            val glasses = readForInstall(installer)
            if (!sameModel(glasses, update.glasses) || !isExactFirmwareBaseMatch(update.glasses.firmwareVersion.orEmpty(), glasses.firmwareVersion.orEmpty())) {
                throw FirmwareUpdateException("Other glasses are connected now. Check for updates again.")
            }
            dispatch(installer.family, FamilyOtaEvent.Downloading(0))
            val candidate = installer.download(update) { dispatch(installer.family, FamilyOtaEvent.Downloading(it)) }
            dispatch(installer.family, FamilyOtaEvent.Validating)
            transfer(installer, candidate, glasses)
        }
    }

    private fun pickAndInstall(installer: FirmwareInstaller) {
        if (isActive || !allowed(installer)) return
        refusal(installer, install = true)?.let { return host.notice(it) }
        scope.launch {
            val document = host.pickDocument() ?: return@launch
            if (installer() === installer) installDocument(installer, document)
        }
    }

    private fun installDocument(installer: FirmwareInstaller, document: PickedDocument) {
        if (!begin(installer, install = true)) return
        dispatch(installer.family, FamilyOtaEvent.Preparing("Reading the firmware file…"))
        run(installer) {
            val bundle = try {
                host.readBundle(document)
            } catch (error: IllegalArgumentException) {
                throw FirmwareUpdateException(error.message ?: "This is not a firmware file CyanBridge can install.")
            }
            dispatch(installer.family, FamilyOtaEvent.Validating)
            if (bundle.cameraFile != null || !bundle.wifiUnchanged) {
                installParts(installer, bundle, document)
            } else {
                val glasses = readForInstall(installer)
                transfer(installer, candidate(bundle, document, glasses), glasses)
            }
        }
    }

    /** The bundle rules both platforms share, and the parts the iPhone cannot install. */
    private fun candidate(bundle: CustomFirmwareBundle, document: PickedDocument, glasses: FamilyGlassesFirmware): FirmwareCandidate {
        if (bundle.family != glasses.family) {
            CustomFirmwareBundleFormat.mismatch(bundle, glasses.toFirmwareInfo())?.let { throw FirmwareUpdateException(it) }
        }
        CustomFirmwareBundleFormat.mismatch(bundle, glasses.toFirmwareInfo())?.let { throw FirmwareUpdateException(it) }
        val model = bundle.baseModelCode
        val reported = glasses.identity?.deviceModelCode ?: glasses.modelCode
        if (model != null && !same(model, reported)) {
            throw FirmwareUpdateException("This firmware is for model $model, but these glasses are ${reported ?: "of an unknown model"}.")
        }
        val image = bundle.requireBle()
        val packed = document.name.endsWith(".zip", ignoreCase = true) || CustomFirmwareBundleFormat.isZip(document.bytes)
        return FirmwareCandidate(
            family = bundle.family,
            fileName = image.name,
            image = image.bytes,
            sha256 = host.sha256Hex(image.bytes),
            origin = if (packed) FirmwareOrigin.BUNDLE else FirmwareOrigin.FILE,
            baseFirmwareVersion = bundle.baseBleFirmwareVersion,
            targetVersion = bundle.firmwareVersion,
        )
    }

    /**
     * A build that also changes the Wi-Fi chip, part by part in Android's order: HeyCyan's Wi-Fi chip first, EyeVue as its
     * build says. Every part is checked against freshly read glasses, and the first one that does not finish ends it all.
     */
    private suspend fun installParts(installer: FirmwareInstaller, bundle: CustomFirmwareBundle, document: PickedDocument) {
        val family = installer.family
        val wifi = installer.wifiPart?.takeIf { canInstallWifi(family) }
            ?: throw FirmwareUpdateException("This firmware also changes the camera (Wi-Fi) chip. Install it with CyanBridge on an Android phone.")
        val first = readForInstall(installer)
        // Both parts must fit before the first one is sent.
        val ble = if (bundle.ble != null) candidate(bundle, document, first) else null
        ble?.let { (installer.check(it, first) as? FirmwareCheck.Refused)?.let { no -> throw FirmwareUpdateException(no.reason) } }
        if (ble == null) CustomFirmwareBundleFormat.mismatch(bundle, first.toFirmwareInfo())?.let { throw FirmwareUpdateException(it) }
        val part = wifiPart(bundle)
        val order = bundle.eyevueOrder.ifEmpty { listOfNotNull(EyevueBundlePart.CAMERA, EyevueBundlePart.BLUETOOTH.takeIf { ble != null }) }
        var version = first.firmwareVersion.orEmpty()
        val outcome = EyevueBundleSequence.run(order) { step ->
            // The part before may have restarted the glasses.
            val glasses = readForInstall(installer)
            refusal(installer, install = true, ownWork = true)?.let { throw FirmwareUpdateException(it) }
            when (step) {
                EyevueBundlePart.CAMERA -> sendWifiPart(wifi, part, glasses)
                EyevueBundlePart.BLUETOOTH -> when (val sent = send(installer, checkNotNull(ble), glasses)) {
                    is FirmwareInstallOutcome.Installed -> EyevuePartOutcome.Done("The glasses run firmware ${sent.version}.").also { version = sent.version }
                    FirmwareInstallOutcome.Unconfirmed -> EyevuePartOutcome.Failed(UNCONFIRMED)
                    is FirmwareInstallOutcome.Failed -> EyevuePartOutcome.Failed(sent.detail)
                    FirmwareInstallOutcome.Cancelled -> EyevuePartOutcome.Cancelled
                }
            }
        }
        dispatch(
            family,
            when {
                outcome.success -> FamilyOtaEvent.Succeeded(version, outcome.message)
                outcome.cancelled -> FamilyOtaEvent.Cancelled(outcome.message)
                else -> FamilyOtaEvent.Failed(outcome.message)
            },
        )
    }

    /** The Wi-Fi image: in the build, or picked after it when the build only names it (HeyCyan). */
    private suspend fun wifiPart(bundle: CustomFirmwareBundle): WifiFirmwarePart {
        bundle.cameraFile?.let { file ->
            val spec = bundle.cameraSpec ?: throw FirmwareUpdateException("The firmware does not say which camera it is for, so it will not be installed.")
            return WifiFirmwarePart(bundle.family, file.name, file.bytes, host.sha256Hex(file.bytes), spec, bundle.cameraVersionAfter)
        }
        bundle.wifi?.let { file -> return WifiFirmwarePart(bundle.family, file.name, file.bytes, host.sha256Hex(file.bytes)) }
        val named = bundle.wifiCatalog ?: throw FirmwareUpdateException("The firmware file has no Wi-Fi part.")
        host.notice("Now choose the Wi-Fi .swu file that came with this firmware.")
        val picked = host.pickDocument() ?: throw FirmwareUpdateException("The Wi-Fi .swu file is needed too. Nothing was sent.")
        if (picked.bytes.size.toLong() != named.size || !host.sha256Hex(picked.bytes).equals(named.sha256, ignoreCase = true)) {
            throw FirmwareUpdateException("This is not the Wi-Fi file that belongs to this firmware. Nothing was sent.")
        }
        return WifiFirmwarePart(bundle.family, picked.name, picked.bytes, named.sha256)
    }

    private suspend fun sendWifiPart(wifi: WifiPartInstaller, part: WifiFirmwarePart, glasses: FamilyGlassesFirmware): EyevuePartOutcome {
        val fields = mapOf(
            "family" to part.family.wire,
            "model" to glasses.modelCode.orEmpty(),
            "from" to glasses.identity?.cameraVersion.orEmpty(),
            "bytes" to part.image.size.toString(),
            "sha256" to part.sha256,
        )
        host.log("wifi firmware update started", fields)
        host.interruptedUpdate = part.family
        val outcome = try {
            wifi.install(part, glasses, { cancelRequested }) { dispatch(part.family, it) }
        } finally {
            host.interruptedUpdate = null
        }
        host.log("wifi firmware update ended", fields + ("result" to if (outcome is WifiPartOutcome.Failed) outcome.message else outcome.toString()))
        return when (outcome) {
            WifiPartOutcome.Installed -> EyevuePartOutcome.Done("The Wi-Fi part is installed.")
            is WifiPartOutcome.Failed -> EyevuePartOutcome.Failed(outcome.message)
            WifiPartOutcome.Cancelled -> EyevuePartOutcome.Cancelled
        }
    }

    private suspend fun transfer(installer: FirmwareInstaller, candidate: FirmwareCandidate, glasses: FamilyGlassesFirmware) {
        val family = installer.family
        val outcome = send(installer, candidate, glasses)
        dispatch(
            family,
            when (outcome) {
                // The section shows the main chip's version.
                is FirmwareInstallOutcome.Installed -> FamilyOtaEvent.Succeeded(
                    outcome.version.takeUnless { candidate.cameraChip },
                    "Installed. The glasses restarted with firmware ${outcome.version}.",
                )
                FirmwareInstallOutcome.Unconfirmed -> FamilyOtaEvent.Failed(UNCONFIRMED)
                is FirmwareInstallOutcome.Failed -> FamilyOtaEvent.Failed(outcome.detail)
                FirmwareInstallOutcome.Cancelled -> FamilyOtaEvent.Cancelled("Stopped. The glasses keep the firmware they had.")
            },
        )
    }

    /** Checks [candidate] against [glasses] once more and sends it. */
    private suspend fun send(installer: FirmwareInstaller, candidate: FirmwareCandidate, glasses: FamilyGlassesFirmware): FirmwareInstallOutcome {
        val family = installer.family
        val check = installer.check(candidate, glasses)
        if (check is FirmwareCheck.Refused) throw FirmwareUpdateException(check.reason)
        val target = (check as FirmwareCheck.Accepted).targetVersion
        // Downloading and checking took a while: look again right before the first byte.
        requireBattery(installer.knownGlasses().batteryPercent ?: glasses.batteryPercent)
        refusal(installer, install = true, ownWork = true)?.let { throw FirmwareUpdateException(it) }
        val fields = mapOf(
            "family" to family.wire,
            "model" to glasses.modelCode.orEmpty(),
            "from" to glasses.firmwareVersion.orEmpty(),
            "to" to target.orEmpty(),
            "origin" to candidate.origin.name,
            "bytes" to candidate.image.size.toString(),
            "sha256" to candidate.sha256,
        )
        host.log("firmware update started", fields)
        host.interruptedUpdate = family
        dispatch(family, FamilyOtaEvent.Installing(null, cancelable = true, detail = "Starting the update on the glasses…"))
        val outcome = try {
            installer.install(candidate, target, glasses, { cancelRequested }) { dispatch(family, it) }
        } finally {
            host.interruptedUpdate = null
        }
        host.log("firmware update ended", fields + ("result" to outcome.toString()))
        return outcome
    }

    private suspend fun read(installer: FirmwareInstaller): FamilyGlassesFirmware {
        val glasses = installer.readGlasses()
            ?: throw FirmwareUpdateException("The glasses did not report their firmware. Reconnect them and try again.")
        publish(glasses, host.section?.blockers.orEmpty())
        if (glasses.firmwareVersion == null) throw FirmwareUpdateException("The glasses did not report their firmware version.")
        return glasses
    }

    private suspend fun readForInstall(installer: FirmwareInstaller): FamilyGlassesFirmware =
        read(installer).also { requireBattery(it.batteryPercent) }

    /** An unknown level refuses too, for every family. */
    private fun requireBattery(percent: Int?) {
        FirmwareBatteryRule.check(percent)?.let { throw FirmwareUpdateException(it, GlassesUpdateProblem.BATTERY) }
    }

    private fun allowed(installer: FirmwareInstaller, offer: Boolean = false): Boolean {
        if (canInstall(installer.family) || offer && canInstallOffer(installer.family)) return true
        host.notice(NOT_ON_IPHONE)
        return false
    }

    private fun begin(installer: FirmwareInstaller, install: Boolean, offer: Boolean = false): Boolean {
        if (isActive || (install && !allowed(installer, offer))) return false
        refusal(installer, install)?.let {
            publish(installer.knownGlasses(), blockersFor(installer, canInstall(installer.family)))
            host.notice(it)
            return false
        }
        lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.OTA) ?: run {
            host.notice("The glasses are busy. Try again in a moment.")
            return false
        }
        cancelRequested = false
        return true
    }

    private fun run(installer: FirmwareInstaller, block: suspend () -> Unit) {
        val family = installer.family
        host.holdAwake(true)
        job = scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                dispatch(family, FamilyOtaEvent.Cancelled("Stopped before anything was sent to the glasses."))
                throw cancelled
            } catch (error: Exception) {
                host.log("firmware update failed", mapOf("family" to family.wire, "error" to (error.message ?: error::class.simpleName.orEmpty())))
                dispatch(
                    family,
                    FamilyOtaEvent.Failed(
                        error.message ?: "The update failed.",
                        (error as? FirmwareUpdateException)?.problem ?: GlassesUpdateProblem.OTHER,
                    ),
                )
            } finally {
                lease?.let(GlassesSessionCoordinator::release)
                lease = null
                cancelRequested = false
                host.holdAwake(false)
            }
        }
        job?.invokeOnCompletion { refreshAfterWork() }
    }

    private fun refreshAfterWork() {
        val installer = installer() ?: return
        publish(installer.knownGlasses(), blockersFor(installer, canInstall(installer.family)))
    }

    /** Why nothing may start now, in Android's words; null when it may. */
    private fun refusal(installer: FirmwareInstaller, install: Boolean, ownWork: Boolean = false): String? {
        val blockers = blockersFor(installer, install, ownWork)
        return when {
            FamilyOtaBlocker.NOT_CONNECTED in blockers -> "Connect the glasses to update their firmware."
            FamilyOtaBlocker.BATTERY_LOW in blockers ->
                "Charge the glasses to at least ${FamilyFirmwareRules.minBatteryPercent(installer.family)}% first."
            FamilyOtaBlocker.GLASSES_BUSY in blockers -> "Stop the media sync or live preview first."
            FamilyOtaBlocker.AUDIO_BUSY in blockers -> "Wait until the voice question, Gemini Live or recording ends."
            install && !host.isInForeground -> "Keep CyanBridge open on the screen during the update."
            else -> null
        }
    }

    /** Looking up an update ([install] false) needs neither battery nor silence. */
    private fun blockersFor(installer: FirmwareInstaller, install: Boolean, ownWork: Boolean = false): Set<FamilyOtaBlocker> {
        val all = FamilyFirmwareRules.blockers(
            connected = installer.isConnected(),
            batteryPercent = installer.knownGlasses().batteryPercent,
            family = installer.family,
            glassesBusy = !ownWork && lease == null && GlassesSessionCoordinator.currentSession() != null,
            audioBusy = host.audioBusy,
        )
        return if (install) all else all - FamilyOtaBlocker.BATTERY_LOW - FamilyOtaBlocker.AUDIO_BUSY
    }

    private fun publish(glasses: FamilyGlassesFirmware, blockers: Set<FamilyOtaBlocker>) = dispatch(
        glasses.family,
        FamilyOtaEvent.Refreshed(glasses.firmwareVersion, glasses.modelCode, glasses.batteryPercent, blockers, glasses.identity),
    )

    private fun dispatch(family: CustomizationFamily, event: FamilyOtaEvent) {
        val section = host.section?.takeIf { it.family == family } ?: return
        val next = FamilyOtaMachine.reduce(section, event)
        if (next != section) host.section = next
    }

    /** Also for MoYoung glasses whose version names no model: the exact version is compared next to it. */
    private fun sameModel(a: FamilyGlassesFirmware, b: FamilyGlassesFirmware): Boolean =
        same(a.modelCode, b.modelCode) || (a.modelCode == null && b.modelCode == null)

    private fun same(a: String?, b: String?): Boolean =
        a != null && b != null && FamilyFirmwareRules.normalizeModel(a) == FamilyFirmwareRules.normalizeModel(b)

    companion object {
        const val NOT_ON_IPHONE = "This firmware cannot be installed from an iPhone yet. Use CyanBridge on an Android phone."
        const val UNCONFIRMED =
            "The firmware was sent, but the glasses are not back yet. Keep them switched on, reconnect them and check the firmware version. Do not send it again."

        internal fun FamilyGlassesFirmware.toFirmwareInfo() = GlassesFirmwareInfo(
            family = family,
            model = modelCode ?: family.label,
            bleHardwareVersion = modelCode ?: family.wire,
            bleFirmwareVersion = firmwareVersion ?: "unknown",
            wifiHardwareVersion = wifiHardwareVersion ?: identity?.coprocessor,
            wifiFirmwareVersion = identity?.cameraVersion,
            identity = identity ?: GlassesIdentity(),
        )
    }
}
