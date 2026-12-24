package com.fersaiyan.cyanbridge.bench

import android.annotation.SuppressLint
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.util.Log
import com.fersaiyan.cyanbridge.R
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueLivePreviewManager
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsLivePreviewManager
import com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager
import com.fersaiyan.cyanbridge.media.rtsp.GlassesLiveConnection
import com.fersaiyan.cyanbridge.shared.media.video.LiveVideoUser
import com.fersaiyan.cyanbridge.media.rtsp.GlassesRtspRelay
import com.fersaiyan.cyanbridge.media.rtsp.LibVlcLivePreviewManager
import com.fersaiyan.cyanbridge.media.rtsp.LiveVideoQuality
import com.fersaiyan.cyanbridge.media.rtsp.RtspDebugFlags
import com.fersaiyan.cyanbridge.ota.LivePreviewManager
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSession
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionCoordinator
import com.fersaiyan.cyanbridge.shared.glasses.GlassesSessionLease
import com.fersaiyan.cyanbridge.shared.media.rtsp.LiveVideoProfile
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Debug builds only: measures the glasses' Bluetooth voice link and Wi-Fi video link at a given position. A script on
 * the PC (~/tools/radio-bench) drives it over adb and reads the results from logcat (tag RadioBench, one JSON object
 * per line). The voice test plays a known signal to the glasses' own speaker and records it back from their microphone,
 * so the level does not depend on the distance; every dropout of the round trip is in the recording.
 */
internal object RadioBench {
    data class Screen(val title: String = "Radio bench", val detail: String = "Waiting for the PC", val canContinue: Boolean = false)

    val screen = MutableStateFlow(Screen())
    private const val TAG = "RadioBench"
    private const val RATE = 16_000
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val voiceLock = Mutex()
    private var stream: Stream? = null
    private var rssiJob: Job? = null
    private var rssiGatt: BluetoothGatt? = null

    fun handle(context: Context, extras: Bundle) {
        val app = context.applicationContext
        when (val cmd = extras.getString("cmd")) {
            "show" -> screen.value = Screen(extras.getString("title").orEmpty(), extras.getString("detail").orEmpty(), extras.getBoolean("wait"))
            "stream_start" -> startStream(app, extras.getString("url"))
            "stream_stop" -> stream?.stop()
            "throttle" -> {
                RtspDebugFlags.benchThrottleKbps = extras.getInt("kbps", 0)
                log("throttle", "kbps" to RtspDebugFlags.benchThrottleKbps)
            }
            "quality" -> {
                val profile = LiveVideoProfile.decode(extras.getString("profile"))
                LiveVideoQuality.select(app, profile)
                log("quality", "profile" to (profile?.encode() ?: "default"))
            }
            "voice" -> scope.launch {
                val label = extras.getString("label") ?: "voice"
                voiceLock.withLock {
                    runCatching { measureVoice(app, label, extras.getInt("seconds", 15), extras.getBoolean("play", true), extras.getBoolean("phone", false)) }
                        .onFailure { log("voice_failed", "label" to label, "error" to it.toString()) }
                }
            }
            "rssi" -> readRssi(app, extras.getBoolean("on", true))
            "state" -> logState(app)
            else -> log("error", "message" to "unknown command $cmd")
        }
    }

    fun onContinue() {
        screen.value = screen.value.copy(canContinue = false)
        log("continue")
    }

    fun log(event: String, vararg values: Pair<String, Any?>) {
        Log.i(TAG, JSONObject().put("event", event).apply { values.forEach { (k, v) -> put(k, v ?: JSONObject.NULL) } }.toString())
    }

    private fun openHandles(): Int = File("/proc/self/fd").list()?.size ?: -1

