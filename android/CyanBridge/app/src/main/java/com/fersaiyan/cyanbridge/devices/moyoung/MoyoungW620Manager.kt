package com.fersaiyan.cyanbridge.devices.moyoung

import android.os.SystemClock
import android.content.Context
import android.util.Log
import com.fersaiyan.cyanbridge.ai.questions.GlassesButtonQuestions
import com.fersaiyan.cyanbridge.ai.questions.MoyoungQuestionPhoto
import com.fersaiyan.cyanbridge.glasses.GlassesPhotoCapture
import com.fersaiyan.cyanbridge.glasses.GlassesPhotoValidation
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungDownload
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungMediaFile
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungMediaList
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungMediaTransfer
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungPhotoCheck
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungSyncFolders
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungTransferPhone
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungTransferResult
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungWifi
import com.fersaiyan.cyanbridge.shared.glasses.MoyoungWifiRefusal
import com.fersaiyan.cyanbridge.shared.prefs.MediaPrefs
import com.fersaiyan.cyanbridge.shared.prefs.get
import com.fersaiyan.cyanbridge.shared.prefs.set
import com.fersaiyan.cyanbridge.shared.glasses.storeKeptCopies
import com.moyoung.glasses.CRPBleClient
import com.moyoung.glasses.conn.CRPBleConnection
import com.moyoung.glasses.conn.CRPBleDevice
import com.moyoung.glasses.conn.callback.CRPCommandCallback
import com.moyoung.glasses.conn.listener.CRPAiDialogueListener
import com.moyoung.glasses.conn.listener.CRPBleConnectionStateListener
import com.moyoung.glasses.conn.listener.CRPWifiChangeListener
import com.moyoung.glasses.conn.protos.FlowStatus
import com.moyoung.glasses.conn.protos.TakePhoto
import com.moyoung.glasses.conn.protos.VersionInfo
import com.moyoung.glasses.conn.type.CRPWifiType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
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
import java.util.concurrent.ConcurrentHashMap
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
    /** The glasses' own switches; null until they told. */
    val wearingDetectionEnabled: Boolean? = null,
    val voiceWakeUpEnabled: Boolean? = null,
    /** The versions of both chips, once asked for. */
    val versions: String? = null,
    val lastError: String? = null,
)

data class MoyoungWifiCredentials(
    val ssid: String,
    val password: String,
)

/** The Wi-Fi name and password the glasses open for this phone. */
fun moyoungWifi(context: Context): MoyoungWifiCredentials {
    val prefs = MediaPrefs.MoyoungW620
    val password = MoyoungWifi.password(prefs.fileWifiPassword[context])
    prefs.fileWifiPassword[context] = password
    return MoyoungWifiCredentials(ssid = prefs.fileWifiSsid[context], password = password)
}

/** The glasses did not open their Wi-Fi. */
class MoyoungWifiRefusedException(val refusal: MoyoungWifiRefusal) : IOException("The glasses did not open their Wi-Fi: $refusal")

/** The glasses listed nothing to copy. */
class MoyoungNothingNewException : IOException("Nothing new on the glasses")

/** Thin adapter around the published MoYoung Android SDK. */
class MoyoungW620Manager private constructor(context: Context) {
    companion object {
        private const val TAG = "MoyoungW620"
        private const val HEARD_WITHIN_MS = 5_000L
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

        /** Longest video when the glasses do not tell their own setting. */
        private const val DEFAULT_VIDEO_SECONDS = 15

        /** Longest sound recording; the Stop button ends it earlier. */
        private const val MAX_AUDIO_SECONDS = 3_600

        @Volatile
        private var instance: MoyoungW620Manager? = null

        fun getInstance(context: Context): MoyoungW620Manager =
            instance ?: synchronized(this) {
                instance ?: MoyoungW620Manager(context.applicationContext).also { instance = it }
            }
    }

    private data class WifiStateEvent(val type: CRPWifiType, val state: Int)

    private val appContext = context.applicationContext
    private val client = CRPBleClient.create(appContext)
    private val mediaMutex = Mutex()
    private val wifiStateEvents = MutableSharedFlow<WifiStateEvent>(extraBufferCapacity = 8)
    private val wifiConnectionEvents = MutableSharedFlow<Boolean>(extraBufferCapacity = 8)
    private val liveUrls = MutableSharedFlow<String>(extraBufferCapacity = 1)
    private val _state = MutableStateFlow(MoyoungW620State())

