package com.fersaiyan.cyanbridge.ai.live

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveProtocol.INPUT_SAMPLE_RATE_HZ
import com.fersaiyan.cyanbridge.ai.live.GeminiLiveProtocol.OUTPUT_SAMPLE_RATE_HZ
import com.fersaiyan.cyanbridge.audio.AudioFocusChange
import com.fersaiyan.cyanbridge.audio.AudioSessionCoordinator
import com.fersaiyan.cyanbridge.audio.AudioSessionGrant
import com.fersaiyan.cyanbridge.audio.AudioSessionHandle
import com.fersaiyan.cyanbridge.audio.AudioSessionListener
import com.fersaiyan.cyanbridge.audio.PcmRecorder
import com.fersaiyan.cyanbridge.audio.TtsSpeaker
import com.fersaiyan.cyanbridge.devices.DeviceProfileStore
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueBleMicrophone
import com.fersaiyan.cyanbridge.devices.heycyan.HeyCyanBleMicrophone
import com.fersaiyan.cyanbridge.audio.VendorPcmMicrophone
import com.fersaiyan.cyanbridge.shared.devices.DeviceClass
import com.fersaiyan.cyanbridge.devices.eyevue.EyevueManager
import com.fersaiyan.cyanbridge.devices.mentra.MentraLiveManager
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungMicrophone
import com.fersaiyan.cyanbridge.devices.moyoung.MoyoungW620Manager
import com.fersaiyan.cyanbridge.shared.audio.AudioRoutePolicy
import com.fersaiyan.cyanbridge.shared.audio.AudioRoutePreference
import com.fersaiyan.cyanbridge.shared.audio.AudioSessionRequest
import com.fersaiyan.cyanbridge.shared.devices.GlassesFamilyProfiles
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Gemini Live audio I/O: microphone capture (phone AudioRecord, Mentra SDK PCM or EyeVue's BLE
 * Opus stream, see [GeminiLiveInputRoute]), model speech
 * playback, and the Live [AudioSessionRequest.Conversation] session that owns communication
 * routing, audio focus and the microphone slot. Session decisions stay in [GeminiLiveClient];
 * this component reports back only through the constructor callbacks.
 *
 * A spoken prompt (approval, voice question) suspends the conversation like a transient focus
 * loss: [onFocusLostTransiently] pauses capture and [onFocusGained] resumes it afterwards.
 */
