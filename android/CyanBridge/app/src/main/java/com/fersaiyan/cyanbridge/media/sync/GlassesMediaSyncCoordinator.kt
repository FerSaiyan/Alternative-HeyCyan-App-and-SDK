package com.fersaiyan.cyanbridge.media.sync

import android.content.Context
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.fersaiyan.cyanbridge.ai.image.HighQualityFailureChoice
import com.fersaiyan.cyanbridge.ai.image.ImageQuestionSource
import com.fersaiyan.cyanbridge.ai.image.ImageQuestionSourcePolicy
import com.fersaiyan.cyanbridge.glasses.GlassesSession
import com.fersaiyan.cyanbridge.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.media.AdaptiveHttpRoute
import com.fersaiyan.cyanbridge.media.AdaptiveIpSource
import com.fersaiyan.cyanbridge.media.AdaptiveSubnetScan
import com.fersaiyan.cyanbridge.media.AdaptiveP2pProfileStore
import com.fersaiyan.cyanbridge.media.AdaptiveProfileLearning
import com.fersaiyan.cyanbridge.media.AdaptiveP2pSyncSession
import com.fersaiyan.cyanbridge.media.AdaptiveSyncCheckpoint
import com.fersaiyan.cyanbridge.media.HeyCyanP2pPolicy
import com.fersaiyan.cyanbridge.media.OfficialHeyCyanApp
import com.fersaiyan.cyanbridge.shared.glasses.MediaSyncTally
import com.fersaiyan.cyanbridge.shared.glasses.MediaSyncTexts
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.shared.media.OggOpusWrapper
import com.fersaiyan.cyanbridge.media.VendorAlbumDownloader
import com.fersaiyan.cyanbridge.media.autocapture.GlassesSyncedAudioIngestor
import com.fersaiyan.cyanbridge.network.GlassesNetworkSessionCoordinator
import com.fersaiyan.cyanbridge.network.HeyCyanP2pLink
import com.fersaiyan.cyanbridge.shared.network.GlassesNetworkAddressing
import com.fersaiyan.cyanbridge.shared.network.GlassesWifiNotify
import com.fersaiyan.cyanbridge.shared.network.session.GlassesLinkClient
import com.fersaiyan.cyanbridge.shared.network.session.GlassesWifiErrorAction
import com.fersaiyan.cyanbridge.shared.network.session.GlassesWifiErrorContext
import com.fersaiyan.cyanbridge.shared.network.session.GlassesWifiErrorPolicy
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSyncFlow
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.glasses.GlassesCondition
import com.fersaiyan.cyanbridge.shared.glasses.GlassesConditionState
import com.fersaiyan.cyanbridge.shared.glasses.GlassesWifiStartHint
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSyncVpnHint
import com.fersaiyan.cyanbridge.ui.MyApplication
import com.fersaiyan.cyanbridge.ui.bleIpBridge
import com.fersaiyan.cyanbridge.ui.debug.DebugLogSupport
import com.fersaiyan.cyanbridge.ui.dialog.ExpressiveDialogs
import com.fersaiyan.cyanbridge.ui.hasBluetooth
import com.fersaiyan.cyanbridge.ui.hasWifiP2pPermission
import com.fersaiyan.cyanbridge.ui.wifi.p2p.WifiP2pManagerSingleton
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.DeviceManager
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.bigData.resp.GlassesDeviceNotifyListener
import com.oudmon.ble.base.communication.bigData.resp.GlassesDeviceNotifyRsp
import java.io.File
import java.io.IOException
import java.net.URL
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * HeyCyan Wi-Fi media sync: the BLE transfer-mode handshake, Wi-Fi Direct peer selection and
 * group teardown, the three user-selectable HTTP download flows ([GlassesSyncFlow]: HeyCyan
 * parity, the v2.3.0 Custom resolver and the experimental Adaptive flow), and the
 * full-resolution image transfer used by image questions. Only the Adaptive flow keeps
 * checkpoints and learns per-device routes.
 */
