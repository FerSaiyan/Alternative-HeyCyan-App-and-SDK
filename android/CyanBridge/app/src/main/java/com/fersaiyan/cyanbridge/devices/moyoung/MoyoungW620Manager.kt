package com.fersaiyan.cyanbridge.devices.moyoung

import android.content.Context
import android.util.Log
import android.os.SystemClock
import com.fersaiyan.cyanbridge.ai.questions.GlassesButtonQuestions
import com.fersaiyan.cyanbridge.ai.questions.MoyoungQuestionPhoto
import com.fersaiyan.cyanbridge.analytics.AnalyticsClient
import com.fersaiyan.cyanbridge.audio.GlassesOpusStream
import com.fersaiyan.cyanbridge.bridge.core.DisplayOnlyAdapter
import com.fersaiyan.cyanbridge.bridge.core.GlassesBridge
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueMicListeners
import com.fersaiyan.cyanbridge.glasses.GlassesPhotoCapture
import com.fersaiyan.cyanbridge.glasses.GlassesPhotoValidation
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.devices.moyoung.MoyoungDisplay
import com.fersaiyan.cyanbridge.shared.devices.moyoung.MoyoungDisplayPort
import com.fersaiyan.cyanbridge.shared.devices.moyoung.MoyoungPacket
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungDownload
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungMediaFile
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungMediaList
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungMediaTransfer
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungPhotoCheck
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungSyncFolders
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungTransferPhone
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungTransferResult
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungVersions
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungWake
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungWifi
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungWifiRefusal
import com.fersaiyan.cyanbridge.shared.glasses.storeKeptCopies
import com.fersaiyan.cyanbridge.shared.media.rtmp.AndroidIncomingServer
import com.fersaiyan.cyanbridge.shared.ota.MoyoungCameraEvent
import com.fersaiyan.cyanbridge.shared.ota.MoyoungCameraUpdate
import com.fersaiyan.cyanbridge.shared.ota.MoyoungCameraUpdatePort
import com.fersaiyan.cyanbridge.shared.ota.ServedFirmware
import com.fersaiyan.cyanbridge.shared.ota.SingleFileServer
import com.fersaiyan.cyanbridge.shared.prefs.AppPrefs
import com.fersaiyan.cyanbridge.shared.prefs.MediaPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.moyoung.glasses.CRPBleClient
import com.moyoung.glasses.conn.CRPBleConnection
import com.moyoung.glasses.conn.CRPBleDevice
import com.moyoung.glasses.conn.callback.CRPCommandCallback
import com.moyoung.glasses.conn.listener.CRPAiDialogueListener
import com.moyoung.glasses.conn.listener.CRPBleConnectionStateListener
import com.moyoung.glasses.conn.listener.CRPOtaListener
import com.moyoung.glasses.conn.listener.CRPWifiChangeListener
import com.moyoung.glasses.conn.protos.TakePhoto
import com.moyoung.glasses.conn.protos.VersionInfo
import com.moyoung.glasses.conn.type.CRPWifiType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

data class MoyoungW620State(
    val connectionLabel: String = "MoYoung / W620 disconnected",
    val protocolState: String = "DISCONNECTED",
    val deviceAddress: String? = null,
    val deviceName: String? = null,
    val batteryPercent: Int? = null,
    val isCharging: Boolean = false,
    val photoCount: Int? = null,
    val videoCount: Int? = null,
    val audioCount: Int? = null,
    val isVideoRecording: Boolean = false,
    val isAudioRecording: Boolean = false,
    /** Null until the glasses said. */
    val wearingDetectionEnabled: Boolean? = null,
    /** The versions of both chips, once asked for. */
    val versions: String? = null,
    val lastError: String? = null,
)

data class MoyoungWifiCredentials(
    val ssid: String,
    val password: String,
)

/** The glasses did not open their Wi-Fi. */
class MoyoungWifiRefusedException(val refusal: MoyoungWifiRefusal) : IOException("The glasses did not open their Wi-Fi: $refusal")

/** The glasses listed nothing to copy. */
class MoyoungNothingNewException : IOException("Nothing new on the glasses")

