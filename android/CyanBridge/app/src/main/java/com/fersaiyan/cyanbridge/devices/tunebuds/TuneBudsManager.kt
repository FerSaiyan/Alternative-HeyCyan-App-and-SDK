package com.fersaiyan.cyanbridge.devices.tunebuds

import android.content.Context
import com.fersaiyan.cyanbridge.shared.devices.firmware.FirmwareBatteryRule
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import android.os.SystemClock
import android.util.Log
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveImageButtonRouter
import com.fersaiyan.cyanbridge.ai.questions.GlassesButtonQuestions
import com.fersaiyan.cyanbridge.ai.questions.TuneBudsQuestionPhoto
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticEvents
import com.fersaiyan.cyanbridge.shared.diagnostics.DiagnosticSubsystem
import com.fersaiyan.cyanbridge.glasses.GlassesPhotoCapture
import com.fersaiyan.cyanbridge.glasses.GlassesPhotoTransferException
import com.fersaiyan.cyanbridge.glasses.NativeGlassesPhotoCapture
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.GlassesIdentity
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsAiPhotoListener
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsFileStartup
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsFota
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsProtocol
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsRtspStartup
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withTimeoutOrNull
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsMediaCounts
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsSessionState
import com.fersaiyan.cyanbridge.shared.devices.tunebuds.TuneBudsStorageInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

data class TuneBudsState(
    val connectionLabel: String = "TuneBuds disconnected",
    val protocolState: String = TuneBudsSppState.DISCONNECTED.name,
    val deviceAddress: String? = null,
    val deviceName: String? = null,
    /** What the glasses reported over the shared AB Mate session, capabilities included. */
    val device: TuneBudsSessionState = TuneBudsSessionState(),
) {
    val batteryPercent: Int? get() = device.batteryPercent
    val firmwareVersion: String? get() = device.firmwareVersion
    val coprocessorVersion: String? get() = device.coprocessorVersion
    val model: String? get() = device.model
    val storage: TuneBudsStorageInfo? get() = device.storage
    val mediaCounts: TuneBudsMediaCounts? get() = device.mediaCounts
    val wifiSupportMask: Int? get() = device.wifiSupportMask
    val wifiState: Int? get() = device.wifiState
    val lastError: String? get() = device.lastError

    // Recording ends with the RFCOMM link.
    val isVideoRecording: Boolean get() = protocolState == TuneBudsSppState.CONNECTED.name && device.isVideoRecording
    val isAudioRecording: Boolean get() = protocolState == TuneBudsSppState.CONNECTED.name && device.isAudioRecording
}

/** Owns the TuneBuds SPP link; the shared [TuneBudsSession] runs the AB Mate commands over it. */
class TuneBudsManager private constructor(context: Context) {
    companion object {
        /** AI record (meeting ASR / translation): [type, 1] starts, [type, 0] stops; audio as 0xB2. */
        private const val CMD_AI_RECORD_STATE = 0xB1
        private const val TAG = "TuneBudsManager"
        private const val MIC_REQUEST_WAIT_MS = 2_000L
        /** A failed AI photo is taken again once only when it failed within this time. */
        private const val PHOTO_RETRY_WINDOW_MS = 6_000L
        private const val PHOTO_RETRY_MIN_TIMEOUT_MS = 5_000L

        /** Per-address project ids seen in the pairing scan (the link does not report them). */

        @Volatile
        private var instance: TuneBudsManager? = null

        fun getInstance(context: Context): TuneBudsManager =
            instance ?: synchronized(this) {
                instance ?: TuneBudsManager(context.applicationContext).also { instance = it }
            }
    }

    private val appContext = context.applicationContext
    private val client = TuneBudsSppClient(appContext)

    /**
     * The AI photo for a wake handled without the main screen. No permission prompt is possible there: the
     * high-quality (hotspot) path relies on the permissions granted earlier in the app.
     */
    private val backgroundQuestionPhoto by lazy { TuneBudsQuestionPhoto({ this }) { _, onGranted -> onGranted() } }
    private val session = client.session
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val operationMutex = Mutex()
    private val _state = MutableStateFlow(TuneBudsState())
    private var connectJob: Job? = null

    /** The current AI photo capture failed in a way a new capture may fix (see [capturePhotoForAi]). */
    @Volatile private var photoFailureRetryable = false
    private val photoCapture = NativeGlassesPhotoCapture(
        device = DeviceClass.TUNEBUDS,
        connected = { client.isConnected },
        trigger = {
            session.logChunks = TuneBudsLinkTuning.chunkLog()
            session.strictPhotoEnd = TuneBudsLinkTuning.strictTail()
            session.requestAiPhoto()
        },
        resetStream = session::resetAiPhoto,
        manualScope = scope,
    )