internal class GlassesMediaSyncCoordinator(
    private val activity: AppCompatActivity,
    private val host: GlassesMediaSyncHost,
    private val transferUi: TransferProgressPresenter,
    private val mediaLibrary: GlassesMediaLibrary,
    // P2P teardown now outlives the Activity inside GlassesNetworkSessionCoordinator; the scope
    // stays in the constructor so the Activity wiring is unchanged.
    @Suppress("unused") private val glassesTeardownScope: CoroutineScope,
) {
    var downloadP2pConnected = false
        private set
    private var downloadFlowMode = GlassesSyncFlow.CUSTOM
    private var downloadBleIp: String? = null
    private var downloadWifiIp: String? = null
    private var downloadPhoneIsGroupOwner: Boolean? = null
    var downloadInProgress = false
        private set
    var downloadAttemptJob: Job? = null
        private set
    private var downloadSessionJob: Job? = null
    private var downloadSessionScope: CoroutineScope? = null
    private var downloadSessionId: Long = 0L
    private var vendorAlbumDownloader: VendorAlbumDownloader? = null
    private var downloadResolvedHttpIp: String? = null
    /** The media-sync claim on the glasses link, owned by [GlassesNetworkSessionCoordinator]. */
    private var downloadP2pLink: HeyCyanP2pLink? = null
    private val downloadWifiP2pManager: WifiP2pManagerSingleton?
        get() = downloadP2pLink?.manager
    private var downloadP2pTeardownInProgress = false
    private var downloadExitTransferRequested = false
    private var downloadCancelledByUser = false
    private var lastDownloadBleIpAtMs: Long = 0L
    private var downloadInitialPhaseTimeoutJob: Job? = null
    private var downloadInitialPhaseCompleted = false
    private var downloadSupportDialogShown = false
    private var downloadStartedAtMs: Long = 0L
    private var noMatchPeerCount = 0
    private var downloadP2pRestartCount = 0
    private var lastP2pResetAtMs = 0L
    private val seenP2pPeers = mutableSetOf<String>()
    /** Any Wi-Fi Direct peer at all in this sync (even a non-matching one): the radio side worked. */
    private var downloadAnyPeerSeen = false
    /** A peer our selector accepted AS the glasses was discovered (distinct from any P2P peer, e.g. a nearby TV). */
    private var downloadGlassesPeerSeen = false
    /**
     * The glasses confirmed Wi-Fi Direct up at least once in this sync (transfer reply dataType 1 / errorCode 1,
     * sent only after their Wi-Fi chip reports P2P success). Kept across command resends,
     * which reset the per-attempt callback fields.
     */
    private var downloadGlassesConfirmedWifiDirect = false
    /** The Wi-Fi Direct link to the glasses came up at least once in this sync (group formed or BLE-reported IP). */
    private var downloadWifiLinkUp = false
    /**
     * The phone itself joined the glasses' Wi-Fi Direct group at least once in this attempt. Unlike [downloadWifiLinkUp]
     * this ignores the glasses' own Bluetooth IP report, which they send as soon as THEIR group is up, even when the
     * phone never sees it.
     */
    private var downloadPhoneJoinedGroup = false
    /** Last `09 ff <reason>` from the glasses in this sync, decoded (support reports). */
    private var downloadLastGlassesWifiError: String? = null
    private var syncEvidenceRecorded = false
    private var lastPeerSetHash: Int = 0
    private var officialSystemSuccess = false
    private var officialBleCallbackSuccess = false
    private var officialFlowRetryCount = 0
    private val officialFlowRetryLimit = 1
    private var officialDisconnectRecoveryJob: Job? = null
    private var transferModeCommandAttempt = 0
    @Volatile
    private var transferModeCommandSequence = 0
    private var transferModeCommandSentAtMs = 0L
    private var transferModeCommandCallbackLatencyMs: Long? = null
    private var transferModeCommandCallbackReceived = false
    private var transferModeCommandEvidenceReceived = false
    private var transferModeCommandCallbackDataType: Int? = null
    private var transferModeCommandCallbackError: Int? = null
    private var transferModeCommandTimeoutJob: Job? = null
    private var officialFlowRetryRequired = false
    private var adaptiveSyncSession: AdaptiveP2pSyncSession? = null
    private var adaptiveRecoveryJob: Job? = null
    private var adaptiveActiveRoute: AdaptiveHttpRoute? = null
    private var adaptiveSuccessfulWarmupMs: Long? = null
    private var adaptiveProfileResultRecorded = false
    private var mediaDownloadPurpose = MediaDownloadPurpose.FULL_SYNC
    var highQualityImageRequest: HighQualityImageRequest? = null
        private set

    // Official app registers the notify listener with cmdType=2 for album import.
    // Keep our main listener (cmdType=100) for general events, and add a narrow
    // one for the download flow so we don't duplicate thumbnail/audio handling.
    private val downloadNotifyListener by lazy { DownloadNotifyListener() }
    private var downloadNotifyListenerRegistered = false
    private val downloadInitialPhaseTimeoutMs = 45_000L

    private val p2pNetwork = GlassesP2pNetwork(
        context = activity,
        linkClaim = { downloadP2pLink?.claim },
        downloadFlowMode = { downloadFlowMode },
        adaptiveActiveRoute = { adaptiveActiveRoute },
        adaptiveSyncSession = { adaptiveSyncSession },
        downloadBleIp = { downloadBleIp },
        downloadWifiIp = { downloadWifiIp },
    )

    /** The Adaptive flow's wrong-IP fallback scan (the same port-80 scan as Custom's). */
    private val adaptiveScanner = HttpSubnetScanner(
        portOpen = { ip, timeoutMs -> p2pNetwork.isPortOpen(ip, 80, timeoutMs) },
        mediaConfigOk = { ip, timeoutMs ->
            p2pNetwork.isPortOpen(ip, 80, (timeoutMs / 2).coerceAtLeast(400)) &&
                p2pNetwork.httpGet(URL("http://$ip/files/media.config"), timeoutMs, timeoutMs)
        },
    )

    private val customResolver = CustomHttpResolver(
        portOpen = { ip, timeoutMs -> p2pNetwork.isPortOpen(ip, 80, timeoutMs) },
        mediaConfigReachable = { ip, timeoutMs ->
            p2pNetwork.httpGet(URL("http://$ip/files/media.config"), timeoutMs, timeoutMs)
        },
    )

    enum class MediaDownloadPurpose {
        FULL_SYNC,
        IMAGE_QUESTION,
    }

    data class HighQualityImageRequest(
        val sourceTag: String,
        val captureStartedAtMs: Long,
    )

    private fun isHighQualityImageTransfer(): Boolean =
        mediaDownloadPurpose == MediaDownloadPurpose.IMAGE_QUESTION && highQualityImageRequest != null

    /** Settings → Media sync, read at each sync; null (or an unknown value) asks every time. */
    private fun savedSyncFlow(): GlassesSyncFlow? = AppPrefs.Main.mediaSyncFlow[activity]

    private fun isAqcMode(): Boolean = com.fersaiyan.cyanbridge.devices.DeviceProfileStore.isAqcModeSelected(activity)

    /**
     * The hotspot first for AQC glasses, for glasses whose last working sync went over their hotspot,
     * and on HarmonyOS phones (as the vendor apps do); otherwise the remembered flow.
     */
    private fun defaultSyncFlow(): GlassesSyncFlow? =
        if (isAqcMode() || DeviceProfileStore.isHotspotPreferredSelected(activity) || isHarmonyOs()) {
            GlassesSyncFlow.HOTSPOT
        } else {
            savedSyncFlow()
        }

    private fun isHarmonyOs(): Boolean = runCatching {
        val brand = Class.forName("com.huawei.system.BuildEx").getMethod("getOsBrand").invoke(null) as? String
        brand.equals("harmony", ignoreCase = true)
    }.getOrDefault(false)

    /**
     * The transfer-mode command for the Wi-Fi Direct flows. AQC firmware needs the 4th (mode)
     * byte and never acknowledges the 3-byte HeyCyan form. The glasses also remember the mode of
     * the last 4-byte command, so after a hotspot start the 3-byte form would bring the hotspot
     * up again. Other HeyCyan units keep the 3-byte form they are known to accept.
     */
    private fun wifiDirectTransferModeCommand(): ByteArray =
        if (isAqcMode() || HeyCyanHotspotSync.hotspotModeRequested) {
            com.fersaiyan.cyanbridge.shared.glasses.AqcHotspotProtocol.TRANSFER_MODE_WIFI_DIRECT
        } else {
            byteArrayOf(0x02, 0x01, 0x04)
        }

    /** A Sync tap: the remembered flow starts at once; without one, [ask] shows the picker. */
    fun startSavedFlowOr(ask: () -> Unit) {
        val saved = defaultSyncFlow() ?: return ask()
        Log.i("DataDownload", "Using the sync flow ${if (isAqcMode()) "for AQC glasses" else "remembered in Settings"}: ${saved.label}")
        startDataDownload(saved)
    }

    fun requestHighQualityImageForQuestion(sourceTag: String) {
        if (highQualityImageRequest == null) {
            highQualityImageRequest = HighQualityImageRequest(
                sourceTag = sourceTag,
                captureStartedAtMs = host.pendingImageCaptureStartedAtMs.takeIf { it > 0L }
                    ?: System.currentTimeMillis(),
            )
        }
        mediaDownloadPurpose = MediaDownloadPurpose.IMAGE_QUESTION
        activity.lifecycleScope.launch {
            // The camera command owns the vendor SDK response slot until its callback returns.
            delay(300)
            if (!isHighQualityImageTransfer()) return@launch
            // AQC: the hotspot; else the remembered flow when there is one, otherwise Custom (v2.3.0).
            startDataDownload(
                mode = defaultSyncFlow() ?: GlassesSyncFlow.CUSTOM,
                purpose = MediaDownloadPurpose.IMAGE_QUESTION,
            )
        }
    }

    /**
     * Adaptive sync asks for the glasses to own the Wi-Fi Direct group: with the phone as owner several
     * firmwares accept the HTTP connection but never serve the media list. The HeyCyan app and Custom flows
     * leave the choice to Android, as the vendor app does.
     */
    private fun syncGroupOwnerIntent(): Int? =
        if (downloadFlowMode == GlassesSyncFlow.ADAPTIVE) ADAPTIVE_GROUP_OWNER_INTENT else null

    fun startDataDownload(
        mode: GlassesSyncFlow = GlassesSyncFlow.CUSTOM,
        retryCount: Int = 0,
        isRetry: Boolean = false,
        afterP2pTeardown: Boolean = false,
        purpose: MediaDownloadPurpose = MediaDownloadPurpose.FULL_SYNC,
        /** The pending media count (`02 04`) was already asked for this sync ([checkPendingMediaThenStart]). */
        pendingCountChecked: Boolean = false,
    ) {
        if (host.rejectHeyCyanOnlyFeature("Wi-Fi media sync")) return

        if (!hasBluetooth(activity) || !hasWifiP2pPermission(activity)) {
            host.ensureGlassesTransportPermissions("Wi-Fi media sync") {
                startDataDownload(
                    mode = mode,
                    retryCount = retryCount,
                    isRetry = isRetry,
                    afterP2pTeardown = afterP2pTeardown,
                    purpose = purpose,
                    pendingCountChecked = pendingCountChecked,
                )
            }
            return
        }

        downloadFlowMode = mode
        mediaDownloadPurpose = purpose
        officialFlowRetryCount = retryCount
        // The fallback starts the hotspot with isRetry = true; any other start (including a remembered hotspot) is
        // a new sync, so a fallback flag left from an earlier sync must not mark it.
        if (!isRetry && !afterP2pTeardown) hotspotFallbackStarted = false
        hotspotFallbackPending = false
        if (!afterP2pTeardown) {
            syncAttemptCensusRecorded = false
            downloadMediaListReached = false
        }

        if (!afterP2pTeardown) {
        Log.i("DataDownload", "Starting BLE+WiFi P2P data download using ${mode.label}...")
        // Classic discovery slows Wi-Fi Direct: stop a pending audio-bond scan for the sync.
        com.fersaiyan.cyanbridge.glasses.HeyCyanClassicBond.postpone("media sync started")
        Log.i("DataDownload", "Sync session flow=${mode.label}")
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC, "sync started", mapOf("flow" to mode.name, "purpose" to purpose.name, "retry" to retryCount.toString()))
        Toast.makeText(activity, "Starting sync using ${mode.label}… Please do not exit the app during transfer.", Toast.LENGTH_LONG).show()

        // Check Bluetooth connection status
        if (!BleOperateManager.getInstance().isConnected) {
            Log.e("DataDownload", "Bluetooth not connected. Please connect to glasses first.")
            if (isHighQualityImageTransfer()) {
                finishHighQualityImageFailure("Bluetooth disconnected before full-resolution image transfer could start.", beforeStart = true)
                return
            }
            Toast.makeText(
                activity,
                "Bluetooth not connected. Please connect to glasses first.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        // Without HeyCyan's Bluetooth service no command reaches the glasses: neither route could ever start.
        com.fersaiyan.cyanbridge.glasses.HeyCyanServiceCheck.missing()?.let { missing ->
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
                "sync blocked: no HeyCyan service",
                mapOf("looks_like" to (missing.family?.name ?: "unknown")),
            )
            if (isHighQualityImageTransfer()) {
                finishHighQualityImageFailure(missing.reason, beforeStart = true)
                return
            }
            com.fersaiyan.cyanbridge.glasses.HeyCyanServiceCheck.explain(activity, missing)
            return
        }

        // Glasses that refused activation on this connection also refuse the Wi-Fi start: say why now
        // instead of waiting for the sync timeout.
        com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateTrigger.syncBlockedBy()?.let { blocked ->
            Log.w("DataDownload", "Sync not started: glasses gate settled as $blocked on this connection")
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
                "sync blocked by glasses activation",
                mapOf("result" to blocked.name),
            )
            if (isHighQualityImageTransfer()) {
                val text = com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGatePrompt.textFor(blocked)
                finishHighQualityImageFailure(text?.second ?: "The glasses refused the transfer.", beforeStart = true)
                return
            }
            com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateTrigger.explain(activity, blocked)
            return
        }

        // Check WiFi is enabled (required for WiFi Direct / P2P)
        val wifiManager = com.fersaiyan.cyanbridge.network.DeviceWifi.wifiManager(activity)
        if (wifiManager == null) {
            Log.e("DataDownload", "No Wi-Fi on this device")
            if (isHighQualityImageTransfer()) {
                finishHighQualityImageFailure(com.fersaiyan.cyanbridge.network.DeviceWifi.NO_WIFI_MESSAGE, beforeStart = true)
                return
            }
            Toast.makeText(activity, com.fersaiyan.cyanbridge.network.DeviceWifi.NO_WIFI_MESSAGE, Toast.LENGTH_LONG).show()
            return
        }
        if (!wifiManager.isWifiEnabled) {
            Log.e("DataDownload", "WiFi is disabled. WiFi must be on for P2P sync.")
            if (isHighQualityImageTransfer()) {
                finishHighQualityImageFailure("Wi-Fi must be enabled to retrieve the full-resolution image.", beforeStart = true)
                return
            }
            Toast.makeText(
                activity,
                "Please enable WiFi to sync with glasses.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        // Like the official app: ask the pending media count first and do not start Wi-Fi when there is nothing new
        // (the glasses then have no media index and close the media-list request, on every flow). AQC firmware does
        // not answer these commands; a photo question always has its new photo.
        if (!isRetry && !pendingCountChecked && purpose == MediaDownloadPurpose.FULL_SYNC && !isAqcMode()) {
            checkPendingMediaThenStart(mode, retryCount)
            return
        }

        if (mode == GlassesSyncFlow.HOTSPOT) {
            startHotspotDownload(purpose)
            return
        }

            if (GlassesSessionCoordinator.isOwnedBy(GlassesSession.MEDIA_SYNC)) {
                if (!isRetry || host.mediaSessionLease?.let(GlassesSessionCoordinator::isActive) != true) {
                    Log.w("DataDownload", "Media sync is already active or still tearing down")
                    Toast.makeText(activity, "Media sync is already using the glasses connection.", Toast.LENGTH_SHORT).show()
                    return
                }
            } else {
                host.mediaSessionLease = host.acquireExclusiveGlassesSession(GlassesSession.MEDIA_SYNC) ?: return
            }

            downloadCancelledByUser = false
            val teardownLease = host.mediaSessionLease
            // P2P removal is asynchronous. Start a retry only after the prior group is gone,
            // otherwise its delayed removal can tear down the newly formed group.
            teardownDownloadP2pSession(
                sendExitTransfer = false,
                hideTransferUi = false,
                releaseExclusiveSession = false,
                onTeardownComplete = {
                    if (downloadCancelledByUser) {
                        Log.i("DataDownload", "Sync was cancelled while waiting for P2P teardown")
                        host.releaseExclusiveGlassesSession(teardownLease)
                    } else {
                        startDataDownload(
                            mode = mode,
                            retryCount = retryCount,
                            isRetry = true,
                            afterP2pTeardown = true,
                            purpose = purpose,
                        )
                    }
                },
            )
            return
        }

        downloadCancelledByUser = false

        // Reset state for a fresh run
        downloadP2pConnected = false
        downloadBleIp = null
        downloadWifiIp = null
        downloadPhoneIsGroupOwner = null
        downloadInProgress = false
        downloadResolvedHttpIp = null
        p2pNetwork.downloadP2pNetwork = null
        lastDownloadBleIpAtMs = 0L
        officialDisconnectRecoveryJob?.cancel()
        officialDisconnectRecoveryJob = null
        resetDownloadSupportState()
        resetOfficialFlowState()
        createDownloadSession()
        if (mode == GlassesSyncFlow.ADAPTIVE) {
            startAdaptiveSyncSession()
        } else {
            adaptiveSyncSession = null
            adaptiveActiveRoute = null
            adaptiveSuccessfulWarmupMs = null
        }

        transferUi.resetTransferUiState()
        transferUi.setTransferUiVisible(true)
        transferUi.setTransferFlowLabel(mode)
        transferUi.setTransferDetail("Starting sync (${mode.label})...")
        startDownloadInitialPhaseWatchdog()

        if (!downloadNotifyListenerRegistered) {
            try {
                LargeDataHandler.getInstance().addOutDeviceListener(2, downloadNotifyListener)
                downloadNotifyListenerRegistered = true
                Log.i("DataDownload", "Registered download notify listener (cmdType=2)")
            } catch (e: Exception) {
                Log.e("DataDownload", "Failed to register download notify listener", e)
            }
        }

        val callback = object : WifiP2pManagerSingleton.WifiP2pCallback {
            override fun onWifiP2pEnabled() {
                Log.i("DataDownload", "WiFi P2P enabled")
            }

            override fun onWifiP2pDisabled() {
                Log.e("DataDownload", "WiFi P2P disabled")
            }

            override fun onPeersChanged(peers: Collection<WifiP2pDevice>) {
                Log.i("DataDownload", "Found ${peers.size} P2P devices")
                if (peers.isEmpty()) return
                downloadAnyPeerSeen = true

                // Debounce: Android often broadcasts PEERS_CHANGED multiple times
                // for the same peer list. Only process when the set actually changes.
                val currentHash = peers.map { it.deviceAddress }.toSet().hashCode()
                if (currentHash == lastPeerSetHash) return
                lastPeerSetHash = currentHash

                // Guard against redundant connection attempts (official app uses isP2PConnecting).
                if (downloadWifiP2pManager?.isConnecting() == true || downloadWifiP2pManager?.isConnected() == true) {
                    Log.i("DataDownload", "Already connecting/connected, skipping peer re-evaluation")
                    return
                }

                if (downloadFlowMode == GlassesSyncFlow.OFFICIAL_HEYCYAN) {
                    val target = GlassesP2pPeerSelector.selectOfficialLikelyGlassesPeer(peers)
                    if (target == null) {
                        val pairedName = try { DeviceManager.getInstance().deviceName } catch (_: Exception) { "?" }
                        val pairedMac = try { DeviceManager.getInstance().deviceAddress } catch (_: Exception) { "?" }
                        peers.forEach { seenP2pPeers.add("${it.deviceName}/${it.deviceAddress}") }
                        Log.i(
                            "DataDownload",
                            "Official flow: no exact glasses peer yet; paired=$pairedName/$pairedMac; discovered=${peers.map { "${it.deviceName}/${it.deviceAddress}" }}"
                        )
                        transferUi.setTransferDetail("Waiting for exact glasses P2P peer...")
                        return
                    }

                    downloadGlassesPeerSeen = true
                    Log.i(
                        "DataDownload",
                        "Official flow connecting to peer: ${target.deviceName} / ${target.deviceAddress}"
                    )
                    downloadP2pLink?.markConnectRequested()
                    downloadWifiP2pManager?.connectToDevice(target, syncGroupOwnerIntent())
                    return
                }

                val target = GlassesP2pPeerSelector.selectBestLikelyGlassesPeer(
                    peers,
                    customFlow = downloadFlowMode == GlassesSyncFlow.CUSTOM,
                )
                if (target == null) {
                    noMatchPeerCount++
                    val pairedName = try { DeviceManager.getInstance().deviceName } catch (_: Exception) { "?" }
                    val pairedMac = try { DeviceManager.getInstance().deviceAddress } catch (_: Exception) { "?" }
                    peers.forEach { seenP2pPeers.add("${it.deviceName}/${it.deviceAddress}") }
                    Log.i(
                        "DataDownload",
                        "No likely glasses peer yet (x$noMatchPeerCount); paired=$pairedName/$pairedMac; ignoring discovered peers: ${peers.map { "${it.deviceName}/${it.deviceAddress}" }}"
                    )
                    transferUi.setTransferDetail("Waiting for glasses P2P peer...")
                    if (downloadFlowMode == GlassesSyncFlow.CUSTOM) {
                        restartCustomDiscoveryAfterNoMatch(pairedDevice = "$pairedName/$pairedMac")
                    }
                    return
                }

                downloadGlassesPeerSeen = true
                noMatchPeerCount = 0
                adaptiveSyncSession?.mark(
                    AdaptiveSyncCheckpoint.MATCHING_PEER_FOUND,
                    "name=${target.deviceName.orEmpty().take(40)}",
                )
                Log.i(
                    "DataDownload",
                    "Connecting to peer: ${target.deviceName} / ${target.deviceAddress}"
                )
                downloadP2pLink?.markConnectRequested()
                downloadWifiP2pManager?.connectToDevice(target, syncGroupOwnerIntent())
            }

            override fun onThisDeviceChanged(device: WifiP2pDevice) {
                Log.i(
                    "DataDownload",
                    "This device changed: ${device.deviceName} - ${device.status}"
                )
            }

            override fun onConnected(info: WifiP2pInfo) {
                Log.i(
                    "DataDownload",
                    "P2P connected: groupFormed=${info.groupFormed}, isGroupOwner=${info.isGroupOwner}"
                )
                onDownloadP2pConnected(info)
            }

            override fun onDisconnected() {
                Log.i("DataDownload", "P2P disconnected")
                downloadP2pConnected = false
                downloadP2pLink?.markGroupFormed(false)
                p2pNetwork.downloadP2pNetwork = null
                p2pNetwork.unbindProcessFromNetwork()

                val shouldRecover = when (downloadFlowMode) {
                    GlassesSyncFlow.OFFICIAL_HEYCYAN -> {
                        !downloadCancelledByUser &&
                            (!downloadInitialPhaseCompleted || downloadAttemptJob?.isActive == true || downloadInProgress)
                    }

                    GlassesSyncFlow.CUSTOM -> {
                        !downloadCancelledByUser &&
                            (downloadAttemptJob?.isActive == true || downloadInProgress)
                    }

                    GlassesSyncFlow.ADAPTIVE -> {
                        !downloadCancelledByUser &&
                            (isDownloadInitialPhaseActive() || downloadAttemptJob?.isActive == true || downloadInProgress)
                    }

                    // The hotspot flow never forms a Wi-Fi Direct group.
                    GlassesSyncFlow.HOTSPOT -> false
                }
                if (shouldRecover) {
                    if (downloadFlowMode == GlassesSyncFlow.OFFICIAL_HEYCYAN) {
                        Log.i("DataDownload", "Official flow: P2P disconnected during sync; restarting discovery in 2000ms")
                        transferUi.setTransferDetail("P2P disconnected; retrying official flow...")
                        downloadWifiP2pManager?.discoverPeersStable()
                        officialDisconnectRecoveryJob?.cancel()
                        officialDisconnectRecoveryJob = CoroutineScope(Dispatchers.Main).launch {
                            delay(2000)
                            if (downloadCancelledByUser) return@launch
                            if (downloadP2pConnected) return@launch
                            downloadWifiP2pManager?.startPeerDiscovery()
                        }
                    } else {
                        Log.i("DataDownload", "P2P disconnected during sync; restarting peer discovery")
                        transferUi.setTransferDetail("P2P disconnected; retrying discovery...")
                        downloadWifiP2pManager?.discoverPeersStable()
                        downloadWifiP2pManager?.startPeerDiscovery()
                    }
                }
            }

            override fun onPeerDiscoveryStarted() {
                Log.i("DataDownload", "Peer discovery started")
                if (downloadFlowMode == GlassesSyncFlow.ADAPTIVE) {
                    // Process one copy of an unchanged peer set in every completed discovery
                    // round. The old cross-round hash suppressed recovery when the same TVs or
                    // printers remained visible.
                    lastPeerSetHash = 0
                }
            }

            override fun onPeerDiscoveryFailed(reason: Int) {
                Log.e("DataDownload", "Peer discovery failed: $reason")
            }

            override fun onConnectRequestSent() {
                Log.i("DataDownload", "Connect request sent")
                adaptiveSyncSession?.mark(AdaptiveSyncCheckpoint.CONNECT_REQUEST_ACCEPTED)
            }

            override fun onConnectRequestFailed(reason: Int) {
                Log.e("DataDownload", "Connect request failed: $reason")
            }

            override fun connecting() {
                Log.i("DataDownload", "Connecting to P2P device...")
            }

            override fun cancelConnect() {
                Log.i("DataDownload", "P2P connection cancelled")
            }

            override fun cancelConnectFail(reason: Int) {
                Log.e("DataDownload", "Cancel connect failed: $reason")
            }

            override fun retryAlsoFailed() {
                if (isHighQualityImageTransfer()) {
                    finishHighQualityImageFailure(
                        "Wi-Fi Direct could not connect to the glasses for the full-resolution image.",
                    )
                    return
                }
                if (downloadFlowMode == GlassesSyncFlow.OFFICIAL_HEYCYAN && officialFlowRetryCount < officialFlowRetryLimit) {
                    restartOfficialWholeFlow("P2P connection retry failed")
                    return
                }
                if (downloadFlowMode == GlassesSyncFlow.ADAPTIVE) {
                    adaptiveSyncSession?.mark(
                        AdaptiveSyncCheckpoint.P2P_CONNECT_FAILED,
                        "connect_retry_exhausted",
                    )
                    setTransferDetailForSession(downloadSessionId, "P2P connect failed; adaptive discovery is continuing...")
                }
                Log.e("DataDownload", "P2P connection retry failed")
            }
        }

        // The shared session registers the receiver and callback and clears the vendor retry
        // state; it first waits for any previous owner's group teardown to be confirmed.
        val sessionId = downloadSessionId
        GlassesNetworkSessionCoordinator.openHeyCyanLinkAsync(
            activity,
            GlassesLinkClient.HEYCYAN_MEDIA_SYNC,
            callback,
        ) { link ->
            if (link == null) {
                if (isDownloadSessionActive(sessionId)) {
                    showDownloadError("Wi-Fi Direct is still busy with another glasses session. Please retry sync.", stage = "busy")
                }
                return@openHeyCyanLinkAsync
            }
            if (!isDownloadSessionActive(sessionId) || downloadP2pTeardownInProgress) {
                Log.i("DataDownload", "Sync ended while claiming the glasses link; releasing it")
                GlassesNetworkSessionCoordinator.closeHeyCyanLink(activity, link) {}
                return@openHeyCyanLinkAsync
            }
            downloadP2pLink = link

            // Start scanning for the glasses over WiFi Direct
            link.manager.startPeerDiscovery(
                // Only the Adaptive flow keeps the glasses state when discovery times out.
                allowDeviceResetOnTimeout = mode != GlassesSyncFlow.ADAPTIVE,
            )

            transferUi.setTransferDetail(
                when (mode) {
                    GlassesSyncFlow.OFFICIAL_HEYCYAN -> "Waiting for P2P + BLE IP (HeyCyan flow)..."
                    GlassesSyncFlow.CUSTOM,
                    GlassesSyncFlow.ADAPTIVE,
                    GlassesSyncFlow.HOTSPOT,
                    -> "Waiting for glasses IP and HTTP server..."
                }
            )

            // Ask the glasses (over BLE) to bring up WiFi/P2P and report their IP,
            // mirroring the official app's importAlbum() flow.
            sendTransferModeCommandWithRetry(sessionId = sessionId)
            if (mode == GlassesSyncFlow.ADAPTIVE) {
                startAdaptiveCheckpointRecovery(sessionId)
            }
        }
    }

    /**
     * Send transfer mode [0x02,0x01,0x04] with retry on error=-1. The HeyCyan and Custom flows
     * send the reset [0x02,0x01,0x0F] before each retry; the adaptive flow retries once without
     * reset and permits a single reset only after a repeated refusal with no progress.
     */
    /** The glasses' pending media from `02 04` for this sync (support info); null when not asked or not answered. */
    @Volatile
    private var lastPendingMedia: Triple<Int, Int, Int>? = null

    /**
     * `02 04` first (photos, videos, recordings not yet downloaded). Zero: say there is nothing new and stop (no
     * Wi-Fi, no fallback, no census failure). No answer within [PENDING_COUNT_TIMEOUT_MS]: sync as before.
     */
    private fun checkPendingMediaThenStart(mode: GlassesSyncFlow, retryCount: Int) {
        lastPendingMedia = null
        activity.lifecycleScope.launch {
            val reply = kotlinx.coroutines.CompletableDeferred<Triple<Int, Int, Int>?>()
            runCatching {
                LargeDataHandler.getInstance().glassesControl(byteArrayOf(0x02, 0x04)) { _, resp ->
                    reply.complete(if (resp.dataType == 4) Triple(resp.imageCount, resp.videoCount, resp.recordCount) else null)
                }
            }.onFailure { reply.complete(null) }
            val counts = kotlinx.coroutines.withTimeoutOrNull(PENDING_COUNT_TIMEOUT_MS) { reply.await() }
            lastPendingMedia = counts
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
                "pending media",
                mapOf("counts" to (counts?.let { "${it.first}/${it.second}/${it.third}" } ?: "no answer"), "flow" to mode.name),
            )
            if (counts != null &&
                com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks.nothingToSync(counts.first, counts.second, counts.third)
            ) {
                Log.i("DataDownload", "Sync not started: the glasses have no pending media")
                Toast.makeText(activity, com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks.NOTHING_NEW, Toast.LENGTH_LONG).show()
                return@launch
            }
            startDataDownload(mode = mode, retryCount = retryCount, purpose = MediaDownloadPurpose.FULL_SYNC, pendingCountChecked = true)
        }
    }

    /**
     * The glasses refused the transfer because they are busy (recording, camera, AI conversation, update): say so and
     * stop, as the official app does. No hotspot fallback and no census failure: the sync never really started.
     */
    private fun stopForGlassesBusy(work: com.fersaiyan.cyanbridge.shared.glasses.GlassesBusyWork) {
        val message = com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks.busyMessage(work)
        Log.i("DataDownload", "Sync stopped: $message (flow=${downloadFlowMode.label})")
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
            "sync stopped: glasses busy",
            mapOf("work" to work.name, "flow" to downloadFlowMode.name),
        )
        downloadCancelledByUser = true
        finishDownloadInitialPhase("glasses busy")
        teardownDownloadP2pSession(sendExitTransfer = false, hideTransferUi = true)
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    /**
     * Glasses that refuse the transfer (not activated) and stay locked refuse every retry and the hotspot too: stop
     * with the activation step instead of waiting for the timeouts. [resent]: the unlock worked and sent it again.
     */
    private fun stopIfRefused(sessionId: Long, sentAt: Long, resent: () -> Boolean) {
        val gate = com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateTrigger
        launchDownloadSession {
            withTimeoutOrNull(TRANSFER_MODE_COMMAND_TIMEOUT_MS) { while (gate.lastControlRefusalAt < sentAt) delay(200) }
                ?: return@launchDownloadSession
            setTransferDetailForSession(sessionId, "Your glasses need to be activated first…")
            gate.awaitUnlock(resent)
            if (resent()) return@launchDownloadSession
            withContext(Dispatchers.Main) {
                if (!isDownloadControlActive(sessionId)) return@withContext
                val message = gate.refusalMessage()
                Log.w("DataDownload", "Sync stopped: the glasses refused the transfer and stayed locked ($message)")
                recordSyncCensus(success = false, stage = HeyCyanHotspotSync.STAGE_REFUSED)
                if (isHighQualityImageTransfer()) {
                    finishHighQualityImageFailure(message, beforeStart = true)
                    return@withContext
                }
                downloadCancelledByUser = true
                finishDownloadInitialPhase("transfer refused")
                teardownDownloadP2pSession(sendExitTransfer = false, hideTransferUi = true)
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun sendTransferModeCommandWithRetry(
        sessionId: Long,
        attempt: Int = 1,
        maxAttempts: Int = 3,
        delayMs: Long = 2000L,
    ) {
        if (!isDownloadControlActive(sessionId)) {
            Log.i("DataDownload", "Skipping transfer-mode command for inactive session=$sessionId")
            return
        }
        if (downloadFlowMode == GlassesSyncFlow.ADAPTIVE) {
            val commandReserved = adaptiveSyncSession?.noteTransferCommand(attempt, maxSends = 3) == true
            if (!commandReserved) {
                Log.w("DataDownload", "Adaptive transfer-command budget exhausted; preserving current checkpoint state")
                return
            }
        }
        transferModeCommandTimeoutJob?.cancel()
        transferModeCommandSequence++
        val commandSequence = transferModeCommandSequence
        val commandSentAtMs = System.currentTimeMillis()
        transferModeCommandAttempt = attempt
        transferModeCommandSentAtMs = commandSentAtMs
        transferModeCommandCallbackReceived = false
        if (attempt == 1) {
            transferModeCommandEvidenceReceived = false
        }
        transferModeCommandCallbackDataType = null
        transferModeCommandCallbackError = null
        Log.i(
            "DataDownload",
            "Sending glassesControl[0x02,0x01,0x04] (attempt $attempt/$maxAttempts); " +
                "official callback watchdog=${TRANSFER_MODE_COMMAND_TIMEOUT_MS}ms",
        )
        transferModeCommandTimeoutJob = launchDownloadSession { watchdogSessionId ->
            delay(TRANSFER_MODE_COMMAND_TIMEOUT_MS)
            if (watchdogSessionId != sessionId || !isDownloadControlActive(sessionId)) return@launchDownloadSession
            if (commandSequence != transferModeCommandSequence) return@launchDownloadSession
            if (!HeyCyanP2pPolicy.transferCommandTimedOut(
                    transferModeCommandCallbackReceived,
                    transferModeCommandEvidenceReceived,
                )
            ) return@launchDownloadSession

            Log.w(
                "DataDownload",
                "Transfer mode command did not return within ${TRANSFER_MODE_COMMAND_TIMEOUT_MS}ms " +
                    "and no P2P/BLE-IP evidence arrived (attempt $attempt/$maxAttempts)",
            )
            withContext(Dispatchers.Main) {
                transferUi.setTransferDetail("Glasses did not acknowledge transfer mode")
                if (downloadFlowMode == GlassesSyncFlow.OFFICIAL_HEYCYAN) {
                    stopOfficialFlowForRetry(
                        "The glasses did not acknowledge transfer mode within 10 seconds.",
                        resetDeviceP2p = false,
                        stage = "transfer_no_ack",
                    )
                } else if (downloadFlowMode == GlassesSyncFlow.ADAPTIVE) {
                    transferUi.setTransferDetail("No transfer response yet; adaptive recovery is continuing...")
                }
            }
        }
        // If the gated transfer command gets the firmware's 0x03 NAK (pre-auth/pre-bind gate),
        // the gate trigger runs the offline unlock and then invokes this one-shot retry of the command.
        val resent = java.util.concurrent.atomic.AtomicBoolean(false)
        com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateTrigger.registerGatedRetry {
            resent.set(true)
            LargeDataHandler.getInstance().glassesControl(wifiDirectTransferModeCommand()) { _, _ -> }
        }
        stopIfRefused(sessionId, android.os.SystemClock.uptimeMillis(), resent::get)
        LargeDataHandler.getInstance().glassesControl(
            wifiDirectTransferModeCommand()
        ) { _, resp ->
            val isLatestCommand = commandSequence == transferModeCommandSequence
            val callbackLatencyMs = System.currentTimeMillis() - commandSentAtMs
            if (resp.dataType == 1 && resp.errorCode == 1) downloadGlassesConfirmedWifiDirect = true
            if (isLatestCommand) {
                transferModeCommandCallbackReceived = true
                transferModeCommandCallbackDataType = resp.dataType
                transferModeCommandCallbackError = resp.errorCode
                transferModeCommandTimeoutJob?.cancel()
                transferModeCommandTimeoutJob = null
                transferModeCommandCallbackLatencyMs = callbackLatencyMs
            }
            Log.i(
                "DataDownload",
                "glassesControl[0x02,0x01,0x04] (attempt $attempt/$maxAttempts) -> " +
                    "dataType=${resp.dataType}, error=${resp.errorCode}, latency=${callbackLatencyMs}ms, " +
                    "sequence=$commandSequence,latest=$isLatestCommand"
            )
            if (downloadFlowMode == GlassesSyncFlow.ADAPTIVE) {
                adaptiveSyncSession?.mark(
                    AdaptiveSyncCheckpoint.TRANSFER_CALLBACK,
                    "attempt=$attempt,sequence=$commandSequence,latest=$isLatestCommand," +
                        "data_type=${resp.dataType},error=${resp.errorCode},latency_ms=$callbackLatencyMs",
                )
            }
            if (!isLatestCommand) {
                Log.i("DataDownload", "Ignoring stale transfer-mode callback sequence=$commandSequence")
            } else if (!isDownloadControlActive(sessionId)) {
                Log.i("DataDownload", "Ignoring transfer-mode response for inactive session=$sessionId")
            } else if (mediaDownloadPurpose == MediaDownloadPurpose.FULL_SYNC &&
                com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks.busyWork(resp.dataType, resp.errorCode, resp.workTypeIng) != null
            ) {
                stopForGlassesBusy(
                    com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks.busyWork(resp.dataType, resp.errorCode, resp.workTypeIng)!!,
                )
            } else if (resp.errorCode == -1 && attempt < maxAttempts) {
                if (
                    downloadFlowMode == GlassesSyncFlow.ADAPTIVE &&
                    (transferModeCommandEvidenceReceived || downloadP2pConnected || downloadInProgress)
                ) {
                    Log.i(
                        "DataDownload",
                        "Ignoring late transfer-command refusal because adaptive sync already has healthy transport evidence",
                    )
                    return@glassesControl
                }
                Log.w("DataDownload", "Transfer mode command refused (error=-1); retrying after ${delayMs}ms")
                launchDownloadSession { retrySessionId ->
                    if (retrySessionId != sessionId || !isDownloadControlActive(sessionId)) {
                        return@launchDownloadSession
                    }
                    delay(delayMs)
                    if (!isDownloadControlActive(sessionId)) {
                        return@launchDownloadSession
                    }
                    if (
                        downloadFlowMode == GlassesSyncFlow.ADAPTIVE &&
                        (transferModeCommandEvidenceReceived || downloadP2pConnected || downloadInProgress)
                    ) {
                        Log.i("DataDownload", "Skipping adaptive command retry because transport progressed during backoff")
                        return@launchDownloadSession
                    }
                    if (
                        downloadFlowMode == GlassesSyncFlow.ADAPTIVE &&
                        (adaptiveSyncSession?.transferCommandSends ?: 0) >= 3
                    ) {
                        Log.i("DataDownload", "Skipping adaptive reset because no transfer-command budget remains")
                        return@launchDownloadSession
                    }
                    // Adaptive flow first retries the command while preserving the current
                    // discovery state. It spends its one glasses reset only after a repeated
                    // refusal; the HeyCyan and Custom flows keep the vendor reset behavior.
                    val shouldReset = downloadFlowMode != GlassesSyncFlow.ADAPTIVE || attempt > 1
                    if (shouldReset) {
                        if (!resetTransferP2pForRetry(sessionId)) {
                            Log.w("DataDownload", "Pre-retry P2P reset did not complete; not sending another transfer command")
                            return@launchDownloadSession
                        }
                        if (downloadFlowMode == GlassesSyncFlow.ADAPTIVE) {
                            adaptiveSyncSession?.noteDeviceReset()
                            transferModeCommandEvidenceReceived = false
                        }
                        delay(500)
                    }
                    if (isDownloadControlActive(sessionId)) {
                        sendTransferModeCommandWithRetry(
                            sessionId = sessionId,
                            attempt = attempt + 1,
                            maxAttempts = maxAttempts,
                            delayMs = delayMs,
                        )
                    }
                }
            }
        }
    }

    private suspend fun resetTransferP2pForRetry(sessionId: Long): Boolean {
        if (!isDownloadControlActive(sessionId)) return false
        if (downloadWifiP2pManager?.isJoinInFlight() == true) {
            // [0x02,0x01,0x0F] makes the glasses drop the group we are joining.
            Log.i("DataDownload", "Skipping pre-retry P2P reset: P2P join in flight")
            return false
        }
        val resetAccepted = withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine<Boolean> { continuation ->
                try {
                    LargeDataHandler.getInstance().glassesControl(
                        byteArrayOf(0x02, 0x01, 0x0F),
                    ) { _, response ->
                        Log.d(
                            "DataDownload",
                            "Pre-retry reset [0x02,0x01,0x0F] -> error=${response.errorCode}",
                        )
                        if (continuation.isActive) {
                            // The vendor parser leaves work type 0x0F at its default errorCode=1.
                            // HeyCyan ignores these response fields; callback arrival is completion.
                            continuation.resume(
                                HeyCyanP2pPolicy.resetCallbackAllowsRetry(
                                    callbackReceived = true,
                                    parsedErrorCode = response.errorCode,
                                ),
                            ) {}
                        }
                    }
                } catch (e: Exception) {
                    Log.w("DataDownload", "Failed to send pre-retry P2P reset", e)
                    if (continuation.isActive) continuation.resume(false) {}
                }
            }
        }
        if (resetAccepted == null) {
            Log.w("DataDownload", "Pre-retry P2P reset timed out; retaining the current media session")
            return false
        }
        return resetAccepted && isDownloadControlActive(sessionId)
    }

    private fun setTransferPlan(jpg: Int, mp4: Int, opus: Int) {
        finishDownloadInitialPhase("media list resolved")
        transferUi.setTransferPlan(jpg, mp4, opus)
    }

    private fun createDownloadSession() {
        downloadSessionJob?.cancel()
        val job = SupervisorJob()
        downloadSessionJob = job
        downloadSessionScope = CoroutineScope(job + Dispatchers.IO)
        downloadSessionId++
        vendorAlbumDownloader = if (downloadFlowMode == GlassesSyncFlow.OFFICIAL_HEYCYAN) {
            VendorAlbumDownloader(
                destinationDir = File(activity.cacheDir, "heycyan_album/$downloadSessionId"),
                requestTag = "cyanbridge_heycyan_album_$downloadSessionId",
            )
        } else {
            null
        }
    }

    private fun cancelDownloadSession() {
        vendorAlbumDownloader?.cancel()
        vendorAlbumDownloader?.clear()
        vendorAlbumDownloader = null
        downloadSessionJob?.cancel()
        downloadSessionJob = null
        downloadSessionScope = null
    }

    private fun isDownloadSessionActive(sessionId: Long): Boolean {
        return sessionId == downloadSessionId &&
            downloadSessionJob?.isActive == true &&
            !downloadCancelledByUser
    }

    private fun isDownloadControlActive(sessionId: Long): Boolean {
        return isDownloadSessionActive(sessionId) &&
            !downloadP2pTeardownInProgress &&
            GlassesSessionCoordinator.currentSession() == GlassesSession.MEDIA_SYNC
    }

    private fun launchDownloadSession(block: suspend CoroutineScope.(Long) -> Unit): Job? {
        val scope = downloadSessionScope ?: return null
        val sessionId = downloadSessionId
        return scope.launch {
            block(sessionId)
        }
    }

    private fun setTransferDetailForSession(sessionId: Long, text: String) {
        if (!isDownloadSessionActive(sessionId)) return
        activity.runOnUiThread {
            if (isDownloadSessionActive(sessionId)) {
                transferUi.setTransferDetail(text)
            }
        }
    }

    private fun maybeReportFileProgress(
        sessionId: Long,
        mediaType: String,
        fileName: String,
        bytesCopied: Long,
        totalBytes: Long,
        startedAtMs: Long,
    ) {
        val now = System.currentTimeMillis()
        if (now - transferUi.lastFileProgressUiAtMs < 750L && bytesCopied < totalBytes) return
        transferUi.lastFileProgressUiAtMs = now

        val speedBps = if (startedAtMs > 0L) {
            val elapsedMs = (now - startedAtMs).coerceAtLeast(1L)
            (bytesCopied * 1000L) / elapsedMs
        } else {
            0L
        }
        val percent = if (totalBytes > 0L) ((bytesCopied * 100L) / totalBytes).coerceIn(0L, 100L) else -1L
        val (typeDone, typeTotal) = when (mediaType) {
            "photo" -> transferUi.transferDoneJpg to transferUi.transferTotalJpg
            "video" -> transferUi.transferDoneMp4 to transferUi.transferTotalMp4
            else -> transferUi.transferDoneOpus to transferUi.transferTotalOpus
        }
        val detail = if (percent >= 0L) {
            "Downloading $mediaType ${typeDone + 1}/$typeTotal: ${percent}% (${TransferProgressPresenter.formatTransferBytes(bytesCopied)}/${TransferProgressPresenter.formatTransferBytes(totalBytes)} at ${TransferProgressPresenter.formatTransferBytes(speedBps)}/s)"
        } else {
            "Downloading $mediaType ${typeDone + 1}/$typeTotal: ${TransferProgressPresenter.formatTransferBytes(bytesCopied)} at ${TransferProgressPresenter.formatTransferBytes(speedBps)}/s"
        }
        if (!isDownloadSessionActive(sessionId)) return
        activity.runOnUiThread {
            if (!isDownloadSessionActive(sessionId)) return@runOnUiThread
            transferUi.renderFileProgress(detail, bytesCopied, totalBytes)
        }
        Log.i(
            "DataDownload",
            "Media progress: type=$mediaType, file=$fileName, bytes=$bytesCopied/$totalBytes, speed=${speedBps}B/s, flow=${downloadFlowMode.label}"
        )
        if (downloadFlowMode == GlassesSyncFlow.ADAPTIVE && bytesCopied > 0L) {
            adaptiveSyncSession?.mark(
                AdaptiveSyncCheckpoint.MEDIA_FILE_PROGRESS,
                "type=$mediaType,bytes=$bytesCopied,total=$totalBytes",
            )
        }
    }

    private fun startDownloadInitialPhaseWatchdog() {
        downloadInitialPhaseTimeoutJob?.cancel()
        downloadInitialPhaseTimeoutJob = CoroutineScope(Dispatchers.Main).launch {
            val timeoutMs = if (downloadFlowMode == GlassesSyncFlow.ADAPTIVE) {
                ADAPTIVE_INITIAL_PHASE_TIMEOUT_MS
            } else {
                downloadInitialPhaseTimeoutMs
            }
            delay(timeoutMs)
            val sessionStillStuck = !downloadInitialPhaseCompleted &&
                !downloadCancelledByUser &&
                !downloadInProgress &&
                host.dashboardTransferState().isVisible

            if (!sessionStillStuck) return@launch

            val waitedSeconds = ((System.currentTimeMillis() - downloadStartedAtMs) / 1000L).coerceAtLeast(1L)
            Log.w("DataDownload", "Initial P2P sync phase timed out after ${waitedSeconds}s (flow=${downloadFlowMode.label})")

            if (isHighQualityImageTransfer()) {
                finishHighQualityImageFailure(
                    "Timed out waiting for the glasses Wi-Fi connection for the full-resolution image.",
                )
                return@launch
            }

            if (downloadFlowMode == GlassesSyncFlow.OFFICIAL_HEYCYAN) {
                // Wi-Fi Direct retry first when the phone saw the glasses, else the hotspot (recoverOfficialFailure).
                if (recoverOfficialFailure("HeyCyan flow timed out after ${waitedSeconds}s", stage = "initial_timeout")) return@launch
                if (officialFlowRetryCount < officialFlowRetryLimit) {
                    restartOfficialWholeFlow("initial sync timeout after ${waitedSeconds}s")
                    return@launch
                }
            }

            if (downloadFlowMode == GlassesSyncFlow.ADAPTIVE) {
                val checkpoint = adaptiveSyncSession?.lastCheckpoint?.name ?: "NONE"
                showDownloadError(
                    "Adaptive sync exhausted its bounded recovery budget at checkpoint $checkpoint after ${waitedSeconds}s.",
                    cleanup = true,
                    userMessage = syncFailureHint(),
                    stage = "initial_timeout",
                )
                return@launch
            }

            // Custom (and the HeyCyan app flow after its retries): nothing moved over Wi-Fi Direct, so try the hotspot.
            if (tryHotspotFallback("no media list over Wi-Fi Direct after ${waitedSeconds}s", stage = "initial_timeout")) return@launch

            recordSyncCensus(success = false, stage = "initial_timeout")
            transferUi.setTransferDetail(vpnBlockHint() ?: "Sync is taking longer than expected")
            // Give up: release the glasses session (it was still held, so the next Sync tap did nothing).
            teardownDownloadP2pSession(sendExitTransfer = true, hideTransferUi = false)
            maybeShowP2pSyncLogHelp(
                reason = "CyanBridge got stuck before media transfer started. The sync button was pressed ${waitedSeconds}s ago and the transfer counters never advanced.",
            )
        }
    }

    private fun finishDownloadInitialPhase(reason: String) {
        if (downloadInitialPhaseCompleted) return
        downloadInitialPhaseCompleted = true
        downloadInitialPhaseTimeoutJob?.cancel()
        downloadInitialPhaseTimeoutJob = null
        Log.i("DataDownload", "Initial sync phase completed: $reason (flow=${downloadFlowMode.label})")
    }

    private fun resetDownloadSupportState() {
        downloadMediaIndexFailure = false
        downloadInitialPhaseTimeoutJob?.cancel()
        downloadInitialPhaseTimeoutJob = null
        downloadInitialPhaseCompleted = false
        downloadSupportDialogShown = false
        downloadStartedAtMs = System.currentTimeMillis()
        noMatchPeerCount = 0
        downloadP2pRestartCount = 0
        seenP2pPeers.clear()
        downloadAnyPeerSeen = false
        downloadGlassesPeerSeen = false
        downloadGlassesConfirmedWifiDirect = false
        downloadWifiLinkUp = false
        downloadPhoneJoinedGroup = false
        downloadLastGlassesWifiError = null
        syncEvidenceRecorded = false
        WifiP2pManagerSingleton.getInstance(activity).resetDiscoveryTelemetry()
        lastPeerSetHash = 0
        transferModeCommandTimeoutJob?.cancel()
        transferModeCommandTimeoutJob = null
        transferModeCommandAttempt = 0
        transferModeCommandSequence = 0
        transferModeCommandSentAtMs = 0L
        transferModeCommandCallbackLatencyMs = null
        transferModeCommandCallbackReceived = false
        transferModeCommandEvidenceReceived = false
        transferModeCommandCallbackDataType = null
        transferModeCommandCallbackError = null
        p2pNetwork.selectedDownloadNetworkSummary = "none"
        officialFlowRetryRequired = false
        adaptiveRecoveryJob?.cancel()
        adaptiveRecoveryJob = null
        adaptiveActiveRoute = null
        adaptiveSuccessfulWarmupMs = null
        adaptiveProfileResultRecorded = false
    }

    private fun startAdaptiveSyncSession() {
        val glassesName = runCatching { DeviceManager.getInstance().deviceName }.getOrNull()
        val glassesAddress = runCatching { DeviceManager.getInstance().deviceAddress }.getOrNull()
        val app = runCatching { MyApplication.getInstance() }.getOrNull()
        val key = AdaptiveP2pProfileStore.profileKey(
            phoneManufacturer = Build.MANUFACTURER,
            phoneModel = Build.MODEL,
            androidSdk = Build.VERSION.SDK_INT,
            glassesName = glassesName,
            glassesAddress = glassesAddress,
            hardwareVersion = app?.hardwareVersion,
            firmwareVersion = app?.firmwareVersion,
        )
        val profile = AdaptiveP2pProfileStore.load(activity, key)
        adaptiveSyncSession = AdaptiveP2pSyncSession(
            profileKey = key,
            profile = profile,
            clockMs = android.os.SystemClock::elapsedRealtime,
        ).also { session ->
            session.mark(
                AdaptiveSyncCheckpoint.BLE_READY,
                "learned_route=${profile.preferredRoute?.name ?: profile.candidateRoute?.name ?: "none"}",
            )
        }
        Log.i(
            "DataDownload",
            "Adaptive sync profile=$key preferredRoute=${profile.preferredRoute} candidateRoute=${profile.candidateRoute} " +
                "preferredWarmupMs=${profile.preferredWarmupMs} completed=${profile.completedSyncs}",
        )
    }

    private fun startAdaptiveCheckpointRecovery(sessionId: Long) {
        adaptiveRecoveryJob?.cancel()
        adaptiveRecoveryJob = launchDownloadSession { recoverySessionId ->
            if (recoverySessionId != sessionId) return@launchDownloadSession
            val startedAt = android.os.SystemClock.elapsedRealtime()

            suspend fun waitUntil(offsetMs: Long) {
                val remaining = startedAt + offsetMs - android.os.SystemClock.elapsedRealtime()
                if (remaining > 0L) delay(remaining)
            }

            waitUntil(ADAPTIVE_COMMAND_RETRY_AT_MS)
            if (!isDownloadControlActive(sessionId)) return@launchDownloadSession
            if (!transferModeCommandEvidenceReceived && transferModeCommandAttempt < 2) {
                Log.i("DataDownload", "Adaptive recovery: resending transfer command without P2P reset")
                setTransferDetailForSession(sessionId, "Retrying the glasses transfer command...")
                sendTransferModeCommandWithRetry(
                    sessionId = sessionId,
                    attempt = 2,
                    maxAttempts = 3,
                    delayMs = 2_000L,
                )
            }

            waitUntil(ADAPTIVE_DISCOVERY_RESTART_AT_MS)
            if (!isDownloadControlActive(sessionId)) return@launchDownloadSession
            if (!downloadP2pConnected) {
                Log.i("DataDownload", "Adaptive recovery: restarting Android discovery while preserving glasses state")
                adaptiveSyncSession?.noteDiscoveryRestart()
                downloadP2pRestartCount++
                lastPeerSetHash = 0
                setTransferDetailForSession(sessionId, "Restarting Android Wi-Fi Direct discovery...")
                downloadWifiP2pManager?.restartPeerDiscovery()
            }

            waitUntil(ADAPTIVE_IP_RETRY_AT_MS)
            if (!isDownloadControlActive(sessionId)) return@launchDownloadSession
            if (downloadP2pConnected && downloadBleIp.isNullOrBlank()) {
                val nextAttempt = (transferModeCommandAttempt + 1).coerceIn(2, 3)
                Log.i("DataDownload", "Adaptive recovery: P2P formed without BLE IP; requesting transfer metadata again")
                setTransferDetailForSession(sessionId, "P2P connected; requesting the glasses IP again...")
                sendTransferModeCommandWithRetry(
                    sessionId = sessionId,
                    attempt = nextAttempt,
                    maxAttempts = 3,
                    delayMs = 2_000L,
                )
            }

            waitUntil(ADAPTIVE_DEVICE_RESET_AT_MS)
            if (!isDownloadControlActive(sessionId)) return@launchDownloadSession
            if (!downloadP2pConnected && adaptiveSyncSession?.deviceResets == 0) {
                Log.i("DataDownload", "Adaptive recovery: spending the bounded glasses P2P reset")
                setTransferDetailForSession(sessionId, "Resetting the glasses Wi-Fi Direct state once...")
                if (resetTransferP2pForRetry(sessionId)) {
                    adaptiveSyncSession?.noteDeviceReset()
                    adaptiveSyncSession?.noteDiscoveryRestart()
                    transferModeCommandEvidenceReceived = false
                    downloadP2pRestartCount++
                    lastPeerSetHash = 0
                    downloadWifiP2pManager?.restartPeerDiscovery()
                    delay(500L)
                    if (isDownloadControlActive(sessionId)) {
                        sendTransferModeCommandWithRetry(
                            sessionId = sessionId,
                            attempt = 3,
                            maxAttempts = 3,
                            delayMs = 2_000L,
                        )
                    }
                }
            }
        }
    }

    private fun resetOfficialFlowState() {
        officialSystemSuccess = false
        officialBleCallbackSuccess = false
    }

    fun isOfficialSyncActive(): Boolean {
        return downloadFlowMode == GlassesSyncFlow.OFFICIAL_HEYCYAN &&
            !downloadCancelledByUser &&
            host.dashboardTransferState().isVisible
    }

    private fun restartOfficialWholeFlow(reason: String) {
        val nextRetry = officialFlowRetryCount + 1
        Log.w(
            "DataDownload",
            "Official flow retrying whole import sequence ($nextRetry/$officialFlowRetryLimit) because $reason"
        )
        transferUi.setTransferDetail("Official flow retrying sync...")
        startDataDownload(
            mode = GlassesSyncFlow.OFFICIAL_HEYCYAN,
            retryCount = nextRetry,
            isRetry = true,
        )
    }

    /** One recent-events entry with the evidence that tells glasses-side from phone-side Wi-Fi Direct failures. */
    private fun recordSyncEvidence() {
        if (syncEvidenceRecorded) return
        syncEvidenceRecorded = true
        val discovery = WifiP2pManagerSingleton.getInstance(activity).discoveryTelemetry()
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
            "sync evidence",
            linkedMapOf(
                "glasses_wifi_direct" to downloadGlassesConfirmedWifiDirect.toString(),
                "any_peer" to downloadAnyPeerSeen.toString(),
                "peer_lists" to discovery["p2p_peer_lists_received"].orEmpty(),
                "discovery" to discovery["p2p_discovery_state"].orEmpty(),
                "glasses_error" to (downloadLastGlassesWifiError ?: ""),
            ),
        )
    }

    private fun glassesCondition(): GlassesCondition =
        GlassesConditionState.snapshot().freshAt(System.currentTimeMillis(), GLASSES_CONDITION_MAX_AGE_MS)

    /**
     * Plain explanation when this sync never saw the glasses' Wi-Fi Direct peer (no peer at all, no group, no
     * BLE-reported IP). The glasses' transfer-mode reply `dataType 1 / errorCode 1` means their Wi-Fi Direct is up
     * which puts the problem on the phone side. Null otherwise.
     */
    private fun glassesWifiStartHint(): String? {
        // "Reached the glasses" = OUR glasses peer was found / connected / gave an IP — NOT merely that some P2P peer
        // was seen (a nearby TV or streaming stick counts as a peer and used to suppress this hint: field 2026-11-24).
        val glassesReached = downloadGlassesPeerSeen || downloadP2pConnected || !downloadBleIp.isNullOrBlank()
        val otherPeersSeen = downloadAnyPeerSeen && !downloadGlassesPeerSeen
        return GlassesWifiStartHint.message(
            glassesCondition(),
            peerSeen = glassesReached,
            glassesWifiUp = downloadGlassesConfirmedWifiDirect,
            peerName = runCatching { GlassesP2pPeerSelector.expectedOfficialP2pName() }.getOrNull(),
            otherPeersSeen = otherPeersSeen,
        )
    }

    /**
     * Plain explanation when the Wi-Fi Direct link came up in this sync but a VPN covers the app: its tunnel also
     * carries the requests for the glasses' private address.
     */
    private fun vpnBlockHint(): String? = GlassesSyncVpnHint.message(
        p2pNetwork.vpnState(),
        glassesReached = downloadWifiLinkUp || downloadP2pConnected || !downloadBleIp.isNullOrBlank(),
    )

    /** This sync's media-list request failed the way a missing/locked media index does (HeyCyanSyncChecks). */
    @Volatile
    private var downloadMediaIndexFailure = false

    /**
     * The most likely cause of a failed sync, when one is known: a VPN in the way, else the glasses' missing media
     * index, else the glasses' Wi-Fi start.
     */
    private fun syncFailureHint(): String? = vpnBlockHint()
        ?: (if (downloadMediaIndexFailure) com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks.MEDIA_INDEX_HINT else null)
        ?: glassesWifiStartHint()

    private fun maybeShowP2pSyncLogHelp(
        reason: String,
        title: String = "P2P sync is stuck",
        dismissButtonLabel: String = "Later",
    ) {
        recordSyncEvidence()
        if (downloadSupportDialogShown || activity.isFinishing || activity.isDestroyed) return
        downloadSupportDialogShown = true
        DebugLogSupport.showSupportOptionsDialog(
            activity = activity,
            title = "$title (${downloadFlowMode.label})",
            issueType = "P2P/WiFi sync issue",
            description = "Flow: ${downloadFlowMode.label}\n\n$reason" +
                (syncFailureHint()?.let { "\n\nLikely cause: $it" } ?: ""),
            extraInfo = syncSupportExtraInfo(),
            dismissButtonLabel = dismissButtonLabel,
        )
    }

    /** Sync state attached to support reports; the adaptive keys stay empty for other flows. */
    private fun syncSupportExtraInfo(): LinkedHashMap<String, String> = linkedMapOf(
        "transfer_detail" to host.dashboardTransferState().detail,
        "pending_media_photos_videos_recordings" to (lastPendingMedia?.let { "${it.first}/${it.second}/${it.third}" } ?: "not asked or no answer"),
        "media_index_failure" to downloadMediaIndexFailure.toString(),
        "transfer_counts" to host.dashboardTransferState().countsLabel,
        "download_flow_mode" to downloadFlowMode.label,
        "download_ble_ip" to (downloadBleIp ?: ""),
        "download_wifi_ip" to (downloadWifiIp ?: ""),
        "download_http_ip" to (downloadResolvedHttpIp ?: ""),
        "download_p2p_connected" to downloadP2pConnected.toString(),
        "download_in_progress" to downloadInProgress.toString(),
        "download_phone_is_group_owner" to (downloadPhoneIsGroupOwner?.toString() ?: "unknown"),
        "transfer_mode_command_attempt" to transferModeCommandAttempt.toString(),
        "transfer_mode_command_sequence" to transferModeCommandSequence.toString(),
        "transfer_mode_callback_received" to transferModeCommandCallbackReceived.toString(),
        "transfer_mode_callback_latency_ms" to (transferModeCommandCallbackLatencyMs?.toString() ?: ""),
        "transfer_mode_callback_data_type" to (transferModeCommandCallbackDataType?.toString() ?: ""),
        "transfer_mode_callback_error" to (transferModeCommandCallbackError?.toString() ?: ""),
        "transfer_mode_evidence_received" to transferModeCommandEvidenceReceived.toString(),
        "expected_official_p2p_name" to GlassesP2pPeerSelector.expectedOfficialP2pName(),
        "selected_download_network" to p2pNetwork.selectedDownloadNetworkSummary,
        "seen_p2p_peers" to seenP2pPeers.joinToString(", "),
        "any_p2p_peer_seen" to downloadAnyPeerSeen.toString(),
        "glasses_confirmed_wifi_direct" to downloadGlassesConfirmedWifiDirect.toString(),
        "glasses_wifi_error" to (downloadLastGlassesWifiError ?: ""),
        "glasses_charging" to (glassesCondition().charging?.toString() ?: "unknown"),
        "glasses_battery_pct" to (glassesCondition().batteryPercent?.toString() ?: ""),
        "glasses_temperature_c" to (glassesCondition().temperatureCelsius?.toString() ?: ""),
        "active_glasses_session" to (GlassesSessionCoordinator.currentSession()?.name ?: "none"),
        "ota_active" to host.isOtaActive().toString(),
        "adaptive_route" to (adaptiveActiveRoute?.name ?: ""),
        "adaptive_warmup_ms" to (adaptiveSuccessfulWarmupMs?.toString() ?: ""),
        "adaptive_profile_key" to (adaptiveSyncSession?.profileKey ?: ""),
        "adaptive_command_sends" to (adaptiveSyncSession?.transferCommandSends?.toString() ?: "0"),
        "adaptive_discovery_restarts" to (adaptiveSyncSession?.discoveryRestarts?.toString() ?: "0"),
        "adaptive_device_resets" to (adaptiveSyncSession?.deviceResets?.toString() ?: "0"),
        "vpn_active" to p2pNetwork.isVpnActive().toString(),
        "vpn_covers_app" to p2pNetwork.vpnState().coversApp.toString(),
        "wifi_link_up" to downloadWifiLinkUp.toString(),
        "official_heycyan_installed" to OfficialHeyCyanApp.isInstalled(activity).toString(),
        "adaptive_trace" to (adaptiveSyncSession?.traceSummary() ?: ""),
    ).apply {
        // Phone side of a missing Wi-Fi Direct peer (log_mwqq8cyw): did discovery run, did Android deliver peer lists,
        // and the phone's Wi-Fi state.
        putAll(WifiP2pManagerSingleton.getInstance(activity).discoveryTelemetry())
        putAll(com.fersaiyan.cyanbridge.network.DeviceWifi.phoneWifiState(activity))
    }

    private suspend fun downloadMediaList(deviceIp: String, sessionId: Long) {
        if (!isDownloadSessionActive(sessionId)) return
        if (downloadFlowMode == GlassesSyncFlow.OFFICIAL_HEYCYAN) {
            downloadVendorMediaList(deviceIp, sessionId)
            return
        }
        try {
            coroutineContext.ensureActive()
            // Lock the device IP for the whole transfer session.
            downloadResolvedHttpIp = deviceIp
            val url = "http://$deviceIp/files/media.config"
            Log.i("DataDownload", "Downloading media list from: $url")

            withContext(Dispatchers.Main) {
                if (!isDownloadSessionActive(sessionId)) return@withContext
                transferUi.showIndeterminateProgress()
                transferUi.setTransferDetail("Fetching media list...")
            }

            var content: String? = null
            p2pNetwork.httpGet(URL(url), 10000, 30000) { stream, _ ->
                content = stream.bufferedReader().use { it.readText() }
            }

            coroutineContext.ensureActive()
            if (!isDownloadSessionActive(sessionId)) return

            content?.let { mediaConfig ->
                Log.i("DataDownload", "=== MEDIA CONFIG CONTENT ===")
                Log.i("DataDownload", mediaConfig)
                Log.i("DataDownload", "=== END MEDIA CONFIG ===")
                parseMediaList(mediaConfig, deviceIp, sessionId)
            } ?: run {
                Log.e("DataDownload", "Failed to download media list.")
                withContext(Dispatchers.Main) {
                    if (isDownloadSessionActive(sessionId)) {
                        showDownloadError("Failed to download media list.", stage = "media_list")
                    }
                }
            }
        } catch (e: CancellationException) {
            Log.i("DataDownload", "Media list download cancelled for session=$sessionId")
            throw e
        } catch (e: Exception) {
            if (!isDownloadSessionActive(sessionId)) return
            Log.e("DataDownload", "Error downloading media list: ${e.message}", e)
            withContext(Dispatchers.Main) {
                if (!isDownloadSessionActive(sessionId)) return@withContext
                when (e) {
                    is java.io.IOException -> {
                        if (e.message?.contains("Cleartext HTTP traffic") == true) {
                            showDownloadError("Network security blocked HTTP connection. Please check app settings.", stage = "media_list")
                        } else if (e.message?.contains("Failed to connect") == true) {
                            showDownloadError("Cannot connect to glasses device. Please ensure P2P connection is established.", stage = "media_list")
                        } else {
                            showDownloadError("Network error: ${e.message}", stage = "media_list")
                        }
                    }
                    else -> showDownloadError("Download failed: ${e.message}", stage = "media_list")
                }
            }
        }
    }

    private suspend fun downloadVendorMediaList(deviceIp: String, sessionId: Long) {
        val downloader = vendorAlbumDownloader
        if (downloader == null) {
            withContext(Dispatchers.Main) {
                if (isDownloadSessionActive(sessionId)) {
                    showDownloadError("HeyCyan downloader was not initialized.")
                }
            }
            return
        }

        val url = "http://$deviceIp/files/media.config"
        Log.i("DataDownload", "HeyCyan vendor downloader fetching media list: $url")
        withContext(Dispatchers.Main) {
            if (isDownloadSessionActive(sessionId)) {
                transferUi.showIndeterminateProgress()
                transferUi.setTransferDetail("Fetching media list with HeyCyan downloader...")
            }
        }

        var lastError = "unknown error"
        repeat(2) { attemptIndex ->
            coroutineContext.ensureActive()
            if (!isDownloadSessionActive(sessionId)) return
            val attempt = attemptIndex + 1
            val result = downloader.download(url, "media.config")
            if (result.isSuccess) {
                val configFile = result.file ?: return
                val content = runCatching { configFile.readText() }.getOrNull()
                configFile.delete()
                if (content != null) {
                    Log.i("DataDownload", "HeyCyan vendor downloader fetched media.config on attempt $attempt/2")
                    parseMediaList(content, deviceIp, sessionId)
                    return
                }
                lastError = "downloaded media.config could not be read"
            } else {
                lastError = "code=${result.errorCode}, detail=${result.errorDetail}"
                Log.w(
                    "DataDownload",
                    "HeyCyan media.config download failed (attempt $attempt/2): $lastError"
                )
            }
        }

        withContext(Dispatchers.Main) {
            if (isDownloadSessionActive(sessionId)) {
                showDownloadError("Failed to download media list with HeyCyan downloader: $lastError", stage = "media_list")
            }
        }
    }
    
        private suspend fun parseMediaList(content: String, deviceIp: String, sessionId: Long) {
            // Parse the media configuration file content - this is a text file containing media file names.
            Log.i("DataDownload", "Parsing media list content...")
            // Wi-Fi Direct worked: the glasses served their media list over it.
            withContext(Dispatchers.Main) { if (isDownloadSessionActive(sessionId)) downloadMediaListReached = true }
            
            try {
                coroutineContext.ensureActive()
                if (!isDownloadSessionActive(sessionId)) return
                // Split by line, each line should be a file name
                val lines = content.trim().lines()
                val jpgFiles = mutableListOf<String>()
                val mp4Files = mutableListOf<String>()
                val opusFiles = mutableListOf<String>()
                val vendorQueue = mutableListOf<VendorMediaItem>()
                var otherFiles = 0
                
                lines.forEach { line ->
                    val trimmedLine = line.trim()
                    if (trimmedLine.isNotEmpty()) {
                        when {
                            trimmedLine.endsWith(".jpg", ignoreCase = true) ||
                                trimmedLine.endsWith(".jpeg", ignoreCase = true) -> {
                                jpgFiles.add(trimmedLine)
                                vendorQueue.add(VendorMediaItem(trimmedLine, VendorMediaType.PHOTO))
                                Log.i("DataDownload", "Found JPG file: $trimmedLine")
                            }

                            trimmedLine.endsWith(".mp4", ignoreCase = true) -> {
                                mp4Files.add(trimmedLine)
                                vendorQueue.add(VendorMediaItem(trimmedLine, VendorMediaType.VIDEO))
                                Log.i("DataDownload", "Found MP4 file: $trimmedLine")
                            }

                            trimmedLine.endsWith(".opus", ignoreCase = true) -> {
                                opusFiles.add(trimmedLine)
                                vendorQueue.add(VendorMediaItem(trimmedLine, VendorMediaType.AUDIO))
                                Log.i("DataDownload", "Found OPUS file: $trimmedLine")
                            }

                            else -> {
                                otherFiles++
                                Log.i("DataDownload", "Found other file: $trimmedLine")
                            }
                        }
                    }
                }

                Log.i(
                    "DataDownload",
                    "Media list parsed: jpg=${jpgFiles.size}, mp4=${mp4Files.size}, opus=${opusFiles.size}, other=$otherFiles"
                )

                if (isHighQualityImageTransfer()) {
                    if (jpgFiles.isEmpty()) {
                        finishHighQualityImageFailure(
                            "The glasses did not report a full-resolution JPG in media.config.",
                        )
                    } else {
                        downloadLatestHighQualityImage(jpgFiles, deviceIp, sessionId)
                    }
                    return
                }

                withContext(Dispatchers.Main) {
                    if (!isDownloadSessionActive(sessionId)) return@withContext
                    setTransferPlan(jpgFiles.size, mp4Files.size, opusFiles.size)
                    val total = jpgFiles.size + mp4Files.size + opusFiles.size
                    transferUi.setTransferDetail("Preparing downloads (0/$total)...")
                }

                if (jpgFiles.isEmpty() && mp4Files.isEmpty() && opusFiles.isEmpty()) {
                    Log.w("DataDownload", "No JPG/MP4/OPUS files found in media.config")
                    withContext(Dispatchers.Main) {
                        if (isDownloadSessionActive(sessionId)) {
                            // Wi-Fi Direct worked and there is simply nothing new: a success, as the hotspot counts it.
                            showDownloadSuccess("No new media on the glasses.")
                        }
                    }
                    return
                }

                withContext(Dispatchers.Main) {
                    if (isDownloadSessionActive(sessionId)) {
                        Toast.makeText(
                            activity,
                            "Transferring media files. Please do not close or exit the app during transfer.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }

                // Download everything we understand. Keep P2P bound until all downloads finish.
                if (downloadFlowMode == GlassesSyncFlow.OFFICIAL_HEYCYAN) {
                    downloadAllMediaFilesVendor(vendorQueue, deviceIp, sessionId)
                } else {
                    downloadAllMediaFiles(jpgFiles, mp4Files, opusFiles, deviceIp, sessionId)
                }
                
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isDownloadSessionActive(sessionId)) return
                Log.e("DataDownload", "Error parsing media list: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    if (isDownloadSessionActive(sessionId)) {
                        showDownloadError("Failed to parse media list: ${e.message}", stage = "media_list")
                    }
                }
            }
        }

    private suspend fun downloadLatestHighQualityImage(
        jpgFiles: List<String>,
        deviceIp: String,
        sessionId: Long,
    ) {
        val request = highQualityImageRequest ?: return
        val latestFileName = jpgFiles.maxWithOrNull(
            compareBy<String> { GlassesMediaLibrary.parseTakenTimeMillisFromFilename(it) ?: Long.MIN_VALUE }
                .thenBy { it },
        ) ?: run {
            finishHighQualityImageFailure("No full-resolution JPG was available for this image question.")
            return
        }

        val outputDir = (activity.getExternalFilesDir("image-questions") ?: File(activity.filesDir, "image-questions"))
            .apply { mkdirs() }
        val safeName = File(latestFileName).name
        val output = File(outputDir, "AI_Full_${System.currentTimeMillis()}_$safeName")
        val partial = File(output.parentFile, "${output.name}.part")
        val url = URL("http://$deviceIp/files/$latestFileName")
        val downloadStartedAtMs = System.currentTimeMillis()

        withContext(Dispatchers.Main) {
            if (isDownloadSessionActive(sessionId)) {
                transferUi.setTransferDetail("Downloading latest full-resolution photo...")
            }
        }
        Log.i("ImageQuestion", "Requesting full-resolution HeyCyan photo: $url")

        val downloaded = runCatching {
            partial.delete()
            p2pNetwork.httpGet(url, connectTimeoutMs = 15_000, readTimeoutMs = 60_000) { input, _ ->
                partial.outputStream().buffered(128 * 1024).use { outputStream ->
                    input.copyTo(outputStream, bufferSize = 128 * 1024)
                }
            }
        }.getOrElse { error ->
            Log.e("ImageQuestion", "Full-resolution image download failed", error)
            false
        }

        if (!downloaded || !partial.exists() || partial.length() <= 0L) {
            partial.delete()
            finishHighQualityImageFailure("Could not download the latest full-resolution photo from the glasses.")
            return
        }
        if (!partial.renameTo(output)) {
            partial.delete()
            finishHighQualityImageFailure("Could not prepare the full-resolution photo for the AI provider.")
            return
        }
        if (!isDownloadSessionActive(sessionId) || !host.isDecodableImageFile(output)) {
            output.delete()
            finishHighQualityImageFailure("The full-resolution photo transfer was incomplete or invalid.")
            return
        }

        val transferDurationMs = System.currentTimeMillis() - request.captureStartedAtMs
        completeHighQualityImageTransfer(output, transferDurationMs)
    }

    private fun completeHighQualityImageTransfer(file: File, transferDurationMs: Long) {
        if (!isHighQualityImageTransfer()) {
            file.delete()
            return
        }
        highQualityImageRequest = null
        if (downloadFlowMode != GlassesSyncFlow.HOTSPOT) DeviceProfileStore.setHotspotPreferredSelected(activity, false)
        recordAdaptiveSyncSuccess()
        recordSyncCensus(success = true, purpose = MediaDownloadPurpose.IMAGE_QUESTION)
        finishDownloadInitialPhase("full-resolution image downloaded")
        teardownDownloadP2pSession(
            sendExitTransfer = true,
            hideTransferUi = true,
            onTeardownComplete = {
                mediaDownloadPurpose = MediaDownloadPurpose.FULL_SYNC
                activity.runOnUiThread {
                    host.onImageReadyForQuestion(
                        imagePath = file.absolutePath,
                        source = ImageQuestionSource.HIGH_QUALITY,
                        transferDurationMs = transferDurationMs,
                    )
                }
            },
        )
    }

    /**
     * [beforeStart]: the sync could not start at all (glasses disconnected, Wi-Fi off, activation refused); that is
     * neither a Wi-Fi Direct failure nor a reason to try the hotspot.
     */
    private fun finishHighQualityImageFailure(reason: String, beforeStart: Boolean = false) {
        val request = highQualityImageRequest ?: return
        if (!beforeStart && ignoreStaleWifiDirectFailure(reason)) return
        if (!beforeStart) {
            // Once Wi-Fi Direct served the media list it worked; a missing or broken photo would be the same over
            // the hotspot, so only a Wi-Fi Direct that never got that far falls back.
            val listReached = downloadMediaListReached
            val stage = if (listReached) "photo_after_list" else "photo_before_list"
            if (!listReached && tryHotspotFallback(reason, stage = stage)) return
            recordSyncCensus(success = false, stage = stage, purpose = MediaDownloadPurpose.IMAGE_QUESTION)
        }
        recordAdaptiveSyncFailure(reason)
        host.cancelParallelAudioQuestion()
        activity.runOnUiThread {
            if (!isHighQualityImageTransfer()) return@runOnUiThread
            Log.e("ImageQuestion", "Full-resolution retrieval failed: $reason")
            finishDownloadInitialPhase("full-resolution image failed")
            teardownDownloadP2pSession(
                sendExitTransfer = true,
                hideTransferUi = true,
                onTeardownComplete = {
                    mediaDownloadPurpose = MediaDownloadPurpose.FULL_SYNC
                    activity.runOnUiThread { showHighQualityImageFailureDialog(request, reason) }
                },
            )
        }
    }

    private fun showHighQualityImageFailureDialog(
        request: HighQualityImageRequest,
        reason: String,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        check(
            ImageQuestionSourcePolicy.onHighQualityFailure() ==
                com.fersaiyan.cyanbridge.ai.image.ImageSourceResolution.AWAITING_EXPLICIT_FALLBACK_CHOICE,
        )
        ExpressiveDialogs.alert(
            activity,
            title = "High-quality image unavailable",
            message = "$reason\n\nCyanBridge has not sent a preview automatically.",
            confirm = ExpressiveDialogs.Action("Retry high quality") {
                when (ImageQuestionSourcePolicy.resolveHighQualityFailure(HighQualityFailureChoice.RETRY_HIGH_QUALITY)) {
                    com.fersaiyan.cyanbridge.ai.image.ImageSourceResolution.HIGH_QUALITY -> {
                        highQualityImageRequest = request
                        host.pendingImageQuestionSource = ImageQuestionSource.HIGH_QUALITY
                        requestHighQualityImageForQuestion(request.sourceTag)
                    }
                    else -> Unit
                }
            },
            dismiss = ExpressiveDialogs.Action("Use fast preview") {
                if (
                    ImageQuestionSourcePolicy.resolveHighQualityFailure(HighQualityFailureChoice.USE_FAST_PREVIEW) ==
                    com.fersaiyan.cyanbridge.ai.image.ImageSourceResolution.FAST_PREVIEW
                ) {
                    highQualityImageRequest = null
                    host.pendingImageQuestionSource = ImageQuestionSource.FAST_PREVIEW
                    host.requestImageThumbnailForQuestion(request.sourceTag)
                }
            },
            neutral = ExpressiveDialogs.Action("Cancel") {
                if (
                    ImageQuestionSourcePolicy.resolveHighQualityFailure(HighQualityFailureChoice.CANCEL) ==
                    com.fersaiyan.cyanbridge.ai.image.ImageSourceResolution.CANCELLED
                ) {
                    highQualityImageRequest = null
                    host.clearPendingVoiceImageQuestion(request.sourceTag)
                }
            },
        )
    }

    private suspend fun downloadAllMediaFilesVendor(
        files: List<VendorMediaItem>,
        deviceIp: String,
        sessionId: Long,
    ) {
        val downloader = vendorAlbumDownloader ?: return
        Log.i("DataDownload", "Starting HeyCyan vendor media queue: files=${files.size}")
        val tally = MediaSyncTally()

        for (item in files) {
            coroutineContext.ensureActive()
            if (!isDownloadSessionActive(sessionId)) return
            if (!PhoneRoomForSync.hasRoom(activity.cacheDir, item.type)) return stopForFullPhone(tally, sessionId)

            var imported = false
            for (attempt in 1..2) {
                if (imported || !isDownloadSessionActive(sessionId)) break
                coroutineContext.ensureActive()

                val url = "http://$deviceIp/files/${item.fileName}"
                val startedAtMs = System.currentTimeMillis()
                withContext(Dispatchers.Main) {
                    if (isDownloadSessionActive(sessionId)) {
                        val (done, total) = vendorTypeProgress(item.type)
                        transferUi.setTransferDetail(
                            "Downloading ${item.type.progressLabel} ${done + 1}/$total with HeyCyan downloader..."
                        )
                    }
                }
                Log.i(
                    "DataDownload",
                    "HeyCyan queue downloading ${item.fileName} (attempt $attempt/2): $url"
                )

                val result = downloader.download(url, item.fileName) { downloaded, total ->
                    maybeReportFileProgress(
                        sessionId = sessionId,
                        mediaType = item.type.progressLabel,
                        fileName = item.fileName,
                        bytesCopied = downloaded,
                        totalBytes = total,
                        startedAtMs = startedAtMs,
                    )
                }

                if (result.isSuccess) {
                    val file = result.file
                    imported = file != null && mediaLibrary.importVendorMediaFile(file, item)
                    file?.delete()
                    if (imported) {
                        Log.i("DataDownload", "HeyCyan queue imported: ${item.fileName}")
                    } else {
                        Log.e("DataDownload", "HeyCyan queue could not import ${item.fileName} (attempt $attempt/2)")
                    }
                } else {
                    Log.w(
                        "DataDownload",
                        "HeyCyan queue download failed for ${item.fileName} (attempt $attempt/2): code=${result.errorCode}, detail=${result.errorDetail}"
                    )
                }

                if (!imported && attempt == 1) {
                    withContext(Dispatchers.Main) {
                        if (isDownloadSessionActive(sessionId)) {
                            transferUi.setTransferDetail("Download failed; retrying ${item.fileName}...")
                        }
                    }
                }
            }

            if (!imported) {
                if (tally.skip(item.fileName)) continue
                stopAfterRepeatedFailures(sessionId)
                return
            }
            tally.imported()

            withContext(Dispatchers.Main) {
                if (!isDownloadSessionActive(sessionId)) return@withContext
                transferUi.onTransferItemDone(
                    when (item.type) {
                        VendorMediaType.PHOTO -> "jpg"
                        VendorMediaType.VIDEO -> "mp4"
                        VendorMediaType.AUDIO -> "opus"
                    }
                )
                transferUi.setTransferDetail("Downloaded ${transferUi.transferItemSummary()}")
            }
        }

        withContext(Dispatchers.Main) {
            if (isDownloadSessionActive(sessionId)) finishMediaDownload(tally)
        }
    }

    private suspend fun stopAfterRepeatedFailures(sessionId: Long) = withContext(Dispatchers.Main) {
        if (isDownloadSessionActive(sessionId)) {
            showDownloadError(
                "The sync stopped after ${MediaSyncTally.MAX_IN_A_ROW} files in a row could not be downloaded. Please sync again.",
                stage = "download",
            )
        }
    }

    /** Wi-Fi Direct works, so this is no failure and no reason to try the hotspot: the other files wait on the glasses. */
    private suspend fun stopForFullPhone(tally: MediaSyncTally, sessionId: Long) {
        val message = MediaSyncTexts.phoneFull()
        withContext(Dispatchers.Main) {
            if (!isDownloadSessionActive(sessionId)) return@withContext
            showDownloadSuccess("${tally.imported} files downloaded")
            showPhoneFull(tally.imported, message)
        }
    }

    private fun showPhoneFull(imported: Int, message: String) {
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
            "sync stopped: phone almost full",
            mapOf("flow" to downloadFlowMode.name, "imported" to imported.toString()),
        )
        if (activity.isFinishing || activity.isDestroyed) return
        ExpressiveDialogs.alert(
            activity,
            title = MediaSyncTally.SKIPPED_TITLE,
            message = message,
            confirm = ExpressiveDialogs.Action("OK") {},
        )
    }

    /** All files were tried: a success that names the files left out, or a failure when none came over. */
    private fun finishMediaDownload(tally: MediaSyncTally) {
        when {
            tally.skipped.isEmpty() -> showDownloadSuccess("All ${tally.imported} files downloaded successfully!")
            tally.imported == 0 -> showDownloadError("Could not download ${tally.skipped.joinToString()}.", stage = "download")
            else -> {
                showDownloadSuccess("${tally.imported} files downloaded")
                showSkippedFiles(tally.imported, tally.skipped)
            }
        }
    }

    private fun vendorTypeProgress(type: VendorMediaType): Pair<Int, Int> {
        return when (type) {
            VendorMediaType.PHOTO -> transferUi.transferDoneJpg to transferUi.transferTotalJpg
            VendorMediaType.VIDEO -> transferUi.transferDoneMp4 to transferUi.transferTotalMp4
            VendorMediaType.AUDIO -> transferUi.transferDoneOpus to transferUi.transferTotalOpus
        }
    }

    private suspend fun downloadAllMediaFiles(
        jpgFiles: List<String>,
        mp4Files: List<String>,
        opusFiles: List<String>,
        deviceIp: String,
        sessionId: Long,
    ) {
            Log.i(
                "DataDownload",
                "Starting download: jpg=${jpgFiles.size}, mp4=${mp4Files.size}, opus=${opusFiles.size}"
            )

            val totalAll = jpgFiles.size + mp4Files.size + opusFiles.size
            withContext(Dispatchers.Main) {
                if (!isDownloadSessionActive(sessionId)) return@withContext
                if (totalAll > 0) {
                    transferUi.showDeterminateProgressStart()
                }
                transferUi.setTransferDetail("Downloading 0/$totalAll...")
            }
            
            val tally = MediaSyncTally()
            var jpgSuccess = 0
            var jpgFail = 0
            var mp4Success = 0
            var mp4Fail = 0
            var opusSuccess = 0
            var opusFail = 0
            
            for ((index, fileName) in jpgFiles.withIndex()) {
                try {
                    coroutineContext.ensureActive()
                    if (!isDownloadSessionActive(sessionId)) return
                    if (!PhoneRoomForSync.hasRoom(activity.cacheDir, VendorMediaType.PHOTO)) return stopForFullPhone(tally, sessionId)
                    withContext(Dispatchers.Main) {
                        if (!isDownloadSessionActive(sessionId)) return@withContext
                        transferUi.setTransferDetail("Downloading photo ${index + 1}/${jpgFiles.size}...")
                    }
                    Log.i("DataDownload", "Downloading file ${index + 1}/${jpgFiles.size}: $fileName")

                    val success = downloadSingleJpgFile(fileName, deviceIp)
                    if (success) {
                        jpgSuccess++
                        tally.imported()
                        Log.i("DataDownload", "✓ Successfully downloaded: $fileName")
                    } else {
                        jpgFail++
                        Log.e("DataDownload", "✗ Failed to download: $fileName")
                        if (!tally.skip(fileName)) return stopAfterRepeatedFailures(sessionId)
                    }

                    withContext(Dispatchers.Main) {
                        if (!isDownloadSessionActive(sessionId)) return@withContext
                        transferUi.onTransferItemDone("jpg")
                        transferUi.setTransferDetail("Downloaded ${transferUi.transferItemSummary()}")
                    }
                    
                    // Add a small delay to avoid excessively fast requests
                    delay(500)
                    
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isDownloadSessionActive(sessionId)) return
                    jpgFail++
                    Log.e("DataDownload", "Error downloading $fileName: ${e.message}", e)
                    if (!tally.skip(fileName)) return stopAfterRepeatedFailures(sessionId)

                    withContext(Dispatchers.Main) {
                        if (!isDownloadSessionActive(sessionId)) return@withContext
                        transferUi.onTransferItemDone("jpg")
                        transferUi.setTransferDetail("Downloaded ${transferUi.transferItemSummary()} (with errors)")
                    }
                }
            }

            for ((index, fileName) in mp4Files.withIndex()) {
                try {
                    coroutineContext.ensureActive()
                    if (!isDownloadSessionActive(sessionId)) return
                    if (!PhoneRoomForSync.hasRoom(activity.cacheDir, VendorMediaType.VIDEO)) return stopForFullPhone(tally, sessionId)
                    withContext(Dispatchers.Main) {
                        if (!isDownloadSessionActive(sessionId)) return@withContext
                        transferUi.setTransferDetail("Downloading video ${index + 1}/${mp4Files.size}...")
                    }
                    Log.i("DataDownload", "Downloading video ${index + 1}/${mp4Files.size}: $fileName")

                    val success = downloadSingleMp4File(fileName, deviceIp, sessionId)
                    if (success) {
                        mp4Success++
                        tally.imported()
                        Log.i("DataDownload", "✓ Successfully downloaded: $fileName")
                    } else {
                        mp4Fail++
                        Log.e("DataDownload", "✗ Failed to download: $fileName")
                        if (!tally.skip(fileName)) return stopAfterRepeatedFailures(sessionId)
                    }

                    withContext(Dispatchers.Main) {
                        if (!isDownloadSessionActive(sessionId)) return@withContext
                        transferUi.onTransferItemDone("mp4")
                        transferUi.setTransferDetail("Downloaded ${transferUi.transferItemSummary()}")
                    }

                    // Videos are larger; be gentler.
                    delay(800)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isDownloadSessionActive(sessionId)) return
                    mp4Fail++
                    Log.e("DataDownload", "Error downloading $fileName: ${e.message}", e)
                    if (!tally.skip(fileName)) return stopAfterRepeatedFailures(sessionId)

                    withContext(Dispatchers.Main) {
                        if (!isDownloadSessionActive(sessionId)) return@withContext
                        transferUi.onTransferItemDone("mp4")
                        transferUi.setTransferDetail("Downloaded ${transferUi.transferItemSummary()} (with errors)")
                    }
                }
            }

            for ((index, fileName) in opusFiles.withIndex()) {
                try {
                    coroutineContext.ensureActive()
                    if (!isDownloadSessionActive(sessionId)) return
                    if (!PhoneRoomForSync.hasRoom(activity.cacheDir, VendorMediaType.AUDIO)) return stopForFullPhone(tally, sessionId)
                    withContext(Dispatchers.Main) {
                        if (!isDownloadSessionActive(sessionId)) return@withContext
                        transferUi.setTransferDetail("Downloading audio ${index + 1}/${opusFiles.size}...")
                    }
                    Log.i("DataDownload", "Downloading audio ${index + 1}/${opusFiles.size}: $fileName")

                    val success = downloadSingleOpusFile(fileName, deviceIp)
                    if (success) {
                        opusSuccess++
                        tally.imported()
                        Log.i("DataDownload", "✓ Successfully downloaded: $fileName")
                    } else {
                        opusFail++
                        Log.e("DataDownload", "✗ Failed to download: $fileName")
                        if (!tally.skip(fileName)) return stopAfterRepeatedFailures(sessionId)
                    }

                    withContext(Dispatchers.Main) {
                        if (!isDownloadSessionActive(sessionId)) return@withContext
                        transferUi.onTransferItemDone("opus")
                        transferUi.setTransferDetail("Downloaded ${transferUi.transferItemSummary()}")
                    }

                    delay(500)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!isDownloadSessionActive(sessionId)) return
                    opusFail++
                    Log.e("DataDownload", "Error downloading $fileName: ${e.message}", e)
                    if (!tally.skip(fileName)) return stopAfterRepeatedFailures(sessionId)

                    withContext(Dispatchers.Main) {
                        if (!isDownloadSessionActive(sessionId)) return@withContext
                        transferUi.onTransferItemDone("opus")
                        transferUi.setTransferDetail("Downloaded ${transferUi.transferItemSummary()} (with errors)")
                    }
                }
            }
            
            // Show final result
            val totalFail = jpgFail + mp4Fail + opusFail
            Log.i(
                "DataDownload",
                "Download completed: jpg=$jpgSuccess/${jpgFiles.size} ok, mp4=$mp4Success/${mp4Files.size} ok, opus=$opusSuccess/${opusFiles.size} ok, failed=$totalFail"
            )
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC, "download counts",
                mapOf(
                    "jpg" to "$jpgSuccess/${jpgFiles.size}", "mp4" to "$mp4Success/${mp4Files.size}",
                    "opus" to "$opusSuccess/${opusFiles.size}", "failed" to totalFail.toString(),
                ),
            )
            
            withContext(Dispatchers.Main) {
                if (!isDownloadSessionActive(sessionId)) return@withContext
                finishMediaDownload(tally)
            }
    }

    private suspend fun downloadSingleJpgFile(fileName: String, deviceIp: String): Boolean {
        return retryAdaptiveMediaFile(fileName) {
            downloadSingleJpgFileOnce(fileName, deviceIp)
        }
    }

    private suspend fun downloadSingleJpgFileOnce(fileName: String, deviceIp: String): Boolean {
        return try {
            val url = "http://$deviceIp/files/$fileName"
            Log.i("DataDownload", "Downloading: $url")

            var saved: GallerySaveResult? = null
            p2pNetwork.httpGet(URL(url), 10000, 30000) { stream, contentLength ->
                val takenMs = GlassesMediaLibrary.parseTakenTimeMillisFromFilename(fileName) ?: System.currentTimeMillis()
                saved = mediaLibrary.saveJpegToGallery(stream, fileName, takenMs, contentLength)
            }

            val savedResult = saved
            if (savedResult != null && savedResult.bytes > 0) {
                Log.i("DataDownload", "File downloaded: $fileName (${savedResult.bytes} bytes)")
            }
            if (savedResult?.success == true) {
                Log.i("DataDownload", "Saved to gallery: name=$fileName uri=${savedResult.uri}")
                true
            } else {
                Log.e("DataDownload", "Failed to download/save: $fileName")
                false
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e("DataDownload", "Error downloading $fileName: ${e.message}", e)
            false
        }
    }

    private suspend fun downloadSingleMp4File(fileName: String, deviceIp: String, sessionId: Long): Boolean {
        return retryAdaptiveMediaFile(fileName) {
            downloadSingleMp4FileOnce(fileName, deviceIp, sessionId)
        }
    }

    private suspend fun downloadSingleMp4FileOnce(fileName: String, deviceIp: String, sessionId: Long): Boolean {
        return try {
            val url = "http://$deviceIp/files/$fileName"
            Log.i("DataDownload", "Downloading: $url")

            var saved: GallerySaveResult? = null
            val startedAtMs = System.currentTimeMillis()
            p2pNetwork.httpGet(URL(url), 15000, 180000) { stream, contentLength ->
                val takenMs = GlassesMediaLibrary.parseTakenTimeMillisFromFilename(fileName) ?: System.currentTimeMillis()
                saved = mediaLibrary.saveMp4ToGallery(stream, fileName, takenMs, contentLength) { bytesCopied, totalBytes ->
                    maybeReportFileProgress(
                        sessionId = sessionId,
                        mediaType = "video",
                        fileName = fileName,
                        bytesCopied = bytesCopied,
                        totalBytes = totalBytes,
                        startedAtMs = startedAtMs,
                    )
                }
            }

            val savedResult = saved
            if (savedResult != null && savedResult.bytes > 0) {
                Log.i("DataDownload", "File downloaded: $fileName (${savedResult.bytes} bytes)")
            }
            if (savedResult?.success == true) {
                Log.i("DataDownload", "Saved to gallery: name=$fileName uri=${savedResult.uri}")
                true
            } else {
                Log.e("DataDownload", "Failed to download/save: $fileName")
                false
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e("DataDownload", "Error downloading $fileName: ${e.message}", e)
            false
        }
    }

    private suspend fun downloadSingleOpusFile(fileName: String, deviceIp: String): Boolean {
        return retryAdaptiveMediaFile(fileName) {
            downloadSingleOpusFileOnce(fileName, deviceIp)
        }
    }

    private suspend fun downloadSingleOpusFileOnce(fileName: String, deviceIp: String): Boolean {
        return try {
            val url = "http://$deviceIp/files/$fileName"
            Log.i("DataDownload", "Downloading: $url")

            var saved: GallerySaveResult? = null
            var payloadBytes: ByteArray? = null
            var rawBytesSize = 0
            var payloadNote = "raw"
            val takenMs = GlassesMediaLibrary.parseTakenTimeMillisFromFilename(fileName) ?: System.currentTimeMillis()
            p2pNetwork.httpGet(URL(url), 15000, 120000) { stream, contentLength ->
                val rawBytes = GlassesMediaLibrary.readAllBytes(stream)
                if (rawBytes.isEmpty()) {
                    throw java.io.EOFException("empty response body")
                }
                if (contentLength >= 0L && rawBytes.size.toLong() != contentLength) {
                    throw java.io.EOFException(
                        "truncated response body ${rawBytes.size}/$contentLength bytes",
                    )
                }
                rawBytesSize = rawBytes.size
                val wrapped = OggOpusWrapper.wrapOpusIfNeeded(rawBytes)
                payloadBytes = wrapped.first
                payloadNote = wrapped.second
                saved = mediaLibrary.saveOpusToLibrary(
                    payloadBytes = wrapped.first,
                    rawBytesSize = rawBytes.size,
                    payloadNote = wrapped.second,
                    displayName = fileName,
                    takenTimeMs = takenMs,
                )
            }

            val savedResult = saved
            if (savedResult != null && savedResult.bytes > 0) {
                Log.i("DataDownload", "File downloaded: $fileName (${savedResult.bytes} bytes)")
            }
            if (savedResult?.success == true) {
                payloadBytes?.let { bytes ->
                    runCatching {
                        val persisted = GlassesSyncedAudioIngestor.persistDownloadedAudio(
                            context = activity.applicationContext,
                            displayName = fileName,
                            payloadBytes = bytes,
                            takenTimeMs = takenMs,
                        )
                        if (persisted.createdSessionId != null) {
                            Log.i(
                                "DataDownload",
                                "Synced audio persisted for recordings/transcription: sessionId=${persisted.createdSessionId} path=${persisted.localPath}"
                            )
                        }
                    }.onFailure {
                        Log.e("DataDownload", "Failed to persist synced audio session for $fileName: ${it.message}", it)
                    }
                }
                Log.i("DataDownload", "Saved to library: name=$fileName uri=${savedResult.uri}")
                true
            } else {
                Log.e("DataDownload", "Failed to download/save: $fileName (raw=$rawBytesSize mode=$payloadNote)")
                false
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e("DataDownload", "Error downloading $fileName: ${e.message}", e)
            false
        }
    }

    private suspend fun retryAdaptiveMediaFile(
        fileName: String,
        transfer: suspend () -> Boolean,
    ): Boolean {
        if (downloadFlowMode != GlassesSyncFlow.ADAPTIVE) return transfer()

        val retryDelaysMs = longArrayOf(0L, 1_000L, 2_000L, 4_000L)
        for ((index, delayMs) in retryDelaysMs.withIndex()) {
            coroutineContext.ensureActive()
            if (delayMs > 0L) {
                adaptiveSyncSession?.mark(
                    AdaptiveSyncCheckpoint.MEDIA_FILE_RETRY,
                    "type=${File(fileName).extension.lowercase(Locale.US).take(8)}," +
                        "attempt=${index + 1},delay_ms=$delayMs,p2p=$downloadP2pConnected",
                )
                setTransferDetailForSession(
                    downloadSessionId,
                    "Retrying ${File(fileName).name} in ${delayMs / 1_000}s...",
                )
                delay(delayMs)
            }
            if (!downloadP2pConnected) {
                Log.w(
                    "DataDownload",
                    "Adaptive file attempt ${index + 1}/${retryDelaysMs.size} waiting for P2P reconnection: $fileName",
                )
                continue
            }
            if (transfer()) return true
            Log.w(
                "DataDownload",
                "Adaptive file attempt ${index + 1}/${retryDelaysMs.size} failed without resetting P2P: $fileName",
            )
        }
        return false
    }

    private fun sendExitTransferModeIfRequested() {
        if (!downloadExitTransferRequested) return
        downloadExitTransferRequested = false
        // Tell the glasses to exit transfer mode (official app does this after downloads finish).
        try {
            LargeDataHandler.getInstance().glassesControl(
                byteArrayOf(0x02, 0x01, 0x09)
            ) { _, resp ->
                Log.i(
                    "DataDownload",
                    "glassesControl[0x02,0x01,0x09] -> dataType=${resp.dataType}, error=${resp.errorCode}",
                )
            }
        } catch (e: Exception) {
            Log.w("DataDownload", "Failed to send exit-transfer command [0x02,0x01,0x09]", e)
        }
    }

    fun abandonDownloadP2pForBluetoothDisconnect() {
        val lease = host.mediaSessionLease
        if (
            lease == null &&
            downloadP2pLink == null &&
            !downloadNotifyListenerRegistered &&
            !downloadP2pTeardownInProgress
        ) {
            return
        }

        Log.i("DataDownload", "Bluetooth disconnected; abandoning media-sync P2P activity.resources")
        downloadCancelledByUser = true
        downloadAttemptJob?.cancel()
        downloadAttemptJob = null
        cancelDownloadSession()
        transferModeCommandTimeoutJob?.cancel()
        transferModeCommandTimeoutJob = null
        downloadInitialPhaseTimeoutJob?.cancel()
        downloadInitialPhaseTimeoutJob = null
        officialDisconnectRecoveryJob?.cancel()
        officialDisconnectRecoveryJob = null
        p2pNetwork.unbindProcessFromNetwork()

        if (downloadNotifyListenerRegistered) {
            runCatching { LargeDataHandler.getInstance().removeOutDeviceListener(2) }
            downloadNotifyListenerRegistered = false
        }

        // Bluetooth is gone: drop the link without waiting for group removal. The next claim
        // removes any group it left behind before connecting again.
        downloadP2pLink?.let { link -> GlassesNetworkSessionCoordinator.abandonHeyCyanLink(activity, link) }
        downloadP2pLink = null
        downloadP2pConnected = false
        downloadInProgress = false
        p2pNetwork.downloadP2pNetwork = null
        downloadResolvedHttpIp = null
        downloadP2pTeardownInProgress = false
        downloadExitTransferRequested = false
        host.releaseExclusiveGlassesSession(lease)
        transferUi.setTransferUiVisible(false)
        transferUi.resetTransferUiState()
    }
    
    private fun teardownDownloadP2pSession(
        sendExitTransfer: Boolean,
        hideTransferUi: Boolean,
        releaseExclusiveSession: Boolean = true,
        onTeardownComplete: (() -> Unit)? = null,
    ) {
        val teardownLease = host.mediaSessionLease
        if (sendExitTransfer) {
            downloadExitTransferRequested = true
        }
        if (downloadP2pTeardownInProgress) {
            sendExitTransferModeIfRequested()
            Log.w("DataDownload", "P2P teardown is already in progress; waiting for its result")
            return
        }
        downloadAttemptJob?.cancel()
        downloadAttemptJob = null
        cancelDownloadSession()
        transferModeCommandTimeoutJob?.cancel()
        transferModeCommandTimeoutJob = null
        downloadInitialPhaseTimeoutJob?.cancel()
        downloadInitialPhaseTimeoutJob = null
        p2pNetwork.unbindProcessFromNetwork()

        if (hideTransferUi) {
            activity.runOnUiThread {
                transferUi.setTransferUiVisible(false)
                transferUi.resetTransferUiState()
            }
        }

        // Stop receiving download-mode notify frames.
        if (downloadNotifyListenerRegistered) {
            try {
                LargeDataHandler.getInstance().removeOutDeviceListener(2)
                downloadNotifyListenerRegistered = false
                Log.i("DataDownload", "Unregistered download notify listener (cmdType=2)")
            } catch (e: Exception) {
                Log.w("DataDownload", "Failed to unregister download notify listener", e)
            }
        }

        sendExitTransferModeIfRequested()

        val link = downloadP2pLink

        val finishTeardown = {
            downloadP2pLink = null
            downloadP2pConnected = false
            downloadInProgress = false
            p2pNetwork.downloadP2pNetwork = null
            downloadResolvedHttpIp = null
            downloadP2pTeardownInProgress = false
            if (releaseExclusiveSession) {
                host.releaseExclusiveGlassesSession(teardownLease)
            }
            onTeardownComplete?.invoke()
            Unit
        }

        if (link == null) {
            finishTeardown()
            return
        }

        // Mirror official app: cancel the P2P connection as part of cleanup. The shared session
        // keeps the media-sync lease until the group removal is confirmed (retrying it while
        // quarantined), because a delayed removal could tear down a newly formed group.
        downloadP2pTeardownInProgress = true
        GlassesNetworkSessionCoordinator.closeHeyCyanLink(activity, link) {
            if (downloadP2pLink === link) {
                Log.i("DataDownload", "Confirmed P2P group is gone after media-sync teardown")
                finishTeardown()
            }
        }
    }

    private fun cleanupP2pAfterDownload() {
        teardownDownloadP2pSession(
            sendExitTransfer = true,
            hideTransferUi = true,
        )
    }

    fun cancelDataDownloadAttempt(reason: String, showToast: Boolean) {
        Log.i("DataDownload", "$reason (flow=${downloadFlowMode.label})")
        if (cancelHotspotSync()) {
            if (showToast) Toast.makeText(activity, reason, Toast.LENGTH_SHORT).show()
            return
        }
        maybeShowP2pSyncLogHelp(
            reason = "The user stopped the P2P sync before media transfer completed. Sharing logs can help diagnose why the sync needed to be cancelled.",
            title = "Sync stopped",
            dismissButtonLabel = "Close",
        )
        downloadCancelledByUser = true
        finishDownloadInitialPhase("cancelled by user")
        transferUi.setTransferDetail("Stopping sync...")
        if (downloadP2pTeardownInProgress) {
            // A pre-start retry owns the teardown callback. Keep its confirmed-disconnect
            // barrier, but make the cancellation visible immediately.
            transferUi.setTransferUiVisible(false)
            transferUi.resetTransferUiState()
        }
        teardownDownloadP2pSession(
            sendExitTransfer = true,
            hideTransferUi = true,
        )
        if (showToast) {
            Toast.makeText(activity, reason, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Anonymous media-sync census: count one terminal attempt {flow, family, outcome, hotspot
     * fallback, purpose, stage, glasses firmware}. Opt-out respected inside AnalyticsClient. A successful sync also refreshes the
     * glasses snapshot, when the firmware versions are freshly known. See docs/GLASSES_CENSUS.md.
     */
    private fun recordSyncCensus(
        success: Boolean,
        flow: GlassesSyncFlow = downloadFlowMode,
        stage: String = "",
        purpose: MediaDownloadPurpose = mediaDownloadPurpose,
        handedToHotspot: Boolean = false,
    ) {
        // One row per Wi-Fi Direct attempt: later errors of an attempt that was already counted (a stale callback,
        // a second watchdog) must not count it again. Each hotspot run counts itself once in finishHotspotDownload.
        if (flow != GlassesSyncFlow.HOTSPOT) {
            if (syncAttemptCensusRecorded) return
            syncAttemptCensusRecorded = true
        }
        val selected = DeviceProfileStore.selectedClass(activity)
        // The BLE firmware read from these glasses (HeyCyan device info; other families do not fill it), so the
        // census can rate syncs per firmware, e.g. after a CyanBridge-line update.
        val firmware = if (selected == com.fersaiyan.cyanbridge.shared.devices.DeviceClass.HEY_CYAN) {
            runCatching { com.fersaiyan.cyanbridge.ui.MyApplication.getInstance().firmwareVersion }.getOrNull()
        } else {
            null
        }
        com.fersaiyan.cyanbridge.analytics.AnalyticsClient.recordSyncAttempt(
            context = activity,
            flow = flow.name,
            family = selected.name,
            success = success,
            hotspotFallback = if (flow == GlassesSyncFlow.HOTSPOT) hotspotFallbackStarted else handedToHotspot,
            purpose = if (purpose == MediaDownloadPurpose.IMAGE_QUESTION) "image_question" else "full_sync",
            stage = if (success) "" else stage.ifBlank { "other" },
            firmware = firmware,
        )
        if (success) com.fersaiyan.cyanbridge.analytics.AnalyticsClient.recordGlassesSnapshot(activity)
    }

    /**
     * A Wi-Fi Direct error that arrives after the session moved to the hotspot (or while the fallback is starting)
     * belongs to the torn-down attempt: acting on it would count a hotspot failure that never happened and send
     * "exit transfer" to glasses that are bringing their hotspot up.
     */
    private fun ignoreStaleWifiDirectFailure(message: String): Boolean {
        if (!hotspotFallbackPending && downloadFlowMode != GlassesSyncFlow.HOTSPOT) return false
        Log.w("DataDownload", "Ignoring a Wi-Fi Direct failure during the hotspot sync: $message")
        return true
    }

    private fun showDownloadSuccess(message: String) {
        if (downloadFlowMode != GlassesSyncFlow.HOTSPOT) DeviceProfileStore.setHotspotPreferredSelected(activity, false)
        recordAdaptiveSyncSuccess()
        finishDownloadInitialPhase("download completed")
        cleanupP2pAfterDownload()
        Log.i("DataDownload", "SUCCESS: $message (flow=${downloadFlowMode.label})")
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC, "sync finished", mapOf("flow" to downloadFlowMode.name))
        recordSyncCensus(success = true)
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    /**
     * [userMessage] replaces the technical [message] in the toast when there is a plainer explanation. [stage] is
     * the census failure-stage token for where Wi-Fi Direct failed.
     */
    private fun showDownloadError(
        message: String,
        cleanup: Boolean = true,
        userMessage: String? = null,
        stage: String = "other",
    ) {
        if (ignoreStaleWifiDirectFailure(message)) return
        // The glasses' media index is missing or locked (closed without response / HTTP 500, no VPN): their state, so
        // the hotspot would fail the same way. Say what helps instead of falling back.
        val mediaIndexFailure = vpnBlockHint() == null &&
            com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks.isMediaIndexFailure(message)
        if (mediaIndexFailure) downloadMediaIndexFailure = true
        // A Wi-Fi Direct failure that falls back to the hotspot is counted as a handed-over failure there.
        if (cleanup && !mediaIndexFailure && tryHotspotFallback(message, stage = stage)) return
        recordSyncCensus(success = false, stage = if (mediaIndexFailure) "media_index" else stage)
        val failedBeforeTransfer = !downloadInitialPhaseCompleted
        recordSyncEvidence()
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.error(com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC, "sync failed: $message", mapOf("flow" to downloadFlowMode.name, "hq_image" to isHighQualityImageTransfer().toString()))
        if (isHighQualityImageTransfer()) {
            recordAdaptiveSyncFailure(message)
            finishHighQualityImageFailure(message)
            return
        }
        recordAdaptiveSyncFailure(message)
        if (!downloadInitialPhaseCompleted) {
            maybeShowP2pSyncLogHelp(
                reason = "CyanBridge failed during the initial P2P sync steps before any media transfer progress was shown. Error: $message",
            )
        }
        finishDownloadInitialPhase("error: $message")
        if (cleanup) {
            cleanupP2pAfterDownload()
        }
        Log.e("DataDownload", "ERROR: $message (flow=${downloadFlowMode.label})")
        // Only before any media moved: once files flowed, the VPN was not what stopped them.
        val shownMessage = userMessage
            ?: (if (failedBeforeTransfer) vpnBlockHint() else null)
            ?: (if (mediaIndexFailure) com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks.MEDIA_INDEX_HINT else null)
        shownMessage?.let {
            Log.i("DataDownload", "Sync failure hint: $it")
            transferUi.setTransferDetail(it)
        }
        Toast.makeText(activity, shownMessage ?: message, Toast.LENGTH_LONG).show()
    }

    private fun recordAdaptiveSyncSuccess() {
        if (adaptiveProfileResultRecorded) return
        AdaptiveProfileLearning.recordSuccess(
            activity,
            downloadFlowMode,
            adaptiveSyncSession,
            activeRoute = adaptiveActiveRoute,
            activeWarmupMs = adaptiveSuccessfulWarmupMs,
        ) ?: return
        adaptiveProfileResultRecorded = true
    }

    private fun recordAdaptiveSyncFailure(message: String) {
        if (adaptiveProfileResultRecorded) return
        AdaptiveProfileLearning.recordFailure(activity, downloadFlowMode, adaptiveSyncSession, message) ?: return
        adaptiveProfileResultRecorded = true
    }

    fun onDownloadBleIp(ip: String) {
        val now = System.currentTimeMillis()
        val ipChanged = ip != downloadBleIp
        if (ip == downloadBleIp && (now - lastDownloadBleIpAtMs) < 1200L) {
            Log.i("DataDownload", "Ignoring duplicate BLE IP report: $ip")
            return
        }
        lastDownloadBleIpAtMs = now
        Log.i("DataDownload", "BLE reported device WiFi IP: $ip")
        markTransferModeEvidence("BLE 0x08 IP")
        downloadBleIp = ip
        downloadWifiLinkUp = true
        if (downloadFlowMode == GlassesSyncFlow.ADAPTIVE) {
            adaptiveSyncSession?.mark(AdaptiveSyncCheckpoint.BLE_IP_RECEIVED, "ip=$ip")
        }
        if (downloadFlowMode == GlassesSyncFlow.OFFICIAL_HEYCYAN) {
            officialBleCallbackSuccess = true
            Log.i("DataDownload", "Official flow BLE readiness satisfied")
        }

        // If we're stuck scanning/probing without a good route, restart the resolver now that
        // we have the authoritative device IP from BLE. The Custom flow restarts on any repeated
        // report, as in v2.3.0.
        val restartResolver = ipChanged || downloadFlowMode == GlassesSyncFlow.CUSTOM
        if (restartResolver && downloadAttemptJob?.isActive == true && !downloadInProgress) {
            Log.i("DataDownload", "New BLE IP arrived; restarting HTTP resolver")
            downloadAttemptJob?.cancel()
            downloadAttemptJob = null
        }
        maybeStartHttpDownload("BLE")
    }

    private fun onDownloadP2pConnected(info: WifiP2pInfo) {
        if (info.groupFormed) markTransferModeEvidence("P2P group formed")
        downloadP2pConnected = info.groupFormed
        if (info.groupFormed) {
            downloadWifiLinkUp = true
            downloadPhoneJoinedGroup = true
        }
        downloadP2pLink?.markGroupFormed(info.groupFormed)
        downloadWifiIp = info.groupOwnerAddress?.hostAddress
        downloadPhoneIsGroupOwner = info.isGroupOwner
        if (downloadFlowMode == GlassesSyncFlow.OFFICIAL_HEYCYAN) {
            officialSystemSuccess = info.groupFormed
            officialDisconnectRecoveryJob?.cancel()
            officialDisconnectRecoveryJob = null
            downloadWifiP2pManager?.resetPeerDiscovery()
            Log.i(
                "DataDownload",
                "Official flow P2P readiness satisfied: systemSuccess=$officialSystemSuccess, phoneIsGroupOwner=${info.isGroupOwner}"
            )
            p2pNetwork.downloadP2pNetwork = null
            p2pNetwork.selectedDownloadNetworkSummary = "plain system routing (HeyCyan parity)"
            Log.i("DataDownload", "Official flow: skipping explicit P2P network binding to mirror vendor app")
        } else {
            p2pNetwork.downloadP2pNetwork = p2pNetwork.findLikelyP2pNetwork()
            if (downloadFlowMode == GlassesSyncFlow.CUSTOM) {
                // v2.3.0: bind the process to the verified P2P network as soon as it forms.
                p2pNetwork.bindProcessToNetwork(p2pNetwork.downloadP2pNetwork)
            }
            adaptiveSyncSession?.mark(
                AdaptiveSyncCheckpoint.P2P_GROUP_FORMED,
                "phone_group_owner=${info.isGroupOwner},group_owner_ip=${downloadWifiIp.orEmpty()}",
            )
            if (p2pNetwork.downloadP2pNetwork != null) {
                adaptiveSyncSession?.mark(
                    AdaptiveSyncCheckpoint.P2P_NETWORK_IDENTIFIED,
                    p2pNetwork.selectedDownloadNetworkSummary,
                )
            }
        }
        Log.i(
            "DataDownload",
            "onDownloadP2pConnected: flow=${downloadFlowMode.label}, p2pConnected=$downloadP2pConnected, isGroupOwner=${info.isGroupOwner}, groupOwnerIp=$downloadWifiIp"
        )
        maybeStartHttpDownload("P2P")
    }

    private fun markTransferModeEvidence(source: String) {
        if (transferModeCommandEvidenceReceived) return
        transferModeCommandEvidenceReceived = true
        transferModeCommandTimeoutJob?.cancel()
        transferModeCommandTimeoutJob = null
        Log.i("DataDownload", "Transfer mode independently confirmed by $source")
        if (downloadFlowMode == GlassesSyncFlow.ADAPTIVE) {
            adaptiveSyncSession?.mark(AdaptiveSyncCheckpoint.TRANSFER_EVIDENCE, source)
        }
    }

    private fun maybeStartHttpDownload(source: String) {
        if (downloadCancelledByUser) {
            Log.i("DataDownload", "Ignoring HTTP start trigger from $source after user stop")
            return
        }
        if (downloadInProgress || downloadAttemptJob?.isActive == true) {
            Log.i("DataDownload", "Download already in progress, ignoring trigger from $source")
            return
        }

        if (!downloadP2pConnected) {
            Log.i("DataDownload", "Ignoring HTTP start trigger from $source; P2P not connected yet")
            return
        }

        when (downloadFlowMode) {
            GlassesSyncFlow.OFFICIAL_HEYCYAN -> maybeStartOfficialHttpDownload(source)
            GlassesSyncFlow.CUSTOM -> maybeStartCustomHttpDownload(source)
            GlassesSyncFlow.ADAPTIVE -> maybeStartAdaptiveHttpDownload(source)
            // Hotspot downloads run in HeyCyanHotspotSync, not from Wi-Fi Direct triggers.
            GlassesSyncFlow.HOTSPOT -> Unit
        }
    }

    private fun maybeStartOfficialHttpDownload(source: String) {
        if (!officialSystemSuccess) {
            Log.i(
                "DataDownload",
                "Ignoring HTTP start trigger from $source; HeyCyan flow is waiting for P2P system success"
            )
            return
        }

        val bleIp = downloadBleIp
        if (!officialBleCallbackSuccess || bleIp.isNullOrBlank()) {
            transferUi.setTransferDetail("Waiting for BLE-reported glasses IP...")
            Log.i(
                "DataDownload",
                "Ignoring HTTP start trigger from $source; HeyCyan flow is waiting for BLE 0x08 IP notify"
            )
            return
        }

        val targetIp = if (downloadPhoneIsGroupOwner == false && !downloadWifiIp.isNullOrBlank()) {
            downloadWifiIp!!
        } else {
            bleIp
        }

        Log.i(
            "DataDownload",
            "Official flow HTTP start trigger from $source. flow=${downloadFlowMode.label}, phoneIsGroupOwner=$downloadPhoneIsGroupOwner, bleIp=$downloadBleIp, groupOwnerIp=$downloadWifiIp, targetIp=$targetIp"
        )

        downloadAttemptJob = launchDownloadSession { sessionId ->
            // The official app waits 2 s (2.5 s when Android's connection result came last) after both readiness signals.
            delay(HTTP_SETTLE_MS)
            if (!isActive || !downloadP2pConnected || downloadCancelledByUser || !isDownloadSessionActive(sessionId)) return@launchDownloadSession
            officialDisconnectRecoveryJob?.cancel()
            officialDisconnectRecoveryJob = null
            downloadWifiP2pManager?.resetPeerDiscovery()
            resetOfficialFlowState()
            downloadResolvedHttpIp = targetIp
            downloadInProgress = true
            Log.i("DataDownload", "Official flow resolved glasses HTTP IP: $targetIp")
            downloadMediaList(targetIp, sessionId)
        }
    }

    /** v2.3.0 Custom flow: [CustomHttpResolver] once P2P is up and the glasses reported an IP. */
    private fun maybeStartCustomHttpDownload(source: String) {
        val hasDeviceIp = !downloadBleIp.isNullOrBlank() || !bleIpBridge.ip.value.isNullOrBlank()
        if (!hasDeviceIp) {
            transferUi.setTransferDetail("Waiting for BLE-reported glasses IP...")
            Log.i("DataDownload", "Ignoring HTTP start trigger from $source; waiting for device IP notify")
            return
        }

        val bridgeIp = bleIpBridge.ip.value
        Log.i(
            "DataDownload",
            "HTTP start trigger from $source. flow=${downloadFlowMode.label}, p2p=$downloadP2pConnected, bleIp=$downloadBleIp, groupOwnerIp=$downloadWifiIp, bleBridgeIp=$bridgeIp"
        )

        downloadAttemptJob = launchDownloadSession { sessionId ->
            // Official app waits briefly after both P2P+BLE-IP signals before fetching media.config.
            delay(CustomHttpResolver.START_DELAY_MS)
            val result = customResolver.resolve(
                inputs = {
                    CustomResolverInputs(
                        bleIp = downloadBleIp,
                        bridgeIp = bleIpBridge.ip.value,
                        groupOwnerIp = downloadWifiIp,
                        phoneIsGroupOwner = downloadPhoneIsGroupOwner,
                        p2pConnected = downloadP2pConnected,
                    )
                },
                interfaceIpv4 = p2pNetwork::p2pInterfaceIpv4,
                stillWanted = { isDownloadSessionActive(sessionId) },
            ) ?: return@launchDownloadSession
            when (result) {
                is CustomHttpResolver.Result.Resolved -> {
                    com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC, "glasses HTTP IP resolved", mapOf("ip" to result.ip, "via_scan" to result.viaScan.toString()))
                    downloadResolvedHttpIp = result.ip
                    downloadInProgress = true
                    downloadMediaList(result.ip, sessionId)
                }
                CustomHttpResolver.Result.TimedOut -> withContext(Dispatchers.Main) {
                    val hint = " If the official HeyCyan app is installed, force-stop it (Settings → Apps → HeyCyan → Force Stop) and try again."
                    showDownloadError(
                        "Could not resolve glasses HTTP IP (bleIp=$downloadBleIp, groupOwnerIp=$downloadWifiIp, p2p=$downloadP2pConnected).$hint",
                        cleanup = true,
                        stage = "http_ip_unresolved",
                    )
                }
            }
        }
    }

    /**
     * v2.3.0 Custom flow: after two discovery batches without the glasses, restart discovery
     * and resend the transfer command; after three restarts, explain the peer conflict.
     */
    private fun restartCustomDiscoveryAfterNoMatch(pairedDevice: String) {
        if (noMatchPeerCount < 2) return
        noMatchPeerCount = 0
        downloadP2pRestartCount++
        Log.i("DataDownload", "P2P restart attempt $downloadP2pRestartCount/$CUSTOM_MAX_P2P_RESTARTS")
        transferUi.setTransferDetail("Retrying P2P discovery ($downloadP2pRestartCount/$CUSTOM_MAX_P2P_RESTARTS)...")
        if (downloadP2pRestartCount >= CUSTOM_MAX_P2P_RESTARTS) {
            Log.w("DataDownload", "P2P sync failed after $CUSTOM_MAX_P2P_RESTARTS restart attempts")
            if (tryHotspotFallback("no matching Wi-Fi Direct peer after $CUSTOM_MAX_P2P_RESTARTS restarts", stage = "no_peer")) return
            recordSyncCensus(success = false, stage = "no_peer")
            finishDownloadInitialPhase("retries exhausted")
            showP2pPeerConflictDialog(seenPeers = seenP2pPeers.toList(), pairedDevice = pairedDevice)
            return
        }
        downloadWifiP2pManager?.restartPeerDiscovery()
        sendTransferModeCommandWithRetry(
            sessionId = downloadSessionId,
            attempt = 1,
            maxAttempts = 2,
            delayMs = 1500L,
        )
    }

    private fun showP2pPeerConflictDialog(seenPeers: List<String>, pairedDevice: String) {
        if (isHighQualityImageTransfer()) {
            finishHighQualityImageFailure(
                "Could not find the glasses Wi-Fi Direct peer for the full-resolution image.",
            )
            return
        }
        if (downloadSupportDialogShown || activity.isFinishing || activity.isDestroyed) return
        downloadSupportDialogShown = true

        val reason = buildString {
            appendLine("CyanBridge found other Wi‑Fi Direct devices but could not find the glasses ($pairedDevice) among them.")
            appendLine()
            appendLine("IMPORTANT: If the official HeyCyan app is installed, force-stop it now (Settings → Apps → HeyCyan → Force Stop). It may be holding the P2P connection and preventing CyanBridge from discovering the glasses.")
            appendLine()
            appendLine("Also try turning OFF the following devices or moving away from them, then tap Try Again:")
            appendLine()
            for (peer in seenPeers) {
                appendLine("  • $peer")
            }
            appendLine()
            appendLine("If the problem persists, send the logs to the CyanBridge server.")
        }

        ExpressiveDialogs.alert(
            activity,
            title = "P2P sync failed",
            message = reason,
            dismiss = ExpressiveDialogs.Action("Later"),
            neutral = ExpressiveDialogs.Action("Send to server") {
                DebugLogSupport.showSupportOptionsDialog(
                    activity = activity,
                    title = "P2P sync failed (${downloadFlowMode.label})",
                    issueType = "P2P/WiFi sync issue",
                    description = "Flow: ${downloadFlowMode.label}\n\nP2P sync could not find glasses after $CUSTOM_MAX_P2P_RESTARTS attempts. Bluetooth is connected but glasses did not appear as a Wi‑Fi Direct peer. Seen P2P peers: ${seenPeers.joinToString(", ")}",
                    extraInfo = syncSupportExtraInfo(),
                )
            },
            confirm = ExpressiveDialogs.Action("Try Again") {
                downloadSupportDialogShown = false
                // The media session is still held: retry through the confirmed P2P teardown.
                startDataDownload(mode = GlassesSyncFlow.CUSTOM, isRetry = true)
            },
        )
    }

    private fun maybeStartAdaptiveHttpDownload(source: String) {
        val deviceIps = GlassesNetworkAddressing.glassesHttpTargets(
            listOf(downloadBleIp, bleIpBridge.ip.value),
            phoneIsGroupOwner = downloadPhoneIsGroupOwner,
        )
        if (deviceIps.isEmpty()) {
            transferUi.setTransferDetail("Waiting for BLE-reported glasses IP...")
            Log.i("DataDownload", "Ignoring HTTP start trigger from $source; waiting for device IP notify")
            return
        }

        val bridgeIp = bleIpBridge.ip.value
        Log.i(
            "DataDownload",
            "HTTP start trigger from $source. flow=${downloadFlowMode.label}, p2p=$downloadP2pConnected, bleIp=$downloadBleIp, groupOwnerIp=$downloadWifiIp, bleBridgeIp=$bridgeIp"
        )

        downloadAttemptJob = launchDownloadSession { sessionId ->
            val adaptive = adaptiveSyncSession ?: return@launchDownloadSession
            val routeOrder = adaptive.profile.routeOrder()
            val warmups = adaptive.profile.warmupScheduleMs()
            val httpRecoveryStartedAt = android.os.SystemClock.elapsedRealtime()
            val phoneIp = p2pNetwork.p2pInterfaceIpv4()
            val learnedIp = adaptive.profile.learnedHttpIp
            val roundIps = AdaptiveSubnetScan.endpointIps(learnedIp, deviceIps, phoneIp, downloadPhoneIsGroupOwner)
            if (learnedIp != null) {
                Log.i("DataDownload", "Adaptive learned glasses IP $learnedIp; round order=$roundIps (phoneIp=$phoneIp)")
            }
            var stickyEndpoint: Pair<String, AdaptiveHttpRoute>? = null
            var scanFoundIp: String? = null
            var scansDone = 0
            var lastScanEndedAt: Long? = null
            val triedIps = LinkedHashSet<String>()
            var lastFailure = "HTTP endpoint was unreachable"

            fun ipSource(ip: String): AdaptiveIpSource = when {
                ip == scanFoundIp -> AdaptiveIpSource.SCAN
                ip in deviceIps -> AdaptiveIpSource.REPORTED
                else -> AdaptiveIpSource.LEARNED
            }

            /** One pass over [endpoints]: true when media.config was fetched or the session ended. */
            suspend fun attemptRound(endpoints: List<Pair<String, AdaptiveHttpRoute>>, warmupMs: Long): Boolean? {
                for ((candidateIp, route) in endpoints) {
                    if (!isActive || !isDownloadSessionActive(sessionId) || !downloadP2pConnected) return true
                    triedIps += candidateIp
                    setTransferDetailForSession(
                        sessionId,
                        "Trying ${adaptiveRouteLabel(route)} to the glasses HTTP server...",
                    )
                    Log.i(
                        "DataDownload",
                        "Adaptive media.config attempt: ip=$candidateIp route=$route warmupMs=$warmupMs",
                    )
                    val result = p2pNetwork.fetchAdaptiveMediaConfig(candidateIp, route)
                    lastFailure = result.failureDetail
                    if (result.serverReached) {
                        stickyEndpoint = candidateIp to route
                        adaptive.mark(
                            AdaptiveSyncCheckpoint.MEDIA_CONFIG_HEADERS,
                            "route=${route.name},status=${result.statusCode ?: -1},detail=${result.failureDetail.take(80)}",
                        )
                    }
                    val content = result.content
                    if (content != null) {
                        val source = ipSource(candidateIp)
                        adaptiveRecoveryJob?.cancel()
                        adaptiveRecoveryJob = null
                        adaptiveActiveRoute = route
                        adaptiveSuccessfulWarmupMs = warmupMs
                        adaptive.noteHttpSuccess(route, warmupMs, candidateIp, source)
                        applyAdaptiveHttpRoute(route)
                        downloadResolvedHttpIp = candidateIp
                        downloadInProgress = true
                        Log.i(
                            "DataDownload",
                            "Adaptive flow resolved media.config: ip=$candidateIp route=$route warmupMs=$warmupMs source=$source",
                        )
                        if (source != AdaptiveIpSource.REPORTED) {
                            DiagnosticEvents.info(
                                DiagnosticSubsystem.SYNC,
                                "adaptive media.config from an unreported glasses address",
                                mapOf("ip" to candidateIp, "source" to source.name, "route" to route.name, "reported" to deviceIps.joinToString(",")),
                            )
                        }
                        parseMediaList(content, candidateIp, sessionId)
                        return true
                    }
                    // A response code or response-body failure proves the route. Preserve the
                    // group and retry only this endpoint after the next firmware warm-up delay.
                    if (result.serverReached) return false
                }
                return null
            }

            /** The wrong-IP fallback: scan the group's /24 for the HTTP server. */
            suspend fun scanForServer(): String? {
                val now = android.os.SystemClock.elapsedRealtime()
                val remainingMs = downloadStartedAtMs + ADAPTIVE_INITIAL_PHASE_TIMEOUT_MS - System.currentTimeMillis()
                if (!AdaptiveSubnetScan.shouldScan(
                        flow = downloadFlowMode,
                        p2pConnected = downloadP2pConnected,
                        roundReachedServer = stickyEndpoint != null,
                        scansDone = scansDone,
                        msSinceLastScan = lastScanEndedAt?.let { now - it },
                        remainingMs = remainingMs,
                    )
                ) return null
                scansDone++
                val interfaceIp = p2pNetwork.p2pInterfaceIpv4() ?: phoneIp
                val hosts = AdaptiveSubnetScan.hosts(
                    phoneInterfaceIp = interfaceIp,
                    groupOwnerIp = downloadWifiIp,
                    reportedIps = deviceIps,
                    phoneIsGroupOwner = downloadPhoneIsGroupOwner,
                    tried = triedIps,
                )
                val limits = AdaptiveSubnetScan.limits(AdaptiveSubnetScan.scanBudgetMs(remainingMs))
                val fields = mapOf(
                    "scan" to "$scansDone/${AdaptiveSubnetScan.MAX_SCANS_PER_ATTEMPT}",
                    "reported" to deviceIps.joinToString(","),
                    "phone_ip" to interfaceIp.orEmpty(),
                    "group_owner_ip" to downloadWifiIp.orEmpty(),
                    "hosts" to hosts.size.toString(),
                    "first_host" to hosts.firstOrNull().orEmpty(),
                    "budget_ms" to limits.overallTimeoutMs.toString(),
                    "last_failure" to lastFailure.take(80),
                )
                if (hosts.isEmpty()) {
                    lastScanEndedAt = android.os.SystemClock.elapsedRealtime()
                    return null
                }
                Log.i("DataDownload", "Adaptive subnet scan started: $fields")
                DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "adaptive subnet scan started", fields)
                adaptive.mark(AdaptiveSyncCheckpoint.SUBNET_SCAN, "start=$scansDone,hosts=${hosts.size},budget_ms=${limits.overallTimeoutMs}")
                setTransferDetailForSession(sessionId, "The glasses address did not answer; searching the Wi-Fi Direct network...")
                val scanStartedAt = android.os.SystemClock.elapsedRealtime()
                val found = adaptiveScanner.scan(hosts, limits)
                lastScanEndedAt = android.os.SystemClock.elapsedRealtime()
                val elapsed = (lastScanEndedAt!! - scanStartedAt).toString()
                if (found != null) {
                    Log.i("DataDownload", "Adaptive subnet scan found the glasses HTTP server at $found in ${elapsed}ms")
                    DiagnosticEvents.info(DiagnosticSubsystem.SYNC, "adaptive subnet scan found server", mapOf("ip" to found, "elapsed_ms" to elapsed, "reported" to deviceIps.joinToString(",")))
                    adaptive.mark(AdaptiveSyncCheckpoint.SUBNET_SCAN, "found=$found,ms=$elapsed")
                } else {
                    Log.w("DataDownload", "Adaptive subnet scan found no HTTP server in ${elapsed}ms")
                    DiagnosticEvents.warn(DiagnosticSubsystem.SYNC, "adaptive subnet scan found nothing", mapOf("elapsed_ms" to elapsed, "hosts" to hosts.size.toString()))
                    adaptive.mark(AdaptiveSyncCheckpoint.SUBNET_SCAN, "found=none,ms=$elapsed")
                }
                return found
            }

            for (warmupMs in warmups) {
                if (!isActive || !isDownloadSessionActive(sessionId) || !downloadP2pConnected) {
                    return@launchDownloadSession
                }
                setTransferDetailForSession(
                    sessionId,
                    "Adaptive HTTP check in ${warmupMs / 1000.0}s...",
                )
                val remainingWarmup = httpRecoveryStartedAt + warmupMs - android.os.SystemClock.elapsedRealtime()
                if (remainingWarmup > 0L) delay(remainingWarmup)

                val ips = listOfNotNull(scanFoundIp) + roundIps.filter { it != scanFoundIp }
                val endpoints = stickyEndpoint?.let(::listOf) ?: ips.flatMap { ip ->
                    routeOrder.map { route -> ip to route }
                }
                if (attemptRound(endpoints, warmupMs) == true) return@launchDownloadSession
                if (stickyEndpoint != null || scanFoundIp != null) continue

                // Neither the learned address nor the reported ones answered at all: the
                // glasses may have reported a wrong or stale IP.
                val found = scanForServer() ?: continue
                scanFoundIp = found
                if (attemptRound(routeOrder.map { route -> found to route }, warmupMs) == true) {
                    return@launchDownloadSession
                }
            }

            adaptive.mark(AdaptiveSyncCheckpoint.FAILED, "http=$lastFailure")
            withContext(Dispatchers.Main) {
                if (!isDownloadSessionActive(sessionId)) return@withContext
                val hint = " If HeyCyan is installed, force-stop it and retry."
                showDownloadError(
                    "Adaptive sync reached P2P and the glasses IP, but media.config never completed: $lastFailure.$hint",
                    cleanup = true,
                    stage = "media_list",
                )
            }
        }
    }

    private fun adaptiveRouteLabel(route: AdaptiveHttpRoute): String = when (route) {
        AdaptiveHttpRoute.P2P_NETWORK -> "the Android P2P network"
        AdaptiveHttpRoute.LOCAL_ADDRESS -> "a P2P-local socket"
        AdaptiveHttpRoute.SYSTEM -> "system routing"
    }

    private fun applyAdaptiveHttpRoute(route: AdaptiveHttpRoute) {
        when (route) {
            AdaptiveHttpRoute.P2P_NETWORK -> {
                p2pNetwork.downloadP2pNetwork = p2pNetwork.findLikelyP2pNetwork() ?: p2pNetwork.downloadP2pNetwork
                p2pNetwork.bindProcessToNetwork(p2pNetwork.downloadP2pNetwork)
            }
            AdaptiveHttpRoute.LOCAL_ADDRESS,
            AdaptiveHttpRoute.SYSTEM,
            -> p2pNetwork.unbindProcessFromNetwork()
        }
        p2pNetwork.selectedDownloadNetworkSummary = "adaptive_route=${route.name}; ${p2pNetwork.selectedDownloadNetworkSummary}"
    }

    private fun isDownloadInitialPhaseActive(): Boolean {
        return !downloadInitialPhaseCompleted &&
            !downloadCancelledByUser &&
            host.dashboardTransferState().isVisible
    }

    private inner class DownloadNotifyListener : GlassesDeviceNotifyListener() {
        @RequiresApi(Build.VERSION_CODES.O)
        override fun parseData(cmdType: Int, response: GlassesDeviceNotifyRsp) {
            // Only handle download-relevant notifications here to avoid duplicating
            // other flows already handled by MyDeviceNotifyListener.
            when (val notify = GlassesWifiNotify.parse(response.loadData) ?: return) {
                is GlassesWifiNotify.GlassesIp -> {
                    Log.i("DeviceNotify", "(download) BLE reported WiFi IP: ${notify.ip}")
                    onDownloadBleIp(notify.ip)
                }

                is GlassesWifiNotify.WifiError -> {
                    Log.e(
                        "DeviceNotify",
                        "(download) P2P/WiFi error from device: ${notify.code} (raw=${notify.raw ?: 0}) " +
                            "reason=${notify.reason ?: "none"}${notify.reasonDescription?.let { " ($it)" }.orEmpty()}",
                    )
                    downloadLastGlassesWifiError = "${notify.code} reason=${notify.reason ?: "none"}" +
                        notify.reasonDescription?.let { " ($it)" }.orEmpty()
                    com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.warn(
                        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
                        "glasses wifi error",
                        mapOf(
                            "code" to notify.code.toString(),
                            "reason" to (notify.reason?.toString() ?: "none"),
                            "meaning" to (notify.reasonDescription ?: ""),
                        ),
                    )
                    if (notify.isNoisyVendorError) {
                        maybeResetP2pAfterError255("download")
                    }
                }

                else -> Unit
            }
        }
    }

    fun maybeResetP2pAfterError255(source: String) {
        // Only react while we're actually in (or attempting) a download session. Otherwise
        // resets can interfere with normal camera/recording usage.
        val sessionActive = downloadP2pConnected || downloadInProgress || downloadAttemptJob?.isActive == true ||
            when (downloadFlowMode) {
                GlassesSyncFlow.OFFICIAL_HEYCYAN -> isOfficialSyncActive()
                GlassesSyncFlow.CUSTOM -> false
                GlassesSyncFlow.ADAPTIVE -> isDownloadInitialPhaseActive()
                GlassesSyncFlow.HOTSPOT -> false
            }
        val action = GlassesWifiErrorPolicy.decide(
            context = when (downloadFlowMode) {
                GlassesSyncFlow.OFFICIAL_HEYCYAN -> GlassesWifiErrorContext.OFFICIAL_MEDIA_SYNC
                GlassesSyncFlow.CUSTOM, GlassesSyncFlow.HOTSPOT -> GlassesWifiErrorContext.CUSTOM_MEDIA_SYNC
                GlassesSyncFlow.ADAPTIVE -> GlassesWifiErrorContext.ADAPTIVE_MEDIA_SYNC
            },
            errorCode = GlassesWifiNotify.NOISY_WIFI_ERROR_CODE,
            sessionActive = sessionActive,
        )
        when (action) {
            GlassesWifiErrorAction.STOP_FOR_RETRY_WITH_DEVICE_RESET -> stopOfficialFlowForRetry(
                "The glasses reported Wi-Fi Direct error 255.",
                resetDeviceP2p = true,
                stage = "error_255",
            )
            GlassesWifiErrorAction.DEFER_TO_ADAPTIVE_RECOVERY -> {
                // Error 255 is noisy on the vendor firmware. Preserve any progress and let the
                // bounded adaptive timeline decide whether its single reset is actually needed.
                adaptiveSyncSession?.mark(
                    AdaptiveSyncCheckpoint.DEVICE_ERROR,
                    "device_error_255_source=$source",
                )
                Log.i("DataDownload", "Adaptive flow observed error=255; deferring reset to checkpoint recovery")
            }
            GlassesWifiErrorAction.RESET_DEVICE_P2P_WHILE_RESOLVING -> {
                // Once the media list has been resolved, suppress resets because they can kill an
                // otherwise healthy HTTP transfer on some devices. During the initial unresolved
                // phase, the vendor app recovers by resetting P2P and waiting for the glasses peer.
                if (downloadInProgress || downloadInitialPhaseCompleted || !downloadResolvedHttpIp.isNullOrBlank()) {
                    Log.i("DataDownload", "Suppressing resetDeviceP2p on error=255 (source=$source) after HTTP/media resolution")
                    return
                }
                val p2p = WifiP2pManagerSingleton.getInstance(activity)
                if (p2p.isJoinInFlight()) {
                    // The reset would tear down the join that is about to deliver the group.
                    Log.i("DataDownload", "Skipping resetDeviceP2p on error=255 (source=$source): P2P join in flight")
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastP2pResetAtMs < 10_000) return
                lastP2pResetAtMs = now
                p2p.resetDeviceP2p()
            }
            else -> Log.i("DataDownload", "Ignoring error=255 reset (source=$source) outside download session")
        }
    }

    private fun stopOfficialFlowForRetry(message: String, resetDeviceP2p: Boolean, stage: String) {
        if (downloadFlowMode != GlassesSyncFlow.OFFICIAL_HEYCYAN || downloadCancelledByUser) return
        if (officialFlowRetryRequired) return
        if (recoverOfficialFailure(message, stage = stage, resetDeviceP2p = resetDeviceP2p)) return
        recordSyncCensus(success = false, stage = stage)
        officialFlowRetryRequired = true
        Log.w("DataDownload", "HeyCyan flow stopped for manual retry: $message")
        val hint = syncFailureHint()
        if (!downloadInitialPhaseCompleted) {
            maybeShowP2pSyncLogHelp(
                reason = "HeyCyan-compatible sync stopped before media transfer. Error: $message",
            )
        }
        finishDownloadInitialPhase("official flow retry required: $message")
        transferUi.setTransferDetail(hint ?: "$message Retry sync.")
        if (resetDeviceP2p) {
            WifiP2pManagerSingleton.getInstance(activity).resetDeviceP2p()
        }
        teardownDownloadP2pSession(
            sendExitTransfer = false,
            hideTransferUi = true,
        )
        Toast.makeText(activity, hint ?: "$message Please retry sync.", Toast.LENGTH_LONG).show()
    }

    /** Activity teardown while the HeyCyan media sync still owns the glasses session. */
    // ---- Hotspot flow ------------------------------------------------------------------------

    private val hotspotSync by lazy { HeyCyanHotspotSync(activity) }
    private var hotspotJob: Job? = null
    private var hotspotCancelled = false
    /** One automatic Wi-Fi Direct -> hotspot fallback per sync the user starts. */
    private var hotspotFallbackStarted = false

    /** Between the fallback decision and the hotspot start, while the Wi-Fi Direct attempt is torn down. */
    private var hotspotFallbackPending = false

    /** The current Wi-Fi Direct attempt was already counted in the census. */
    private var syncAttemptCensusRecorded = false

    /** The current Wi-Fi Direct attempt got the glasses' media list, so Wi-Fi Direct itself worked. */
    private var downloadMediaListReached = false

    /**
     * HeyCyan app flow, Wi-Fi Direct failed before any media moved. When the phone saw the glasses over Wi-Fi Direct
     * (their peer in discovery, or a group the phone joined; the glasses' own Bluetooth IP report does not count) Wi-Fi
     * Direct got far, so the flow's one silent whole-sequence retry goes
     * first, as before 2.6.0; the hotspot follows if that retry fails too. When the phone never saw them, the hotspot
     * goes first: retrying Wi-Fi Direct would only repeat the same miss, and the hotspot needs the user to approve
     * Android's dialog, so it should come while they are still waiting. True when a retry or the fallback took over.
     */
    private fun recoverOfficialFailure(reason: String, stage: String, resetDeviceP2p: Boolean = false): Boolean {
        val sawGlasses = downloadGlassesPeerSeen || downloadPhoneJoinedGroup
        if (sawGlasses && officialFlowRetryCount < officialFlowRetryLimit) {
            Log.i("DataDownload", "Wi-Fi Direct saw the glasses before failing ($stage); retrying Wi-Fi Direct once before the hotspot")
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
                "wifi direct retry before hotspot",
                mapOf("stage" to stage, "peer_seen" to downloadGlassesPeerSeen.toString(), "joined_group" to downloadPhoneJoinedGroup.toString()),
            )
            if (resetDeviceP2p) WifiP2pManagerSingleton.getInstance(activity).resetDeviceP2p()
            restartOfficialWholeFlow("$reason ($stage)")
            return true
        }
        return tryHotspotFallback(reason, stage = stage)
    }

    /**
     * A Wi-Fi Direct sync of HeyCyan-protocol glasses failed before any media moved: tear it down and
     * retry the same request over the glasses' hotspot. True when the fallback took over the failure.
     */
    private fun tryHotspotFallback(reason: String, stage: String): Boolean {
        if (downloadFlowMode == GlassesSyncFlow.HOTSPOT || hotspotFallbackStarted) return false
        if (downloadCancelledByUser || downloadInitialPhaseCompleted || downloadP2pTeardownInProgress) return false
        if (DeviceProfileStore.selectedClass(activity) != com.fersaiyan.cyanbridge.shared.devices.DeviceClass.HEY_CYAN) return false
        if (com.fersaiyan.cyanbridge.glasses.offlineauth.HeyCyanGateTrigger.syncBlockedBy() != null) return false
        if (!BleOperateManager.getInstance().isConnected) return false
        // Count the Wi-Fi Direct attempt as a failure handed over to the hotspot (its own census row).
        recordSyncCensus(success = false, stage = stage, handedToHotspot = true)
        hotspotFallbackStarted = true
        hotspotFallbackPending = true
        val purpose = mediaDownloadPurpose
        Log.w("DataDownload", "Wi-Fi Direct failed before any media ($reason); retrying over the glasses' hotspot")
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
            "hotspot fallback",
            mapOf("from_flow" to downloadFlowMode.name, "reason" to reason.take(160), "stage" to stage, "purpose" to purpose.name),
        )
        finishDownloadInitialPhase("falling back to the hotspot")
        transferUi.setTransferDetail("Wi-Fi Direct did not connect; trying the glasses' hotspot…")
        teardownDownloadP2pSession(
            sendExitTransfer = true,
            hideTransferUi = false,
            onTeardownComplete = {
                // Let the failing caller finish its own clean-up before the hotspot claims the session.
                activity.lifecycleScope.launch {
                    delay(HOTSPOT_FALLBACK_DELAY_MS)
                    startDataDownload(mode = GlassesSyncFlow.HOTSPOT, isRetry = true, purpose = purpose)
                }
            },
        )
        return true
    }

    fun isHotspotSyncActive(): Boolean = hotspotJob?.isActive == true

    /**
     * [GlassesSyncFlow.HOTSPOT]: the phone joins the glasses' hotspot ([HeyCyanHotspotSync]). For an
     * image question only the newest photo is fetched and handed to the question.
     */
    private fun startHotspotDownload(purpose: MediaDownloadPurpose) {
        if (hotspotJoinPromptShowing) {
            Log.w(HeyCyanHotspotSync.TAG, "The hotspot explanation is already on screen")
            return
        }
        val firstJoin = !DeviceProfileStore.isHotspotJoinApprovedSelected(activity)
        if (firstJoin && !activity.isFinishing && !activity.isDestroyed) {
            confirmFirstHotspotJoin(purpose)
            return
        }
        runHotspotDownload(purpose, firstJoin)
    }

    /** The first-join explanation is on screen: the glasses have not been asked for their hotspot yet. */
    private var hotspotJoinPromptShowing = false

    /**
     * Before the first hotspot join with these glasses. Android asks the user to approve the glasses' Wi-Fi in a
     * system dialog, so the glasses are asked for their hotspot only once the user has read what is coming and tapped
     * Continue; [HeyCyanHotspotSync] then keeps the hotspot alive while that dialog is open. Android remembers the approval, so this
     * shows once per pair of glasses (see [DeviceProfileStore.isHotspotJoinApprovedSelected]).
     */
    private fun confirmFirstHotspotJoin(purpose: MediaDownloadPurpose) {
        hotspotJoinPromptShowing = true
        var decided = false
        val decide: (Boolean) -> Unit = { proceed ->
            if (!decided) {
                decided = true
                hotspotJoinPromptShowing = false
                if (proceed) runHotspotDownload(purpose, firstJoin = true) else declineFirstHotspotJoin(purpose)
            }
        }
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
            "hotspot first-join explanation",
            mapOf("fallback" to hotspotFallbackStarted.toString(), "purpose" to purpose.name),
        )
        val shown = ExpressiveDialogs.alert(
            activity,
            title = "Connect to your glasses' Wi-Fi",
            message = (if (hotspotFallbackStarted) "Wi-Fi Direct did not connect, so CyanBridge will use your glasses' own Wi-Fi. " else "CyanBridge gets your media over your glasses' own Wi-Fi. ") +
                "Android will ask you once to allow it: choose your glasses in the list, then tap Connect.\n\n" +
                "CyanBridge keeps your glasses' Wi-Fi on while Android asks, so take your time.",
            confirm = ExpressiveDialogs.Action("Continue") { decide(true) },
            dismiss = ExpressiveDialogs.Action("Not now") { decide(false) },
            // Back or a tap outside: the button actions run right after the close, so wait a frame before
            // treating the close as "Not now".
            onDismiss = { activity.window.decorView.post { decide(false) } },
        )
        if (shown == null) {
            hotspotJoinPromptShowing = false
            runHotspotDownload(purpose, firstJoin = true)
        }
    }

    /**
     * "Not now" on the first-join explanation: nothing was asked of the glasses. After a Wi-Fi Direct hand-over this
     * still closes that hand-over in the census (HOTSPOT failure, stage `declined`), so every hand-over has its hotspot
     * row; a hotspot the user opened on purpose and declined is a plain cancellation and is not counted.
     */
    private fun declineFirstHotspotJoin(purpose: MediaDownloadPurpose) {
        Log.i(HeyCyanHotspotSync.TAG, "Hotspot sync declined at the first-join explanation")
        if (hotspotFallbackStarted) {
            recordSyncCensus(success = false, flow = GlassesSyncFlow.HOTSPOT, stage = "declined", purpose = purpose)
        }
        transferUi.setTransferUiVisible(false)
        transferUi.resetTransferUiState()
        if (purpose == MediaDownloadPurpose.IMAGE_QUESTION && highQualityImageRequest != null) {
            finishHotspotImageFailure("The glasses' Wi-Fi connection was not started.")
        } else {
            mediaDownloadPurpose = MediaDownloadPurpose.FULL_SYNC
        }
    }

    private fun runHotspotDownload(purpose: MediaDownloadPurpose, firstJoin: Boolean) {
        val imageQuestion = purpose == MediaDownloadPurpose.IMAGE_QUESTION && highQualityImageRequest != null
        if (isHotspotSyncActive() || GlassesSessionCoordinator.isOwnedBy(GlassesSession.MEDIA_SYNC)) {
            Log.w(HeyCyanHotspotSync.TAG, "Media sync is already active")
            if (imageQuestion) {
                finishHotspotImageFailure("Media sync is already using the glasses connection.")
            } else {
                Toast.makeText(activity, "Media sync is already using the glasses connection.", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val lease = host.acquireExclusiveGlassesSession(GlassesSession.MEDIA_SYNC) ?: run {
            if (imageQuestion) finishHotspotImageFailure("Another glasses session is active.")
            return
        }
        host.mediaSessionLease = lease
        hotspotCancelled = false
        downloadFlowMode = GlassesSyncFlow.HOTSPOT
        transferUi.resetTransferUiState()
        transferUi.setTransferUiVisible(true)
        transferUi.setTransferFlowLabel(GlassesSyncFlow.HOTSPOT)
        transferUi.setTransferDetail("Starting hotspot sync…")
        val startedAtMs = System.currentTimeMillis()
        val temporaryDirectory = java.io.File(activity.cacheDir, "hotspot_media_$startedAtMs")
        var lastBytesUiAtMs = 0L
        hotspotJob = activity.lifecycleScope.launch(Dispatchers.IO) {
            var imported = 0
            var skipped = emptyList<String>()
            var failure: Throwable? = null
            var questionPhoto: java.io.File? = null
            try {
                skipped = hotspotSync.run(
                    temporaryDirectory = temporaryDirectory,
                    latestPhotoOnly = imageQuestion,
                    firstJoin = firstJoin,
                    onDetail = { detail -> withContext(Dispatchers.Main) { transferUi.setTransferDetail(detail) } },
                    onListed = { files ->
                        withContext(Dispatchers.Main) {
                            transferUi.transferTotalJpg = files.count { it.type == VendorMediaType.PHOTO }
                            transferUi.transferTotalMp4 = files.count { it.type == VendorMediaType.VIDEO }
                            transferUi.transferTotalOpus = files.count { it.type == VendorMediaType.AUDIO }
                            transferUi.renderTransferProgress()
                            if (files.isEmpty()) transferUi.setTransferDetail("No new media on the glasses.")
                        }
                    },
                    onBytes = { file, copied, total ->
                        val now = System.currentTimeMillis()
                        if (now - lastBytesUiAtMs >= 500L || copied == total) {
                            lastBytesUiAtMs = now
                            val share = if (total > 0) " ${copied * 100 / total}%" else ""
                            activity.runOnUiThread {
                                if (!hotspotCancelled) transferUi.setTransferDetail("Downloading ${file.fileName}$share")
                            }
                        }
                    },
                    onFile = { file, local ->
                        if (imageQuestion) {
                            val kept = java.io.File(activity.cacheDir, "hotspot_question_${System.currentTimeMillis()}_${file.fileName}")
                            local.copyTo(kept)
                            questionPhoto = kept
                            true
                        } else {
                            val ok = mediaLibrary.importVendorMediaFile(local, VendorMediaItem(file.fileName, file.type))
                            withContext(Dispatchers.Main) {
                                when (file.type) {
                                    VendorMediaType.PHOTO -> transferUi.onTransferItemDone("jpg")
                                    VendorMediaType.VIDEO -> transferUi.onTransferItemDone("mp4")
                                    VendorMediaType.AUDIO -> transferUi.onTransferItemDone("opus")
                                }
                                transferUi.setTransferDetail("Downloaded ${transferUi.transferItemSummary()}")
                            }
                            if (ok) imported++
                            ok
                        }
                    },
                ).skipped
            } catch (error: Throwable) {
                failure = error
                if (error is kotlinx.coroutines.CancellationException) throw error
            } finally {
                temporaryDirectory.deleteRecursively()
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    hotspotJob = null
                    transferUi.setTransferUiVisible(false)
                    host.releaseExclusiveGlassesSession(lease)
                    host.mediaSessionLease = null
                    finishHotspotDownload(imageQuestion, imported, skipped, failure, questionPhoto, startedAtMs)
                }
            }
        }
    }

    private fun finishHotspotDownload(
        imageQuestion: Boolean,
        imported: Int,
        skipped: List<String>,
        failure: Throwable?,
        questionPhoto: java.io.File?,
        startedAtMs: Long,
    ) {
        val cancelled = hotspotCancelled || failure is kotlinx.coroutines.CancellationException
        val message = failure?.message ?: failure?.javaClass?.simpleName ?: "unknown error"
        when {
            imageQuestion && questionPhoto != null && !cancelled -> {
                DeviceProfileStore.setHotspotPreferredSelected(activity, true)
                highQualityImageRequest = null
                mediaDownloadPurpose = MediaDownloadPurpose.FULL_SYNC
                host.onImageReadyForQuestion(
                    imagePath = questionPhoto.absolutePath,
                    source = ImageQuestionSource.HIGH_QUALITY,
                    transferDurationMs = System.currentTimeMillis() - startedAtMs,
                )
                recordSyncCensus(success = true, flow = GlassesSyncFlow.HOTSPOT, purpose = MediaDownloadPurpose.IMAGE_QUESTION)
            }
            imageQuestion -> {
                // A user cancellation is neither a success nor a failure for the census.
                if (!cancelled) {
                    recordSyncCensus(
                        success = false,
                        flow = GlassesSyncFlow.HOTSPOT,
                        stage = hotspotStage(failure),
                        purpose = MediaDownloadPurpose.IMAGE_QUESTION,
                    )
                }
                finishHotspotImageFailure(if (cancelled) "The transfer was cancelled." else message)
            }
            cancelled -> {
                mediaDownloadPurpose = MediaDownloadPurpose.FULL_SYNC
                Log.i(HeyCyanHotspotSync.TAG, "Hotspot sync cancelled after $imported files")
            }
            hotspotStage(failure) == HotspotFileQueue.STAGE_PHONE_FULL -> {
                // The hotspot worked; the files not asked for are still on the glasses.
                mediaDownloadPurpose = MediaDownloadPurpose.FULL_SYNC
                DeviceProfileStore.setHotspotPreferredSelected(activity, true)
                recordSyncCensus(success = true, flow = GlassesSyncFlow.HOTSPOT, purpose = MediaDownloadPurpose.FULL_SYNC)
                activity.lifecycleScope.launch { showPhoneFull(imported, MediaSyncTexts.phoneFull()) }
            }
            hotspotStage(failure) == "glasses_busy" -> {
                // Refused because the glasses are busy: not a failed sync (no census, no support prompt).
                mediaDownloadPurpose = MediaDownloadPurpose.FULL_SYNC
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
                    com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
                    "sync stopped: glasses busy",
                    mapOf("flow" to GlassesSyncFlow.HOTSPOT.name),
                )
                Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
            }
            failure != null -> {
                mediaDownloadPurpose = MediaDownloadPurpose.FULL_SYNC
                // A hotspot that stopped working must not keep Wi-Fi Direct from being tried next time.
                if (!isAqcMode()) DeviceProfileStore.setHotspotPreferredSelected(activity, false)
                Log.e(HeyCyanHotspotSync.TAG, "Hotspot sync failed", failure)
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.error(
                    com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
                    "sync failed: $message",
                    mapOf("flow" to GlassesSyncFlow.HOTSPOT.name, "imported" to imported.toString(), "stage" to hotspotStage(failure)),
                )
                recordSyncCensus(
                    success = false,
                    flow = GlassesSyncFlow.HOTSPOT,
                    stage = hotspotStage(failure),
                    purpose = MediaDownloadPurpose.FULL_SYNC,
                )
                if (hotspotStage(failure) == "media_index") downloadMediaIndexFailure = true
                when (hotspotStage(failure)) {
                    // The unlock's own popup (front button, other account…) is or was on screen: only repeat its step.
                    HeyCyanHotspotSync.STAGE_REFUSED -> Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                    HeyCyanHotspotSync.STAGE_NOT_RESPONDING -> {
                        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                        maybeShowP2pSyncLogHelp(reason = message, title = "Your glasses aren't responding")
                    }
                    else -> {
                        Toast.makeText(
                            activity,
                            if (hotspotStage(failure) == "media_index") com.fersaiyan.cyanbridge.shared.glasses.HeyCyanSyncChecks.MEDIA_INDEX_HINT
                            else "Hotspot sync failed: $message",
                            Toast.LENGTH_LONG,
                        ).show()
                        maybeShowP2pSyncLogHelp(reason = "Hotspot sync failed after $imported files. Error: $message", title = "Hotspot sync failed")
                    }
                }
            }
            else -> {
                mediaDownloadPurpose = MediaDownloadPurpose.FULL_SYNC
                DeviceProfileStore.setHotspotPreferredSelected(activity, true)
                com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
                    com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
                    "sync finished",
                    mapOf("flow" to GlassesSyncFlow.HOTSPOT.name, "imported" to imported.toString()),
                )
                recordSyncCensus(success = true, flow = GlassesSyncFlow.HOTSPOT, purpose = MediaDownloadPurpose.FULL_SYNC)
                if (skipped.isEmpty()) {
                    Toast.makeText(activity, "Hotspot sync complete: $imported files", Toast.LENGTH_LONG).show()
                } else {
                    showSkippedFiles(imported, skipped)
                }
            }
        }
    }

    /** The sync finished, but some files could not be downloaded: name them. */
    private fun showSkippedFiles(imported: Int, skipped: List<String>) {
        com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents.info(
            com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem.SYNC,
            "files left out",
            mapOf("flow" to downloadFlowMode.name, "imported" to imported.toString(), "skipped" to skipped.joinToString(",").take(300)),
        )
        if (activity.isFinishing || activity.isDestroyed) return
        ExpressiveDialogs.alert(
            activity,
            title = MediaSyncTally.SKIPPED_TITLE,
            message = MediaSyncTally.skippedMessage(imported, skipped),
            confirm = ExpressiveDialogs.Action("OK") {},
        )
    }

    /** Census stage of a failed hotspot run ([HotspotSyncException.stage], else `other`). */
    private fun hotspotStage(failure: Throwable?): String =
        (failure as? HotspotSyncException)?.stage ?: "other"

    private fun finishHotspotImageFailure(reason: String) {
        val request = highQualityImageRequest ?: return
        mediaDownloadPurpose = MediaDownloadPurpose.FULL_SYNC
        host.cancelParallelAudioQuestion()
        Log.e("ImageQuestion", "Full-resolution retrieval over the hotspot failed: $reason")
        showHighQualityImageFailureDialog(request, reason)
    }

    private fun cancelHotspotSync(): Boolean {
        val job = hotspotJob?.takeIf { it.isActive } ?: return false
        hotspotCancelled = true
        transferUi.setTransferDetail("Stopping sync...")
        job.cancel()
        return true
    }

    fun stopForActivityDestroy() {
        cancelHotspotSync()
        downloadCancelledByUser = true
        teardownDownloadP2pSession(
            sendExitTransfer = true,
            hideTransferUi = false,
        )
    }

    companion object {
        /** Glasses battery/temperature reports older than this are not used to explain a failed sync. */
        private const val GLASSES_CONDITION_MAX_AGE_MS = 10 * 60_000L
        private const val TRANSFER_MODE_COMMAND_TIMEOUT_MS = 10_000L
        /** The media count (`02 04`) normally answers within a second. */
        private const val PENDING_COUNT_TIMEOUT_MS = 4_000L
        /** The official app waits 2 s after both readiness signals before its first HTTP request. */
        private const val HTTP_SETTLE_MS = 2_000L
        private const val HOTSPOT_FALLBACK_DELAY_MS = 750L
        private const val CUSTOM_MAX_P2P_RESTARTS = 3
        private const val ADAPTIVE_INITIAL_PHASE_TIMEOUT_MS = 85_000L
        /** Wi-Fi Direct group-owner intent 0 = prefer the glasses as group owner. */
        private const val ADAPTIVE_GROUP_OWNER_INTENT = 0
        private const val ADAPTIVE_COMMAND_RETRY_AT_MS = 12_000L
        private const val ADAPTIVE_DISCOVERY_RESTART_AT_MS = 20_000L
        private const val ADAPTIVE_IP_RETRY_AT_MS = 28_000L
        private const val ADAPTIVE_DEVICE_RESET_AT_MS = 36_000L
    }
}
