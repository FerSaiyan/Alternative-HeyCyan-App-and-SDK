package com.fersaiyan.cyanbridge.ota

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.media.sync.HeyCyanHotspotSync
import com.fersaiyan.cyanbridge.network.GlassesNetworkSessionCoordinator
import com.fersaiyan.cyanbridge.network.HeyCyanP2pLink
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateHub
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateProblem
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateStep
import com.fersaiyan.cyanbridge.shared.glasses.GlassesUpdateUiState
import com.fersaiyan.cyanbridge.shared.network.GlassesNetworkAddressing
import com.fersaiyan.cyanbridge.shared.network.GlassesWifiNotify
import com.fersaiyan.cyanbridge.shared.network.HeyCyanP2pPeerMatching
import com.fersaiyan.cyanbridge.shared.network.session.GlassesLinkClient
import com.fersaiyan.cyanbridge.shared.network.session.GlassesWifiErrorAction
import com.fersaiyan.cyanbridge.shared.network.session.GlassesWifiErrorContext
import com.fersaiyan.cyanbridge.shared.network.session.GlassesWifiErrorPolicy
import com.fersaiyan.cyanbridge.ui.wifi.p2p.WifiP2pManagerSingleton
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.DeviceManager
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.bigData.resp.GlassesDeviceNotifyListener
import com.oudmon.ble.base.communication.bigData.resp.GlassesDeviceNotifyRsp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface

enum class OtaTarget {
    V821_WIFI,
    JIELI_BLE,
}

enum class OtaState {
    IDLE,
    CHECKING_CONNECTION,
    ENTERING_OTA_MODE,
    STARTING_P2P,
    WAITING_BLE_IP,
    STARTING_HTTP_SERVER,
    SENDING_URL,
    DOWNLOADING,
    TEARING_DOWN_P2P,
    WAITING_FOR_FRESH_BLE,
    PREPARING_BLE_DFU,
    BLE_DFU_TRANSFERRING,
    VERIFYING_FIRMWARE,
    CANCELLING,
    COMPLETE,
    FAILED,
}

/** Readiness checkpoints required before the next OTA stage may use BLE. */
enum class OtaReadinessStage {
    AFTER_WIFI,
    AFTER_BLE,

    /** After a Bluetooth-only update: the Wi-Fi chip was not touched, so only the BLE versions are required. */
    AFTER_BLE_ONLY,
    ;

    val afterBleDfu: Boolean get() = this == AFTER_BLE || this == AFTER_BLE_ONLY
}

/**
 * Where an OTA that ended in [OtaState.FAILED] stopped. [CONFIRM]: the transfer finished but the glasses did not
 * reconnect and report their (new) version in time, so the update may well be installed (2026-12-06 field case).
 */
enum class OtaFailureStage {
    /** Refused before anything was sent: not enough glasses battery (FirmwareBatteryRule). */
    BATTERY,
    DOWNLOAD,
    TRANSFER,
    CONFIRM,
}

internal fun isWifiOtaModeReady(
    dataType: Int,
    glassWorkType: Int,
    otaStatus: Int,
): Boolean = dataType == 1 && glassWorkType == 5 && otaStatus == 1

internal fun isWifiOtaCompleteNotification(notifyType: Int, result: Int?): Boolean =
    notifyType == 0x07 && result == 1

internal fun isCombinedOtaFilenamePair(wifiFilename: String, bleFilename: String): Boolean =
    OtaTarget.V821_WIFI.isExpectedFirmwareFilename(wifiFilename) &&
        OtaTarget.JIELI_BLE.isExpectedFirmwareFilename(bleFilename)

data class OtaUiState(
    val state: OtaState = OtaState.IDLE,
    val detail: String = "",
    val progress: Int? = null,
    val error: String? = null,
    /** Percent of the image that is going to the glasses now. */
    val sent: Int? = null,
    /** The glasses have the camera image and write it. */
    val installing: Boolean = false,
    /** 1 or 2 when both chips are updated. */
    val part: Int? = null,
    /** With [OtaState.FAILED]: what the user can do about it. */
    val problem: GlassesUpdateProblem = GlassesUpdateProblem.OTHER,
    val failureStage: OtaFailureStage? = null,
) {
    /**
     * Stopping now keeps the firmware the glasses have. The camera chip installs by itself once it has the image; the
     * Bluetooth chip keeps running the old firmware until it verified the whole new one.
     */
    val canCancel: Boolean
        get() = when (state) {
            OtaState.CHECKING_CONNECTION, OtaState.ENTERING_OTA_MODE, OtaState.STARTING_P2P, OtaState.WAITING_BLE_IP,
            OtaState.STARTING_HTTP_SERVER, OtaState.SENDING_URL, OtaState.DOWNLOADING, OtaState.PREPARING_BLE_DFU -> !installing
            OtaState.BLE_DFU_TRANSFERRING -> sent != 100
            else -> false
        }
}

/** The glasses screen's card for this state; [batteryPercent] explains a refusal for too little battery. */
internal fun OtaUiState.updateCard(batteryPercent: Int? = null): GlassesUpdateUiState? {
    fun card(step: GlassesUpdateStep, percent: Int? = null) = GlassesUpdateUiState(step, percent, part = part, canCancel = canCancel)
    return when (state) {
        OtaState.IDLE -> null
        OtaState.CHECKING_CONNECTION, OtaState.ENTERING_OTA_MODE, OtaState.STARTING_P2P, OtaState.WAITING_BLE_IP,
        OtaState.STARTING_HTTP_SERVER, OtaState.SENDING_URL, OtaState.PREPARING_BLE_DFU -> card(GlassesUpdateStep.PREPARING)
        OtaState.DOWNLOADING ->
            if (installing) card(GlassesUpdateStep.INSTALLING).copy(installMinutes = CAMERA_INSTALL_MINUTES) else card(GlassesUpdateStep.SENDING, sent)
        OtaState.BLE_DFU_TRANSFERRING -> card(GlassesUpdateStep.SENDING, sent)
        OtaState.TEARING_DOWN_P2P, OtaState.WAITING_FOR_FRESH_BLE, OtaState.VERIFYING_FIRMWARE -> card(GlassesUpdateStep.CHECKING)
        OtaState.CANCELLING -> card(GlassesUpdateStep.STOPPING)
        OtaState.COMPLETE -> GlassesUpdateUiState(GlassesUpdateStep.DONE)
        OtaState.FAILED -> when (failureStage) {
            OtaFailureStage.CONFIRM -> GlassesUpdateUiState(GlassesUpdateStep.UNCONFIRMED)
            OtaFailureStage.BATTERY ->
                GlassesUpdateUiState(GlassesUpdateStep.FAILED, problem = GlassesUpdateProblem.BATTERY, batteryPercent = batteryPercent)
            else -> GlassesUpdateUiState(GlassesUpdateStep.FAILED, problem = problem)
        }
    }
}