    val state: StateFlow<TuneBudsState> = _state.asStateFlow()

    /** The glasses opened an AI chat on their own (their wake word): 1 = SCO, 2 = Opus. */
    val wakeWordEvents: SharedFlow<Int> get() = session.wakeEvents

    init {
        com.fersaiyan.cyanbridge.glasses.GlassesLinkState.follow(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.TUNEBUDS, client.state.map { it == TuneBudsSppState.CONNECTED })
        session.aiPhotoListener = object : TuneBudsAiPhotoListener {
            override fun onChunk(startsPhoto: Boolean) {
                photoCapture.onPacket()
                if (startsPhoto) {
                    GeminiLiveImageButtonRouter.nativePhotoReceiver(DeviceClass.TUNEBUDS)?.let { receiver ->
                        photoCapture.onManualStreamStart(15_000, receiver)
                    }
                }
            }

            override fun onPhoto(image: ByteArray) {
                photoCapture.onPhoto(image)
            }

            override fun onFailure(message: String) {
                Log.w(TAG, message)
                photoFailureRetryable = session.lastPhotoFailureRetryable
                photoCapture.onFailure(message)
            }
        }
        scope.launch {
            client.state.collect { transportState ->
                if (transportState == TuneBudsSppState.DISCONNECTED || transportState == TuneBudsSppState.ERROR) {
                    GlassesPhotoCapture.invalidate(DeviceClass.TUNEBUDS)
                    session.resetAiPhoto()
                }
                val label = when (transportState) {
                    TuneBudsSppState.DISCONNECTED -> "TuneBuds disconnected"
                    TuneBudsSppState.BONDING -> "Pairing TuneBuds"
                    TuneBudsSppState.CONNECTING -> "Connecting to TuneBuds"
                    TuneBudsSppState.CONNECTED -> "TuneBuds connected"
                    TuneBudsSppState.ERROR -> session.state.value.lastError ?: "TuneBuds connection failed"
                }
                _state.update { it.copy(connectionLabel = label, protocolState = transportState.name) }
                // Support reports: the link history (identical states fold into one event).
                DiagnosticEvents.info(DiagnosticSubsystem.BLE, "tunebuds link", mapOf("state" to transportState.name))
            }
        }
        // A wake while the main screen does not exist (screen-off apps keep it; Android may destroy it, or the user
        // swipes the app away): the background question path, like the Mentra and MemoMind buttons. While the screen
        // exists, DeviceManagerRegistry's collector handles the wake and onWake does nothing.
        scope.launch {
            session.wakeEvents.collect { mode ->
                DiagnosticEvents.info(DiagnosticSubsystem.BLE, "tunebuds wake", mapOf("mode" to mode.toString()))
                GlassesButtonQuestions.onWake(appContext, DeviceClass.TUNEBUDS, "tunebuds") { backgroundQuestionPhoto }
            }
        }
        // Read the latest value, not the emitted one, so a late update never restores stale data.
        scope.launch { session.state.collect { _state.update { it.copy(device = session.state.value) } } }
        // Firmware identity in the log, for comparing units in field reports.
        scope.launch {
            session.state.map { Triple(it.model, it.firmwareVersion, it.coprocessorVersion) }
                .distinctUntilChanged()
                .collect { (model, firmware, coprocessor) ->
                    if (firmware != null || coprocessor != null) {
                        Log.i("TuneBudsManager", "TuneBuds versions: model=$model firmware=$firmware camera=$coprocessor")
                    }
                }
        }
    }

    @Synchronized
    fun connect(address: String, deviceName: String? = null) {
        val normalizedAddress = address.trim()
        if (normalizedAddress.isBlank()) {
            updateError("No TuneBuds Bluetooth address was selected")
            return
        }
        val sameAddress = _state.value.deviceAddress.equals(normalizedAddress, ignoreCase = true)
        if (sameAddress && (client.isConnected || connectJob?.isActive == true)) {
            return
        }
        connectJob?.cancel()
        GlassesPhotoCapture.invalidate(DeviceClass.TUNEBUDS)
        session.reset()
        _state.value = TuneBudsState(
            connectionLabel = "Connecting to TuneBuds",
            protocolState = TuneBudsSppState.CONNECTING.name,
            deviceAddress = normalizedAddress,
            deviceName = deviceName,
        )
        DiagnosticEvents.info(DiagnosticSubsystem.BLE, "tunebuds connect", mapOf("same_address" to sameAddress.toString()))
        connectJob = scope.launch {
            client.connect(normalizedAddress).getOrElse { error ->
                updateError(error.message ?: "TuneBuds connection failed")
                return@launch
            }
            _state.update {
                it.copy(connectionLabel = "TuneBuds connected", protocolState = TuneBudsSppState.CONNECTED.name)
            }
            runCatching { session.initialize(readCapabilities = true) }
                .onFailure { error -> updateError("TuneBuds status initialization failed: ${error.message}") }
        }
    }