/** Thin adapter around the published MoYoung Android SDK. */
class MoyoungW620Manager private constructor(context: Context) : GlassesOpusStream {
    companion object {
        private const val TAG = "MoyoungW620"
        private const val DISPLAY_ADAPTER_ID = "moyoung_w620"
        private const val DISPLAY_QUERY_DELAY_MS = 9_000L // After the versions.
        private const val WIFI_READY_TIMEOUT_MS = 30_000L
        private const val WIFI_CONNECTION_TIMEOUT_MS = 45_000L
        private const val COUNT_TIMEOUT_MS = 5_000L
        private const val LIST_ATTEMPTS = 3
        private const val LIST_RETRY_MS = 3_000L

        /** Below this the sync stops, so that the phone keeps working. */
        private const val MIN_FREE_BYTES = 300L * 1024 * 1024
        private const val PROBE_TIMEOUT_MS = 15_000L
        private const val ANSWER_TIMEOUT_MS = 5_000L
        private const val AI_PHOTO_TIMEOUT_MS = 45_000L
        private const val VERSIONS_DELAY_MS = 4_000L // The connect-time reads come first.

        /** Longest video when the glasses do not tell their own setting. */
        private const val DEFAULT_VIDEO_SECONDS = 15

        /** An audio recording runs until it is stopped (MoYoung's SDK example). */
        private const val AUDIO_WITHOUT_LIMIT = 0

        /** Right after a stop the glasses would still say that they record. */
        private const val STOPPED_AFTER_MS = 2_000L

        /** The SDK example lets the glasses settle this long in file or live mode before Android's join prompt. */
        private const val WIFI_SETTLE_MS = 5_000L

        /** Speech frames of the glasses' AI dialogue closer together than this belong to the same wake. */

        /** The microphone sends whole Opus packets of this size. */
        private const val OPUS_PACKET_BYTES = 40

        /** Where MoYoung's app serves a camera firmware to the glasses. */
        private const val CAMERA_FIRMWARE_PORT = 8182

        @Volatile
        private var instance: MoyoungW620Manager? = null

        fun getInstance(context: Context): MoyoungW620Manager =
            instance ?: synchronized(this) {
                instance ?: MoyoungW620Manager(context.applicationContext).also { instance = it }
            }

        /** The versions last read from this pair, also while it is not connected; null when never read. */
        fun knownVersions(context: Context, address: String): MoyoungVersions? =
            MoyoungVersions.parse(AppPrefs.DeviceProfile.moyoungVersions[versionsKey(address)][context])

        internal fun rememberVersions(context: Context, address: String, versions: MoyoungVersions) {
            AppPrefs.DeviceProfile.moyoungVersions[versionsKey(address)][context] = versions.label
        }

        /** The Wi-Fi name and password the glasses open for this phone. */
        fun wifiCredentials(context: Context): MoyoungWifiCredentials {
            val prefs = MediaPrefs.MoyoungW620
            val password = MoyoungWifi.password(prefs.fileWifiPassword[context])
            prefs.fileWifiPassword[context] = password
            return MoyoungWifiCredentials(ssid = prefs.fileWifiSsid[context], password = password)
        }

        private fun versionsKey(address: String) = address.trim().uppercase().replace(':', '_')
    }

    private data class WifiStateEvent(val type: CRPWifiType, val state: Int)

    private val appContext = context.applicationContext
    private val client = CRPBleClient.create(appContext)
    private val mediaMutex = Mutex()
    private val versionsMutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var versionsJob: Job? = null
    private val wifiStateEvents = MutableSharedFlow<WifiStateEvent>(extraBufferCapacity = 8)
    private val wifiConnectionEvents = MutableSharedFlow<Boolean>(extraBufferCapacity = 8)
    private val _state = MutableStateFlow(MoyoungW620State())

    @Volatile
    private var batteryAnswer: CompletableDeferred<Int>? = null

    @Volatile
    private var countAnswer: CompletableDeferred<Int>? = null

