package com.fersaiyan.cyanbridge.ota

import com.fersaiyan.cyanbridge.media.rtsp.VlcFontCache
import android.content.Context
import android.Manifest
import android.net.Uri
import android.graphics.Bitmap
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.devices.heycyan.HeyCyanLiveVideoView
import com.fersaiyan.cyanbridge.devices.heycyan.HeyCyanVideoFrameOutput
import com.fersaiyan.cyanbridge.media.rtsp.GlassesRtspRelay
import com.fersaiyan.cyanbridge.media.rtsp.GlassesVideoControl
import com.fersaiyan.cyanbridge.media.rtsp.LiveVideoQuality
import com.fersaiyan.cyanbridge.shared.analytics.UsageAnalytics
import com.fersaiyan.cyanbridge.shared.analytics.UsageFeature
import com.fersaiyan.cyanbridge.shared.glasses.GlassesVideoRefusal
import com.fersaiyan.cyanbridge.shared.glasses.HeyCyanLiveStart
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser
import com.fersaiyan.cyanbridge.media.rtsp.QuietVideo
import com.fersaiyan.cyanbridge.media.rtsp.RtspDebugFlags
import com.fersaiyan.cyanbridge.media.rtsp.lowLatencyLiveOptions
import com.fersaiyan.cyanbridge.network.AndroidGlassesNetworkRoutes
import com.fersaiyan.cyanbridge.network.GlassesNetworkSessionCoordinator
import com.fersaiyan.cyanbridge.network.GlassesP2pNetworkMatch
import com.fersaiyan.cyanbridge.network.HeyCyanP2pLink
import com.fersaiyan.cyanbridge.shared.glasses.LiveQualitySupport
import com.fersaiyan.cyanbridge.shared.network.GlassesNetworkAddressing
import com.fersaiyan.cyanbridge.shared.network.GlassesWifiNotify
import com.fersaiyan.cyanbridge.shared.network.HeyCyanP2pPeerMatching
import com.fersaiyan.cyanbridge.shared.network.session.GlassesLinkClient
import com.fersaiyan.cyanbridge.ui.localization.AppLanguagePreferences
import com.fersaiyan.cyanbridge.ui.wifi.p2p.WifiP2pManagerSingleton
import com.oudmon.ble.base.bluetooth.BleOperateManager
import com.oudmon.ble.base.bluetooth.DeviceManager
import com.oudmon.ble.base.communication.LargeDataHandler
import com.oudmon.ble.base.communication.bigData.resp.GlassesDeviceNotifyListener
import com.oudmon.ble.base.communication.bigData.resp.GlassesDeviceNotifyRsp
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import java.io.IOException
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer

private const val TAG = "LivePreview"

data class LivePreviewState(
    val stateLabel: String = "Idle",
    val detail: String = "",
    val isScanning: Boolean = false,
    val isPlaying: Boolean = false,
    val streamUrl: String? = null,
    val canStart: Boolean = true,
    val canStop: Boolean = false,
)

/**
 * HeyCyan realtime preview over the stock V821 Wi-Fi/RTSP path.
 *
 * The official app realtime-preview command is 02 01 14 01. CyanBridge arms
 * the BLE IP listener and Wi-Fi Direct discovery first, sends that command via
 * the vendor glasses-control channel, binds to the resulting P2P network, then
 * plays the RTSP feed with LibVLC. On phones that reject process binding, a
 * TCP probe must confirm the local socket address belongs to the P2P route.
 *
 * The official app URL (8554/ch0) is tried first. The V821/live555 endpoint
 * found in firmware analysis (554/testH264VideoStreamer) remains a fallback.
 *
 * All logcat tags: "LivePreview". Filter: `adb logcat -s LivePreview`
 */
