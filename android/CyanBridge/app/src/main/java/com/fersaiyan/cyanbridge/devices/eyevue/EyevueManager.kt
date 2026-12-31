package com.fersaiyan.cyanbridge.devices.eyevue

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.glasses.GlassesPhotoCapture
import com.fersaiyan.cyanbridge.glasses.NativeGlassesPhotoCapture
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueDeviceInfo
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraResultLatch
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueCameraUpdateProtocol
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueFrame
import com.fersaiyan.cyanbridge.shared.devices.eyevue.EyevueProtocol
import com.fersaiyan.cyanbridge.shared.devices.eyevue.RcspOtaSender
import com.fersaiyan.cyanbridge.shared.devices.eyevue.RcspTargetInfo
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareBatteryRule
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveImageButtonRouter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

data class EyevueState(
    val connectionLabel: String = "Disconnected",
    val protocolState: String = EyevueLinkPhase.IDLE.protocolState,
    val linkPhase: EyevueLinkPhase = EyevueLinkPhase.IDLE,
    val deviceAddress: String? = null,
    val deviceName: String? = null,
    val batteryPercent: Int? = null,
    val isCharging: Boolean = false,
    val storageCount: Int? = null,
    val wifiSsid: String? = null,
    val customer: String? = null,
    val project: String? = null,
    /** The last device-info reply (Bluetooth and camera-chip firmware versions); null until read. */
    val deviceInfo: EyevueDeviceInfo? = null,
    val isVideoRecording: Boolean = false,
    val isAudioRecording: Boolean = false,
    val aiWakeWordEnabled: Boolean? = null,
    val localOfflineSpeechEnabled: Boolean? = null,
    val lastError: String? = null,
)

/** Progress of an EyeVue RCSP firmware install. */
sealed interface RcspInstallProgress {
    /** [cancelable]: stopping now keeps the installed firmware (a dual-bank transfer). */
    data class Sending(val percent: Int, val cancelable: Boolean) : RcspInstallProgress

    /** The glasses dropped the link to restart as part of the update; reconnecting. */
    data object Restarting : RcspInstallProgress
}

/**
 * Owns Eyevue's native BLE connection and exposes vendor commands to the app.
 *
 * Once asked to connect, the manager keeps the glasses connected until [disconnect]: when the link
 * drops (glasses off, out of range) it waits with Android's background connection plus a low-power
 * scan filtered to the glasses, instead of repeating direct attempts that time out. See [runLink].
 */
class EyevueManager private constructor(context: Context) : com.fersaiyan.cyanbridge.audio.GlassesOpusStream {
    companion object {
        private const val TAG = "EyevueManager"
        private const val RCSP_IDLE_TIMEOUT_MS = 20_000L
        private const val RCSP_INFO_TIMEOUT_MS = 6_000L
        private const val RCSP_RESTART_WAIT_MS = 4_000L
        private const val BATTERY_ASK_MS = 5_000L
        private const val RCSP_RECONNECT_ATTEMPTS = 20
        private const val RCSP_RECONNECT_DELAY_MS = 3_000L
        private const val RCSP_CANCEL_POLL_MS = 500L

        /**
         * Safety net for an AI photo. The transfer's own deadlines end it first: no start within
         * 4 s, 1.5 s without a frame, or 3 s + size / 1500 B/s (see EyevuePhotoAssembler).
         */
        private const val PHOTO_SAFETY_TIMEOUT_MS = 30_000L

        /** After a scan hit, how long Android's own background connection gets before a direct attempt. */
        private const val SEEN_GRACE_MS = 3_000L

        /** A background connection that failed outright (rare) is reopened after this, doubling. */
        private const val BACKGROUND_RETRY_FIRST_MS = 5_000L
        private const val BACKGROUND_RETRY_MAX_MS = 60_000L

        /** Without the Bluetooth permission there is nothing to try; check again this often. */
        private const val PERMISSION_RECHECK_MS = 10_000L

        @Volatile
        private var instance: EyevueManager? = null

        fun getInstance(context: Context): EyevueManager =
            instance ?: synchronized(this) {
                instance ?: EyevueManager(context.applicationContext).also { instance = it }
            }

        /** The manager if EyeVue was used in this process (so switching devices does not create one). */
        fun instanceOrNull(): EyevueManager? = instance
    }