    @Volatile
    private var aiPhotoAnswer: CompletableDeferred<ByteArray>? = null
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }

    private var device: CRPBleDevice? = null
    private var displayTap: MoyoungSdkTap? = null
    private var displayJob: Job? = null

    /** Some models have a display; the glasses say so themselves. */
    private val display = MoyoungDisplay(object : MoyoungDisplayPort {
        override suspend fun send(packet: MoyoungPacket) = sendDisplayPacket(packet)
    })
    private val displayAdapter = DisplayOnlyAdapter(DISPLAY_ADAPTER_ID, "MoYoung / W620", display).also(GlassesBridge::registerAdapter)
    private var connection: CRPBleConnection? = null

    val state: StateFlow<MoyoungW620State> = _state.asStateFlow()

    private val _wakeWordEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The glasses opened their AI dialogue: their wake word or AI button. */
    val wakeWordEvents: SharedFlow<Unit> = _wakeWordEvents.asSharedFlow()
    private val backgroundQuestionPhoto by lazy { MoyoungQuestionPhoto { this } }
    private val micMutex = Mutex()
    private val micListeners = EyevueMicListeners()

    private val wake = MoyoungWake()

    /** True while the phone is on the Wi-Fi of a live video; false once either side ended it. */
    private val _liveRunning = MutableStateFlow(false)
    val liveRunning: StateFlow<Boolean> = _liveRunning.asStateFlow()

    /** The glasses confirmed live mode; when they then leave it, the video is over. */
    @Volatile
    private var liveConfirmed = false

    @Volatile
    private var liveWanted = false

    private val _photoTransferActive = MutableStateFlow(false)
    override val photoTransferActive: StateFlow<Boolean> = _photoTransferActive.asStateFlow()

    init {
        com.fersaiyan.cyanbridge.glasses.GlassesLinkState.follow(com.fersaiyan.cyanbridge.glasses.GlassesLinkState.Source.MOYOUNG, _state.map { it.protocolState == "CONNECTED" })
    }

    @Synchronized
    fun connect(address: String, deviceName: String? = null) {
        val normalizedAddress = address.trim()
        if (normalizedAddress.isBlank()) {
            updateError("No MoYoung Bluetooth address was selected")
            return
        }
        if (isConnected() && _state.value.deviceAddress.equals(normalizedAddress, ignoreCase = true)) return

        runCatching { device?.disconnect() }
        _state.value = MoyoungW620State(
            connectionLabel = "Connecting to MoYoung / W620",
            protocolState = "CONNECTING",
            deviceAddress = normalizedAddress,
            deviceName = deviceName,
        )
        try {
            val nextDevice = client.getBleDevice(normalizedAddress)
                ?: throw IOException("MoYoung SDK could not open the selected BLE device")
            val nextConnection = nextDevice.connect()
                ?: throw IOException("MoYoung SDK did not create a BLE connection")
            device = nextDevice
            connection = nextConnection
            displayTap?.close()
            displayTap = MoyoungSdkTap.install(nextConnection, display::onPacket)
            installListeners(nextConnection)
            if (nextDevice.isConnected) onConnected(nextConnection)
        } catch (error: Throwable) {
            updateError("MoYoung connection failed: ${error.message}")
        }
    }

    fun disconnect() {
        runCatching { connection?.disableWifi() }
        runCatching { device?.disconnect() }
        device = null
        connection = null
        _state.value = MoyoungW620State()
    }

    fun isConnected(): Boolean = device?.isConnected == true && _state.value.protocolState == "CONNECTED"

    suspend fun probe(address: String, deviceName: String?): Boolean {
        connect(address, deviceName)
        val identified = withTimeoutOrNull(PROBE_TIMEOUT_MS) {
            state.filter { it.protocolState == "CONNECTED" }.first()
            true
        } == true
        if (!identified) disconnect()
        return identified
    }

    fun requestBattery() {
        connectedOrNull()?.queryBattery()
    }

    fun requestMediaCount() {
        connectedOrNull()?.queryNewMediaFile()
    }

    /** Takes a photo that stays on the glasses. False when they took none (low battery, busy); null when not connected. */
    suspend fun takePhoto(): Boolean? {
        val active = connectedOrNull() ?: return null
        val before = newMediaCount()
        active.takePhoto(TakePhoto.PhotoMode.ModeNormal)
        return MoyoungPhotoCheck.wasTaken(before, ::newMediaCount) { delay(MoyoungPhotoCheck.CHECK_EVERY_MS) }
    }

    /** Starts or stops a video on the glasses. False when they refused; null when not connected. */
    suspend fun toggleVideo(): Boolean? {
        val active = connectedOrNull() ?: return null
        if (_state.value.isVideoRecording) {
            active.stopVideo()
            _state.value = _state.value.copy(isVideoRecording = false)
            delay(STOPPED_AFTER_MS)
            active.queryFeatureActiveState()
            return true
        }
        val seconds = answerOf<Int> { answer -> active.queryVideoConfig { answer.complete(it.maxDuration) } }
        val started = accepted("video") { active.startVideo(seconds?.takeIf { it > 0 } ?: DEFAULT_VIDEO_SECONDS, it) }
        if (started) _state.value = _state.value.copy(isVideoRecording = true)
        return started
    }

    /** Starts or stops an audio recording on the glasses. False when they refused; null when not connected. */
    suspend fun toggleAudio(): Boolean? {
        val active = connectedOrNull() ?: return null
        if (_state.value.isAudioRecording) {
            active.stopAudio()
            _state.value = _state.value.copy(isAudioRecording = false)
            delay(STOPPED_AFTER_MS)
            active.queryFeatureActiveState()
            return true
        }
        val started = accepted("audio recording") { active.startAudio(AUDIO_WITHOUT_LIMIT, it) }
        if (started) _state.value = _state.value.copy(isAudioRecording = true)
        return started
    }

    private suspend fun accepted(what: String, command: (CRPCommandCallback) -> Unit): Boolean = answerOf<Boolean> { answer ->
        command(object : CRPCommandCallback {
            override fun onSuccess() { answer.complete(true) }
            override fun onFailure(code: Int) {
                Log.w(TAG, "The glasses refused the $what: $code")
                answer.complete(false)
            }
        })
    } == true

    /** Turns the wear sensor on or off; [state] then shows what the glasses say. */
    fun setWearingDetection(enabled: Boolean) {
        val active = connectedOrNull() ?: return
        active.sendWearCheckState(enabled)
        queryWearingDetection(active)
    }

    private fun queryWearingDetection(active: CRPBleConnection) = active.queryWearCheckState { enabled ->
        _state.value = _state.value.copy(wearingDetectionEnabled = enabled)
    }

    /** Reads the versions of both chips into [state]; null when not connected or without an answer. */
    suspend fun readVersions(): String? {
        val text = askVersions()?.label ?: return null
        _state.value = _state.value.copy(versions = text)
        return text
    }

    /** Asks both chips and remembers the answer for this pair. One at a time: the SDK keeps a single version callback. */
    private suspend fun askVersions(): MoyoungVersions? = versionsMutex.withLock {
        // Together, so that the versions belong to the glasses this connection talks to.
        val (active, address) = synchronized(this) { connectedOrNull() to _state.value.deviceAddress }
        if (active == null || address == null) return@withLock null
        suspend fun version(type: VersionInfo.VersionType) =
            answerOf<String> { answer -> active.queryDeviceVersion(type) { answer.complete(it.ver) } }
        val firmware = version(VersionInfo.VersionType.VerFirmware) ?: return@withLock null
        MoyoungVersions.of(firmware, version(VersionInfo.VersionType.VerFirmware1))
            ?.also { rememberVersions(appContext, address, it) }
    }

    /** False when not connected. */
    fun syncTime(): Boolean = connectedOrNull()?.let { it.syncTime(); true } ?: false

    /** A photo for the assistant over Bluetooth, under the camera lease all glasses share. */
    suspend fun capturePhotoForAi(): ByteArray = GlassesPhotoCapture.withCapture(DeviceClass.MOYOUNG_W620) {
        val active = connectedOrNull() ?: throw IOException("Connect MoYoung / W620 glasses first")
        val answer = CompletableDeferred<ByteArray>().also { aiPhotoAnswer = it }
        try {
            _photoTransferActive.value = true
            active.takePhoto(TakePhoto.PhotoMode.ModeAIRecognition)
            val jpeg = withTimeoutOrNull(AI_PHOTO_TIMEOUT_MS) { answer.await() }
                ?: throw IOException("The glasses did not send a photo")
            GlassesPhotoValidation.requireJpeg(jpeg)
        } finally {
            aiPhotoAnswer = null
            _photoTransferActive.value = false
        }
    }

    private suspend fun <T : Any> answerOf(ask: (CompletableDeferred<T>) -> Unit): T? {
        val answer = CompletableDeferred<T>()
        ask(answer)
        return withTimeoutOrNull(ANSWER_TIMEOUT_MS) { answer.await() }
    }

    fun stopMediaSync() {
        runCatching { connection?.disableWifi() }
    }

    /** The battery level the glasses report now; null when they did not say. */
    suspend fun readBattery(): Int? {
        val answer = CompletableDeferred<Int>().also { batteryAnswer = it }
        requestBattery()
        return withTimeoutOrNull(COUNT_TIMEOUT_MS) { answer.await() }
    }

    /** How many files the glasses list; null when they did not say. */
    suspend fun newMediaCount(): Int? {
        val answer = CompletableDeferred<Int>().also { countAnswer = it }
        requestMediaCount()
        return withTimeoutOrNull(COUNT_TIMEOUT_MS) { answer.await() }
    }

    /** Stores what earlier syncs of any pair of glasses downloaded and could not store. */
    suspend fun storeKeptMedia(store: suspend (File) -> Boolean): Int = mediaMutex.withLock {
        syncFolders(store).storeKeptCopies(::isPhoto)
    }

    /**
     * Copies the glasses' files with [MoyoungMediaTransfer]. The SDK's own download is not used: it orders the glasses to
     * delete everything as soon as the files arrived, before the app stored them.
     */
    suspend fun downloadMedia(
        wifiCredentials: MoyoungWifiCredentials,
        store: suspend (File) -> Boolean,
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
    ): MoyoungTransferResult = mediaMutex.withLock {
        // Together, so that the folder belongs to the glasses this connection talks to.
        val (activeConnection, folder) = synchronized(this) {
            connectedOrNull() to MoyoungSyncFolders.nameFor(_state.value.deviceAddress)
        }
        if (activeConnection == null || folder == null) throw IOException("Connect MoYoung / W620 glasses before syncing media")

        try {
            val baseUrl = openWifi(activeConnection, CRPWifiType.FILE) {
                activeConnection.enableWifi(CRPWifiType.FILE, wifiCredentials.ssid, wifiCredentials.password)
            }
            MoyoungMediaTransfer(syncFolders(store, onProgress).phone(folder), ::isPhoto).run(baseUrl, mediaConfig(baseUrl), ::isMedia)
        } finally {
            runCatching { activeConnection.disableWifi() }
        }
    }

    /**
     * Lets the glasses open their Wi-Fi in [type] with [enable], joins it (hotspot or Wi-Fi Direct, as the SDK chose) and
     * returns the address the glasses gave. The caller ends it with `disableWifi`.
     */
    private suspend fun openWifi(active: CRPBleConnection, type: CRPWifiType, enable: () -> Unit): String {
        enableWifi(type, enable)?.let { throw MoyoungWifiRefusedException(it) }
        delay(WIFI_SETTLE_MS)
        if (!joinWifi(active)) throw IOException("The phone did not join the glasses' Wi-Fi")
        return com.moyoung.x.e.c().a() ?: throw MoyoungWifiRefusedException(MoyoungWifiRefusal.NOT_STARTED)
    }

    /** Null when the glasses opened their Wi-Fi in [type] after [enable], else why not. */
    private suspend fun enableWifi(type: CRPWifiType, enable: () -> Unit): MoyoungWifiRefusal? = coroutineScope {
        val ready = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(WIFI_READY_TIMEOUT_MS) { wifiStateEvents.filter { it.type == type }.first().state }
        }
        enable()
        refusal(ready.await())
    }

    private suspend fun joinWifi(active: CRPBleConnection): Boolean = coroutineScope {
        val connected = async(start = CoroutineStart.UNDISPATCHED) {
            withTimeoutOrNull(WIFI_CONNECTION_TIMEOUT_MS) { wifiConnectionEvents.filter { it }.first() }
        }
        active.connectWifi()
        connected.await() == true
    }

    // ── Live video ──

    /** Starts the glasses' live video, joins their Wi-Fi and returns its RTSP address. End it with [closeLive]. */
    suspend fun openLive(wifiCredentials: MoyoungWifiCredentials): String = mediaMutex.withLock {
        val active = connectedOrNull() ?: throw IOException("Connect MoYoung / W620 glasses first")
        liveConfirmed = false
        liveWanted = true
        openWifi(active, CRPWifiType.LIVE) {
            active.enableWifi(CRPWifiType.LIVE, wifiCredentials.ssid, wifiCredentials.password)
        }.also { _liveRunning.value = true }
    }

    /** Ends the live video and the glasses' Wi-Fi, in the order of MoYoung's example. */
    fun closeLive() {
        liveWanted = false
        liveConfirmed = false
        _liveRunning.value = false
        connection?.let { active ->
            runCatching { active.stopLive() }
            runCatching { active.disableWifi() }
        }
    }

    // ── Microphone and wake word ──

    override suspend fun startMicStream(background: Boolean, listener: (ByteArray) -> Unit): Boolean = micMutex.withLock {
        val active = connectedOrNull() ?: return@withLock false
        micListeners.add(listener, background)
        active.setTranslationListener(::onMicAudio)
        startMic(active).also { started -> if (!started) micListeners.remove(listener) }
    }

    override suspend fun restartMicStream(listener: (ByteArray) -> Unit): Boolean = micMutex.withLock {
        val active = connectedOrNull()
        active != null && listener in micListeners && startMic(active)
    }

    override suspend fun stopMicStream(listener: ((ByteArray) -> Unit)?) = micMutex.withLock {
        if (listener != null) {
            if (listener !in micListeners) return@withLock
            micListeners.remove(listener)
            if (!micListeners.isEmpty) return@withLock
        }
        micListeners.clear()
        connectedOrNull()?.stopTranslation()
        Unit
    }

    /** The SDK calls the glasses' plain microphone stream "translation". */
    private suspend fun startMic(active: CRPBleConnection): Boolean {
        micListeners.onStartSent()
        return accepted("microphone") { active.startTranslation(it) }
    }

    private fun onMicAudio(payload: ByteArray?) {
        when {
            payload == null || payload.isEmpty() -> Unit
            payload.size % OPUS_PACKET_BYTES == 0 -> micListeners.receive(payload)
            else -> Log.w(TAG, "Microphone frame of ${payload.size} bytes is not made of $OPUS_PACKET_BYTES-byte packets; dropped")
        }
    }

    /** The phone answers a wake: the glasses need not listen any longer. */
    fun exitAiDialogue() {
        connectedOrNull()?.exitAIDialogue()
    }

    /** One wake sends many frames, some still after [exitAiDialogue]. */
    private fun onDialogueSpeech() {
        if (!wake.isNew(SystemClock.elapsedRealtime()) || !micListeners.isWakeWord()) return
        Log.i(TAG, "MoYoung wake word or AI button opened a dialogue")
        _wakeWordEvents.tryEmit(Unit)
        // Without the main screen (its collector is gone): the background question path; no-op otherwise.
        GlassesButtonQuestions.onWake(appContext, DeviceClass.MOYOUNG_W620, "moyoung") { backgroundQuestionPhoto }
    }

    // ── Camera chip firmware ──

    /** Lets [run] update the camera chip ([com.fersaiyan.cyanbridge.shared.ota.MoyoungCameraUpdate]) while no sync or live video uses the Wi-Fi. */
    suspend fun updateCameraFirmware(run: suspend (MoyoungCameraUpdatePort) -> MoyoungCameraUpdate.Result): MoyoungCameraUpdate.Result =
        mediaMutex.withLock {
            val active = connectedOrNull() ?: throw IOException("Connect MoYoung / W620 glasses first")
            run(CameraUpdatePort(active))
        }

    private inner class CameraUpdatePort(private val active: CRPBleConnection) : MoyoungCameraUpdatePort {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private var server: SingleFileServer? = null

        /** The SDK describes a file on disk to the glasses. */
        private var file: File? = null

        override val isConnected: Boolean get() = this@MoyoungW620Manager.isConnected()

        @Volatile override var onEvent: ((MoyoungCameraEvent) -> Unit)? = null

        override suspend fun enterUpdateMode(): Boolean {
            enableWifi(CRPWifiType.OTA) { active.enableWifi(CRPWifiType.OTA) }?.let { onEvent?.invoke(MoyoungCameraEvent.Refused(it)) }
            return true
        }

        override suspend fun join(): String? {
            if (!joinWifi(active)) return "no connection"
            com.moyoung.x.e.c().a()?.let { onEvent?.invoke(MoyoungCameraEvent.Address(it)) }
            return null
        }

        /** The SDK does not say why; asking again would show Android's question again. */
        override val joinDeclined = true

        override suspend fun phoneAddress(glassesHost: String?): String? = glassesHost?.let { host ->
            withContext(Dispatchers.IO) { runCatching { phoneAddressTowards(host) }.getOrNull() }
        }

        override suspend fun serve(address: String, fileName: String, image: ByteArray): () -> ServedFirmware = withContext(Dispatchers.IO) {
            file = File(appContext.cacheDir, "moyoung_ota").apply { mkdirs() }.resolve(fileName).apply { writeBytes(image) }
            active.resumeAllWinnerOta(object : CRPOtaListener {
                override fun onDownloadStarting() = Unit
                override fun onDownloadComplete() = Unit
                override fun onProgressStarting() = Unit
                override fun onProgressChanged(percent: Int) { onEvent?.invoke(MoyoungCameraEvent.Progress(percent)) }
                override fun onCompleted() { onEvent?.invoke(MoyoungCameraEvent.Installed) }
                override fun onAborted() { onEvent?.invoke(MoyoungCameraEvent.Failed("stopped")) }
                override fun onError(type: Int, message: String?) { onEvent?.invoke(MoyoungCameraEvent.Failed(message ?: "error $type")) }
            })
            val listener = AndroidIncomingServer(address, CAMERA_FIRMWARE_PORT)
            val files = SingleFileServer(listener, "http://$address:${listener.port}/$fileName", image, scope) { Log.i(TAG, it) }
            server = files
            files.start();
            { files.state }
        }

        override suspend fun sendAddress(url: String, size: Int): Boolean {
            val image = file ?: return false
            return accepted("camera firmware") { sendCameraFirmwareAddress(url, image, it) }
        }

        override suspend fun leaveUpdateMode() {
            active.disableWifi()
        }

        override suspend fun close() {
            server?.close()
            scope.cancel()
            file?.delete()
        }
    }

    /** The SDK only offers this together with its own file server, whose library the app does not have. */
    private fun sendCameraFirmwareAddress(url: String, file: File, answer: CRPCommandCallback) =
        com.moyoung.i.d.c().a(com.moyoung.d.e.a(url, file), com.moyoung.j.a.a.valueOf("HIGH"), answer)

    /** This phone's address on the network that leads to [host]; sends nothing. */
    private fun phoneAddressTowards(host: String): String = DatagramSocket().use { socket ->
        socket.connect(InetAddress.getByName(host), 80)
        socket.localAddress.hostAddress ?: throw IOException("The phone has no address on the glasses' Wi-Fi")
    }

    private fun refusal(state: Int?): MoyoungWifiRefusal? = when (state) {
        CRPWifiChangeListener.STATE_SUCCESS -> null
        CRPWifiChangeListener.STATE_LOW_BATTERY -> MoyoungWifiRefusal.LOW_BATTERY
        CRPWifiChangeListener.STATE_BUSY -> MoyoungWifiRefusal.BUSY
        else -> MoyoungWifiRefusal.NOT_STARTED
    }

    private fun installListeners(activeConnection: CRPBleConnection) {
        activeConnection.setConnectionStateListener { newState ->
            when (newState) {
                CRPBleConnectionStateListener.STATE_CONNECTED -> onConnected(activeConnection)
                CRPBleConnectionStateListener.STATE_CONNECTING -> {
                    _state.value = _state.value.copy(
                        connectionLabel = "Connecting to MoYoung / W620",
                        protocolState = "CONNECTING",
                    )
                }
                else -> {
                    GlassesPhotoCapture.invalidate(DeviceClass.MOYOUNG_W620)
                    _liveRunning.value = false
                    displayJob?.cancel()
                    display.onDisconnected()
                    displayAdapter.setReady(false)
                    micListeners.clear()
                    _state.value = _state.value.copy(
                        connectionLabel = "MoYoung / W620 disconnected",
                        protocolState = "DISCONNECTED",
                        isVideoRecording = false,
                        isAudioRecording = false,
                        wearingDetectionEnabled = null,
                    )
                }
            }
        }
        activeConnection.setBatteryListener { battery ->
            _state.value = _state.value.copy(
                batteryPercent = battery.lvl.coerceIn(0, 100),
                isCharging = battery.charging,
                lastError = null,
            )
            batteryAnswer?.complete(battery.lvl.coerceIn(0, 100))
        }
        activeConnection.setMediaFileChangeListener { files ->
            if (files != null) {
                _state.value = _state.value.copy(
                    photoCount = files.photoCount,
                    videoCount = files.videoCount,
                    audioCount = files.audioCount,
                    lastError = null,
                )
                countAnswer?.complete(files.photoCount + files.videoCount + files.audioCount)
            }
        }
        activeConnection.setFeatureActiveStateListener { status ->
            _state.value = _state.value.copy(isVideoRecording = status.videoRecording, isAudioRecording = status.audioRecording)
            if (status.livingMode) {
                liveConfirmed = liveWanted
            } else if (liveConfirmed) {
                liveConfirmed = false
                _liveRunning.value = false
            }
        }
        activeConnection.setAiDialogueListener(object : CRPAiDialogueListener {
            override fun onDialogueStart() = onDialogueSpeech()
            override fun onDialogueAudioChange(opus: ByteArray?) = onDialogueSpeech()
            override fun onDialogueImageChange(photo: File) = onAiPhoto(photo)
            override fun onDialogueStop(canceled: Boolean) = Unit
        })
        // After the dialogue listener, which takes the photos over when it is first set.
        com.moyoung.g.b.a().a { photo: File -> onAiPhoto(photo) }
        activeConnection.setWifiListener(object : CRPWifiChangeListener {
            override fun onWifiStateChange(type: CRPWifiType, state: Int) {
                Log.i(TAG, "Wi-Fi state type=$type state=$state")
                wifiStateEvents.tryEmit(WifiStateEvent(type, state))
            }

            override fun onWifiConnectionStateChanged(connected: Boolean) {
                Log.i(TAG, "Wi-Fi connected=$connected")
                if (!connected) _liveRunning.value = false
                wifiConnectionEvents.tryEmit(connected)
            }

            override fun onLiveUrlChanged(url: String?) {
                Log.d(TAG, "SDK media/live base URL=${url.orEmpty()}")
            }
        })
    }

    private fun onAiPhoto(photo: File) {
        val answer = aiPhotoAnswer ?: return
        runCatching { photo.readBytes() }
            .onSuccess { answer.complete(it) }
            .onFailure { answer.completeExceptionally(it) }
    }

    private fun onConnected(activeConnection: CRPBleConnection) {
        _state.value = _state.value.copy(
            connectionLabel = "MoYoung / W620 connected",
            protocolState = "CONNECTED",
            lastError = null,
        )
        activeConnection.syncTime()
        activeConnection.queryBattery()
        activeConnection.queryNewMediaFile()
        activeConnection.queryFeatureActiveState()
        queryWearingDetection(activeConnection)
        // Like EyeVue: without it the glasses do not listen for their wake word.
        activeConnection.queryVoiceWakeUpState { on -> if (!on) activeConnection.sendVoiceWakeUpState(true) }
        reportVersions()
        askForDisplay()
    }

    /** Last of the connect-time questions: glasses without a display may leave it unanswered, which holds the SDK's queue. */
    private fun askForDisplay() {
        displayJob?.cancel()
        if (displayTap == null) return
        displayJob = scope.launch {
            delay(DISPLAY_QUERY_DELAY_MS)
            display.onConnected()
            displayAdapter.setReady(display.available.value)
            if (display.available.value) GlassesBridge.setActiveAdapter(DISPLAY_ADAPTER_ID)
            Log.i(TAG, "Display: ${display.available.value}")
        }
    }

    /** Through the SDK's queue, so that its own commands and these do not mix. */
    private suspend fun sendDisplayPacket(packet: MoyoungPacket): Boolean {
        if (connectedOrNull() == null) return false
        val answer = answerOf<Boolean> { answer ->
            com.moyoung.i.d.c().a(packet.encode(), com.moyoung.j.a.a.valueOf("NORMAL"), object : CRPCommandCallback {
                override fun onSuccess() { answer.complete(true) }
                override fun onFailure(code: Int) {
                    Log.w(TAG, "The glasses refused display command ${packet.group}/${packet.command}: $code")
                    answer.complete(false)
                }
            })
        }
        // The SDK would hold the next command until yet another one comes after its own 5 s.
        if (answer == null && connectedOrNull() != null) com.moyoung.j.c.b().f()
        return answer == true
    }

    /** The anonymous glasses census was already sent when the app opened, before the glasses connected. */
    @Synchronized
    private fun reportVersions() {
        versionsJob?.cancel()
        versionsJob = scope.launch {
            delay(VERSIONS_DELAY_MS)
            if (askVersions() != null) AnalyticsClient.recordGlassesSnapshot(appContext)
        }
    }

    /** With an empty list the glasses close the connection without an answer. */
    private suspend fun mediaConfig(baseUrl: String): String {
        repeat(LIST_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(LIST_RETRY_MS)
            try {
                get(MoyoungMediaList.configUrl(baseUrl)) { if (it.isSuccessful) it.body?.string() else null }?.let { return it }
            } catch (error: IOException) {
                Log.w(TAG, "media.config: ${error.message}")
            }
        }
        throw if (newMediaCount() == 0) MoyoungNothingNewException() else MoyoungWifiRefusedException(MoyoungWifiRefusal.NOT_STARTED)
    }

    private suspend fun <T> get(url: String, read: (Response) -> T): T = suspendCancellableCoroutine { continuation ->
        val call = http.newCall(Request.Builder().url(url).build())
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) = continuation.resumeWith(runCatching { response.use(read) })
        })
    }

    private fun isPhoto(name: String) = extension(name) in setOf("jpg", "jpeg", "png", "heic")

    private fun isMedia(name: String) = isPhoto(name) || extension(name) in setOf("mp4", "mov", "m4v", "opus", "ogg", "wav", "mp3", "pcm")

    private fun extension(name: String) = name.substringAfterLast('.', "").lowercase()

    internal fun syncFolders(store: suspend (File) -> Boolean, onProgress: (Int, Int) -> Unit = { _, _ -> }) = object : MoyoungSyncFolders {
        private val root = File(appContext.filesDir, "moyoung_sync")

        override fun names(): List<String> = root.listFiles(File::isDirectory).orEmpty().map(File::getName)

        override fun phone(folder: String): MoyoungTransferPhone = Phone(File(root, folder), store, onProgress)
    }

    /** Complete copies wait in [directory], which Android does not clear, until [store] put them in the gallery. */
    private inner class Phone(
        private val directory: File,
        private val storeFile: suspend (File) -> Boolean,
        private val progress: (Int, Int) -> Unit,
    ) : MoyoungTransferPhone {
        private val notes = File(directory, "notes.list")

        init {
            directory.mkdirs()
        }

        private fun copy(file: MoyoungMediaFile) = File(directory, file.name)

        override fun hasRoom(): Boolean = directory.usableSpace >= MIN_FREE_BYTES

        override fun hasCopy(file: MoyoungMediaFile): Boolean = copy(file).isFile

        override suspend fun download(file: MoyoungMediaFile, url: String): MoyoungDownload {
            val part = File(directory, "${file.name}.part")
            return try {
                get(url) { response ->
                    val body = response.body
                    when {
                        !response.isSuccessful || body == null -> MoyoungDownload.Refused(response.code)
                        // The gallery gets a second copy.
                        directory.usableSpace < 2 * body.contentLength() -> MoyoungDownload.NoRoom
                        else -> {
                            part.outputStream().use { output ->
                                body.byteStream().copyTo(output)
                                output.fd.sync()
                            }
                            if (!part.renameTo(copy(file))) throw IOException("could not keep ${file.name}")
                            MoyoungDownload.Complete
                        }
                    }
                }
            } catch (error: IOException) {
                Log.w(TAG, "Download of ${file.name} failed: ${error.message}")
                MoyoungDownload.Failed(error.message.orEmpty())
            } finally {
                part.delete()
            }
        }

        override suspend fun store(file: MoyoungMediaFile): Boolean = withContext(NonCancellable) {
            val stored = runCatching { storeFile(copy(file)) }
                .onFailure { Log.w(TAG, "Could not store ${file.name}", it) }
                .getOrDefault(false)
            if (stored) dropCopy(file)
            stored
        }

        override fun dropCopy(file: MoyoungMediaFile) {
            copy(file).delete()
        }

        override fun loadNotes(): String? = notes.takeIf(File::isFile)?.let { runCatching(it::readText).getOrNull() }

        override fun saveNotes(notes: String) {
            runCatching {
                val next = File(directory, "notes.part").apply { writeText(notes) }
                check(next.renameTo(this.notes))
            }.onFailure { Log.w(TAG, "Could not save the sync notes", it) }
        }

        override fun onProgress(done: Int, total: Int) = progress(done, total)
    }

    private fun connectedOrNull(): CRPBleConnection? = connection?.takeIf { isConnected() }

    private fun updateError(message: String) {
        Log.w(TAG, message)
        _state.value = _state.value.copy(
            connectionLabel = message,
            protocolState = "ERROR",
            lastError = message,
        )
    }
}