    fun disconnect() {
        GlassesPhotoCapture.invalidate(DeviceClass.TUNEBUDS)
        session.resetAiPhoto()
        connectJob?.cancel()
        connectJob = null
        client.disconnect()
    }

    fun isConnected(): Boolean = client.isConnected

    fun takePhoto() = launchCommand("take photo", usesCamera = true) {
        takeRecordingPhoto()
    }

    suspend fun takePhotoBlocking(lease: GlassesPhotoCapture.Lease) = operationMutex.withLock {
        check(lease.device == DeviceClass.TUNEBUDS)
        lease.ensureActive()
        takeRecordingPhoto()
        lease.ensureActive()
    }

    private suspend fun takeRecordingPhoto() {
        session.takePhoto()
        delay(2_500L)
        session.closeCamera()
    }

    /**
     * Takes an AI photo over the command link. A transfer the glasses failed (failure status, or a
     * final chunk showing missing data) is taken again once when it failed quickly.
     */
    internal suspend fun capturePhotoForAi(
        timeoutMs: Long = 15_000L,
        events: NativeGlassesPhotoCapture.PhotoEvents? = null,
    ): ByteArray {
        check(operationMutex.tryLock()) { "TuneBuds camera is busy with another operation" }
        try {
            val startedAt = SystemClock.elapsedRealtime()
            photoFailureRetryable = false
            try {
                return photoCapture.capture(timeoutMs, events)
            } catch (failure: GlassesPhotoTransferException) {
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                if (!photoFailureRetryable || elapsed >= PHOTO_RETRY_WINDOW_MS || !TuneBudsLinkTuning.retryOnFail()) {
                    throw failure
                }
                Log.i(TAG, "AI photo failed after $elapsed ms (${failure.message}); taking it again once")
                photoFailureRetryable = false
                return photoCapture.capture((timeoutMs - elapsed).coerceAtLeast(PHOTO_RETRY_MIN_TIMEOUT_MS), events).also {
                    Log.i(TAG, "AI photo retry succeeded after ${SystemClock.elapsedRealtime() - startedAt} ms")
                }
            }
        } finally {
            operationMutex.unlock()
        }
    }

    fun toggleVideo() = launchCommand("toggle video recording", usesCamera = true) { session.toggleVideo() }

    fun toggleAudio() = launchCommand("toggle audio recording", usesCamera = true) { session.toggleAudio() }

    fun requestBattery() = launchCommand("read battery") { session.requestBattery() }

    fun requestVersion() = launchCommand("read versions") {
        session.requestVersion()
        runCatching { session.requestCapabilities() }
            .onFailure { Log.w(TAG, "Optional TuneBuds capability query failed", it) }
    }

    fun requestMediaCount() = launchCommand("read media count") { session.requestMediaCounts() }

    fun syncTime() = launchCommand("sync time") { session.syncTime() }

    fun refreshStatus() = launchCommand("refresh status") { session.refreshStatus() }

    suspend fun startFileManager(
        hotspotSsid: String,
        hotspotPassword: String,
        channel: Int = 0,
        timeoutMs: Long = 60_000L,
    ): String? = operationMutex.withLock {
        if (!client.isConnected) return@withLock null
        session.awaitPendingMediaCounts()
        session.clearWifiState()
        TuneBudsFileStartup(session.frames, session::request).open(0, hotspotSsid, hotspotPassword, channel, timeoutMs)
    }

    internal suspend fun startP2pFileManager(ssid: String, connect: suspend (String) -> Unit): String = operationMutex.withLock {
        if (!client.isConnected) throw IOException("TuneBuds Bluetooth is not connected")
        session.awaitPendingMediaCounts()
        session.clearWifiState()
        TuneBudsFileStartup(session.frames, session::request).open(
            2, ssid, "", timeoutMs = 150_000L, connect = connect,
        )
    }

    suspend fun finishTransferBlocking() = operationMutex.withLock { session.closeCamera() }