    @Volatile
    private var countAnswer: CompletableDeferred<Int>? = null

    @Volatile
    private var aiPhotoAnswer: CompletableDeferred<ByteArray>? = null
    private val http by lazy {
        OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build()
    }

    private val _voiceWakes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** The wearer said the wake word: the glasses now send their microphone. */
    val voiceWakes: SharedFlow<Unit> = _voiceWakes.asSharedFlow()

    @Volatile
    private var dialogueOpen = false

    /** When the wake word or the last audio block arrived. */
    @Volatile
    private var heardAt = 0L

    /**
     * True while the glasses send their microphone. They stop 10 s after the wake word unless told to start, but
     * close the dialogue only 30 s after it, so silence ends it here: longer than the pause while a photo transfers.
     */
    val isHearing: Boolean get() = dialogueOpen && SystemClock.elapsedRealtime() - heardAt < HEARD_WITHIN_MS

    @Volatile
    private var voiceListener: ((ByteArray) -> Unit)? = null

    /** True while something records the wake word's dialogue. */
    val isVoiceRecorded: Boolean get() = voiceListener != null

    /** Who hears the glasses' microphone stream, by owner. */
    private val microphoneListeners = ConcurrentHashMap<String, (ByteArray) -> Unit>()

    @Volatile
    private var liveViewOpen = false

    private var device: CRPBleDevice? = null
    private var connection: CRPBleConnection? = null