class LivePreviewManager(
    private val context: Context,
) {

    private val _uiState = MutableStateFlow(LivePreviewState())
    val uiState: StateFlow<LivePreviewState> = _uiState

    private var libVlc: LibVLC? = null
    private var rtspRelay: GlassesRtspRelay? = null
    private var player: MediaPlayer? = null
    private var videoView: HeyCyanLiveVideoView? = null
    private var viewAttached: CompletableDeferred<Unit>? = null
    private var frameOutput: HeyCyanVideoFrameOutput? = null
    private var frameConsumer: ((Bitmap) -> Unit)? = null
    private var quietVideo: QuietVideo? = null
    private var videoUser = LiveVideoUser.PREVIEW
    private var audioMuted = true
    /** The last stopped relay: the glasses may still have to answer it. */
    private var closingRelay: GlassesRtspRelay? = null
    private var linkClosing = false
    private var bluetoothLost = false
    private var ended = CompletableDeferred<Unit>().apply { complete(Unit) }
    private var videoControl: GlassesVideoControl? = null
    private var mainJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    private var p2pLink: HeyCyanP2pLink? = null
    private var notifyListener: GlassesDeviceNotifyListener? = null
    private var notifyRegistered = false
    @Volatile private var cleanupComplete = true
    @Volatile private var cleanupInProgress = false
    @Volatile private var sessionFinishNotified = true
    private var releaseScopeAfterCleanup = false
    private var onSessionFinished: () -> Unit = {}

    @Volatile private var bleIpReceived: String? = null
    @Volatile private var p2pConnected = false
    @Volatile private var p2pInfo: WifiP2pInfo? = null
    @Volatile private var p2pFailure: String? = null
    private val peerConnectionState = HeyCyanLiveP2pConnectionState()
    @Volatile private var flowStartTimeMs = 0L

    val isActive: Boolean get() = mainJob?.isActive == true

    /** Why the glasses gave no video at the last start, when the user can do something about it. */
    @Volatile var refusal: GlassesVideoRefusal? = null
        private set

    companion object {
        private val WIFI_IP_COMMAND = byteArrayOf(0x02, 0x03)

        // Official app first; V821/live555 firmware endpoint second.
        private val RTSP_PORTS = intArrayOf(8554, 554)
        private val STREAM_PATHS = arrayOf(
            "ch0",
            "testH264VideoStreamer",
            "live",
            "stream",
            "video",
            "h264",
            "",
        )
        private const val STOPPING = "Stopping"
        private const val PROBE_TIMEOUT_MS = 8_000L
        private const val BLE_IP_TIMEOUT_MS = 45_000L
        private const val P2P_CONNECT_TIMEOUT_MS = 20_000L
        private const val P2P_ROUTE_SETTLE_TIMEOUT_MS = 3_000L
        private const val P2P_ROUTE_SETTLE_POLL_MS = 150L
        private const val QUALITY_CHANGE_SETTLE_MS = 600L
    }

    private fun elapsed(): Long = System.currentTimeMillis() - flowStartTimeMs

    fun start(onSessionFinished: () -> Unit) {
        if (mainJob?.isActive == true) {
            Log.w(TAG, "start() called but flow already active, ignoring")
            return
        }
        cleanupComplete = false
        cleanupInProgress = false
        refusal = null
        closingRelay = null
        linkClosing = false
        bluetoothLost = false
        ended = CompletableDeferred()
        sessionFinishNotified = false
        this.onSessionFinished = onSessionFinished
        flowStartTimeMs = System.currentTimeMillis()
        Log.i(TAG, "========================================")
        Log.i(TAG, "  LIVESTREAM FLOW START")
        Log.i(TAG, "  Time: ${java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())}")
        Log.i(TAG, "  BLE connected: ${BleOperateManager.getInstance().isConnected}")
        Log.i(TAG, "  Device: ${try { DeviceManager.getInstance().deviceName } catch (_: Exception) { "?" }}")
        Log.i(TAG, "========================================")
        UsageAnalytics.recorder?.started(UsageFeature.LIVESTREAM, "hey_cyan")
        mainJob = scope.launch { runLivestream() }
    }

    /**
     * Headless decoder for [user]: Walking Aid, or Gemini Live ([quietVideo]). Caller owns each delivered bitmap.
     * What the glasses stream follows from [user] alone ([LiveVideoQuality.newSession]).
     */
    internal fun startFrames(
        onFrame: (Bitmap) -> Unit,
        user: LiveVideoUser,
        quietVideo: QuietVideo? = null,
        onSessionFinished: () -> Unit,
    ) {
        check(!isActive) { "HeyCyan live stream is already active" }
        frameConsumer = onFrame
        this.quietVideo = quietVideo
        videoUser = user
        audioMuted = true
        start(onSessionFinished)
    }

    /** Returns once the glasses' live mode and Wi-Fi Direct have ended, so they are free for the next user. */
    suspend fun stopAndJoin() {
        val active = mainJob
        stop()
        active?.join()
        withTimeoutOrNull(HeyCyanLive.END_LIMIT_MS) { ended.await() } ?: Log.w(TAG, "The glasses' Wi-Fi Direct is still closing")
    }

    fun getPlayer(): MediaPlayer? = player

    fun attachVideoView(view: HeyCyanLiveVideoView) {
        if (videoView !== view) videoView?.bindPlayer(null)
        videoView = view
        player?.let {
            view.bindPlayer(it)
            viewAttached?.complete(Unit)
        }
    }

    fun detachVideoView(view: HeyCyanLiveVideoView) {
        view.bindPlayer(null)
        if (videoView === view) videoView = null
    }

    fun setAudioMuted(muted: Boolean) {
        audioMuted = muted
        player?.setVolume(if (muted) 0 else 100)
    }

    fun stop() {
        Log.i(TAG, "[${elapsed()}ms] stop() called")
        UsageAnalytics.recorder?.ended(UsageFeature.LIVESTREAM)
        mainJob?.cancel()
        mainJob = null
        cleanup()
        _uiState.value = if (cleanupInProgress) LivePreviewState(stateLabel = STOPPING) else LivePreviewState()
        Log.i(TAG, "[${elapsed()}ms] ${_uiState.value.stateLabel}")
    }

    fun release() {
        Log.i(TAG, "release() called")
        releaseScopeAfterCleanup = true
        stop()
        if (cleanupComplete) {
            scope.cancel()
        }
    }

    fun onBluetoothDisconnected() {
        Log.i(TAG, "Bluetooth disconnected; ending the preview")
        mainJob?.cancel()
        mainJob = null
        bluetoothLost = true
        // The usual end: it no longer waits for the glasses, and the live stop follows when they are back.
        if (linkClosing) abandonLink() else cleanup()
    }

    /** Bluetooth is gone: drop the link now; the next claim clears any stale group. */
    private fun abandonLink() {
        p2pLink?.let { link -> GlassesNetworkSessionCoordinator.abandonHeyCyanLink(context, link) }
        finishCleanup()
    }

    private fun cleanup() {
        if (cleanupComplete || cleanupInProgress) return
        cleanupInProgress = true
        HeyCyanLive.onEnding()
        Log.i(TAG, "[${elapsed()}ms] cleanup: releasing resources...")
        val playerWasActive = player != null
        releaseRelay()
        releasePlayer()
        if (playerWasActive) Log.i(TAG, "[${elapsed()}ms] cleanup: LibVLC released")
        // Undispatched: without a stream there is nothing to wait for, and the end is immediate.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { HeyCyanLive.end(closingRelay, removeWifi = ::closeLink) }
    }

    private fun closeLink() {
        unbindP2pNetwork()
        if (bluetoothLost) return abandonLink()
        val link = p2pLink
        if (link == null) {
            finishCleanup()
            return
        }
        linkClosing = true
        // The preview lease stays held until the shared session confirms the group is gone.
        GlassesNetworkSessionCoordinator.closeHeyCyanLink(context, link) {
            Log.i(TAG, "[${elapsed()}ms] cleanup: confirmed P2P group is gone")
            finishCleanup()
        }
    }

    private fun finishCleanup() {
        if (!cleanupInProgress) return
        if (notifyRegistered) {
            try {
                LargeDataHandler.getInstance().removeOutDeviceListener(2)
                Log.d(TAG, "[${elapsed()}ms] cleanup: BLE notify listener removed")
            } catch (e: Exception) {
                Log.w(TAG, "[${elapsed()}ms] cleanup: removeOutDeviceListener failed: ${e.message}")
            }
            notifyRegistered = false
        }
        p2pLink = null
        notifyListener = null
        p2pConnected = false
        p2pInfo = null
        p2pFailure = null
        cleanupInProgress = false
        cleanupComplete = true
        HeyCyanLive.onEnded()
        if (_uiState.value.stateLabel == STOPPING) _uiState.value = LivePreviewState()
        ended.complete(Unit)
        notifySessionFinished()
        Log.i(TAG, "[${elapsed()}ms] cleanup: done")
        if (releaseScopeAfterCleanup) {
            scope.cancel()
        }
    }

    private fun notifySessionFinished() {
        if (sessionFinishNotified) return
        sessionFinishNotified = true
        onSessionFinished()
    }

    private suspend fun runLivestream() {
        try {
            bleIpReceived = null
            p2pConnected = false
            p2pInfo = null
            p2pFailure = null
            peerConnectionState.reset()

            updateState("Connecting", "Checking Bluetooth and Wi-Fi...", scanning = true)
            if (!BleOperateManager.getInstance().isConnected) {
                updateState("BLE disconnected", "Connect to HeyCyan glasses over Bluetooth first.")
                return
            }
            if (!hasWifiP2pPermission()) {
                updateState("P2P permission required", "Grant Nearby devices or Location permission before starting preview.")
                return
            }
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifiManager == null) {
                updateState("No Wi-Fi", com.fersaiyan.cyanbridge.network.DeviceWifi.NO_WIFI_MESSAGE)
                return
            }
            if (!wifiManager.isWifiEnabled) {
                updateState("Wi-Fi disabled", "Enable Wi-Fi before starting live preview.")
                return
            }

            // First preview after an install or update: let LibVLC finish its font scan before
            // the glasses start streaming, so none of the stream timeouts run during it.
            updateState("Preparing video", "Getting the video player ready...", scanning = true)
            VlcFontCache.awaitReady(context)

            // Do both before the BLE trigger: the IP notify and peer appearance
            // can arrive immediately after V821 realtime mode starts.
            if (!registerNotifyListener()) {
                updateState("Listener unavailable", "Could not receive the glasses Wi-Fi IP notification.")
                return
            }
            updateState("P2P connecting", "Looking for the HeyCyan Wi-Fi Direct peer...", scanning = true)
            if (!startP2p()) {
                updateState("P2P unavailable", "Could not start Wi-Fi Direct discovery.")
                return
            }

            updateState("Starting live mode", "Starting the glasses realtime camera...", scanning = true)
            Log.i(TAG, "[${elapsed()}ms] Starting live mode")
            // Official preview keeps realtime mode alive independently of RTSP.
            coroutineScope {
                val heartbeat = launch {
                    while (isActive) {
                        delay(5_000)
                        if (BleOperateManager.getInstance().isConnected) {
                            runCatching { LargeDataHandler.getInstance().syncHeartBeat(4) }
                                .onFailure { Log.w(TAG, "Live heartbeat failed: ${it.message}") }
                        }
                    }
                }
                // Wi-Fi Direct comes up meanwhile.
                val starting = launch {
                    val started = HeyCyanLive.mode.start(beforeStop = {
                        releaseRelay()
                        closingRelay?.let { withContext(Dispatchers.IO) { it.awaitStopped() } }
                    })
                    when (started) {
                        HeyCyanLiveStart.STARTED -> Log.i(TAG, "[${elapsed()}ms] The glasses are in live mode")
                        HeyCyanLiveStart.LOW_BATTERY -> endStart(GlassesVideoRefusal.LOW_BATTERY)
                        HeyCyanLiveStart.NO_ANSWER -> endStart(GlassesVideoRefusal.CAMERA_STUCK)
                    }
                }
                try {
                    runStreamAfterStart()
                } finally {
                    heartbeat.cancel()
                    starting.cancel()
                }
            }
        } catch (e: CancellationException) {
            Log.i(TAG, "[${elapsed()}ms] HEYCYAN LIVESTREAM CANCELLED")
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "[${elapsed()}ms] HeyCyan livestream failed: ${e.message}", e)
            updateState("Error", e.message ?: "HeyCyan live preview failed")
        } finally {
            frameConsumer = null
            quietVideo = null
            videoUser = LiveVideoUser.PREVIEW
            cleanup()
        }
    }

    private suspend fun runStreamAfterStart() {
        delay(350)
        requestWifiIp()

        val glassesIp = waitForBleIp(BLE_IP_TIMEOUT_MS)
        if (glassesIp == null) {
            updateState("No IP", "The glasses did not report their Wi-Fi Direct IP. Reconnect and try again.")
            return
        }
        if (!waitForP2pConnection(P2P_CONNECT_TIMEOUT_MS)) {
            updateState("P2P unavailable", "The glasses reported $glassesIp, but the Wi-Fi Direct group did not connect.")
            return
        }
        if (!bindToP2pNetwork(glassesIp)) {
            updateState("P2P route unavailable", "Could not route RTSP through the glasses Wi-Fi Direct network.")
            return
        }

        updateState("Opening stream", "Trying the official HeyCyan RTSP endpoint...", scanning = true)
        val control = LiveVideoQuality.newSession(context, videoUser)
        videoControl = control
        val quality = LiveVideoQuality.uiState(context)
        while (true) {
            val opened = quality.value?.selected
            val streamUrl = probeRtsp(glassesIp)
            if (streamUrl == null) {
                updateState("No RTSP found", "Realtime mode is active, but no compatible RTSP endpoint answered.")
                return
            }

            HeyCyanLive.mode.onPictures()
            UsageAnalytics.recorder?.succeeded(UsageFeature.LIVESTREAM, stays = true)
            Log.i(TAG, "HEYCYAN LIVESTREAM SUCCESS url=$streamUrl total=${elapsed()}ms")
            _uiState.value = LivePreviewState(
                stateLabel = "Playing",
                detail = streamUrl,
                isPlaying = true,
                streamUrl = streamUrl,
                canStart = false,
                canStop = true,
            )
            try {
                coroutineScope {
                    val relay = rtspRelay
                    val quiet = quietVideo?.takeUnless { it.gaveUp || relay == null }?.let { launch { it.follow(relay!!) } }
                    if (control == null || videoUser == LiveVideoUser.WALKING_AID || quality.value?.support != LiveQualitySupport.SUPPORTED) awaitCancellation()
                    // The picture size is fixed once a stream is open, so a new choice reopens the video.
                    // Wi-Fi Direct and the glasses' live mode stay up.
                    do {
                        quality.first { it?.selected != opened }
                        delay(QUALITY_CHANGE_SETTLE_MS)
                    } while (quality.value?.selected == opened)
                    quiet?.cancelAndJoin()
                }
                Log.i(TAG, "[${elapsed()}ms] Live quality changed to ${quality.value?.selected?.encode() ?: "glasses default"}")
                updateState("Changing quality", "Reopening the video...", scanning = true)
            } catch (error: IOException) {
                // Quiet video did not come back: open it the usual way, once.
                Log.w(TAG, "[${elapsed()}ms] ${error.message}; opening the stream again")
                updateState("Opening stream", "Reopening the video...", scanning = true)
            }
            releasePlayer()
            releaseRelay()
        }
    }

    /** The glasses give no video now: no waiting for their address. */
    private fun endStart(reason: GlassesVideoRefusal) {
        if (cleanupInProgress || mainJob?.isActive != true) return
        Log.w(TAG, "[${elapsed()}ms] No video from the glasses: $reason")
        refusal = reason
        updateState(if (reason == GlassesVideoRefusal.LOW_BATTERY) "Battery low" else "Camera does not answer", reason.text(appLanguageTag()))
        mainJob?.cancel(CancellationException("the glasses give no video: $reason"))
    }

    private fun appLanguageTag() =
        AppLanguagePreferences.selected(context).languageTag.ifBlank { java.util.Locale.getDefault().toLanguageTag() }

    private fun requestWifiIp() {
        if (!BleOperateManager.getInstance().isConnected) return
        runCatching {
            LargeDataHandler.getInstance().glassesControl(WIFI_IP_COMMAND) { _, _ -> }
        }.onFailure { Log.d(TAG, "Wi-Fi IP poll failed: ${it.message}") }
    }

    /**
     * Start P2P peer discovery and connection.
     * Logs every P2P event with details.
     */
    private suspend fun startP2p(): Boolean {
        Log.i(TAG, "[${elapsed()}ms] [P2P] Claiming the glasses link, registering callback")

        val callback = object : WifiP2pManagerSingleton.WifiP2pCallback {
            override fun onWifiP2pEnabled() {
                Log.i(TAG, "[${elapsed()}ms] [P2P] Wi-Fi P2P enabled")
            }
            override fun onWifiP2pDisabled() {
                Log.w(TAG, "[${elapsed()}ms] [P2P] Wi-Fi P2P DISABLED — P2P will not work")
                failP2p("Wi-Fi Direct was disabled.")
            }

            override fun onPeersChanged(peers: Collection<WifiP2pDevice>) {
                if (cleanupInProgress) {
                    Log.d(TAG, "[${elapsed()}ms] [P2P] Ignoring peers during teardown")
                    return
                }
                Log.i(TAG, "[${elapsed()}ms] [P2P] Peers changed: ${peers.size} peer(s) found")
                peers.forEachIndexed { i, peer ->
                    Log.d(TAG, "[${elapsed()}ms] [P2P]   peer[$i]: name='${peer.deviceName}' addr=${peer.deviceAddress} status=${peer.status}")
                }

                val link = p2pLink ?: return
                if (link.manager.isConnecting()) {
                    Log.d(TAG, "[${elapsed()}ms] [P2P] Already connecting, skipping peer selection")
                    return
                }
                if (link.manager.isConnected()) {
                    Log.d(TAG, "[${elapsed()}ms] [P2P] Already connected, skipping peer selection")
                    return
                }

                val pairedName = try { DeviceManager.getInstance().deviceName } catch (_: Exception) { null }
                val pairedMac = try { DeviceManager.getInstance().deviceAddress } catch (_: Exception) { null }
                Log.d(TAG, "[${elapsed()}ms] [P2P] Looking for paired device: name='$pairedName' mac=$pairedMac")

                // Wi-Fi Direct has its own MAC. The official peer name embeds
                // the full BLE MAC (e.g. AIMB-G3_C4E3BFC3A402), whereas the BLE
                // name may contain only its last four digits (AIMB-G3_A402).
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
                    if (!peerConnectionState.beginConnect()) {
                        Log.d(TAG, "[${elapsed()}ms] [P2P] Connect already requested; waiting for group formation")
                        return
                    }
                    Log.i(TAG, "[${elapsed()}ms] [P2P] Matched glasses peer: '${target.deviceName}' (${target.deviceAddress})")
                    Log.i(TAG, "[${elapsed()}ms] [P2P] Sending connect request (WPS PBC)...")
                    link.markConnectRequested()
                    link.manager.connectToDevice(target)
                } else {
                    Log.w(TAG, "[${elapsed()}ms] [P2P] No matching glasses peer among ${peers.size} peers")
                    Log.w(TAG, "[${elapsed()}ms] [P2P]   Paired: '$pairedName' / $pairedMac")
                    peers.forEach { peer ->
                        Log.w(TAG, "[${elapsed()}ms] [P2P]   Available: '${peer.deviceName}' / ${peer.deviceAddress}")
                    }
                }
            }

            override fun onConnected(info: WifiP2pInfo) {
                Log.i(TAG, "[${elapsed()}ms] [P2P] Connected!")
                Log.i(TAG, "[${elapsed()}ms] [P2P]   groupFormed=${info.groupFormed}")
                Log.i(TAG, "[${elapsed()}ms] [P2P]   isGroupOwner=${info.isGroupOwner}")
                Log.i(TAG, "[${elapsed()}ms] [P2P]   groupOwnerAddress=${info.groupOwnerAddress?.hostAddress}")
                Log.i(TAG, "[${elapsed()}ms] [P2P]   groupOwnerAddress=${info.groupOwnerAddress}")
                p2pConnected = info.groupFormed
                peerConnectionState.onConnectionInfo(info.groupFormed)
                p2pInfo = info
                p2pLink?.markGroupFormed(info.groupFormed)
            }

            override fun onDisconnected() {
                Log.w(TAG, "[${elapsed()}ms] [P2P] Disconnected!")
                val wasConnected = peerConnectionState.onDisconnected()
                p2pConnected = false
                p2pLink?.markGroupFormed(false)
                if (wasConnected && !cleanupInProgress) {
                    failP2p("The Wi-Fi Direct group disconnected.")
                }
            }

            override fun onPeerDiscoveryStarted() {
                Log.i(TAG, "[${elapsed()}ms] [P2P] Peer discovery started")
            }
            override fun onPeerDiscoveryFailed(reason: Int) {
                Log.e(TAG, "[${elapsed()}ms] [P2P] Peer discovery FAILED: reason=$reason")
                failP2p("Wi-Fi Direct peer discovery failed (reason=$reason).")
            }
            override fun onConnectRequestSent() {
                Log.i(TAG, "[${elapsed()}ms] [P2P] Connect request sent to peer")
            }
            override fun onConnectRequestFailed(reason: Int) {
                Log.e(TAG, "[${elapsed()}ms] [P2P] Connect request FAILED: reason=$reason")
                failP2p("Wi-Fi Direct connection failed (reason=$reason).")
            }
            override fun onThisDeviceChanged(device: WifiP2pDevice) {
                Log.d(TAG, "[${elapsed()}ms] [P2P] This device changed: ${device.deviceName}")
            }
            override fun connecting() {
                Log.i(TAG, "[${elapsed()}ms] [P2P] Connecting to peer...")
            }
            override fun cancelConnect() {
                Log.i(TAG, "[${elapsed()}ms] [P2P] Connect cancelled")
            }
            override fun cancelConnectFail(reason: Int) {
                Log.e(TAG, "[${elapsed()}ms] [P2P] Cancel connect failed: reason=$reason")
                if (!cleanupInProgress) {
                    failP2p("Wi-Fi Direct connection cancellation failed (reason=$reason).")
                }
            }
            override fun retryAlsoFailed() {
                Log.e(TAG, "[${elapsed()}ms] [P2P] Retry also failed")
                failP2p("Wi-Fi Direct could not connect after its retry.")
            }
        }

        val link = GlassesNetworkSessionCoordinator.openHeyCyanLink(
            context,
            GlassesLinkClient.HEYCYAN_LIVE_PREVIEW,
            callback,
        ) ?: run {
            Log.e(TAG, "[${elapsed()}ms] [P2P] Could not claim the glasses Wi-Fi Direct link")
            return false
        }
        p2pLink = link
        val manager = link.manager
        Log.i(TAG, "[${elapsed()}ms] [P2P] Registered receiver, reset fail count, starting discovery...")
        // Never let generic discovery timeout send 0x0F while realtime preview owns V821.
        manager.startPeerDiscovery(allowDeviceResetOnTimeout = false)
        return true
    }

    private fun failP2p(detail: String) {
        if (cleanupInProgress || mainJob?.isActive != true || p2pFailure != null) return
        p2pFailure = detail
        Log.e(TAG, "[${elapsed()}ms] [P2P] Terminal failure: $detail")
        updateState("P2P unavailable", detail)
        mainJob?.cancel(CancellationException(detail))
    }

    /**
     * Register the glasses IP listener before sending the validated realtime-preview trigger.
     * Logs every BLE notification received.
     */
    private fun registerNotifyListener(): Boolean {
        if (notifyRegistered) return true
        Log.i(TAG, "[${elapsed()}ms] [BLE] Registering notify listener (cmdType=2) for IP notification (0x08)...")

        notifyListener = object : GlassesDeviceNotifyListener() {
            override fun parseData(cmdType: Int, response: GlassesDeviceNotifyRsp) {
                val load = response.loadData
                val loadHex = load.take(12).joinToString(" ") { "0x${it.toString(16).padStart(2, '0')}" }
                Log.d(TAG, "[${elapsed()}ms] [BLE] Notify: cmdType=$cmdType, loadData.size=${load.size}, first12=[$loadHex]")

                if (load.size < 7) {
                    Log.w(TAG, "[${elapsed()}ms] [BLE] Notify too short (${load.size} < 7 bytes), ignoring")
                    return
                }

                when (val notify = GlassesWifiNotify.parse(load) ?: return) {
                    is GlassesWifiNotify.GlassesIp -> {
                        val (b7, b8, b9, b10) = notify.octets
                        Log.i(TAG, "[${elapsed()}ms] [BLE] *** GLASSES IP RECEIVED: ${notify.ip} ***")
                        Log.i(TAG, "[${elapsed()}ms] [BLE]   Raw bytes: load[7]=$b7, load[8]=$b8, load[9]=$b9, load[10]=$b10")
                        bleIpReceived = notify.ip
                    }
                    is GlassesWifiNotify.GlassesIpTooShort -> {
                        Log.w(TAG, "[${elapsed()}ms] [BLE] IP notify (0x08) too short: ${notify.size} bytes (need >= 11)")
                    }
                    is GlassesWifiNotify.WifiError -> {
                        Log.e(TAG, "[${elapsed()}ms] [BLE] P2P/WiFi ERROR (0x09): errorCode=${notify.code}, raw=${notify.raw}")
                    }
                    is GlassesWifiNotify.OtaProgress -> {
                        Log.d(TAG, "[${elapsed()}ms] [BLE] OTA progress (0x04): progress=${notify.percent}%, phase=${notify.phase}")
                    }
                    is GlassesWifiNotify.OtaResult -> {
                        Log.i(TAG, "[${elapsed()}ms] [BLE] OTA complete (0x07)")
                    }
                    is GlassesWifiNotify.Other -> {
                        Log.d(TAG, "[${elapsed()}ms] [BLE] Unknown notify type: 0x${notify.type.toString(16).padStart(2, '0')} (${notify.size} bytes)")
                    }
                }
            }
        }

        val listener = notifyListener ?: return false
        return try {
            LargeDataHandler.getInstance().addOutDeviceListener(2, listener)
            notifyRegistered = true
            Log.i(TAG, "[${elapsed()}ms] [BLE] Notify listener registered successfully")
            true
        } catch (e: Exception) {
            Log.e(TAG, "[${elapsed()}ms] [BLE] Failed to register notify listener: ${e.message}", e)
            false
        }
    }

    /** Wait for the already-registered glasses IP notification type 0x08. */
    private suspend fun waitForBleIp(timeoutMs: Long): String? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var pollCount = 0
        while (System.currentTimeMillis() < deadline) {
            bleIpReceived?.let {
                Log.i(TAG, "[${elapsed()}ms] [BLE] IP received after $pollCount polls: $it")
                return it
            }
            pollCount++
            if (pollCount == 1 || pollCount % 6 == 0) requestWifiIp()
            delay(500)
        }
        Log.e(TAG, "[${elapsed()}ms] [BLE] Timed out waiting for glasses IP")
        return null
    }

    private suspend fun waitForP2pConnection(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (p2pConnected) {
                Log.i(TAG, "[${elapsed()}ms] [P2P] P2P group is ready: $p2pInfo")
                return true
            }
            delay(250)
        }
        Log.e(TAG, "[${elapsed()}ms] [P2P] Timed out waiting for a P2P group after ${timeoutMs}ms")
        return false
    }

    /**
     * Probe RTSP server on the glasses IP.
     * Logs every port check and LibVLC attempt with timing.
     */
    private suspend fun probeRtsp(glassesIp: String): String? {
        var totalAttempts = 0

        for (port in RTSP_PORTS) {
            if (mainJob?.isActive != true) {
                Log.w(TAG, "[${elapsed()}ms] [RTSP] Probe cancelled (job inactive)")
                return null
            }

            Log.i(TAG, "[${elapsed()}ms] [RTSP] Checking port $glassesIp:$port...")
            val portStartTime = System.currentTimeMillis()
            val portOpen = withContext(Dispatchers.IO) {
                isPortOpen(glassesIp, port, 2000)
            }
            val portElapsed = System.currentTimeMillis() - portStartTime
            Log.i(TAG, "[${elapsed()}ms] [RTSP] Port $port: ${if (portOpen) "OPEN" else "CLOSED"} (${portElapsed}ms)")

            if (!portOpen) continue

            for (path in STREAM_PATHS) {
                if (mainJob?.isActive != true) {
                    Log.w(TAG, "[${elapsed()}ms] [RTSP] Probe cancelled mid-path (job inactive)")
                    return null
                }
                totalAttempts++

                val url = if (path.isEmpty()) "rtsp://$glassesIp:$port/"
                          else "rtsp://$glassesIp:$port/$path"

                Log.i(TAG, "[${elapsed()}ms] [RTSP] Attempt #$totalAttempts: $url")
                _uiState.value = _uiState.value.copy(detail = "Trying: $url")

                val attemptStartTime = System.currentTimeMillis()
                var success = openThroughRelay(glassesIp, port, path)
                if (!success && mainJob?.isActive == true && videoControl?.fallBack() == true) {
                    Log.w(TAG, "[${elapsed()}ms] [RTSP] No picture with the asked video; trying the glasses' own")
                    success = openThroughRelay(glassesIp, port, path)
                }
                val attemptElapsed = System.currentTimeMillis() - attemptStartTime

                if (success) {
                    Log.i(TAG, "[${elapsed()}ms] [RTSP] *** SUCCESS: $url (${attemptElapsed}ms) ***")
                    return GlassesRtspRelay.URL
                } else {
                    Log.d(TAG, "[${elapsed()}ms] [RTSP] Failed: $url (${attemptElapsed}ms)")
                    updateState("Opening stream", "Trying the next HeyCyan RTSP endpoint...", scanning = true)
                }
            }
        }

        Log.e(TAG, "[${elapsed()}ms] [RTSP] All probes failed: $totalAttempts attempts across ${RTSP_PORTS.size} ports")
        return null
    }

    /**
     * Both the inline decoder and external clients use one local relay; only its upstream connection talks RTSP to the
     * glasses. The one place where a HeyCyan stream opens.
     */
    private suspend fun openThroughRelay(glassesIp: String, port: Int, path: String): Boolean {
        val relay = GlassesRtspRelay(
            glassesIp, port, streamPath = "/$path", upstreamPlayRange = null,
            log = { Log.i(TAG, "[RTSP relay] $it") },
            videoOnly = true,
            preferUdp = RtspDebugFlags.preferUdp(),
            videoControl = videoControl,
        )
        relay.startWhenPortFree() // A port collision is explicit, never a random-port fallback.
        rtspRelay = relay
        var success = false
        try {
            success = tryPlayUrl(GlassesRtspRelay.URL)
        } finally {
            if (success) videoControl?.onPicture() else releaseRelay()
        }
        return success
    }

    private fun hasWifiP2pPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }

    private suspend fun bindToP2pNetwork(glassesIp: String): Boolean {
        val link = p2pLink ?: return false
        val routes = GlassesNetworkSessionCoordinator.routes(context)
        val subnetHints = GlassesNetworkAddressing.subnetHints(glassesIp)

        val deadline = System.currentTimeMillis() + P2P_CONNECT_TIMEOUT_MS
        var attempts = 0
        var settled = false
        while (System.currentTimeMillis() < deadline) {
            attempts++
            val match = try {
                routes.findVerifiedP2pNetwork(subnetHints)
            } catch (e: Exception) {
                Log.w(TAG, "[${elapsed()}ms] [P2P] Could not enumerate Wi-Fi routes: ${e.message}")
                null
            }
            if (match != null && !settled) {
                // The group network is listed, with its DHCP address, while it is still
                // CONNECTING. On CONNECTED the platform pushes new LinkProperties; when they
                // drop that address it destroys every TCP socket bound to it (ECONNABORTED,
                // "Software caused connection abort"). Open no glasses socket before that,
                // then select the route again from the settled LinkProperties.
                settled = awaitP2pRouteSettled(routes, match)
                if (!settled) delay(500)
                continue
            }
            if (match != null) {
                Log.i(
                    TAG,
                    "[${elapsed()}ms] [P2P] Selected route: if=${match.interfaceName} addresses=${match.addresses} " +
                        "(matchesGlassesSubnet=${subnetHints.any { prefix -> match.addresses.any { it.startsWith(prefix) } }})"
                )
                if (GlassesNetworkSessionCoordinator.bindProcessToNetwork(context, link.claim, match.network)) {
                    Log.i(TAG, "[${elapsed()}ms] [P2P] Bound process to the P2P route for RTSP")
                    return true
                }
                Log.w(TAG, "[${elapsed()}ms] [P2P] bindProcessToNetwork was refused (attempt=$attempts)")
                // Samsung may expose the local-only P2P Network but reject
                // process binding. Its kernel route still works for ordinary
                // sockets (the vendor media-sync path uses this too). Verify
                // the actual socket source before allowing LibVLC to use it.
                val directRoute = withContext(Dispatchers.IO) {
                    HeyCyanLiveP2pRouteProbe.findRoute(glassesIp, RTSP_PORTS, match.addresses.toSet())
                }
                if (directRoute != null && p2pConnected) {
                    Log.i(
                        TAG,
                        "[${elapsed()}ms] [P2P] Verified direct P2P socket route: " +
                            "${directRoute.localAddress} -> $glassesIp:${directRoute.port} " +
                            "if=${match.interfaceName}; process binding is unavailable",
                    )
                    return true
                }
            } else if (attempts % 4 == 0) {
                Log.i(TAG, "[${elapsed()}ms] [P2P] Waiting for a route on the glasses subnet (attempt=$attempts)")
            }
            delay(500)
        }

        Log.e(TAG, "[${elapsed()}ms] [P2P] No bound or verified direct P2P route after ${P2P_CONNECT_TIMEOUT_MS}ms")
        return false
    }

    /** True once [match] is CONNECTED and its LinkProperties stopped changing; false when it vanished. */
    private suspend fun awaitP2pRouteSettled(routes: AndroidGlassesNetworkRoutes, match: GlassesP2pNetworkMatch): Boolean {
        val network = match.network
        val started = System.currentTimeMillis()
        val initiallyConnected = routes.isConnected(network)
        var previous: String? = null
        while (System.currentTimeMillis() - started < P2P_ROUTE_SETTLE_TIMEOUT_MS) {
            val connected = routes.isConnected(network)
            val snapshot = routes.linkSnapshot(network) ?: return false
            if (connected != false && snapshot == previous) {
                Log.i(TAG, "[${elapsed()}ms] [P2P] Route settled after ${System.currentTimeMillis() - started}ms " +
                    "(connected=$connected, initially=$initiallyConnected)")
                return true
            }
            if (previous != null && snapshot != previous) {
                Log.i(TAG, "[${elapsed()}ms] [P2P] Route changed while settling: $snapshot")
            }
            previous = if (connected != false) snapshot else null
            delay(P2P_ROUTE_SETTLE_POLL_MS)
        }
        Log.w(TAG, "[${elapsed()}ms] [P2P] Route not settled after ${P2P_ROUTE_SETTLE_TIMEOUT_MS}ms (connected=${routes.isConnected(network)}); continuing")
        return true
    }

    private fun unbindP2pNetwork() {
        val link = p2pLink ?: return
        if (GlassesNetworkSessionCoordinator.unbindProcess(context, link.claim)) {
            Log.d(TAG, "[${elapsed()}ms] [P2P] Restored the default process network")
        }
    }

    private fun isPortOpen(host: String, port: Int, timeoutMs: Int): Boolean =
        GlassesNetworkSessionCoordinator.routes(context).isPortOpen(host, port, timeoutMs)

    /**
     * Try one RTSP URL with the same LibVLC stack proven on Eyevue. Visible
     * preview attaches a VLC view; Walking Aid attaches an ImageReader sink.
     */
    private suspend fun tryPlayUrl(url: String): Boolean = withContext(Dispatchers.Main.immediate) {
        releasePlayer()
        val ready = CompletableDeferred<Unit>()
        val attached = CompletableDeferred<Unit>()
        viewAttached = attached
        val vlc = LibVLC(context)
        libVlc = vlc
        val vlcPlayer = MediaPlayer(vlc)
        player = vlcPlayer
        try {
            val media = Media(vlc, Uri.parse(url))
            media.addOption(":codec=avcodec")
            media.addOption(":rtsp-tcp")
            media.addOption(":network-caching=300")
            media.addOption(":live-caching=100")
            media.addOption(":drop-late-frames=true")
            media.addOption(":skip-frames=true")
            lowLatencyLiveOptions.forEach(media::addOption)
            if (quietVideo != null) media.addOption(QuietVideo.PLAYER_OPTION)
            vlcPlayer.media = media
            media.release()
            vlcPlayer.setVolume(if (audioMuted) 0 else 100)

            var playing = false
            var videoOutputReady = false
            fun completeWhenReady() {
                if (playing && videoOutputReady && !ready.isCompleted) ready.complete(Unit)
            }
            fun fail(error: Throwable) {
                if (!ready.isCompleted) {
                    ready.completeExceptionally(error)
                } else if (player === vlcPlayer && mainJob?.isActive == true) {
                    scope.launch {
                        updateState("Stream interrupted", error.message ?: "HeyCyan RTSP stream stopped")
                        mainJob?.cancel(CancellationException("HeyCyan RTSP stream stopped"))
                    }
                }
            }

            vlcPlayer.setEventListener(MediaPlayer.EventListener { event ->
                when (event.type) {
                    MediaPlayer.Event.Playing -> {
                        playing = true
                        Log.i(TAG, "[${elapsed()}ms] [LibVLC] Playing $url")
                        completeWhenReady()
                    }
                    MediaPlayer.Event.Vout -> if (event.voutCount > 0) {
                        videoOutputReady = true
                        val track = vlcPlayer.currentVideoTrack
                        Log.i(TAG, "[${elapsed()}ms] [LibVLC] video=${track?.width}x${track?.height}")
                        completeWhenReady()
                    }
                    MediaPlayer.Event.EndReached -> fail(IOException("HeyCyan RTSP stream ended"))
                    MediaPlayer.Event.EncounteredError -> fail(IOException("HeyCyan RTSP playback error"))
                    MediaPlayer.Event.Buffering -> Log.d(TAG, "[${elapsed()}ms] [LibVLC] buffering=${event.buffering}%")
                    else -> Unit
                }
            })

            // Publishing the player before play lets Compose attach the inline
            // VLC surface while this candidate is buffering.
            _uiState.value = LivePreviewState(
                stateLabel = "Buffering",
                detail = url,
                isScanning = true,
                isPlaying = true,
                streamUrl = url,
                canStart = false,
                canStop = true,
            )
            val consumer = frameConsumer
            if (consumer != null) {
                frameOutput = HeyCyanVideoFrameOutput(
                    onFrame = consumer,
                    onError = { error -> if (!ready.isCompleted) ready.completeExceptionally(error) },
                ).also { it.attach(vlcPlayer) }
            } else {
                videoView?.let { attachVideoView(it) }
            }
            vlcPlayer.play()
            if (consumer == null && videoView == null) {
                withTimeoutOrNull(2_500L) { attached.await() }
            }

            val success = withTimeoutOrNull(PROBE_TIMEOUT_MS + if (videoControl?.asks == true) GlassesRtspRelay.VIDEO_CONTROL_LIMIT_MS else 0L) {
                ready.await()
                true
            } == true
            if (!success) releasePlayer()
            success
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            Log.w(TAG, "[${elapsed()}ms] [LibVLC] failed $url: ${error.message}")
            releasePlayer()
            false
        } finally {
            viewAttached = null
        }
    }

    private fun releasePlayer() {
        val oldPlayer = player
        val oldVlc = libVlc
        oldPlayer?.setEventListener(null)
        videoView?.bindPlayer(null)
        frameOutput?.close(oldPlayer)
        frameOutput = null
        player = null
        libVlc = null
        if (oldPlayer != null || oldVlc != null) {
            kotlin.concurrent.thread(name = "HeyCyanVlcRelease", isDaemon = true) {
                runCatching { oldPlayer?.stop() }
                runCatching { oldPlayer?.release() }
                runCatching { oldVlc?.release() }
            }
        }
    }

    private fun releaseRelay() {
        LiveVideoQuality.endSession()
        rtspRelay?.let {
            it.stop()
            closingRelay = it
        }
        rtspRelay = null
    }

    private fun updateState(label: String, detail: String, scanning: Boolean = false) {
        Log.d(TAG, "[${elapsed()}ms] State: '$label' | detail='$detail' | scanning=$scanning")
        // Every state that is not a step on the way is a reason the video ended ("P2P unavailable", "No IP").
        if (!scanning) UsageAnalytics.recorder?.failed(UsageFeature.LIVESTREAM, label.replace(' ', '_'))
        _uiState.value = LivePreviewState(
            stateLabel = label,
            detail = detail,
            isScanning = scanning,
            canStart = !scanning,
            canStop = scanning,
        )
    }
}