    suspend fun startLivestream(
        credentials: TuneBudsHotspotCredentials,
        quality: Int = -1,
    ): String {
        if (!isConnected()) throw IOException("TuneBuds Bluetooth is not connected")
        session.awaitPendingMediaCounts()
        session.clearWifiState()
        return TuneBudsRtspStartup(session.frames, session::request).open(
            credentials.ssid, credentials.password, credentials.channel, quality,
        )
    }

    /** Re-reads the battery level; null when unknown. */
    suspend fun refreshBattery(): Int? = operationMutex.withLock {
        if (client.isConnected) runCatching { session.requestBattery() }
        session.state.value.batteryPercent
    }

    /**
     * Remembers the project id the glasses advertised while being paired (see
     * [TuneBudsProtocol.projectIdFromAdvert]) for each of their [addresses].
     */
    fun rememberAdvertisedProjectId(projectId: String, vararg addresses: String?) {
        val code = GlassesIdentity.modelCode(projectId) ?: return
        addresses.mapNotNull { it?.trim()?.uppercase()?.takeIf(String::isNotEmpty) }.distinct().forEach { address ->
            AppPrefs.DeviceProfile.tuneBudsProjectId[address.replace(':', '_')].set(code)
        }
    }

    /** The project id [address] advertised when it was paired; null when it was never seen. */
    fun advertisedProjectId(address: String? = _state.value.deviceAddress): String? {
        val key = address?.trim()?.uppercase()?.takeIf(String::isNotEmpty)?.replace(':', '_') ?: return null
        return GlassesIdentity.modelCode(AppPrefs.DeviceProfile.tuneBudsProjectId[key].get())
    }

    /**
     * What the connected glasses reported about their model: the advertised project id, the model string
     * from device info, and the camera coprocessor's version and type. Unreported fields are null.
     */
    fun identity(): GlassesIdentity {
        val device = _state.value.device
        return GlassesIdentity(
            deviceModelCode = advertisedProjectId(),
            modelString = GlassesIdentity.modelString(device.model),
            cameraVersion = GlassesIdentity.version(device.coprocessorVersion),
            coprocessor = GlassesIdentity.tuneBudsCoprocessor(device.cameraCoprocessorType),
        )
    }

    /** Re-reads the firmware version, model and coprocessor version; returns the session state. */
    suspend fun refreshVersions() = operationMutex.withLock {
        if (client.isConnected) runCatching { session.requestVersion() }
        session.state.value
    }

    /**
     * Opens the glasses microphone as Opus over 0xB2 (AI chat, Opus mode); [listener] gets the raw
     * 0xB2 bytes. The glasses may not answer the request itself, so only a short wait is spent on it.
     */
    suspend fun startMicStream(listener: (ByteArray) -> Unit): Boolean {
        if (!client.isConnected) return false
        session.micAudioListener = listener
        return runCatching {
            withTimeoutOrNull(MIC_REQUEST_WAIT_MS) {
                session.request(TuneBudsProtocol.CMD_AI_CHAT_STATE, byteArrayOf(TuneBudsProtocol.AI_CHAT_OPEN_OPUS.toByte()))
            } ?: Log.i(TAG, "TuneBuds sent no response to the Opus mic request; waiting for audio anyway")
            true
        }.getOrElse { error ->
            Log.w(TAG, "Could not open the TuneBuds microphone", error)
            session.micAudioListener = null
            false
        }
    }