    val state: StateFlow<MoyoungW620State> = _state.asStateFlow()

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
            installListeners(nextConnection)
            if (nextDevice.isConnected) onConnected(nextConnection)
        } catch (error: Throwable) {
            updateError("MoYoung connection failed: ${error.message}")
        }
    }

    fun disconnect() {
        // Before the link goes: the preview's own cleanup runs too late to reach the glasses.
        if (liveViewOpen) closeLiveView()
        runCatching { connection?.disableWifi() }
        if (microphoneListeners.isNotEmpty()) runCatching { connection?.stopTranslation() }
        runCatching { device?.disconnect() }
        device = null
        connection = null
        dialogueOpen = false
        microphoneListeners.clear()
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

    /** The Opus blocks of the dialogue the wake word opened, on the Bluetooth thread. */
    fun listenToVoice(listener: (ByteArray) -> Unit) {
        voiceListener = listener
        // The official app's "start": the glasses then send 10 s more from now.
        connectedOrNull()?.sendAIDialogueState(FlowStatus.FlowStatusType.FlowStatusStart)
    }

    /** Stops the glasses' microphone. */
    fun endVoice() {
        voiceListener = null
        if (!dialogueOpen) return
        dialogueOpen = false
        // The glasses reply by closing the dialogue.
        connectedOrNull()?.sendAIDialogueState(FlowStatus.FlowStatusType.FlowStatusComplete)
    }

    /**
     * The glasses' microphone without their wake word: the Opus blocks of the SDK's "translation" stream, which runs
     * from the first [owner] that opens it until the last one closes it. False when not connected.
     */
    @Synchronized
    fun openMicrophone(owner: String, listener: (ByteArray) -> Unit): Boolean {
        val active = connectedOrNull() ?: return false
        val first = microphoneListeners.isEmpty()
        microphoneListeners[owner] = listener
        if (!first) return true
        active.setTranslationListener { block -> microphoneListeners.values.forEach { it(block) } }
        active.startTranslation(object : CRPCommandCallback {
            override fun onSuccess() = Unit
            override fun onFailure(code: Int) { Log.w(TAG, "The glasses refused their microphone: $code") }
        })
        return true
    }

    /** [listener] is what [owner] opened with: a later one under the same owner keeps the stream. */
    @Synchronized
    fun closeMicrophone(owner: String, listener: (ByteArray) -> Unit) {
        if (microphoneListeners.remove(owner, listener) && microphoneListeners.isEmpty()) {
            connectedOrNull()?.stopTranslation()
        }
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
            // Right away the glasses would still say that they record.
            delay(2_000L)
            active.queryFeatureActiveState()
            return true
        }
        val seconds = answerOf<Int> { answer -> active.queryVideoConfig { answer.complete(it.maxDuration) } }
        val started = accepted { active.startVideo(seconds?.takeIf { it > 0 } ?: DEFAULT_VIDEO_SECONDS, it) }
        if (started) _state.value = _state.value.copy(isVideoRecording = true)
        return started
    }

    /** Starts or stops a sound recording on the glasses. False when they refused; null when not connected. */
    suspend fun toggleAudio(): Boolean? {
        val active = connectedOrNull() ?: return null
        if (_state.value.isAudioRecording) {
            active.stopAudio()
            _state.value = _state.value.copy(isAudioRecording = false)
            delay(2_000L)
            active.queryFeatureActiveState()
            return true
        }
        val started = accepted { active.startAudio(MAX_AUDIO_SECONDS, it) }
        if (started) _state.value = _state.value.copy(isAudioRecording = true)
        return started
    }

    /** Wear detection pauses the glasses while they are not worn. */
    fun setWearingDetection(enabled: Boolean) {
        val active = connectedOrNull() ?: return
        active.sendWearCheckState(enabled)
        queryWearingDetection(active)
    }

    /** The glasses restart when their wake word is switched. */
    fun setVoiceWakeUp(enabled: Boolean) {
        val active = connectedOrNull() ?: return
        active.sendVoiceWakeUpState(enabled)
        _state.value = _state.value.copy(voiceWakeUpEnabled = enabled)
    }

    private fun queryWearingDetection(active: CRPBleConnection) =
        active.queryWearCheckState { _state.value = _state.value.copy(wearingDetectionEnabled = it) }

    private suspend fun accepted(send: (CRPCommandCallback) -> Unit): Boolean = answerOf<Boolean> { answer ->
        send(object : CRPCommandCallback {
            override fun onSuccess() { answer.complete(true) }
            override fun onFailure(code: Int) {
                Log.w(TAG, "The glasses refused the recording: $code")
                answer.complete(false)
            }
        })
    } == true

    /** Reads the versions of both chips into [state]; null when not connected or without an answer. */
    suspend fun readVersions(): String? {
        val active = connectedOrNull() ?: return null
        suspend fun version(type: VersionInfo.VersionType) =
            answerOf<String> { answer -> active.queryDeviceVersion(type) { answer.complete(it.ver) } }
        val firmware = version(VersionInfo.VersionType.VerFirmware) ?: return null
        val camera = version(VersionInfo.VersionType.VerFirmware1)
        val text = "Firmware: $firmware" + camera?.takeIf { it.isNotBlank() }?.let { "\nCamera: $it" }.orEmpty()
        _state.value = _state.value.copy(versions = text)
        return text
    }

    /** False when not connected. */
    fun syncTime(): Boolean = connectedOrNull()?.let { it.syncTime(); true } ?: false

    /** A photo for the assistant over Bluetooth, under the camera lease all glasses share. */
    suspend fun capturePhotoForAi(): ByteArray = GlassesPhotoCapture.withCapture(DeviceClass.MOYOUNG_W620) {
        val active = connectedOrNull() ?: throw IOException("Connect MoYoung / W620 glasses first")
        val answer = CompletableDeferred<ByteArray>().also { aiPhotoAnswer = it }
        try {
            active.takePhoto(TakePhoto.PhotoMode.ModeAIRecognition)
            val jpeg = withTimeoutOrNull(AI_PHOTO_TIMEOUT_MS) { answer.await() }
                ?: throw IOException("The glasses did not send a photo")
            GlassesPhotoValidation.requireJpeg(jpeg)
        } finally {
            aiPhotoAnswer = null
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
            joinWifi(activeConnection, CRPWifiType.FILE, wifiCredentials)

            val baseUrl = com.moyoung.x.e.c().a() ?: throw MoyoungWifiRefusedException(MoyoungWifiRefusal.NOT_STARTED)
            MoyoungMediaTransfer(syncFolders(store, onProgress).phone(folder), ::isPhoto).run(baseUrl, mediaConfig(baseUrl), ::isMedia)
        } finally {
            runCatching { activeConnection.disableWifi() }
        }
    }

    /** Has the glasses open their Wi-Fi for [type], then joins it. */
    private suspend fun joinWifi(active: CRPBleConnection, type: CRPWifiType, credentials: MoyoungWifiCredentials) =
        coroutineScope {
            val wifiReady = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeoutOrNull(WIFI_READY_TIMEOUT_MS) {
                    wifiStateEvents.filter { it.type == type }.first().state
                }
            }
            active.enableWifi(type, credentials.ssid, credentials.password)
            refusal(wifiReady.await())?.let { throw MoyoungWifiRefusedException(it) }

            // The SDK example waits for the glasses' Wi-Fi to settle before requesting Android's join prompt.
            delay(5_000L)
            val wifiConnected = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeoutOrNull(WIFI_CONNECTION_TIMEOUT_MS) {
                    wifiConnectionEvents.filter { it }.first()
                }
            }
            active.connectWifi()
            wifiConnected.await() ?: throw IOException("Could not join the glasses' Wi-Fi")
        }

    /** Turns on the glasses' camera on their own Wi-Fi and returns the RTSP address to play. */
    suspend fun openLiveView(credentials: MoyoungWifiCredentials): String = coroutineScope {
        val active = connectedOrNull() ?: throw IOException("Connect MoYoung / W620 glasses first")
        val url = async(start = CoroutineStart.UNDISPATCHED) { liveUrls.first() }
        liveViewOpen = true
        joinWifi(active, CRPWifiType.LIVE, credentials)
        // The SDK adds a slash that the glasses answer with "404 Stream Not Found".
        val address = withTimeoutOrNull(WIFI_CONNECTION_TIMEOUT_MS) { url.await() }
        address?.trimEnd('/') ?: throw IOException("The glasses gave no live video address")
    }

    fun closeLiveView() {
        liveViewOpen = false
        runCatching { connection?.stopLive() }
        runCatching { connection?.disableWifi() }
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
                    dialogueOpen = false
                    microphoneListeners.clear()
                    liveViewOpen = false
                    GlassesPhotoCapture.invalidate(DeviceClass.MOYOUNG_W620)
                    _state.value = _state.value.copy(
                        connectionLabel = "MoYoung / W620 disconnected",
                        protocolState = "DISCONNECTED",
                        isVideoRecording = false,
                        isAudioRecording = false,
                        wearingDetectionEnabled = null,
                        voiceWakeUpEnabled = null,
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
            // Left on by a run of the app that ended while recording.
            if (status.simuInterpretation && microphoneListeners.isEmpty()) activeConnection.stopTranslation()
            _state.value = _state.value.copy(
                isVideoRecording = status.videoRecording,
                isAudioRecording = status.audioRecording,
            )
        }
        // The SDK passes the voice to com.jieli.jl_audio_decode.opus.OpusManager, CyanBridge's stand-in.
        activeConnection.setAiDialogueListener(object : CRPAiDialogueListener {
            override fun onDialogueStart() {
                Log.i(TAG, "Wake word: the glasses send their microphone")
                dialogueOpen = true
                heardAt = SystemClock.elapsedRealtime()
                _voiceWakes.tryEmit(Unit)
                // Without the main screen (its collector is gone): the background question path; no-op otherwise.
                GlassesButtonQuestions.onWake(appContext, DeviceClass.MOYOUNG_W620, "moyoung") {
                    MoyoungQuestionPhoto { this@MoyoungW620Manager }
                }
            }

            override fun onDialogueAudioChange(data: ByteArray) {
                heardAt = SystemClock.elapsedRealtime()
                voiceListener?.invoke(data)
            }

            override fun onDialogueImageChange(file: File) = onAiPhoto(file)

            override fun onDialogueStop(cancelled: Boolean) {
                Log.i(TAG, "The glasses ended their microphone (cancelled=$cancelled)")
                dialogueOpen = false
            }
        })
        activeConnection.setWifiListener(object : CRPWifiChangeListener {
            override fun onWifiStateChange(type: CRPWifiType, state: Int) {
                Log.i(TAG, "Wi-Fi state type=$type state=$state")
                wifiStateEvents.tryEmit(WifiStateEvent(type, state))
            }

            override fun onWifiConnectionStateChanged(connected: Boolean) {
                Log.i(TAG, "Wi-Fi connected=$connected")
                wifiConnectionEvents.tryEmit(connected)
            }

            override fun onLiveUrlChanged(url: String?) {
                Log.d(TAG, "SDK media/live base URL=${url.orEmpty()}")
                if (url?.startsWith("rtsp://") == true) liveUrls.tryEmit(url)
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
        activeConnection.queryVoiceWakeUpState { _state.value = _state.value.copy(voiceWakeUpEnabled = it) }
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

    private fun isMedia(name: String) = isPhoto(name) || extension(name) in setOf("mp4", "mov", "m4v", "opus", "ogg", "wav")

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