internal class GeminiLiveAudioIo(
    context: Context,
    private val scope: CoroutineScope,
    private val onFocusLost: () -> Unit,
    private val onFocusLostTransiently: () -> Unit,
    private val onFocusGained: () -> Unit,
    private val onRouteChanged: () -> Unit,
    private val onCaptureError: (String) -> Unit,
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** True while microphone input should be forwarded to Gemini. */
    val captureEnabled = AtomicBoolean(false)

    /** True while the Mentra SDK microphone is the PCM source. */
    @Volatile var mentraMicActive = false
        private set

    /** True while EyeVue's BLE Opus microphone is (or is becoming) the PCM source. */
    @Volatile var glassesMicActive = false
        private set
    private var glassesMic: VendorPcmMicrophone? = null
    private var glassesMicJob: Job? = null

    /**
     * EyeVue's BLE microphone has no echo canceller and the reply plays over A2DP: Gemini's voice
     * is kept out of the microphone stream while it plays ([PlaybackEchoGate]).
     */
    val echoGate = PlaybackEchoGate(SystemClock::elapsedRealtime)

    /** Usage of the current [playback] track (voice communication on SCO, media on A2DP). */
    private var playbackUsage = AudioAttributes.USAGE_VOICE_COMMUNICATION
    private var playbackIdleJob: Job? = null

    private var recorder: PcmRecorder? = null
    private var recorderJob: Job? = null
    private var playback: AudioTrack? = null

    @Volatile
    private var session: AudioSessionHandle? = null
    @Volatile private var liveAudioRouteConfigured = false
    @Volatile private var routeOnBluetooth = false

    private val sessionListener = object : AudioSessionListener {
        override fun onSuspended() {
            Log.i(TAG, "Live microphone suspended for another audio session")
            onFocusLostTransiently()
        }

        override fun onResumed() {
            Log.i(TAG, "Live microphone available again")
            onFocusGained()
        }

        override fun onEnded() = onFocusLost()
    }

    private fun onFocusChange(change: AudioFocusChange) = when (change) {
        AudioFocusChange.LOST -> onFocusLost()
        AudioFocusChange.LOST_TRANSIENTLY -> onFocusLostTransiently()
        AudioFocusChange.GAINED -> onFocusGained()
    }

    /** False while another audio session holds the microphone (capture must wait). */
    val microphoneAvailable: Boolean get() = session?.isActive == true

    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = onRouteChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = onRouteChanged()
    }

    fun registerDeviceCallback() {
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
    }

    fun unregisterDeviceCallback() {
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
    }

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun deviceAudio() = GlassesFamilyProfiles.forClass(DeviceProfileStore.selectedClass(appContext)).audio

    /** True when the selected glasses stream microphone PCM through their SDK (Mentra Live). */
    fun usesVendorPcmInput(): Boolean =
        AudioRoutePolicy.forDevice(AudioRoutePreference.COMMUNICATION_BLUETOOTH_PREFERRED, deviceAudio()) ==
            AudioRoutePreference.DEVICE_SDK

    /** Where Live takes its microphone from now (the vision mode decides for EyeVue). */
    /** Debug builds only: `adb shell setprop debug.cyanbridge.live_mic ble|sco` forces the Live microphone. */
    private fun liveMicOverride(): String {
        if (!com.fersaiyan.cyanbridge.BuildConfig.DEBUG) return ""
        return runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.live_mic"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("")
    }

    /** The image mode the audio session opened with: it picked the route, so a change waits for the next session. */
    @Volatile private var sessionImageMode: Int? = null

    fun inputRoute(): GeminiLiveInput {
        val deviceClass = DeviceProfileStore.selectedClass(appContext)
        val route = GeminiLiveInputRoute.select(
            deviceClass,
            sessionImageMode ?: GeminiLiveVisionPreferences.imageDelaySeconds(appContext),
            vendorPcm = usesVendorPcmInput(),
            override = liveMicOverride(),
        )
        val connected = when (deviceClass) {
            DeviceClass.EYEVUE -> EyevueManager.instanceOrNull()?.isConnected() == true
            DeviceClass.HEY_CYAN -> com.oudmon.ble.base.bluetooth.BleOperateManager.getInstance().isConnected
            DeviceClass.TUNEBUDS -> com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager.getInstance(appContext).isConnected()
            DeviceClass.MOYOUNG_W620 -> MoyoungW620Manager.getInstance(appContext).isConnected()
            else -> false
        }
        val chosen = if (route == GeminiLiveInput.GLASSES_BLE_MIC && !connected) GeminiLiveInput.PHONE_HEADSET else route
        Log.i(TAG, "Live input route=$chosen class=$deviceClass")
        return chosen
    }

    /**
     * EyeVue's BLE Opus microphone as the ONLY input: no SCO and no AudioRecord, so the radio stays
     * free for per-turn AI photos. The reply plays as media (A2DP). When no 0x46 frame arrives
     * within a second, [onUnavailable] runs so the caller can fall back to the headset route.
     */
    fun startGlassesMicInput(onPcm: (ByteArray) -> Unit, onUnavailable: () -> Unit) {
        val microphone: VendorPcmMicrophone = when (DeviceProfileStore.selectedClass(appContext)) {
            DeviceClass.HEY_CYAN -> HeyCyanBleMicrophone()
            DeviceClass.TUNEBUDS -> com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsSppMicrophone(
                com.fersaiyan.cyanbridge.devices.tunebuds.TuneBudsManager.getInstance(appContext),
            )
            DeviceClass.MOYOUNG_W620 -> MoyoungMicrophone(MoyoungW620Manager.getInstance(appContext))
            else -> EyevueBleMicrophone(EyevueManager.instanceOrNull() ?: return onUnavailable())
        }
        glassesMicOpened = kotlinx.coroutines.CompletableDeferred()
        startPlayback(AudioAttributes.USAGE_MEDIA)
        glassesMic = microphone
        glassesMicActive = true
        glassesMicJob = scope.launch {
            try {
                microphone.open(EYEVUE_OWNER, onPcm)
                glassesMicOpened?.complete(true)
                Log.i(TAG, "Live input: glasses BLE Opus microphone (no SCO); reply audio over A2DP")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                glassesMicOpened?.complete(false)
                Log.w(TAG, "Glasses BLE microphone unavailable (${error.message}); Live falls back to the headset (SCO) route")
                microphone.close(EYEVUE_OWNER)
                if (glassesMic === microphone) {
                    glassesMic = null
                    glassesMicActive = false
                    onUnavailable()
                }
            }
        }
    }

    /** Completes when the glasses mic streams (true) or failed (false); null before it was started. */
    @Volatile var glassesMicOpened: kotlinx.coroutines.CompletableDeferred<Boolean>? = null

    fun stopGlassesMicInput() {
        glassesMicJob?.cancel()
        glassesMicJob = null
        glassesMic?.close(EYEVUE_OWNER)
        glassesMic = null
        glassesMicActive = false
    }

    /**
     * Waits (up to [maxMs]) until a cue would play where Gemini's replies do, and returns the attributes for it. A
     * cue spoken before the headset (SCO) route is up plays on the phone, or loses its first words.
     */
    suspend fun awaitReplyAudio(maxMs: Long): AudioAttributes = withContext(Dispatchers.Default) {
        val onCallRoute = inputRoute() == GeminiLiveInput.PHONE_HEADSET && withTimeoutOrNull(maxMs) {
            while (!callRouteReady()) delay(50)
            if (routeOnBluetooth) delay(SCO_SETTLE_MS)
            true
        } == true
        if (onCallRoute) TtsSpeaker.VOICE_COMMUNICATION_SPEECH else MEDIA_SPEECH
    }

    private fun callRouteReady(): Boolean = liveAudioRouteConfigured && (
        !routeOnBluetooth || Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            audioManager.communicationDevice?.type in setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)
        )

    /** Queued reply audio left to play; negative once it has run out. */
    fun playbackRemainingMs(): Long = echoGate.playbackEndsAt() - SystemClock.elapsedRealtime()

    /** Waits (up to [maxMs]) until queued reply audio has played out, before a per-turn photo. */
    suspend fun awaitPlaybackDrained(maxMs: Long) {
        val wait = (echoGate.playbackEndsAt() - SystemClock.elapsedRealtime()).coerceIn(0, maxMs)
        if (wait > 0) {
            Log.i(TAG, "Per-turn photo waits $wait ms for the reply audio to finish")
            delay(wait)
        }
    }

    /**
     * Uses Mentra SDK PCM as the ONLY input. SCO and a second AudioRecord can duplicate audio
     * and force output away from Mentra's Bluetooth media profile.
     */
    fun startMentraInput(onPcm: (ByteArray) -> Unit) {
        val manager = MentraLiveManager.getInstance(appContext)
        if (!manager.connected || !manager.ready) {
            captureEnabled.set(false)
            onCaptureError("Mentra Live is not ready")
            return
        }
        startPlayback()
        mentraMicActive = true
        runCatching { manager.openMicrophone(TAG, onPcm) }.onFailure { error ->
            runCatching { manager.closeMicrophone(TAG) }
            mentraMicActive = false
            captureEnabled.set(false)
            onCaptureError(error.message ?: "Mentra microphone failed")
        }
    }

    /**
     * Mute the headset mic while Gemini's reply plays: HeyCyan's headset link has no working echo
     * cancellation, so Gemini heard itself and answered its own voice (field test 2026-12-01).
     * MoYoung's phone microphone is gated like their glasses microphone: media replies give it no echo reference.
     * Debug builds: `debug.cyanbridge.live_echo_gate` = 1 forces it on, 0 off.
     */
    fun headsetEchoGate(): Boolean {
        val override = if (com.fersaiyan.cyanbridge.BuildConfig.DEBUG) runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.live_echo_gate"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("") else ""
        return when (override) {
            "1" -> true
            "0" -> false
            else -> DeviceProfileStore.selectedClass(appContext) == DeviceClass.HEY_CYAN || inputRoute() == GeminiLiveInput.PHONE_MIC
        }
    }

    /** Debug builds only: `adb shell setprop debug.cyanbridge.<name> 1`. */
    fun debugSwitch(name: String): Boolean {
        if (!com.fersaiyan.cyanbridge.BuildConfig.DEBUG) return false
        return runCatching {
            Runtime.getRuntime().exec(arrayOf("getprop", "debug.cyanbridge.$name"))
                .inputStream.bufferedReader().use { it.readText() }.trim()
        }.getOrDefault("") == "1"
    }

    /** Android's own echo canceller and noise suppressor on the Live microphone (headset route). */
    private var echoEffects: List<android.media.audiofx.AudioEffect> = emptyList()

    private fun attachEchoCanceller(sessionId: Int) {
        echoEffects.forEach { runCatching { it.release() } }
        val aec = if (android.media.audiofx.AcousticEchoCanceler.isAvailable())
            runCatching { android.media.audiofx.AcousticEchoCanceler.create(sessionId) }.getOrNull() else null
        val ns = if (android.media.audiofx.NoiseSuppressor.isAvailable())
            runCatching { android.media.audiofx.NoiseSuppressor.create(sessionId) }.getOrNull() else null
        listOfNotNull(aec, ns).forEach { runCatching { it.enabled = true } }
        echoEffects = listOfNotNull(aec, ns)
        Log.i(TAG, "Live echo canceller available=${android.media.audiofx.AcousticEchoCanceler.isAvailable()} " +
            "aec=${aec?.enabled} ns=${ns?.enabled}")
    }

    /**
     * Routes to communication audio and reads 40 ms packets while [keepRunning] and capture are on.
     * [onError] reports a microphone that could not be opened (default: the session's capture error).
     */
    @Synchronized
    fun startPhoneInput(keepRunning: () -> Boolean, onPcm: (ByteArray) -> Unit, onError: (String) -> Unit = onCaptureError) {
        configureAudioRoute()
        startPlayback(
            if (inputRoute() == GeminiLiveInput.PHONE_MIC) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION,
        )
        val owner = session
        val newRecorder = try {
            checkNotNull(owner) { "Live audio session is not open" }.openRecorder(
                source = MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                sampleRateHz = INPUT_SAMPLE_RATE_HZ,
                bufferBytes = { minBuffer -> maxOf(minBuffer, INPUT_CHUNK_BYTES * 4) },
            )
        } catch (error: PcmRecorder.OpenException) {
            captureEnabled.set(false)
            onError(
                if (error.failure == PcmRecorder.Failure.NO_BUFFER) "Microphone is unavailable"
                else "Microphone could not be initialized",
            )
            return
        } catch (error: IllegalStateException) {
            captureEnabled.set(false)
            onError("Microphone could not be initialized")
            return
        }
        if (!captureEnabled.get()) {
            // Capture was paused while the recorder opened (stopPhoneInput waits for this method).
            owner.closeRecorder(newRecorder)
            return
        }
        recorder = newRecorder
        if (debugSwitch("live_aec")) attachEchoCanceller(newRecorder.audioSessionId)
        recorderJob = scope.launch {
            val buffer = ByteArray(INPUT_CHUNK_BYTES)
            newRecorder.start()
            while (keepRunning() && captureEnabled.get()) {
                val count = newRecorder.read(buffer, 0, buffer.size, blocking = true)
                if (count > 0) {
                    val packet = if (count == buffer.size) buffer else buffer.copyOf(count)
                    onPcm(packet)
                }
            }
        }
    }

    fun stopMentraInput() {
        if (mentraMicActive) {
            mentraMicActive = false
            runCatching {
                MentraLiveManager.getInstance(appContext).apply {
                    closeMicrophone(TAG)
                    setOwnAudioPlaying(false)
                }
            }
        }
    }

    @Synchronized
    fun stopPhoneInput() {
        recorderJob?.cancel()
        recorderJob = null
        recorder?.let { active -> session?.closeRecorder(active) ?: active.close() }
        recorder = null
    }

    private fun startPlayback(usage: Int = playbackUsage) {
        if (playback != null && usage == playbackUsage) return
        if (playback != null) {
            // The input route changed (EyeVue BLE <-> SCO): rebuild so the reply follows it.
            Log.i(TAG, "Live playback usage $playbackUsage -> $usage")
            releasePlayback()
        }
        playbackUsage = usage
        val minBuffer = AudioTrack.getMinBufferSize(
            OUTPUT_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(OUTPUT_SAMPLE_RATE_HZ / 5)
        playback = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(OUTPUT_SAMPLE_RATE_HZ)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build(),
            )
            .setBufferSizeInBytes(minBuffer * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { it.play() }
    }

    /** Blocking write of 24 kHz PCM16; [onWritten] receives each successful write's byte count. */
    fun play(bytes: ByteArray, onWritten: (Int) -> Unit) {
        if (playback == null) startPlayback()
        setMentraOwnAudioPlaying(true)
        val track = playback ?: return
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
            runCatching { track.play() }
        }
        playbackIdleJob?.cancel()
        echoGate.onPlayback(bytes.size * 1_000L / (OUTPUT_SAMPLE_RATE_HZ * 2))
        var offset = 0
        while (offset < bytes.size) {
            val written = track.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_BLOCKING)
            if (written <= 0) {
                Log.w(TAG, "Live audio playback write failed result=$written remaining=${bytes.size - offset}")
                break
            }
            offset += written
            onWritten(written)
        }
    }

    /** Drops queued model speech after a server interruption; the track stays allocated. */
    fun interruptPlayback() {
        echoGate.onPlaybackFlushed()
        playback?.let { track ->
            runCatching { track.pause() }
            runCatching { track.flush() }
        }
    }

    /**
     * The reply ended: on A2DP, pause the track once it has played out, so the Bluetooth output
     * can go to standby instead of streaming silence while a per-turn photo arrives over BLE.
     */
    fun idlePlayback() {
        if (playbackUsage != AudioAttributes.USAGE_MEDIA) return
        playbackIdleJob?.cancel()
        playbackIdleJob = scope.launch {
            delay((echoGate.playbackEndsAt() - SystemClock.elapsedRealtime()).coerceAtLeast(0) + PLAYBACK_IDLE_MARGIN_MS)
            playback?.let { track -> runCatching { track.pause() } }
        }
    }

    /** Tells Mentra glasses whether app audio is playing, when the selected glasses need that signal. */
    fun setMentraOwnAudioPlaying(playing: Boolean) {
        if (AudioRoutePolicy.needsPlaybackSignal(deviceAudio())) {
            runCatching { MentraLiveManager.getInstance(appContext).setOwnAudioPlaying(playing) }
        }
    }

    fun stopPlayback() {
        setMentraOwnAudioPlaying(false)
        releasePlayback()
    }

    private fun releasePlayback() {
        playbackIdleJob?.cancel()
        playbackIdleJob = null
        playback?.let {
            runCatching { it.pause() }
            runCatching { it.flush() }
            it.release()
        }
        playback = null
    }

    private fun configureAudioRoute() {
        if (liveAudioRouteConfigured) return
        val route = session?.connectRouteNow() ?: return
        routeOnBluetooth = route.bluetoothActive
        liveAudioRouteConfigured = true
        Log.i(TAG, "Live audio route selectedBluetooth=${route.bluetoothActive} device=${route.inputDevice?.productName}")
    }

    /**
     * Opens the Live conversation session on first use and (re)asserts its audio focus. Mentra
     * input leaves phone routing alone. A session that must wait for the microphone reports
     * [microphoneAvailable] false until the blocking session ends.
     */
    fun requestAudioFocus() {
        val current = session ?: synchronized(this) {
            session ?: openSession()?.also { session = it }
        } ?: return
        current.requestFocus(::onFocusChange)
    }

    private fun openSession(): AudioSessionHandle? {
        sessionImageMode = GeminiLiveVisionPreferences.imageDelaySeconds(appContext)
        // PHONE_MIC leaves routing alone: the phone's microphone, replies on the current media output.
        val wanted = if (inputRoute() == GeminiLiveInput.PHONE_MIC) AudioRoutePreference.SYSTEM_DEFAULT
            else AudioRoutePreference.COMMUNICATION_BLUETOOTH_PREFERRED
        val route = AudioRoutePolicy.forDevice(wanted, deviceAudio())
        return when (
            val grant = AudioSessionCoordinator.open(appContext, AudioSessionRequest.Conversation(TAG, route), sessionListener)
        ) {
            is AudioSessionGrant.Granted -> grant.handle
            is AudioSessionGrant.Denied -> {
                Log.w(TAG, "Live audio session denied: ${grant.reason}")
                null
            }
        }
    }

    /** Ends the Live session: releases focus, the shared route and the microphone slot. */
    fun endSession() {
        val ended = synchronized(this) { session.also { session = null } }
        liveAudioRouteConfigured = false
        sessionImageMode = null
        ended?.close()
    }

    private companion object {
        const val TAG = "GeminiLiveClient"
        const val INPUT_CHUNK_BYTES = 1_280 // 40 ms PCM16 mono at 16 kHz; halves WS message rate vs 20 ms.
        const val EYEVUE_OWNER = "GeminiLive"
        /** Audio sent right after the headset link came up is cut off at the start. */
        const val SCO_SETTLE_MS = 300L
        val MEDIA_SPEECH: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        const val PLAYBACK_IDLE_MARGIN_MS = 500L
    }
}