    private fun logState(context: Context) {
        val audio = context.getSystemService(AudioManager::class.java)
        log(
            "state",
            "glasses" to DeviceProfileStore.selectedClass(context).name,
            "phone" to "${Build.MANUFACTURER} ${Build.MODEL}",
            "android" to Build.VERSION.SDK_INT,
            "voice_devices" to audio.availableCommunicationDevices.joinToString { "${it.type}:${it.productName}" },
            "ble" to connectedGlassesNames(context).joinToString(),
            "streaming" to (stream != null),
            "handles" to openHandles(),
        )
    }

    // --- Wi-Fi video -------------------------------------------------------------------------------------------------

    private class Stream(val lease: GlassesSessionLease, val stop: () -> Unit)

    private fun startStream(context: Context, url: String?) {
        if (stream != null) return log("stream", "state" to "already running")
        val lease = GlassesSessionCoordinator.tryAcquireLease(GlassesSession.LIVE_PREVIEW)
            ?: return log("stream", "state" to "busy", "session" to GlassesSessionCoordinator.currentSession()?.label)
        RtspDebugFlags.bench = true
        val frames = AtomicInteger()
        var watcher: Job? = null
        val finished = {
            watcher?.cancel()
            GlassesSessionCoordinator.release(lease)
            stream = null
            RtspDebugFlags.bench = false
            RtspDebugFlags.benchThrottleKbps = 0
            log("stream", "state" to "stopped")
        }
        fun watch(label: () -> Pair<String, String>) = scope.launch {
            var last = ""
            while (isActive) {
                val (state, detail) = label()
                if (state != last) log("stream", "state" to state, "detail" to detail)
                last = state
                // VLC cannot open a stream once the process holds more than 1024 file handles.
                log("frames", "fps" to frames.getAndSet(0), "handles" to openHandles())
                delay(1_000)
            }
        }
        val glasses = DeviceProfileStore.selectedClass(context)
        if (url == null && glasses == DeviceClass.HEY_CYAN) {
            val manager = LivePreviewManager(context)
            stream = Stream(lease, manager::stop)
            // The quality card sets what the bench measures.
            manager.startFrames({ frames.incrementAndGet(); it.recycle() }, LiveVideoUser.PREVIEW) { finished(); manager.release() }
            watcher = watch { manager.uiState.value.let { it.stateLabel to it.detail } }
            return
        }
        val manager: LibVlcLivePreviewManager = when {
            url != null -> LibVlcLivePreviewManager(context, UrlConnection(url), "Test stream", TAG, lowLatency = true)
            glasses == DeviceClass.EYEVUE -> EyevueLivePreviewManager(context, EyevueManager.getInstance(context))
            glasses == DeviceClass.TUNEBUDS -> TuneBudsLivePreviewManager(context, TuneBudsManager.getInstance(context))
            else -> {
                finished()
                return log("stream", "state" to "unsupported", "glasses" to glasses.name)
            }
        }
        stream = Stream(lease, manager::stop)
        manager.startFrames({ frames.incrementAndGet(); it.recycle() }) { finished() }
        watcher = watch { manager.uiState.value.let { it.stateLabel to it.detail } }
    }

    /** A camera server at a plain RTSP URL through the app's relay (the emulated camera firmware). */
    private class UrlConnection(url: String) : GlassesLiveConnection {
        private val uri = URI(url)
        private var relay: GlassesRtspRelay? = null
        override suspend fun open(onStatus: (String, String) -> Unit): String {
            relay = GlassesRtspRelay(uri.host, uri.port, streamPath = uri.path, upstreamPlayRange = null,
                log = { Log.i("LivePreview", "[RTSP relay] $it") }, videoOnly = true).also { it.startWhenPortFree() }
            return GlassesRtspRelay.URL
        }
        override suspend fun close() { relay?.stop() }
    }