/** What writing the camera image took on real glasses. */
private const val CAMERA_INSTALL_MINUTES = 3

/**
 * Orchestrates OTA firmware updates to the glasses.
 *
 * Combined flow (mirrors the official HeyCyan app):
 * 1. Verify BLE connection
 * 2. Flash the Wi-Fi SWU over P2P/HTTP and require notify 0x07/result 1
 * 3. Tear down P2P and restore the phone's default route while retaining the lease
 * 4. Re-read BLE/device info, then run the verified JieLi DFU sequence
 * 5. Clear stale BLE firmware state, reconnect, and require a fresh final read
 *
 * One per process ([shared]): an update outlives the screen that started it, and the next screen shows it.
 */
class OtaManager private constructor(
    private val context: Context,
) {
    private val _uiState = MutableStateFlow(OtaUiState())
    val uiState: StateFlow<OtaUiState> = _uiState

    private var httpServer: OtaHttpServer? = null
    private var bleDfuManager: BleDfuManager? = null
    private var otaJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var p2pLink: HeyCyanP2pLink? = null
    private var otaNotifyListener: GlassesDeviceNotifyListener? = null
    private var otaNotifyRegistered = false
    private var otaWakeLock: PowerManager.WakeLock? = null
    private var cleanupInProgress = false
    private var cleanupCompletion: CompletableDeferred<Unit>? = null
    private var retainSessionAfterCleanup = false
    private var resetUiAfterCleanup = false
    @Volatile private var sessionFinishNotified = true
    private var onSessionFinished: () -> Unit = {}

    @Volatile
    private var bleIpReceived: String? = null

    @Volatile
    private var p2pConnected = false

    @Volatile
    private var p2pInfo: WifiP2pInfo? = null

    @Volatile
    private var otaComplete = false

    @Volatile
    private var otaFailed = false

    @Volatile
    private var awaitingFreshBleReadiness = false

    /** Where the last OTA that ended in [OtaState.FAILED] stopped; null after a success or before any failure. */
    @Volatile
    var failureStage: OtaFailureStage? = null
        private set

    /** 1 or 2 while both chips are updated. */
    private var part: Int? = null

    /** Percent of the camera image the glasses report as received; null outside of that transfer. */
    @Volatile
    private var cameraImageSent: Int? = null

    /** The glasses have the whole camera image: they install it whatever the phone does. Stays until the next part. */
    @Volatile
    private var installing = false

    /** Includes the cleanup/recovery window after the coroutine's transport work ends. */
    val isActive: Boolean get() = otaJob?.isActive == true || !sessionFinishNotified

    val isAwaitingFreshBleReadiness: Boolean get() = awaitingFreshBleReadiness

    /**
     * Start the official combined order: Wi-Fi SWU, then BLE/JieLi BIN. With no [wifiFirmwareFile] (a custom build that
     * changes nothing on the Wi-Fi chip) only the BLE stage runs and the glasses keep their installed Wi-Fi firmware.
     * With no [bleFirmwareFile] only the Wi-Fi stage runs and the Bluetooth chip is not written.
     */
    fun startCombinedOta(
        wifiFirmwareFile: File?,
        bleFirmwareFile: File?,
        awaitFreshBleReadiness: suspend (OtaReadinessStage) -> Boolean,
        /** Why the glasses battery does not allow an update (FirmwareBatteryRule); null when it does. */
        batteryRefusal: suspend () -> String? = { null },
        onSessionFinished: () -> Unit,
    ) {
        if (isActive) {
            Log.w(TAG, "OTA already in progress")
            return
        }
        sessionFinishNotified = false
        failureStage = null
        part = if (wifiFirmwareFile != null && bleFirmwareFile != null) 1 else null
        cameraImageSent = null
        installing = false
        cleanupInProgress = false
        cleanupCompletion = null
        retainSessionAfterCleanup = false
        resetUiAfterCleanup = false
        this.onSessionFinished = onSessionFinished
        val invalidPairMessage = when {
            bleFirmwareFile == null -> validateWifiOnly(wifiFirmwareFile)
            wifiFirmwareFile == null -> validateBleOnly(bleFirmwareFile)
            else -> validateFirmwarePair(wifiFirmwareFile, bleFirmwareFile)
        }
        if (invalidPairMessage != null) {
            Log.e(TAG, invalidPairMessage)
            updateState(OtaState.FAILED, error = invalidPairMessage)
            cleanup()
            return
        }
        acquireOtaWakeLock()
        FirmwareUpdateService.begin(context, this)
        // Asking for the battery comes first and has no state of its own.
        GlassesUpdateHub.publish(GlassesUpdateUiState(GlassesUpdateStep.PREPARING, part = part, canCancel = true))
        otaJob = scope.launch {
            try {
                // Before anything is sent: HeyCyan firmware does not refuse a low-battery update itself.
                batteryRefusal()?.let { reason ->
                    failureStage = OtaFailureStage.BATTERY
                    updateState(OtaState.FAILED, error = reason)
                    return@launch
                }
                if (wifiFirmwareFile != null) {
                    com.fersaiyan.cyanbridge.glasses.HeyCyanCameraVersions.forget(context)
                    val wifiSucceeded = runWifiOta(wifiFirmwareFile)
                    if (!wifiSucceeded) {
                        if (failureStage == null) failureStage = OtaFailureStage.TRANSFER
                        return@launch
                    }

                    // Do not let a BLE reconnect or another command race the P2P teardown.
                    updateState(
                        OtaState.TEARING_DOWN_P2P,
                        if (bleFirmwareFile == null) "Camera chip updated. Closing the Wi-Fi link..." else "Stage 1/2 complete. Tearing down Wi-Fi Direct before BLE DFU...",
                        progress = if (bleFirmwareFile == null) 100 else 50,
                    )
                    awaitingFreshBleReadiness = true
                    cleanupWifiTransportForNextStage()
                    ensureActive()

                    updateState(
                        OtaState.WAITING_FOR_FRESH_BLE,
                        if (bleFirmwareFile == null) "Camera chip updated. Reading its new version..." else "Stage 1/2 complete. Waiting for a fresh BLE/device-info read...",
                        progress = if (bleFirmwareFile == null) 100 else 50,
                    )
                    if (!awaitFreshBleReadiness(OtaReadinessStage.AFTER_WIFI)) {
                        failureStage = if (bleFirmwareFile == null) OtaFailureStage.CONFIRM else OtaFailureStage.TRANSFER
                        updateState(
                            OtaState.FAILED,
                            error = "Could not establish a fresh BLE/device-info session after Wi-Fi OTA",
                        )
                        return@launch
                    }
                    awaitingFreshBleReadiness = false
                }
                if (bleFirmwareFile == null) {
                    updateState(OtaState.COMPLETE, "Camera chip update complete. The Bluetooth firmware was not changed.", progress = 100)
                    return@launch
                }

                if (part != null) part = 2
                installing = false
                updateState(
                    OtaState.PREPARING_BLE_DFU,
                    if (wifiFirmwareFile != null) "Stage 2/2: preparing the BLE/JieLi firmware transfer..."
                    else "Bluetooth-only update: preparing the BLE/JieLi firmware transfer (Wi-Fi firmware unchanged)...",
                    progress = if (wifiFirmwareFile != null) 50 else 0,
                )
                val bleSucceeded = runBleDfu(bleFirmwareFile)
                if (!bleSucceeded) return@launch

                // The official app clears its BLE firmware cache, disconnects, and only then
                // considers the update ready. Do not report a pair success before that read.
                awaitingFreshBleReadiness = true
                updateState(
                    OtaState.VERIFYING_FIRMWARE,
                    if (wifiFirmwareFile != null) "Stage 2/2 complete. Reconnecting and verifying both firmware components..."
                    else "Bluetooth transfer complete. Waiting for the glasses to restart and report the new version...",
                    progress = 100,
                )
                val afterBle = if (wifiFirmwareFile != null) OtaReadinessStage.AFTER_BLE else OtaReadinessStage.AFTER_BLE_ONLY
                if (!awaitFreshBleReadiness(afterBle)) {
                    failureStage = OtaFailureStage.CONFIRM
                    updateState(
                        OtaState.FAILED,
                        error = "BLE DFU completed, but fresh post-update device info was unavailable",
                    )
                    return@launch
                }
                awaitingFreshBleReadiness = false
                updateState(
                    OtaState.COMPLETE,
                    if (wifiFirmwareFile != null) "Combined OTA complete. Both firmware components are ready."
                    else "Bluetooth update complete. The Wi-Fi firmware was not changed.",
                )
            } catch (error: CancellationException) {
                Log.i(TAG, "========== COMBINED OTA FLOW CANCELLED ==========")
                throw error
            } catch (error: Exception) {
                Log.e(TAG, "========== COMBINED OTA FLOW EXCEPTION ==========", error)
                if (failureStage == null) {
                    failureStage = if (awaitingFreshBleReadiness) OtaFailureStage.CONFIRM else OtaFailureStage.TRANSFER
                }
                updateState(OtaState.FAILED, error = "OTA failed: ${error.message ?: error.javaClass.simpleName}")
            } finally {
                awaitingFreshBleReadiness = false
                cleanup()
            }
        }
    }

    /**
     * Stops the update; false when it is too late for that ([OtaUiState.canCancel]). The app can only leave: nothing
     * tells the glasses to stop, so they would go on installing while the app says that nothing runs.
     */
    fun cancel(): Boolean {
        val ui = _uiState.value
        if (isActive && ui.state !in ENDED && !ui.canCancel) {
            Log.i(TAG, "Not cancelled: too late in ${ui.state}")
            return false
        }
        Log.i(TAG, "OTA cancelled by user")
        awaitingFreshBleReadiness = false
        resetUiAfterCleanup = true
        updateState(OtaState.CANCELLING, "Cancelling the combined OTA session...")
        otaJob?.cancel()
        bleDfuManager?.cancel()
        bleDfuManager = null
        cleanup()
        return true
    }

    fun onBluetoothDisconnected() {
        if (awaitingFreshBleReadiness) {
            Log.i(TAG, "Bluetooth disconnected during the expected OTA readiness reconnect")
            return
        }
        val wasActive = isActive
        if (wasActive && _uiState.value.state != OtaState.CANCELLING) {
            failureStage = if (installsAlone()) OtaFailureStage.CONFIRM else OtaFailureStage.TRANSFER
            updateState(OtaState.FAILED, error = "Bluetooth disconnected during OTA", problem = GlassesUpdateProblem.BLUETOOTH)
        }
        Log.i(TAG, "Bluetooth disconnected; abandoning OTA resources")
        otaJob?.cancel()
        httpServer?.stop()
        httpServer = null
        bleDfuManager?.cancel()
        bleDfuManager = null
        if (!sessionFinishNotified) {
            // Keep the lease until the normal retrying P2P teardown confirms that the
            // shared Wi-Fi Direct controller is no longer owned by this OTA session.
            cleanup()
        }
    }

    /** The camera chip has all it needs and there is no second part: the update may well succeed without the app. */
    private fun installsAlone() = installing && !otaFailed && part == null

    /** Retry a quarantined P2P teardown after the BLE link becomes usable again. */
    fun onBluetoothConnected() {
        GlassesNetworkSessionCoordinator.onBluetoothConnected(DeviceClass.HEY_CYAN)
    }

    private fun cleanup(retainSession: Boolean = false) {
        if (cleanupInProgress) {
            // A final cleanup (cancellation, failure, or completion) supersedes an
            // intermediate Wi-Fi teardown so the lease cannot be stranded.
            if (!retainSession) {
                retainSessionAfterCleanup = false
                GlassesNetworkSessionCoordinator.retryQuarantinedTeardown(DeviceClass.HEY_CYAN)
            }
            return
        }
        cleanupInProgress = true
        retainSessionAfterCleanup = retainSession
        httpServer?.stop()
        httpServer = null
        bleDfuManager?.cancel()
        bleDfuManager = null
        val link = p2pLink

        if (link == null) {
            finishCleanup()
            return
        }

        // The shared session keeps the OTA link reserved (and retries a quarantined removal)
        // until the group is confirmed gone; only then may the BLE DFU stage or the next
        // workflow use the glasses.
        GlassesNetworkSessionCoordinator.closeHeyCyanLink(context, link) {
            Log.i(TAG, "Confirmed OTA P2P group is gone")
            finishCleanup()
        }
    }

    /** Tear down only the Wi-Fi transport while retaining the exclusive OTA lease. */
    private suspend fun cleanupWifiTransportForNextStage() {
        if (p2pLink == null && httpServer == null && !otaNotifyRegistered) {
            restoreDefaultNetwork()
            return
        }

        val completion = CompletableDeferred<Unit>()
        cleanupCompletion = completion
        cleanup(retainSession = true)
        try {
            val confirmed = withTimeoutOrNull(P2P_TEARDOWN_TIMEOUT_MS) {
                completion.await()
                true
            } ?: false
            if (!confirmed) {
                throw IllegalStateException("Could not confirm Wi-Fi Direct teardown before BLE DFU")
            }
        } finally {
            if (!completion.isCompleted) {
                cleanup(retainSession = false)
            }
        }
    }

    private fun finishCleanup() {
        if (!cleanupInProgress) return
        val retainSession = retainSessionAfterCleanup
        retainSessionAfterCleanup = false
        if (otaNotifyRegistered) {
            try {
                LargeDataHandler.getInstance().removeOutDeviceListener(OTA_NOTIFY_CMD_TYPE)
            } catch (_: Exception) {
            }
            otaNotifyRegistered = false
        }
        p2pLink = null
        otaNotifyListener = null
        p2pConnected = false
        p2pInfo = null
        WifiP2pManagerSingleton.lastGroupOwnerIp = null
        cleanupInProgress = false
        restoreDefaultNetwork()

        val completion = cleanupCompletion
        cleanupCompletion = null
        if (retainSession) {
            completion?.complete(Unit)
            return
        }

        releaseOtaWakeLock()
        notifySessionFinished()
        if (resetUiAfterCleanup) {
            resetUiAfterCleanup = false
            _uiState.value = OtaUiState()
            GlassesUpdateHub.publish(null)
        }
        completion?.complete(Unit)
    }

    private fun restoreDefaultNetwork() {
        try {
            GlassesNetworkSessionCoordinator.restoreDefaultProcessNetwork(context)
            Log.i(TAG, "Restored the default process network after OTA P2P teardown")
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not restore the default process network after OTA P2P teardown", error)
        }
    }

    /** Match the official activity's wake protection while either OTA transport owns the device. */
    private fun acquireOtaWakeLock() {
        if (otaWakeLock?.isHeld == true) return
        val powerManager = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
            ?: return
        try {
            otaWakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "CyanBridge:Ota",
            ).apply {
                setReferenceCounted(false)
                acquire(OTA_WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (error: SecurityException) {
            Log.w(TAG, "Could not acquire OTA wake lock", error)
            otaWakeLock = null
        }
    }

    private fun releaseOtaWakeLock() {
        val wakeLock = otaWakeLock ?: return
        otaWakeLock = null
        try {
            if (wakeLock.isHeld) wakeLock.release()
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not release OTA wake lock", error)
        }
    }

    private fun notifySessionFinished() {
        if (sessionFinishNotified) return
        sessionFinishNotified = true
        FirmwareUpdateService.end(
            context,
            this,
            when {
                _uiState.value.state == OtaState.COMPLETE -> FirmwareUpdateResult.INSTALLED
                _uiState.value.state != OtaState.FAILED -> FirmwareUpdateResult.CANCELLED
                failureStage == OtaFailureStage.CONFIRM -> FirmwareUpdateResult.SENT_UNCONFIRMED
                else -> FirmwareUpdateResult.FAILED
            },
        )
        onSessionFinished()
    }

    private suspend fun runWifiOta(swuFile: File): Boolean {
        val otaStartTime = System.currentTimeMillis()
        Log.i(TAG, "========== WIFI OTA FLOW START ==========")
        Log.i(TAG, "  SWU file: ${swuFile.absolutePath}")
        Log.i(TAG, "  SWU size: ${swuFile.length()} bytes (${swuFile.length() / 1024 / 1024} MB)")

        try {
            // Reset state
            bleIpReceived = null
            p2pConnected = false
            p2pInfo = null
            otaComplete = false
            otaFailed = false

            // Step 1: Check BLE connection
            Log.i(TAG, "[Step 1/7] Checking BLE connection...")
            updateState(OtaState.CHECKING_CONNECTION, "Checking BLE connection...")
            if (!BleOperateManager.getInstance().isConnected) {
                Log.e(TAG, "[Step 1/7] FAIL: BLE not connected")
                updateState(OtaState.FAILED, error = "Bluetooth not connected to glasses", problem = GlassesUpdateProblem.BLUETOOTH)
                return false
            }

            val deviceName = try {
                DeviceManager.getInstance().deviceName ?: "unknown"
            } catch (_: Exception) {
                "unknown"
            }
            val deviceMac = try {
                DeviceManager.getInstance().deviceAddress ?: "unknown"
            } catch (_: Exception) {
                "unknown"
            }
            Log.i(TAG, "[Step 1/7] OK: Connected to $deviceName ($deviceMac)")

            if (!hasWifiP2pPermission()) {
                Log.e(TAG, "[Step 1/7] FAIL: Required Wi-Fi Direct permission is missing")
                updateState(OtaState.FAILED, error = "Grant Nearby devices or Location permission before Wi-Fi OTA", problem = GlassesUpdateProblem.WIFI)
                return false
            }
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiManager?.isWifiEnabled != true) {
                Log.e(TAG, "[Step 1/7] FAIL: Wi-Fi is disabled")
                updateState(OtaState.FAILED, error = "Enable Wi-Fi before Wi-Fi OTA", problem = GlassesUpdateProblem.WIFI_OFF)
                return false
            }

            // Register before the OTA-mode command so an immediate 0x08 IP notify is not lost.
            if (!registerOtaNotifyListener()) {
                Log.e(TAG, "[Step 1/7] FAIL: Could not register the OTA BLE notify listener")
                updateState(OtaState.FAILED, error = "Could not receive OTA P2P notifications")
                return false
            }

            // Step 2: Enter OTA mode
            Log.i(TAG, "[Step 2/7] Sending OTA mode command (glassesControl {0x02, 0x01, 0x05})...")
            updateState(OtaState.ENTERING_OTA_MODE, "Sending OTA mode command...")
            val otaModeStart = System.currentTimeMillis()
            val otaModeOk = enterOtaMode()
            val otaModeElapsed = System.currentTimeMillis() - otaModeStart
            if (!otaModeOk) {
                Log.e(TAG, "[Step 2/7] FAIL: Glasses did not report OTA readiness (${otaModeElapsed}ms)")
                updateState(OtaState.FAILED, error = "Glasses did not report OTA mode ready")
                return false
            }
            Log.i(TAG, "[Step 2/7] OK: OTA mode accepted (${otaModeElapsed}ms)")

            // Step 3: Start P2P
            Log.i(TAG, "[Step 3/7] Starting P2P discovery...")
            updateState(OtaState.STARTING_P2P, "Starting P2P connection...")
            if (!startP2p()) {
                updateState(OtaState.FAILED, error = "Could not start Wi-Fi Direct discovery", problem = GlassesUpdateProblem.WIFI)
                return false
            }
            Log.i(TAG, "[Step 3/7] P2P discovery initiated")

            // Step 4: Wait for BLE IP notification
            Log.i(TAG, "[Step 4/7] Waiting for glasses P2P IP via BLE notify (type 0x08), timeout=45s...")
            updateState(OtaState.WAITING_BLE_IP, "Waiting for glasses P2P IP via BLE...")
            val bleIpStart = System.currentTimeMillis()
            val glassesIp = waitForBleIp(timeoutMs = 45_000)
            val bleIpElapsed = System.currentTimeMillis() - bleIpStart
            if (glassesIp == null) {
                Log.e(TAG, "[Step 4/7] FAIL: Timed out waiting for BLE IP (${bleIpElapsed}ms)")
                Log.e(TAG, "  bleIpReceived=$bleIpReceived, p2pConnected=$p2pConnected")
                updateState(OtaState.FAILED, error = "Timed out waiting for glasses IP (BLE 0x08)", problem = GlassesUpdateProblem.WIFI)
                return false
            }
            Log.i(TAG, "[Step 4/7] OK: Glasses IP=$glassesIp (${bleIpElapsed}ms)")

            Log.i(TAG, "[Step 4/7] Waiting for the Android P2P group before selecting the phone address...")
            if (!waitForP2pConnection(P2P_CONNECT_TIMEOUT_MS)) {
                Log.e(TAG, "[Step 4/7] FAIL: BLE reported $glassesIp but the P2P group did not connect")
                updateState(OtaState.FAILED, error = "Glasses reported an IP, but Wi-Fi Direct did not connect", problem = GlassesUpdateProblem.WIFI)
                return false
            }

            // Step 5: Start HTTP server
            val localIp = waitForLocalP2pIp(glassesIp, LOCAL_P2P_IP_TIMEOUT_MS)
            if (localIp == null) {
                Log.e(TAG, "[Step 5/7] FAIL: Could not identify the phone's local P2P address for glasses IP $glassesIp")
                updateState(OtaState.FAILED, error = "Could not identify the phone's Wi-Fi Direct address", problem = GlassesUpdateProblem.WIFI)
                return false
            }
            Log.i(TAG, "[Step 5/7] Starting HTTP server on $localIp:$HTTP_PORT...")
            updateState(OtaState.STARTING_HTTP_SERVER, "Starting HTTP server on $localIp:$HTTP_PORT...")
            httpServer = OtaHttpServer(HTTP_PORT, onServed = ::onCameraImageServed)
            withContext(Dispatchers.IO) {
                httpServer!!.start(swuFile, localIp)
            }
            Log.i(TAG, "[Step 5/7] OK: HTTP server started, serving ${swuFile.name}")

            // Step 6: Send OTA URL to glasses
            val firmwareName = swuFile.name
            val url = "http://$localIp:$HTTP_PORT/$firmwareName"
            Log.i(TAG, "[Step 6/7] Sending OTA URL to glasses via BLE writeIpToSoc (0xFC)...")
            Log.i(TAG, "  URL: $url")
            updateState(OtaState.SENDING_URL, "Sending OTA URL: $url")
            sendOtaUrl(url)
            Log.i(TAG, "[Step 6/7] OK: OTA URL sent")

            // Step 7: Wait for download + flash
            Log.i(TAG, "[Step 7/7] Waiting for glasses to download and flash SWU (timeout=5min)...")
            updateState(OtaState.DOWNLOADING, "Glasses downloading and flashing SWU...")
            val downloadStart = System.currentTimeMillis()
            val success = waitForOtaResult(timeoutMs = 300_000) // 5 min timeout
            val downloadElapsed = System.currentTimeMillis() - downloadStart
            val totalElapsed = System.currentTimeMillis() - otaStartTime

            if (success) {
                Log.i(TAG, "[Step 7/7] OK: Wi-Fi OTA complete! (${downloadElapsed}ms download, ${totalElapsed}ms total)")
                Log.i(TAG, "========== WIFI OTA FLOW SUCCESS ==========")
                return true
            } else {
                Log.e(TAG, "[Step 7/7] FAIL: OTA failed or timed out (${downloadElapsed}ms)")
                Log.e(TAG, "  otaComplete=$otaComplete, otaFailed=$otaFailed")
                Log.e(TAG, "========== OTA FLOW FAILED ==========")
                if (installsAlone()) failureStage = OtaFailureStage.CONFIRM
                updateState(OtaState.FAILED, error = "Wi-Fi OTA failed or timed out during download/flash")
                return false
            }
        } catch (e: CancellationException) {
            Log.i(TAG, "========== OTA FLOW CANCELLED ==========")
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "========== OTA FLOW EXCEPTION ==========", e)
            Log.e(TAG, "  ${e.javaClass.simpleName}: ${e.message}")
            updateState(OtaState.FAILED, error = "OTA failed: ${e.message}")
            return false
        }
    }

    /**
     * BLE DFU OTA flow for the JieLi chip (.bin firmware).
     * Uses DfuHandle from the glasses SDK — no P2P, no HTTP, pure BLE.
     */
    private suspend fun runBleDfu(binFile: File): Boolean {
        val startTime = System.currentTimeMillis()
        Log.i(TAG, "========== BLE DFU FLOW START ==========")
        Log.i(TAG, "  BIN file: ${binFile.absolutePath}")
        Log.i(TAG, "  BIN size: ${binFile.length()} bytes (${binFile.length() / 1024} KB)")

        try {
            // Step 1: Check BLE connection
            Log.i(TAG, "[Step 1/2] Checking BLE connection...")
            updateState(OtaState.CHECKING_CONNECTION, "Checking BLE connection...")
            if (!BleOperateManager.getInstance().isConnected) {
                Log.e(TAG, "[Step 1/2] FAIL: BLE not connected")
                failureStage = OtaFailureStage.TRANSFER
                updateState(OtaState.FAILED, error = "Bluetooth not connected to glasses", problem = GlassesUpdateProblem.BLUETOOTH)
                return false
            }

            val deviceName = try {
                DeviceManager.getInstance().deviceName ?: "unknown"
            } catch (_: Exception) {
                "unknown"
            }
            Log.i(TAG, "[Step 1/2] OK: Connected to $deviceName")

            // Step 2: Start BLE DFU transfer
            Log.i(TAG, "[Step 2/2] Starting BLE DFU transfer...")
            updateState(OtaState.BLE_DFU_TRANSFERRING, "Transferring firmware via BLE...")

            val dfuManager = BleDfuManager()
            bleDfuManager = dfuManager

            val result = suspendCancellableCoroutine<Pair<Boolean, String?>> { cont ->
                cont.invokeOnCancellation { dfuManager.cancel() }
                dfuManager.startDfu(
                    binFile = binFile,
                    onProgress = { percent ->
                        updateState(
                            OtaState.BLE_DFU_TRANSFERRING,
                            "Stage 2/2: BLE transfer: $percent%",
                            progress = 50 + (percent.coerceIn(0, 100) / 2),
                            sent = percent.coerceIn(0, 100),
                        )
                    },
                    onComplete = {
                        // The glasses reboot into the new image right away; that disconnect is expected from here
                        // on, not "Bluetooth disconnected during OTA" (it could beat the resume below).
                        awaitingFreshBleReadiness = true
                        if (cont.isActive) cont.resume(true to null) {}
                    },
                    onError = { msg ->
                        Log.e(TAG, "BLE DFU error: $msg")
                        if (cont.isActive) cont.resume(false to msg) {}
                    },
                )
            }

            val elapsed = System.currentTimeMillis() - startTime
            if (result.first) {
                Log.i(TAG, "[Step 2/2] OK: BLE DFU complete! (${elapsed}ms)")
                Log.i(TAG, "========== BLE DFU FLOW SUCCESS ==========")
                return true
            } else {
                Log.e(TAG, "[Step 2/2] FAIL: BLE DFU failed (${elapsed}ms)")
                Log.e(TAG, "========== BLE DFU FLOW FAILED ==========")
                failureStage = OtaFailureStage.TRANSFER
                updateState(OtaState.FAILED, error = result.second ?: "BLE DFU transfer failed")
                return false
            }
        } catch (e: CancellationException) {
            Log.i(TAG, "========== BLE DFU FLOW CANCELLED ==========")
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "========== BLE DFU FLOW EXCEPTION ==========", e)
            failureStage = OtaFailureStage.TRANSFER
            updateState(OtaState.FAILED, error = "BLE DFU failed: ${e.message}")
            return false
        }
    }

    /**
     * Send glassesControl({2,1,5}) to enter OTA mode.
     * The vendor parser reports OTA readiness as otaStatus==1 for glassWorkType 5.
     */
    private suspend fun enterOtaMode(): Boolean = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { cont ->
            // After a hotspot transfer the glasses would open their hotspot again for the short command.
            val command = if (HeyCyanHotspotSync.hotspotModeRequested) {
                AqcHotspotProtocol.UPDATE_MODE_WIFI_DIRECT
            } else {
                byteArrayOf(0x02, 0x01, 0x05)
            }
            LargeDataHandler.getInstance().glassesControl(command) { _, response ->
                if (cont.isActive) {
                    val ready = isWifiOtaModeReady(
                        dataType = response.dataType,
                        glassWorkType = response.glassWorkType,
                        otaStatus = response.otaStatus,
                    )
                    Log.i(
                        TAG,
                        "glassesControl OTA response: dataType=${response.dataType}, " +
                            "glassWorkType=${response.glassWorkType}, errorCode=${response.errorCode}, " +
                            "otaStatus=${response.otaStatus}, workTypeIng=${response.workTypeIng}, ready=$ready",
                    )
                    cont.resume(ready) {}
                }
            }
            // Timeout fallback
            scope.launch {
                delay(10_000)
                if (cont.isActive) {
                    Log.e(TAG, "enterOtaMode timed out")
                    cont.resume(false) {}
                }
            }
        }
    }

    /**
     * Start P2P peer discovery and connection, mirroring the official app flow.
     */
    private suspend fun startP2p(): Boolean {
        val callback = object : WifiP2pManagerSingleton.WifiP2pCallback {
            override fun onWifiP2pEnabled() {
                Log.i(TAG, "P2P enabled")
            }

            override fun onWifiP2pDisabled() {
                Log.w(TAG, "P2P disabled")
            }

            override fun onPeersChanged(peers: Collection<WifiP2pDevice>) {
                val link = p2pLink ?: return
                if (cleanupInProgress) {
                    Log.d(TAG, "Ignoring P2P peers during OTA teardown")
                    return
                }
                Log.i(TAG, "P2P peers changed: ${peers.size} peers")
                if (link.manager.isConnecting() || link.manager.isConnected()) {
                    return
                }
                // Find the glasses peer by matching the paired device name/address
                val pairedName = try {
                    DeviceManager.getInstance().deviceName
                } catch (_: Exception) {
                    null
                }
                val pairedMac = try {
                    DeviceManager.getInstance().deviceAddress
                } catch (_: Exception) {
                    null
                }
                val target = HeyCyanP2pPeerMatching.selectPreferringAvailable(
                    peers,
                    isAvailable = { it.status == WifiP2pDevice.AVAILABLE },
                ) { peer ->
                    HeyCyanP2pPeerMatching.matchesPairedGlassesPeer(
                        peer.deviceName,
                        peer.deviceAddress,
                        pairedName,
                        pairedMac,
                    )
                }
                if (target != null) {
                    Log.i(TAG, "Found glasses P2P peer: ${target.deviceName} / ${target.deviceAddress}")
                    link.markConnectRequested()
                    link.manager.connectToDevice(target)
                } else {
                    Log.w(TAG, "No matching glasses peer found among ${peers.size} peers")
                }
            }

            override fun onConnected(info: WifiP2pInfo) {
                Log.i(TAG, "P2P connected: groupFormed=${info.groupFormed}, isGroupOwner=${info.isGroupOwner}")
                p2pConnected = info.groupFormed
                p2pInfo = info
                p2pLink?.markGroupFormed(info.groupFormed)
            }

            override fun onDisconnected() {
                Log.w(TAG, "P2P disconnected")
                p2pConnected = false
                p2pLink?.markGroupFormed(false)
            }

            override fun onPeerDiscoveryStarted() {
                Log.i(TAG, "P2P discovery started")
            }

            override fun onPeerDiscoveryFailed(reason: Int) {
                Log.e(TAG, "P2P discovery failed: reason=$reason")
            }

            override fun onConnectRequestSent() {
                Log.i(TAG, "P2P connect request sent")
            }

            override fun onConnectRequestFailed(reason: Int) {
                Log.e(TAG, "P2P connect request failed: reason=$reason")
            }

            override fun onThisDeviceChanged(device: WifiP2pDevice) {
                Log.i(TAG, "P2P this device changed: ${device.deviceName}")
            }

            override fun connecting() {
                Log.i(TAG, "P2P connecting...")
            }

            override fun cancelConnect() {
                Log.i(TAG, "P2P connect cancelled")
            }

            override fun cancelConnectFail(reason: Int) {
                Log.e(TAG, "P2P cancel connect failed: reason=$reason")
            }

            override fun retryAlsoFailed() {
                Log.e(TAG, "P2P retry also failed")
            }
        }

        val link = GlassesNetworkSessionCoordinator.openHeyCyanLink(
            context,
            GlassesLinkClient.HEYCYAN_OTA,
            callback,
        ) ?: run {
            Log.e(TAG, "Failed to claim the glasses Wi-Fi Direct link for OTA")
            return false
        }
        p2pLink = link
        link.manager.startPeerDiscovery()
        return true
    }

    private fun hasWifiP2pPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    /** Register for OTA notifications before the mode command can emit a P2P IP. */
    private fun registerOtaNotifyListener(): Boolean {
        if (otaNotifyRegistered) return true
        otaNotifyListener = object : GlassesDeviceNotifyListener() {
            override fun parseData(cmdType: Int, response: GlassesDeviceNotifyRsp) {
                val load = response.loadData
                when (val notify = GlassesWifiNotify.parse(load) ?: return) {
                    is GlassesWifiNotify.GlassesIp -> {
                        // Glasses IP address
                        Log.i(TAG, "[BLE] Glasses IP received: ${notify.ip} (raw bytes: ${load[7]},${load[8]},${load[9]},${load[10]})")
                        bleIpReceived = notify.ip
                    }
                    is GlassesWifiNotify.GlassesIpTooShort -> {
                        Log.w(TAG, "[BLE] IP notify too short: ${notify.size} bytes")
                    }
                    is GlassesWifiNotify.WifiError -> {
                        // P2P/WiFi error
                        Log.e(TAG, "[BLE] P2P/WiFi error from glasses: errorCode=${notify.code} (raw=${notify.raw})")
                        // 255 is a noisy vendor notification; other error codes are fatal.
                        val action = GlassesWifiErrorPolicy.decide(
                            GlassesWifiErrorContext.OTA,
                            notify.code,
                            sessionActive = true,
                        )
                        if (action == GlassesWifiErrorAction.FAIL_OTA) otaFailed = true
                    }
                    is GlassesWifiNotify.OtaProgress -> {
                        // OTA progress
                        if (notify.size >= 10) {
                            Log.i(TAG, "[BLE] OTA progress: ${notify.percent}% (phase=${notify.phase})")
                            onCameraProgress(notify.percent)
                        }
                    }
                    is GlassesWifiNotify.OtaResult -> {
                        if (isWifiOtaCompleteNotification(notifyType = notify.type, result = notify.result)) {
                            Log.i(TAG, "[BLE] OTA COMPLETE notification received!")
                            otaComplete = true
                        } else {
                            // The official app accepts type 0x07 only when loadData[7] == 1.
                            Log.w(TAG, "[BLE] OTA completion notification was not successful: result=${notify.result}")
                            otaFailed = true
                        }
                    }
                    is GlassesWifiNotify.Other -> {
                        Log.d(TAG, "[BLE] Unknown notify type: 0x${notify.type.toString(16)} (${notify.size} bytes)")
                    }
                }
            }
        }

        val listener = otaNotifyListener ?: return false
        return try {
            LargeDataHandler.getInstance().addOutDeviceListener(OTA_NOTIFY_CMD_TYPE, listener)
            otaNotifyRegistered = true
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to register OTA notify listener: ${e.message}")
            false
        }
    }

    /** The glasses count the bytes they received up to 100 and then write the image for minutes without a count. */
    private fun onCameraProgress(percent: Int) {
        if (_uiState.value.state != OtaState.DOWNLOADING || installing) return
        val sent = percent.coerceIn(0, 100)
        if (sent == cameraImageSent) return
        cameraImageSent = sent
        installing = sent == 100
        showCameraProgress()
    }

    /** For glasses that report no progress: they took the whole file. */
    private fun onCameraImageServed() {
        if (_uiState.value.state != OtaState.DOWNLOADING || installing) return
        installing = true
        showCameraProgress()
    }

    private fun showCameraProgress() = updateState(
        OtaState.DOWNLOADING,
        if (installing) "Glasses installing the camera firmware..." else "Glasses downloading the camera firmware...",
        sent = cameraImageSent.takeUnless { installing },
    )

    /** Wait for the already-registered glasses P2P IP notification (type 0x08). */
    private suspend fun waitForBleIp(timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (otaFailed) return null
            val ip = bleIpReceived
            if (ip != null) return ip
            delay(500)
        }
        return null
    }

    private suspend fun waitForP2pConnection(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (otaFailed) return false
            if (p2pConnected) return true
            delay(250)
        }
        return false
    }

    private suspend fun waitForLocalP2pIp(glassesIp: String, timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        do {
            if (otaFailed) return null
            getLocalP2pIp(glassesIp)?.let { return it }
            delay(250)
        } while (System.currentTimeMillis() < deadline)
        return null
    }

    /**
     * Send the OTA URL to the glasses via BLE writeIpToSoc (0xFC).
     */
    private fun sendOtaUrl(url: String) {
        Log.i(TAG, "Sending OTA URL via BLE: $url")
        LargeDataHandler.getInstance().writeIpToSoc(url) { cmdType, response ->
            Log.i(TAG, "writeIpToSoc callback: cmdType=$cmdType, response=$response")
        }
    }

    /**
     * Wait for OTA download + flash to complete.
     * Monitors BLE notifications for progress (0x04) and completion (0x07).
     */
    private suspend fun waitForOtaResult(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (otaComplete) return true
            if (otaFailed) return false
            delay(1000)
        }
        return false
    }

    /**
     * Get the phone's local IP on the P2P network.
     * Typically 192.168.49.1 when the phone is the P2P group owner.
     */
    private fun getLocalP2pIp(glassesIp: String): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            val candidates = mutableListOf<Pair<String, String>>()
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        candidates += intf.name to ip
                    }
                }
            }
            val selected = GlassesNetworkAddressing.selectLocalP2pIpv4(glassesIp, candidates)
            Log.i(TAG, "P2P local IP candidates=$candidates, glassesIp=$glassesIp, selected=$selected")
            return selected
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get local P2P IP: ${e.message}")
        }
        return null
    }

    private fun validateWifiOnly(wifiFile: File?): String? {
        if (wifiFile == null || !wifiFile.isFile || !wifiFile.canRead() || wifiFile.length() <= 0L) {
            return "Wi-Fi OTA requires a readable, non-empty .swu file"
        }
        if (!OtaTarget.V821_WIFI.isExpectedFirmwareFilename(wifiFile.name)) return "A camera chip update requires one .swu Wi-Fi image"
        return null
    }

    private fun validateBleOnly(bleFile: File): String? {
        if (!bleFile.isFile || !bleFile.canRead() || bleFile.length() <= 0L) {
            return "BLE OTA requires a readable, non-empty .bin file"
        }
        if (!bleFile.name.endsWith(".bin", ignoreCase = true)) return "A Bluetooth-only update requires one .bin BLE image"
        return null
    }

    private fun validateFirmwarePair(wifiFile: File, bleFile: File): String? {
        if (!wifiFile.isFile || !wifiFile.canRead() || wifiFile.length() <= 0L) {
            return "Wi-Fi OTA requires a readable, non-empty .swu file"
        }
        if (!bleFile.isFile || !bleFile.canRead() || bleFile.length() <= 0L) {
            return "BLE OTA requires a readable, non-empty .bin file"
        }
        if (!isCombinedOtaFilenamePair(wifiFile.name, bleFile.name)) {
            return "Combined OTA requires one .swu Wi-Fi image and one .bin BLE image"
        }
        return null
    }

    private fun updateState(
        state: OtaState,
        detail: String = "",
        error: String? = null,
        progress: Int? = null,
        sent: Int? = null,
        problem: GlassesUpdateProblem = GlassesUpdateProblem.OTHER,
    ) {
        val previous = _uiState.value.state
        if (state != previous || error != null) {
            // Support reports: each step once (transfer percentages are not repeated), failures with their reason.
            val fields = buildMap {
                put("state", state.name)
                put("from", previous.name)
                failureStage?.takeIf { state == OtaState.FAILED }?.let { put("stage", it.name) }
                error?.let { put("error", it.take(160)) }
            }
            if (state == OtaState.FAILED) DiagnosticEvents.warn(DiagnosticSubsystem.BLE, "ota", fields)
            else DiagnosticEvents.info(DiagnosticSubsystem.BLE, "ota", fields)
        }
        _uiState.value = OtaUiState(
            state = state,
            detail = detail,
            error = error,
            progress = progress ?: when (state) {
                OtaState.COMPLETE -> 100
                OtaState.FAILED, OtaState.CANCELLING -> null
                else -> _uiState.value.progress.takeIf { state == OtaState.BLE_DFU_TRANSFERRING }
            },
            sent = sent,
            installing = installing,
            part = part,
            problem = problem,
            failureStage = failureStage.takeIf { state == OtaState.FAILED },
        )
        Log.i(TAG, "State: $state — $detail")
        val card = _uiState.value.updateCard(HeyCyanFirmwareBattery.reported()?.percent)
        GlassesUpdateHub.publish(card)
        FirmwareUpdateService.progress(context, this, card?.percent, card?.step)
    }

    companion object {
        private const val TAG = "OtaManager"
        private val ENDED = setOf(OtaState.IDLE, OtaState.COMPLETE, OtaState.FAILED)
        private const val HTTP_PORT = 8080
        private const val P2P_CONNECT_TIMEOUT_MS = 40_000L
        private const val LOCAL_P2P_IP_TIMEOUT_MS = 5_000L
        private const val P2P_TEARDOWN_TIMEOUT_MS = 25_000L
        // The official OTAActivity uses listener slot 1; slot 2 is used by media/P2P flows.
        @android.annotation.SuppressLint("StaticFieldLeak") // the application context
        @Volatile private var instance: OtaManager? = null

        fun shared(context: Context): OtaManager = instance ?: synchronized(this) {
            instance ?: OtaManager(context.applicationContext).also { instance = it }
        }

        private const val OTA_NOTIFY_CMD_TYPE = 1
        private const val OTA_WAKE_LOCK_TIMEOUT_MS = 10 * 60_000L
    }
}