    /**
     * Debug trial of the official app's non-SCO microphone paths. Logs the AI capabilities, marks
     * the AI service as authorised (0xF7 key 0x8B = 01 01, as the official app does after its AI
     * kit starts), then asks for AI record (0xB1 [00 01]); if that is refused and the glasses
     * report Opus support, AI chat in Opus mode (0xB0 [02]). Audio arrives as 0xB2 on [listener].
     * Returns the path that was accepted ("record" or "chat"), or null.
     */
    suspend fun startAiRecordMic(listener: (ByteArray) -> Unit): String? {
        if (!client.isConnected) return null
        runCatching { session.requestCapabilities() }
        val st = session.state.value
        Log.i(TAG, "TuneBuds AI capabilities: opus=${st.supportOpus} aiChat=${st.supportAiChat} aiKit=${st.aiKitSupport}")
        session.micAudioListener = listener
        val auth = runCatching {
            withTimeoutOrNull(MIC_REQUEST_WAIT_MS) {
                session.request(TuneBudsProtocol.CMD_GLASS_CONFIG, TuneBudsProtocol.buildConfigPayload(0x8B, byteArrayOf(1, 1)))
            }
        }
        Log.i(TAG, "TuneBuds AI service-auth config: ${auth.getOrNull()?.payload?.let { TuneBudsProtocol.parseStatus(it) } ?: auth.exceptionOrNull()?.message ?: "no response"}")
        val record = runCatching {
            withTimeoutOrNull(MIC_REQUEST_WAIT_MS) { session.request(CMD_AI_RECORD_STATE, byteArrayOf(0, 1)) }
        }
        val recordStatus = record.getOrNull()?.payload?.let { TuneBudsProtocol.parseStatus(it) }
        Log.i(TAG, "TuneBuds AI record start 0xB1 [00 01]: status=$recordStatus ${record.exceptionOrNull()?.message ?: ""}")
        if (recordStatus == 0) return "record"
        if (st.supportOpus == 1 || st.supportOpus == null) {
            val chat = runCatching {
                withTimeoutOrNull(MIC_REQUEST_WAIT_MS) {
                    session.request(TuneBudsProtocol.CMD_AI_CHAT_STATE, byteArrayOf(TuneBudsProtocol.AI_CHAT_OPEN_OPUS.toByte()))
                }
            }
            Log.i(TAG, "TuneBuds AI chat Opus 0xB0 [02]: status=${chat.getOrNull()?.payload?.let { TuneBudsProtocol.parseStatus(it) }} ${chat.exceptionOrNull()?.message ?: ""}")
            return "chat"
        }
        session.micAudioListener = null
        return null
    }

    suspend fun stopAiRecordMic(path: String?) {
        try {
            if (client.isConnected) runCatching {
                withTimeoutOrNull(MIC_REQUEST_WAIT_MS) {
                    if (path == "record") session.request(CMD_AI_RECORD_STATE, byteArrayOf(0, 0))
                    else session.request(TuneBudsProtocol.CMD_AI_CHAT_STATE, byteArrayOf(TuneBudsProtocol.AI_CHAT_CLOSE.toByte()))
                }
            }
        } finally {
            session.micAudioListener = null
        }
    }

    suspend fun stopMicStream() {
        try {
            if (client.isConnected) {
                runCatching {
                    withTimeoutOrNull(MIC_REQUEST_WAIT_MS) {
                        session.request(TuneBudsProtocol.CMD_AI_CHAT_STATE, byteArrayOf(TuneBudsProtocol.AI_CHAT_CLOSE.toByte()))
                    }
                }
            }
        } finally {
            session.micAudioListener = null
        }
    }

    /** Closes an AI chat the glasses opened (request 0xB0 [00]); fire and forget. */
    fun closeAiChat() {
        scope.launch {
            if (!client.isConnected) return@launch
            runCatching {
                session.sendWithoutResponse(TuneBudsProtocol.CMD_AI_CHAT_STATE, byteArrayOf(TuneBudsProtocol.AI_CHAT_CLOSE.toByte()))
            }.onFailure { Log.w(TAG, "Could not close the TuneBuds AI chat", it) }
        }
    }

    /** AB Mate firmware update (the glasses verify the whole image before applying it). */
    suspend fun installFirmware(
        image: ByteArray,
        md5Prefix: ByteArray,
        version: Long,
        onProgress: (Long, Long) -> Unit,
    ): TuneBudsFota.Outcome = operationMutex.withLock {
        if (!client.isConnected) return@withLock TuneBudsFota.Outcome.Failed("TuneBuds Bluetooth is not connected")
        // Every way to this update passes here: nothing is sent below the minimum or with an unknown level.
        val battery = if (runCatching { session.requestBattery() }.isSuccess) session.state.value.batteryPercent else null
        FirmwareBatteryRule.check(battery)?.let { return@withLock TuneBudsFota.Outcome.Failed(it) }
        TuneBudsFota(session).push(image, md5Prefix, version, onProgress)
    }

    private fun launchCommand(operation: String, usesCamera: Boolean = false, block: suspend () -> Unit) {
        scope.launch {
            if (!client.isConnected) {
                updateError("Connect TuneBuds glasses before trying to $operation")
                return@launch
            }
            runCatching {
                if (usesCamera) GlassesPhotoCapture.withCapture(DeviceClass.TUNEBUDS) { operationMutex.withLock { block() } }
                else operationMutex.withLock { block() }
            }
                .onFailure { error -> updateError("Could not $operation: ${error.message}") }
        }
    }

    private fun updateError(message: String) {
        Log.w(TAG, message)
        // Connection and command failures reach support reports (android.util.Log alone is often cut by the phone).
        DiagnosticEvents.warn(DiagnosticSubsystem.BLE, "tunebuds: $message")
        session.reportError(message)
    }
}