    // --- Bluetooth voice ---------------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private suspend fun measureVoice(context: Context, label: String, seconds: Int, play: Boolean, phoneAudio: Boolean) {
        val audio = context.getSystemService(AudioManager::class.java)
        val previousMode = audio.mode
        val names = connectedGlassesNames(context)
        val device = audio.availableCommunicationDevices.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            .let { all -> all.firstOrNull { d -> names.any { it.equals(d.productName?.toString(), ignoreCase = true) } } ?: all.singleOrNull() }
        if (device == null && !phoneAudio) return log("voice_failed", "label" to label, "error" to "no single Bluetooth headset; connected: $names")
        var recorder: AudioRecord? = null
        var player: AudioTrack? = null
        try {
            val openedAt = System.currentTimeMillis()
            if (device != null && !phoneAudio) {
                audio.mode = AudioManager.MODE_IN_COMMUNICATION
                if (!audio.setCommunicationDevice(device)) return log("voice_failed", "label" to label, "error" to "route refused")
                while (audio.communicationDevice?.id != device.id) {
                    if (System.currentTimeMillis() - openedAt > 8_000) return log("voice_failed", "label" to label, "error" to "voice link timeout")
                    delay(50)
                }
            }
            val bytes = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(6_400)
            // VOICE_RECOGNITION: no echo canceller, which would remove the test signal.
            recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bytes * 4)
            if (device != null && !phoneAudio) {
                audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && it.address == device.address }
                    ?.let(recorder::setPreferredDevice)
            }
            if (play) player = referencePlayer(context)
            recorder.startRecording()
            player?.play()
            delay(1_200) // Voice link and glasses microphone settle.
            val routed = recorder.routedDevice?.let { "${it.type}:${it.productName}" }
            log("voice_start", "label" to label, "route" to routed, "open_ms" to System.currentTimeMillis() - openedAt,
                "volume" to audio.getStreamVolume(AudioManager.STREAM_VOICE_CALL))
            val pcm = withContext(Dispatchers.IO) {
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(bytes)
                val wanted = seconds * RATE * 2
                while (out.size() < wanted) {
                    val n = recorder.read(buffer, 0, minOf(buffer.size, wanted - out.size()))
                    if (n <= 0) break
                    out.write(buffer, 0, n)
                }
                out.toByteArray()
            }
            val file = File(context.getExternalFilesDir("bench"), "$label.wav")
            withContext(Dispatchers.IO) { file.writeBytes(wavHeader(pcm.size) + pcm) }
            log("voice_done", "label" to label, "file" to file.absolutePath, "bytes" to pcm.size)
        } finally {
            runCatching { recorder?.stop() }
            recorder?.release()
            runCatching { player?.stop() }
            player?.release()
            audio.clearCommunicationDevice()
            audio.mode = previousMode
        }
    }

    private fun referencePlayer(context: Context): AudioTrack {
        val pcm = context.resources.openRawResource(R.raw.radio_bench_ref).use { it.readBytes() }.drop(44).toByteArray()
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size).build()
            .apply { write(pcm, 0, pcm.size); setLoopPoints(0, pcm.size / 2, -1) }
    }

    private fun wavHeader(size: Int): ByteArray = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
        .putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16).put("data".toByteArray()).putInt(size).array()

    // --- Bluetooth signal strength -----------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    private fun connectedGlassesNames(context: Context): List<String> =
        context.getSystemService(BluetoothManager::class.java).getConnectedDevices(BluetoothProfile.GATT).mapNotNull { it.name }

    /** What the phone hears from the glasses over Bluetooth LE, twice a second. Uses the connection the app already has. */
    @SuppressLint("MissingPermission")
    private fun readRssi(context: Context, on: Boolean) {
        rssiJob?.cancel()
        rssiGatt?.close()
        rssiGatt = null
        if (!on) return
        val device = context.getSystemService(BluetoothManager::class.java).getConnectedDevices(BluetoothProfile.GATT).firstOrNull()
            ?: return log("rssi", "error" to "no Bluetooth LE glasses connected")
        val gatt = device.connectGatt(context, false, object : BluetoothGattCallback() {
            override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) = log("rssi", "dbm" to rssi, "status" to status)
        }) ?: return
        rssiGatt = gatt
        rssiJob = scope.launch {
            delay(500)
            while (isActive) {
                gatt.readRemoteRssi()
                delay(500)
            }
        }
    }
}