    private val appContext = context.applicationContext
    private val client = EyevueGattClient(appContext)
    private val scanner = EyevueNearbyScanner(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(EyevueState())
    private val _wakeWordEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The AI photo for a wake handled without the main screen (GlassesButtonQuestions.onWake). */
    private val backgroundQuestionPhoto by lazy { com.fersaiyan.cyanbridge.ai.questions.EyevueQuestionPhoto({ this }) }

    /** The glasses the app wants connected; null when idle or after the user pressed Disconnect. */
    private data class LinkTarget(val address: String, val name: String?)

    @Volatile private var target: LinkTarget? = null
    private var linkJob: Job? = null
    private val linkLock = Any()

    /** The glasses' Classic link came up, or another sign that they are nearby (see [onGlassesNearby]). */
    private val nearbyHints = Channel<Unit>(Channel.CONFLATED)

    private val bluetoothOn = MutableStateFlow(isAdapterEnabled())

    /** A firmware install drives its own reconnects; the link loop stays out of its way meanwhile. */
    private val updateInProgress = MutableStateFlow(false)

    /**
     * Sent once per connection after the startup reads (AutoPair sets the hidden maximum recording
     * length here so it survives every reconnect).
     */
    @Volatile var recordingSecondsOnConnect: Int? = null
    private val photoCapture = NativeGlassesPhotoCapture(
        device = DeviceClass.EYEVUE,
        connected = client::isConnected,
        trigger = {
            client.preparePhotoTransfer()
            // AA15 AI stream; await the actual write rather than launching a detached command.
            if (!sendNow(EyevueProtocol.buildAiPhotoPacket(), "take AI photo")) {
                throw IOException("Could not request the Eyevue photo")
            }
        },
        resetStream = client::resetPhotoStream,
        manualScope = scope,
    )

    val state: StateFlow<EyevueState> = _state.asStateFlow()
    val wakeWordEvents: SharedFlow<Unit> = _wakeWordEvents.asSharedFlow()
    private val rcspMutex = Mutex()

    /** The camera-update result notification, counted only once the image upload started. */
    private val cameraUpdateResult = EyevueCameraResultLatch()

    /** The camera firmware version from the last device-info reply that carried one. */
    private val cameraFirmwareVersion = MutableStateFlow<String?>(null)

    /** Orders the glasses-mic start (0x57) and stop (0x56) writes. */
    private val micMutex = Mutex()

    /** The wake-word path's 0x56; a following stream start waits for it. */
    @Volatile private var voiceRecognitionStop: Job? = null

    /** An AI photo is requested or streaming (see [EyevueGattClient.photoTransferActive]). */
    override val photoTransferActive: StateFlow<Boolean> get() = client.photoTransferActive

    /** The last AI photo had missing chunks (logged as `photo gap`); the image was still handed on. */
    val lastPhotoHadGap: Boolean get() = client.lastPhotoResult?.hasGap == true

    /** The RCSP target info read last on this connection (firmware version). */
    @Volatile var rcspInfo: RcspTargetInfo? = null
        private set

    init {
        client.photoPacketListener = { photoCapture.onPacket() }
        client.photoStartListener = {
            GeminiLiveImageButtonRouter.nativePhotoReceiver(DeviceClass.EYEVUE)?.let { receiver ->
                photoCapture.onManualStreamStart(PHOTO_SAFETY_TIMEOUT_MS, receiver)
            }
        }
        client.photoListener = { image -> photoCapture.onPhoto(image) }
        client.photoFailureListener = { message -> photoCapture.onFailure(message) }
        com.fersaiyan.cyanbridge.glasses.GlassesLinkState.follow(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.EYEVUE, client.state.map { it == EyevueGattState.CONNECTED })
        scope.launch {
            client.state.collect { gattState ->
                if (gattState == EyevueGattState.DISCONNECTED || gattState == EyevueGattState.WAITING) {
                    GlassesPhotoCapture.invalidate(DeviceClass.EYEVUE)
                }
                if (target == null) {
                    // No link loop (firmware tools or a closed link): show the transport as it is.
                    setPhase(
                        when (gattState) {
                            EyevueGattState.CONNECTED -> EyevueLinkPhase.CONNECTED
                            EyevueGattState.CONNECTING -> EyevueLinkPhase.CONNECTING
                            else -> EyevueLinkPhase.IDLE
                        },
                    )
                } else if (gattState == EyevueGattState.CONNECTING && _state.value.linkPhase.reconnecting) {
                    // The background connection found the glasses; the session is being set up.
                    setPhase(EyevueLinkPhase.CONNECTING)
                }
            }
        }
        scope.launch {
            client.frames.collect(::handleFrame)
        }
        registerBluetoothStateReceiver()
    }

    private fun isAdapterEnabled(): Boolean = runCatching {
        (appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled == true
    }.getOrDefault(false)

    private fun registerBluetoothStateReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> if (bluetoothOn.value) {
                        bluetoothOn.value = false
                        // Pending GATT objects die with the adapter; drop them now so nothing waits on them.
                        client.disconnect()
                    }
                    BluetoothAdapter.STATE_ON -> bluetoothOn.value = true
                }
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }.onFailure { Log.w(TAG, "Bluetooth state receiver not registered: ${it.message}") }
    }

    private fun setPhase(phase: EyevueLinkPhase) {
        val previous = _state.value.linkPhase
        _state.update {
            it.copy(connectionLabel = phase.label, protocolState = phase.protocolState, linkPhase = phase)
        }
        if (previous != phase) Log.i(TAG, "Eyevue link: $previous -> $phase")
    }

    /**
     * Connects to [address] now (one direct attempt) and keeps the glasses connected from then on,
     * until [disconnect]. Used for a user's pick or Reconnect press; restarts any running loop.
     */
    fun connect(address: String, deviceName: String? = null) {
        val normalized = address.trim()
        if (normalized.isBlank()) {
            Log.w(TAG, "No Eyevue Bluetooth address was selected")
            _state.value = _state.value.copy(lastError = "No Eyevue Bluetooth address was selected")
            return
        }
        GlassesPhotoCapture.invalidate(DeviceClass.EYEVUE)
        synchronized(linkLock) {
            linkJob?.cancel()
            // The GATT client keeps an open link as is: drop it first when other glasses were chosen.
            val previous = _state.value.deviceAddress
            if (previous != null && !previous.equals(normalized, ignoreCase = true)) client.disconnect()
            val next = LinkTarget(normalized, deviceName ?: target?.takeIf { it.address.equals(normalized, true) }?.name)
            target = next
            _state.value = EyevueState(
                connectionLabel = EyevueLinkPhase.CONNECTING.label,
                protocolState = EyevueLinkPhase.CONNECTING.protocolState,
                linkPhase = EyevueLinkPhase.CONNECTING,
                deviceAddress = normalized,
                deviceName = next.name,
            )
            linkJob = scope.launch { runLink(next) }
        }
    }

    /**
     * Makes sure the link loop runs for [address] (AutoPair, Bluetooth on, app start). A no-op while
     * it already does, so repeated calls never stack connection attempts.
     */
    fun ensureConnection(address: String, deviceName: String? = null) {
        val current = target
        val running = synchronized(linkLock) { linkJob?.isActive == true }
        if (current != null && running && current.address.equals(address.trim(), ignoreCase = true) &&
            _state.value.linkPhase != EyevueLinkPhase.PERMISSION_MISSING
        ) {
            return
        }
        connect(address, deviceName)
    }

    /**
     * A sign that the glasses are on and close (their Classic link came up). While waiting, this
     * counts like a scan hit: a direct attempt follows unless the background connection lands first.
     */
    fun onGlassesNearby(address: String) {
        val current = target ?: return
        if (!current.address.equals(address.trim(), ignoreCase = true)) return
        if (!_state.value.linkPhase.reconnecting) return
        Log.i(TAG, "Eyevue glasses reported nearby")
        nearbyHints.trySend(Unit)
    }

    /** User Disconnect (or other glasses chosen): closes the link and stops reconnecting. */
    fun disconnect() {
        GlassesPhotoCapture.invalidate(DeviceClass.EYEVUE)
        synchronized(linkLock) {
            target = null
            linkJob?.cancel()
            linkJob = null
        }
        client.disconnect()
        _state.value = EyevueState(
            connectionLabel = EyevueLinkPhase.IDLE.label,
            protocolState = EyevueLinkPhase.IDLE.protocolState,
            linkPhase = EyevueLinkPhase.IDLE,
        )
    }

    private enum class WaitOutcome { CONNECTED, SEEN, PROBE, BACKGROUND_FAILED, BLUETOOTH_OFF }

    /**
     * Keeps [link] connected while it is the target:
     * - first one direct attempt (10 s); if it fails the glasses are treated as off or away
     *   ([EyevueLinkPhase.WAITING]), not as an error;
     * - while waiting, one background connection (`autoConnect`) is pending and a low-power scan
     *   watches for the glasses; when the scan (or their Classic link) sees them and the background
     *   connection has not completed within [SEEN_GRACE_MS], one direct attempt runs instead;
     * - direct attempts that fail while the glasses are seen nearby back off (3/10/30/60 s) and,
     *   after three in a row, show [EyevueLinkPhase.FAILING] while still retrying;
     * - Bluetooth off and a missing permission are shown and waited out;
     * - after every connection the startup reads run again.
     * Only one attempt is ever open at a time.
     */
    private suspend fun runLink(link: LinkTarget) {
        val backoff = EyevueReconnectBackoff()
        val probes = EyevueProbeSchedule()
        var backgroundRetryMs = BACKGROUND_RETRY_FIRST_MS
        var direct = true
        var seenNearby = false
        var probing = false
        while (currentCoroutineContext().isActive && target === link) {
            if (updateInProgress.value) {
                setPhase(EyevueLinkPhase.CONNECTING)
                updateInProgress.first { !it }
                continue
            }
            if (client.isConnected()) {
                backoff.reset()
                probes.reset()
                backgroundRetryMs = BACKGROUND_RETRY_FIRST_MS
                setPhase(EyevueLinkPhase.CONNECTED)
                _state.update { it.copy(lastError = null) }
                onSessionReady()
                client.state.first { it != EyevueGattState.CONNECTED }
                if (!updateInProgress.value) Log.i(TAG, "Eyevue link lost; waiting for the glasses to come back")
                direct = false
                seenNearby = false
                continue
            }
            if (!bluetoothOn.value) {
                setPhase(EyevueLinkPhase.BLUETOOTH_OFF)
                bluetoothOn.first { it }
                direct = true
                seenNearby = false
                continue
            }
            if (!client.hasConnectPermission()) {
                setPhase(EyevueLinkPhase.PERMISSION_MISSING)
                delay(PERMISSION_RECHECK_MS)
                direct = true
                continue
            }
            if (direct) {
                // A backup probe keeps the calm "will reconnect" label; it is a guess, not a sighting.
                if (!backoff.failing && !probing) setPhase(EyevueLinkPhase.CONNECTING)
                val result = client.connect(link.address)
                probing = false
                if (result.isSuccess) continue
                Log.i(TAG, "Eyevue direct connection failed: ${result.exceptionOrNull()?.message}")
                direct = false
                if (seenNearby) {
                    val wait = backoff.onFailure()
                    setPhase(if (backoff.failing) EyevueLinkPhase.FAILING else EyevueLinkPhase.WAITING)
                    if (wait > 0) delay(wait)
                } else {
                    setPhase(EyevueLinkPhase.WAITING)
                }
                continue
            }
            if (!backoff.failing) setPhase(EyevueLinkPhase.WAITING)
            when (awaitGlasses(link, probes)) {
                WaitOutcome.CONNECTED -> Unit
                WaitOutcome.SEEN -> {
                    direct = true
                    seenNearby = true
                }
                WaitOutcome.PROBE -> {
                    direct = true
                    seenNearby = false
                    probing = true
                }
                WaitOutcome.BACKGROUND_FAILED -> {
                    delay(backgroundRetryMs)
                    backgroundRetryMs = (backgroundRetryMs * 2).coerceAtMost(BACKGROUND_RETRY_MAX_MS)
                }
                WaitOutcome.BLUETOOTH_OFF -> Unit
            }
        }
    }

    /** One background connection plus the nearby watchers; returns whichever settles first. */
    private suspend fun awaitGlasses(link: LinkTarget, probes: EyevueProbeSchedule): WaitOutcome = coroutineScope {
        while (nearbyHints.tryReceive().isSuccess) Unit // drop hints from before this wait
        val background = async { client.connect(link.address, background = true) }
        val nearby = Channel<WaitOutcome>(Channel.CONFLATED)
        launch {
            if (scanner.awaitAdvertising(link.address, link.name)) {
                nearby.send(WaitOutcome.SEEN)
            } else {
                // No scan possible: back the background connection up with a rare direct attempt.
                delay(probes.nextDelayMs())
                nearby.send(WaitOutcome.PROBE)
            }
        }
        val bluetoothOff = async { bluetoothOn.first { !it } }
        val first = select<WaitOutcome> {
            background.onAwait { if (it.isSuccess) WaitOutcome.CONNECTED else WaitOutcome.BACKGROUND_FAILED }
            nearby.onReceive { it }
            nearbyHints.onReceive { WaitOutcome.SEEN }
            bluetoothOff.onAwait { WaitOutcome.BLUETOOTH_OFF }
        }
        val outcome = when (first) {
            WaitOutcome.SEEN, WaitOutcome.PROBE -> {
                // Android's own connection often lands at the same moment; give it a short head start.
                val early = if (first == WaitOutcome.SEEN) withTimeoutOrNull(SEEN_GRACE_MS) { background.await() } else null
                when {
                    early?.isSuccess == true -> WaitOutcome.CONNECTED
                    early == null && client.state.value == EyevueGattState.CONNECTING ->
                        if (background.await().isSuccess) WaitOutcome.CONNECTED else first
                    else -> {
                        Log.i(TAG, "Eyevue glasses ${if (first == WaitOutcome.SEEN) "seen nearby" else "probe"}: direct attempt")
                        first
                    }
                }
            }
            WaitOutcome.BACKGROUND_FAILED -> {
                Log.i(TAG, "Eyevue background connection ended: ${background.await().exceptionOrNull()?.message}")
                first
            }
            else -> first
        }
        coroutineContext.cancelChildren()
        outcome
    }

    /** The startup reads of the vendor app (no Oudmon command), after every connection. */
    private suspend fun onSessionReady() {
        sendNow(EyevueProtocol.buildGetCustomerPacket(), "get customer")
        sendNow(EyevueProtocol.buildGetBatteryPacket(), "get battery")
        sendNow(EyevueProtocol.buildGetCapacityPacket(), "get capacity")
        sendNow(EyevueProtocol.buildGetVoiceAssistantStatusPacket(), "get AI wake-word status")
        recordingSecondsOnConnect?.let { seconds ->
            if (sendNow(EyevueProtocol.buildRecordDurationPacket(seconds), "set recording duration")) {
                Log.i(TAG, "EyeVue recording duration defaulted to ${seconds}s")
            }
        }
    }

    /** Normal BLE connection priority while the livestream uses Wi-Fi Direct and SCO. */
    fun relaxPriorityForLivestream() = client.relaxPriorityForLivestream()

    fun isConnected(): Boolean = client.isConnected()

    /**
     * Homescreen/manual shutter. Sends `AB 55 00 03 22 30 52`.
     * Saves to glasses storage and flashes the LED.
     */
    fun takeManualPhoto() = send(
        EyevueProtocol.buildManualPhotoPacket(),
        "take photo",
    )

    fun takePhoto(highQuality: Boolean = false) = send(
        EyevueProtocol.buildPhotoPacket(highQuality),
        "take photo",
    )

    suspend fun capturePhotoForAi(timeoutMs: Long = PHOTO_SAFETY_TIMEOUT_MS): ByteArray = photoCapture.capture(timeoutMs)

    fun stopVoiceRecognition() {
        voiceRecognitionStop = scope.launch {
            micMutex.withLock { sendNow(EyevueProtocol.buildStopVoiceRecognitionPacket(), "stop voice recognition") }
        }
    }

    fun toggleVideo() {
        launchCameraCommand("toggle video") {
            val start = !_state.value.isVideoRecording
            if (sendNow(if (start) EyevueProtocol.buildStartVideoPacket() else EyevueProtocol.buildStopVideoPacket(), "toggle video")) {
                _state.value = _state.value.copy(isVideoRecording = start)
            }
        }
    }

    fun toggleAudio() {
        launchCameraCommand("toggle audio") {
            val start = !_state.value.isAudioRecording
            if (sendNow(EyevueProtocol.buildAudioPacket(start), "toggle audio")) {
                _state.value = _state.value.copy(isAudioRecording = start)
            }
        }
    }

    fun requestBattery() = send(EyevueProtocol.buildGetBatteryPacket(), "get battery")

    fun requestMediaCount() = send(
        EyevueProtocol.valuePacket(EyevueProtocol.CMD_GET_MEDIA_COUNT, 0),
        "get media count",
    )

    fun requestDeviceInfo() = send(EyevueProtocol.buildGetDeviceInfoPacket(), "get device info")

    fun requestSupportFunction() = send(
        EyevueProtocol.valuePacket(EyevueProtocol.CMD_GET_SUPPORT_FUNCTION, 0),
        "get supported functions",
    )

    fun requestWifiInfo(p2p: Boolean) = send(
        EyevueProtocol.buildGetWifiInfoPacket(p2p),
        "get Wi-Fi information",
    )

    /** Requests the thumbnail count and waits for the 64/66 reply. Null on timeout. */
    suspend fun awaitMediaCount(timeoutMs: Long = 8_000L): Int? {
        _state.value = _state.value.copy(storageCount = null)
        if (!sendNow(EyevueProtocol.valuePacket(EyevueProtocol.CMD_GET_MEDIA_COUNT, 0), "get media count")) {
            return null
        }
        return withTimeoutOrNull(timeoutMs) {
            state
                .filter { it.storageCount != null }
                .first()
                .storageCount
        }
    }

    /** Requests the battery level and waits for the reply. Null on timeout. */
    suspend fun awaitBatteryPercent(timeoutMs: Long = 8_000L): Int? {
        _state.value = _state.value.copy(batteryPercent = null)
        if (!sendNow(EyevueProtocol.buildGetBatteryPacket(), "get battery")) {
            return null
        }
        return withTimeoutOrNull(timeoutMs) {
            state
                .filter { it.batteryPercent != null }
                .first()
                .batteryPercent
        }
    }

    suspend fun awaitWifiSsid(p2p: Boolean, timeoutMs: Long = 15_000L): String? {
        _state.value = _state.value.copy(wifiSsid = null)
        if (!sendNow(EyevueProtocol.buildGetWifiInfoPacket(p2p), "start media Wi-Fi")) {
            throw IOException("Could not request the Eyevue media Wi-Fi network")
        }
        return withTimeoutOrNull(timeoutMs) {
            state
                .filter { !it.wifiSsid.isNullOrBlank() }
                .first()
                .wifiSsid
        }
    }

    suspend fun awaitProject(timeoutMs: Long = 15_000L): String? = coroutineScope {
        _state.value = _state.value.copy(customer = null, project = null)
        val project = async(start = CoroutineStart.UNDISPATCHED) {
            state
                .filter { !it.project.isNullOrBlank() }
                .first()
                .project
        }
        try {
            if (!sendNow(EyevueProtocol.buildGetCustomerPacket(), "get customer")) {
                throw IOException("Could not request the Eyevue project/model")
            }
            withTimeoutOrNull(timeoutMs) { project.await() }
        } finally {
            if (project.isActive) project.cancel()
        }
    }

    /** Asks for the device info (Bluetooth and camera-chip firmware versions); null when the glasses do not answer. */
    suspend fun awaitDeviceInfo(timeoutMs: Long = 6_000L): EyevueDeviceInfo? = coroutineScope {
        _state.update { it.copy(deviceInfo = null) }
        val info = async(start = CoroutineStart.UNDISPATCHED) { state.filter { it.deviceInfo != null }.first().deviceInfo }
        try {
            if (!sendNow(EyevueProtocol.buildGetDeviceInfoPacket(), "get device info")) return@coroutineScope null
            withTimeoutOrNull(timeoutMs) { info.await() }
        } finally {
            if (info.isActive) info.cancel()
        }
    }

    /**
     * What the glasses reported about their model: the update code (project + customer) and the camera
     * chip's firmware version. Fields the glasses have not reported yet are null.
     */
    fun identity(): GlassesIdentity {
        val current = _state.value
        return GlassesIdentity(
            deviceModelCode = GlassesIdentity.eyevueModelCode(current.project, current.customer),
            cameraVersion = GlassesIdentity.version(current.deviceInfo?.cameraVersion),
        )
    }

    suspend fun startLiveAndAwaitSsid(ap: Boolean, timeoutMs: Long = 15_000L): String? = coroutineScope {
        _state.value = _state.value.copy(wifiSsid = null)
        val ssid = async(start = CoroutineStart.UNDISPATCHED) {
            state
                .filter { !it.wifiSsid.isNullOrBlank() }
                .first()
                .wifiSsid
        }
        val packet = if (ap) {
            EyevueProtocol.buildStartLiveApPacket()
        } else {
            EyevueProtocol.buildStartLiveP2pPacket()
        }
        try {
            if (!sendNow(packet, "start live")) {
                throw IOException("Could not send the Eyevue live command")
            }
            withTimeoutOrNull(timeoutMs) { ssid.await() }
        } finally {
            if (ssid.isActive) ssid.cancel()
        }
    }

    suspend fun stopLiveBlocking() {
        sendNow(EyevueProtocol.buildFinishTransferPacket(), "stop live")
    }

    fun syncTime() = send(EyevueProtocol.buildSetTimePacket(), "sync time")

    fun requestVolume() = send(
        EyevueProtocol.valuePacket(EyevueProtocol.CMD_GET_VOLUME, 0),
        "get volume",
    )

    fun setWearingDetection(enabled: Boolean) = send(
        EyevueProtocol.buildWearDetectionPacket(enabled),
        "set wearing detection",
    )

    fun setRecordingDuration(seconds: Int) = send(
        EyevueProtocol.buildRecordDurationPacket(seconds),
        "set recording duration",
    )

    fun finishTransfer() = send(EyevueProtocol.buildFinishTransferPacket(), "finish transfer")

    /**
     * Vendor stopP2pWifiConnect mirror: clear the glasses storage only when every
     * file arrived, report partial progress otherwise, keep files when nothing did.
     * Suspending so cleanup ordering stays explicit.
     */
    suspend fun finishMediaSync(completed: Int, total: Int) {
        val packet = when {
            completed > 0 && completed == total -> EyevueProtocol.buildFinishTransferAndClearPacket()
            completed > 0 -> EyevueProtocol.buildFinishTransferPartialPacket(completed)
            else -> EyevueProtocol.buildFinishTransferPacket()
        }
        sendNow(packet, "finish transfer")
    }

    // ── Glasses microphone (customization wake samples) ──

    private val micListeners = EyevueMicListeners()

    private suspend fun sendMicStart(what: String): Boolean {
        micListeners.onStartSent()
        return sendNow(EyevueProtocol.buildStartVoiceStreamPacket(), what)
    }

    private fun removeMicListener(listener: (ByteArray) -> Unit) {
        micListeners.remove(listener)
        if (micListeners.isEmpty) client.voiceListener = null
    }

    /**
     * Opens the glasses-mic Opus stream; [listener] gets every 0x46 payload (N x 40-byte packets). [background]: a
     * recording during which the wake word still works.
     */
    override suspend fun startMicStream(background: Boolean, listener: (ByteArray) -> Unit): Boolean {
        // A wake word's 0x56 written after this 0x57 would end the new stream.
        voiceRecognitionStop?.join()
        return micMutex.withLock {
            micListeners.add(listener, background)
            client.voiceListener = micListeners::receive
            val sent = sendMicStart("start the glasses microphone")
            if (!sent) removeMicListener(listener)
            sent
        }
    }

    /** Sends 0x57 again for a stream [listener] still owns (the glasses stopped streaming on their own). */
    override suspend fun restartMicStream(listener: (ByteArray) -> Unit): Boolean = micMutex.withLock {
        listener in micListeners && sendMicStart("restart the glasses microphone")
    }

    /** Ends [listener]'s part (null: everyone's); the stream itself closes with the last one. */
    override suspend fun stopMicStream(listener: ((ByteArray) -> Unit)?) {
        micMutex.withLock {
            if (listener != null) {
                if (listener !in micListeners) return@withLock
                removeMicListener(listener)
                if (!micListeners.isEmpty) return@withLock
            }
            try {
                sendNow(EyevueProtocol.buildStopVoiceRecognitionPacket(), "stop the glasses microphone")
            } finally {
                micListeners.clear()
                client.voiceListener = null
            }
        }
    }

    // ── JieLi RCSP (AE00): firmware version and firmware update ──

    /** Authenticates on AE00 and reads the target info (op 0x03); null when the glasses do not answer. */
    suspend fun readRcspTargetInfo(): RcspTargetInfo? = rcspMutex.withLock {
        if (!client.isConnected() || !client.hasRcsp()) return@withLock null
        val sender = RcspOtaSender(ByteArray(0), readInfoOnly = true)
        val result = runRcsp(sender, reconnect = { false }, onProgress = {}, cancelRequested = { false }, idleTimeoutMs = RCSP_INFO_TIMEOUT_MS)
        if (result == "ok") sender.info.also { rcspInfo = it } else {
            Log.w(TAG, "RCSP target info failed: $result")
            null
        }
    }

    /**
     * Installs a `.ufw` through JieLi RCSP. The glasses restart during the update; this reconnects
     * by address (the loader exposes only AE00). Returns "ok" or "error: ...".
     */
    suspend fun installRcspFirmware(ufw: ByteArray, onProgress: (String) -> Unit): String =
        installRcspFirmware(ufw, cancelRequested = { false }) { event ->
            onProgress(
                when (event) {
                    is RcspInstallProgress.Sending -> "Sending firmware: ${event.percent}%"
                    RcspInstallProgress.Restarting -> "The glasses are restarting; reconnecting…"
                },
            )
        }

    /**
     * [installRcspFirmware] with structured progress and a cancel request: [cancelRequested] is
     * honoured only while stopping keeps the installed firmware intact ([RcspOtaSender.canCancel]);
     * a cancelled install returns "error: cancelled".
     */
    suspend fun installRcspFirmware(
        ufw: ByteArray,
        cancelRequested: () -> Boolean,
        onEvent: (RcspInstallProgress) -> Unit,
    ): String = rcspMutex.withLock {
        val address = _state.value.deviceAddress ?: return@withLock "error: no EyeVue address"
        if (!client.isConnected()) return@withLock "error: EyeVue is not connected"
        // Every way to this update passes here: nothing is sent below the minimum or with an unknown level.
        FirmwareBatteryRule.check(awaitBatteryPercent(BATTERY_ASK_MS) ?: awaitBatteryPercent(BATTERY_ASK_MS))
            ?.let { return@withLock "error: $it" }
        val sender = RcspOtaSender(ufw)
        updateInProgress.value = true
        val result = try {
            runRcsp(
                sender,
                reconnect = {
                    onEvent(RcspInstallProgress.Restarting)
                    reconnectForUpdate(address)
                },
                onProgress = onEvent,
                cancelRequested = cancelRequested,
            )
        } finally {
            // The link loop picks the glasses up again (also after they restart into the new firmware).
            updateInProgress.value = false
        }
        rcspInfo = sender.info
        if (result == "ok") {
            "ok: firmware ${sender.versionBefore ?: "?"} -> ${sender.info.version ?: "?"}"
        } else {
            result
        }
    }

    // ── Camera chip firmware update (vendor GATT link + the camera chip's Wi-Fi) ──

    /**
     * Starts the camera chip's update mode (Wi-Fi Direct) and waits for the Wi-Fi name the glasses report.
     * Null when they do not answer in [timeoutMs].
     */
    suspend fun enterCameraUpdateAndAwaitSsid(timeoutMs: Long): String? = coroutineScope {
        cameraUpdateResult.disarm()
        _state.update { it.copy(wifiSsid = null) }
        val ssid = async(start = CoroutineStart.UNDISPATCHED) {
            state.filter { !it.wifiSsid.isNullOrBlank() }.first().wifiSsid
        }
        try {
            if (!sendNow(EyevueCameraUpdateProtocol.buildEnterCameraUpdatePacket(), "start the camera update")) {
                throw IOException("Could not send the camera update command to the glasses")
            }
            withTimeoutOrNull(timeoutMs) { ssid.await() }
        } finally {
            if (ssid.isActive) ssid.cancel()
        }
    }

    /** Reads the camera chip's firmware version from the device info; null when the glasses report none. */
    suspend fun awaitCameraFirmwareVersion(timeoutMs: Long = 5_000L): String? = coroutineScope {
        cameraFirmwareVersion.value = null
        val version = async(start = CoroutineStart.UNDISPATCHED) { cameraFirmwareVersion.filter { it != null }.first() }
        try {
            if (!sendNow(EyevueProtocol.buildGetDeviceInfoPacket(), "get device info")) return@coroutineScope null
            withTimeoutOrNull(timeoutMs) { version.await() }
        } finally {
            if (version.isActive) version.cancel()
        }
    }

    /** Forgets earlier camera-update notifications; call right before the image upload starts. */
    fun armCameraUpdateResult() = cameraUpdateResult.arm()

    /** Waits for the glasses' camera-update result (true = written) since [armCameraUpdateResult]; null on timeout. */
    suspend fun awaitCameraUpdateResult(timeoutMs: Long): Boolean? = cameraUpdateResult.await(timeoutMs)

    /** Stores the camera firmware version on the glasses after an update, as the vendor app does. */
    suspend fun sendCameraVersion(version: String): Boolean {
        val packet = EyevueCameraUpdateProtocol.buildCameraVersionPacket(version) ?: return false
        return sendNow(packet, "store the camera firmware version")
    }

    /** Ends the camera chip's Wi-Fi mode after a failed or cancelled camera update. */
    suspend fun endCameraUpdateMode(): Boolean =
        sendNow(EyevueCameraUpdateProtocol.buildEndWifiModePacket(), "end the camera update mode")

    private suspend fun reconnectForUpdate(address: String): Boolean {
        repeat(RCSP_RECONNECT_ATTEMPTS) {
            delay(RCSP_RECONNECT_DELAY_MS)
            client.disconnect()
            if (client.connect(address, requireVendorService = false).isSuccess) return true
        }
        return false
    }

    private suspend fun runRcsp(
        sender: RcspOtaSender,
        reconnect: suspend () -> Boolean,
        onProgress: (RcspInstallProgress) -> Unit,
        cancelRequested: () -> Boolean,
        idleTimeoutMs: Long = RCSP_IDLE_TIMEOUT_MS,
    ): String {
        val incoming = Channel<ByteArray>(Channel.UNLIMITED)
        client.rcspListener = { incoming.trySend(it) }
        try {
            if (client.enableRcsp().isFailure) return "error: the glasses have no JieLi update service"
            suspend fun flush(): Boolean {
                // Remember a passed auth before writing: the next session on this link reuses it.
                if (sender.linkAuthenticated) client.markRcspAuthenticated()
                return sender.drainOutbox().all { client.writeRcsp(it).isSuccess }
            }
            sender.onConnected(linkAuthenticated = client.rcspAuthenticated)
            if (!flush()) return "error: write failed"
            var lastPercent = -1
            while (sender.state != RcspOtaSender.State.DONE) {
                if (cancelRequested() && sender.cancel()) {
                    flush()
                    return "error: cancelled"
                }
                val restarting = sender.state == RcspOtaSender.State.RECONNECT || sender.state == RcspOtaSender.State.REBOOTING
                // Short waits so a cancel request is seen promptly; the idle limit stays the same.
                val wait = if (restarting) RCSP_RESTART_WAIT_MS else idleTimeoutMs
                var data: ByteArray? = null
                var waited = 0L
                while (data == null && waited < wait && !(cancelRequested() && sender.canCancel)) {
                    val slice = minOf(RCSP_CANCEL_POLL_MS, wait - waited)
                    data = withTimeoutOrNull(slice) { incoming.receive() }
                    waited += slice
                }
                if (data == null && cancelRequested() && sender.canCancel) continue
                if (data != null) {
                    sender.onBytes(data)
                    if (!flush() && !restarting) return "error: write failed"
                    sender.progressPercent?.takeIf { it != lastPercent }?.let {
                        lastPercent = it
                        onProgress(RcspInstallProgress.Sending(it, cancelable = sender.canCancel))
                    }
                    continue
                }
                if (!restarting && client.isConnected()) return "error: the glasses stopped answering (${sender.state})"
                val wasRebooting = sender.state == RcspOtaSender.State.REBOOTING
                if (!reconnect()) {
                    return if (wasRebooting) "ok" else "error: could not reconnect to the glasses"
                }
                if (client.enableRcsp().isFailure) return "error: the glasses have no JieLi update service after restart"
                while (incoming.tryReceive().isSuccess) Unit
                sender.onReconnected()
                if (!flush()) return "error: write failed"
            }
            return sender.result ?: "error: no result"
        } finally {
            client.rcspListener = null
        }
    }

    private fun send(packet: ByteArray, operation: String) {
        if (packet.size > 4 && (packet[4].toInt() and 255) == EyevueProtocol.CMD_TAKE_PHOTO) {
            launchCameraCommand(operation) { sendNow(packet, operation) }
            return
        }
        scope.launch { sendNow(packet, operation) }
    }

    private fun launchCameraCommand(operation: String, block: suspend () -> Unit) {
        scope.launch {
            runCatching { GlassesPhotoCapture.withCapture(DeviceClass.EYEVUE) { block() } }
                .onFailure { updateError("Could not $operation: ${it.message}") }
        }
    }

    private suspend fun sendNow(packet: ByteArray, operation: String): Boolean {
        if (!client.isConnected()) {
            // Not an error: the glasses are off, away or still being set up; the link loop reconnects.
            Log.i(TAG, "Eyevue $operation skipped: the glasses are not connected")
            return false
        }
        val result = client.write(packet)
        if (result.isFailure) {
            val error = result.exceptionOrNull() ?: IOException("Unknown Eyevue write failure")
            Log.w(TAG, "Eyevue $operation failed: ${error.message}")
            updateError("Could not $operation: ${error.message}")
            return false
        } else {
            Log.d(TAG, "Eyevue command sent: $operation")
            return true
        }
    }

    private fun handleFrame(frame: EyevueFrame) {
        Log.d(TAG, "Eyevue frame cmd=${frame.commandId} payloadSize=${frame.payload.size}")
        EyevueProtocol.parseBattery(frame)?.let { battery ->
            _state.value = _state.value.copy(
                batteryPercent = battery.percent.coerceIn(0, 100),
                isCharging = battery.isCharging,
                lastError = null,
            )
        }
        EyevueProtocol.parseWifiSsid(frame)?.let { ssid ->
            _state.value = _state.value.copy(wifiSsid = ssid, lastError = null)
        }
        EyevueProtocol.parseCustomer(frame)?.let { customer ->
            _state.value = _state.value.copy(
                customer = customer.customer,
                project = customer.project,
                lastError = null,
            )
        }
        EyevueProtocol.parseDeviceInfo(frame)?.let { info ->
            _state.update { it.copy(deviceInfo = info) }
        }
        EyevueProtocol.parseVoiceAssistantStatus(frame)?.let { status ->
            _state.value = _state.value.copy(
                aiWakeWordEnabled = status.aiWakeWordEnabled,
                localOfflineSpeechEnabled = status.localOfflineSpeechEnabled,
            )
            if (!status.aiWakeWordEnabled) {
                send(
                    EyevueProtocol.buildSetVoiceAssistantStatusPacket(
                        localOfflineSpeechEnabled = status.localOfflineSpeechEnabled,
                        aiWakeWordEnabled = true,
                    ),
                    "enable AI wake word",
                )
            }
        }

        EyevueCameraUpdateProtocol.parseCameraFirmwareVersion(frame)?.let { cameraFirmwareVersion.value = it }
        if (cameraUpdateResult.onFrame(frame)) Log.i(TAG, "Eyevue camera update notification: ${frame.payload.firstOrNull()}")

        when (frame.commandId) {
            EyevueProtocol.CMD_RECEIVE_VOICE_DATA_START -> if (micListeners.isWakeWord()) {
                Log.i(TAG, "Eyevue AI wake word started a voice stream")
                _wakeWordEvents.tryEmit(Unit)
                // Without the main screen (its collector is gone): the background question path; no-op otherwise.
                com.fersaiyan.cyanbridge.ai.questions.GlassesButtonQuestions.onWake(appContext, DeviceClass.EYEVUE, "eyevue") {
                    backgroundQuestionPhoto
                }
            }
        }
        EyevueProtocol.parseMediaCount(frame)?.let { count -> _state.value = _state.value.copy(storageCount = count) }
        EyevueProtocol.parseRecordingState(frame)?.let { recording ->
            _state.value = _state.value.copy(isVideoRecording = recording.video, isAudioRecording = recording.audio)
        }
    }

    /** A failed command. The connection headline keeps showing the link's real state. */
    private fun updateError(message: String) {
        Log.w(TAG, message)
        _state.update { it.copy(lastError = message) }
    }
}
