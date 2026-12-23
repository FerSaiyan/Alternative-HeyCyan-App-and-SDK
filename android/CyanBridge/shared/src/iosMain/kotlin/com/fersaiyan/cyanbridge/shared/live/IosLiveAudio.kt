package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlin.concurrent.Volatile
import kotlin.coroutines.resume
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCObjectVar
import kotlinx.cinterop.alloc
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.set
import kotlinx.cinterop.value
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.AVFAudio.AVAudioCommonFormat
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioEngineConfigurationChangeNotification
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatFloat32
import platform.AVFAudio.AVAudioPCMFormatFloat64
import platform.AVFAudio.AVAudioPCMFormatInt16
import platform.AVFAudio.AVAudioPCMFormatInt32
import platform.AVFAudio.AVAudioPlayerNode
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryAmbient
import platform.AVFAudio.AVAudioSessionCategoryOptionAllowBluetooth
import platform.AVFAudio.AVAudioSessionCategoryOptionAllowBluetoothA2DP
import platform.AVFAudio.AVAudioSessionCategoryOptionDefaultToSpeaker
import platform.AVFAudio.AVAudioSessionCategoryPlayAndRecord
import platform.AVFAudio.AVAudioSessionInterruptionNotification
import platform.AVFAudio.AVAudioSessionInterruptionTypeBegan
import platform.AVFAudio.AVAudioSessionInterruptionTypeKey
import platform.AVFAudio.AVAudioSessionMediaServicesWereResetNotification
import platform.AVFAudio.AVAudioSessionModeDefault
import platform.AVFAudio.AVAudioSessionPortBluetoothHFP
import platform.AVFAudio.AVAudioSessionPortBuiltInMic
import platform.AVFAudio.AVAudioSessionPortDescription
import platform.AVFAudio.AVAudioSessionRecordPermissionDenied
import platform.AVFAudio.AVAudioSessionRecordPermissionGranted
import platform.AVFAudio.AVAudioSessionRouteChangeNotification
import platform.AVFAudio.AVAudioSessionRouteChangeReasonKey
import platform.AVFAudio.AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation
import platform.AVFAudio.IOBufferDuration
import platform.AVFAudio.availableInputs
import platform.AVFAudio.currentRoute
import platform.AVFAudio.inputNumberOfChannels
import platform.AVFAudio.sampleRate
import platform.AVFAudio.setActive
import platform.Foundation.NSError
import platform.Foundation.NSNotification
import platform.Foundation.NSNotificationCenter
import platform.Foundation.NSNumber
import platform.Foundation.NSOperationQueue
import platform.Foundation.NSThread
import platform.UIKit.UIApplication
import platform.UIKit.UIApplicationState
import platform.darwin.NSObjectProtocol
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import com.fersaiyan.cyanbridge.shared.generated.resources.Res
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_audio_category_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_audio_services_reset
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_audio_session_failed
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_audio_stopped_starting
import com.fersaiyan.cyanbridge.shared.generated.resources.i18n_ios_live_mic_permission
import org.jetbrains.compose.resources.getString

/** Options of [IosLiveAudio]. */
data class IosLiveAudioOptions(
    /**
     * Apple voice processing, only ever on the iPhone microphone. Over the glasses' HFP input it switched the
     * session to VoiceChat, which stopped the engine and left the input at 0 Hz (device run 2, 2026-11-25).
     */
    val voiceProcessingOnPhoneMic: Boolean = false,
    /** Prefer the glasses' Bluetooth HFP microphone when it is available. */
    val preferBluetooth: Boolean = true,
    /** Without a Bluetooth headset, play Gemini through the loudspeaker instead of the earpiece. */
    val defaultToSpeaker: Boolean = true,
)

/**
 * Gemini Live audio on iOS (Android: GeminiLiveAudioIo). It owns its own AVAudioEngine and is the
 * only code touching the audio session between [begin] and [end].
 *
 * - Session: PlayAndRecord, mode **Default**, AllowBluetooth (HFP: the glasses' microphone and
 *   speakers) + DefaultToSpeaker. The voice question that started Live (IosChatPlatform's
 *   configureRecordingSession) left exactly that active, so it is reused without a category change:
 *   never VoiceChat (voice processing's mode change stopped the engine on the M02), no preferred rate
 *   or I/O buffer, never deactivated first (iOS lets a background app keep, not newly start, recording).
 * - Capture: [LiveCaptureSupervisor] (commonMain, unit-tested) owns every engine start: restarts
 *   with backoff when the engine stops or no buffer arrives for 1.5 s, retries a 0 Hz input, and walks
 *   the glasses' other HFP input and then the iPhone microphone (Gemini on the glasses over A2DP).
 *   This class is its [LiveCaptureDriver]; notifications only [LiveCaptureSupervisor.poke] it.
 * - The tap converts any Float32/Int16/Int32 buffer (interleaved or not) to 16 kHz PCM16; model speech
 *   (24 kHz) plays through an AVAudioPlayerNode on the same engine. Echo: no voice processing over
 *   HFP, so iOS runs Live half duplex ([IosLiveOptions.echo]: the engine's echo gate silences the
 *   microphone while Gemini speaks, plus its tail); [isPlaying] includes a short tail of its own.
 * - [end]: stops the engine, clears the preferred input, deactivates the session with
 *   NotifyOthersOnDeactivation (the HFP call link closes, so the glasses' camera button and "Hey Cyan"
 *   work again) and sets Ambient like IosChatPlatform.releaseAudioSession; [restoreRoute] replaces that.
 *
 * Main thread: begin/end, engine starts (the supervisor runs on Main), observers. Tap thread: conversion, stats.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosLiveAudio(
    private val options: IosLiveAudioOptions = IosLiveAudioOptions(),
    /** Gives the audio session back after Live; null deactivates it and sets Ambient. */
    private val restoreRoute: (() -> Unit)? = null,
) : LiveAudioPort {
    private val lock = SynchronizedObject()
    private val resampler = LiveInputResampler()
    private val observers = mutableListOf<NSObjectProtocol>()
    private var mainScope: CoroutineScope? = null
    private var supervisor: LiveCaptureSupervisor? = null

    @Volatile private var engine: AVAudioEngine? = null
    @Volatile private var player: AVAudioPlayerNode? = null
    @Volatile private var playerFormat: AVAudioFormat? = null
    @Volatile private var onPcm: ((ByteArray) -> Unit)? = null
    @Volatile private var events: LiveAudioEvents? = null
    @Volatile private var generation = 0
    @Volatile private var sessionConfigured = false
    @Volatile private var engineSerial = 0
    @Volatile private var engineStartedAtMs = 0L
    @Volatile private var voiceProcessingOn = false
    @Volatile private var usingPhoneMic = false

    // Tap statistics (written on the tap thread under [lock]).
    private var totalBuffers = 0L
    private var lastBufferAtMs = 0L
    private var firstBufferLoggedFor = 0
    private var windowBuffers = 0
    private var windowUsable = 0
    private var windowFrames = 0L
    private var windowSumSquares = 0.0
    private var windowSamples = 0L
    private var windowMaxRms = 0.0
    private var windowRate = 0
    @Volatile private var unsupportedLogged = false

    // Playback.
    private var scheduledBuffers = 0
    private var playbackGeneration = 0
    private var lastPlaybackEndMs = 0L

    override val isPlaying: Boolean
        get() = synchronized(lock) {
            scheduledBuffers > 0 || platformElapsedRealtimeMillis() - lastPlaybackEndMs < PLAYBACK_TAIL_MS
        }

    override suspend fun begin(onPcm16k: (ByteArray) -> Unit, events: LiveAudioEvents): String? =
        withContext(Dispatchers.Main) { beginOnMain(onPcm16k, events) }

    private suspend fun beginOnMain(onPcm16k: (ByteArray) -> Unit, events: LiveAudioEvents): String? {
        val myGeneration = ++generation
        this.onPcm = onPcm16k
        this.events = events
        resetStats()
        if (!requestRecordPermission()) return getString(Res.string.i18n_ios_live_mic_permission)
        val session = AVAudioSession.sharedInstance()
        PlatformLogger.i(TAG, "Live audio begin app=${appStateName()} ${describeSession()} inputs=[${availableInputsDescription()}]")
        var categoryOptions = AVAudioSessionCategoryOptionAllowBluetooth
        if (options.defaultToSpeaker) categoryOptions = categoryOptions or AVAudioSessionCategoryOptionDefaultToSpeaker
        val alreadySet = session.category == AVAudioSessionCategoryPlayAndRecord &&
            session.mode == AVAudioSessionModeDefault && session.categoryOptions == categoryOptions
        if (alreadySet) {
            PlatformLogger.i(TAG, "Session already PlayAndRecord/Default with Bluetooth: kept as is (no category change)")
        } else {
            nsError { session.setCategory(AVAudioSessionCategoryPlayAndRecord, mode = AVAudioSessionModeDefault, options = categoryOptions, error = it) }
                ?.let { return getString(Res.string.i18n_ios_live_audio_category_failed, it) }
        }
        nsError { session.setActive(true, error = it) }
            ?.let { return getString(Res.string.i18n_ios_live_audio_session_failed, it, appStateName()) }
        sessionConfigured = true
        if (options.preferBluetooth) preferBluetoothInput(session)
        if (myGeneration != generation) return getString(Res.string.i18n_ios_live_audio_stopped_starting)
        installObservers()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        mainScope = scope
        val capture = LiveCaptureSupervisor(
            scope = scope,
            driver = captureDriver,
            clock = ::platformElapsedRealtimeMillis,
            settings = LiveCaptureSettings(voiceProcessingOnPhoneMic = options.voiceProcessingOnPhoneMic),
            listener = object : LiveCaptureSupervisor.Listener {
                override fun onStep(message: String) = PlatformLogger.w(TAG, message)
                override fun onHealthy(message: String) = PlatformLogger.i(TAG, message)
                override fun onNotice(detail: String) {
                    this@IosLiveAudio.events?.onInputNotice(detail)
                }
                override fun onGaveUp(detail: String) {
                    PlatformLogger.e(TAG, detail)
                    this@IosLiveAudio.events?.onCaptureError(detail)
                }
            },
        )
        supervisor = capture
        capture.begin(onPhoneMicrophone = currentInput()?.portType == AVAudioSessionPortBuiltInMic)
        PlatformLogger.i(TAG, "Live audio session ready app=${appStateName()}; the capture supervisor starts the engine")
        return null
    }

    private suspend fun preferBluetoothInput(session: AVAudioSession) {
        val hfp = session.availableInputs?.filterIsInstance<AVAudioSessionPortDescription>()
            ?.firstOrNull { it.portType == AVAudioSessionPortBluetoothHFP }
        if (hfp == null) {
            PlatformLogger.w(TAG, "No Bluetooth HFP input available: Live uses the iPhone microphone (are the glasses connected as a headset?)")
            return
        }
        if (currentInput()?.UID == hfp.UID) {
            PlatformLogger.i(TAG, "Glasses microphone already the input: ${hfp.portName}")
            return
        }
        nsError { session.setPreferredInput(hfp, error = it) }?.let { PlatformLogger.w(TAG, "Preferring ${hfp.portName} failed: $it") }
        // HFP takes a moment to come up after setPreferredInput.
        repeat(25) {
            if (currentInput()?.portType == AVAudioSessionPortBluetoothHFP) {
                PlatformLogger.i(TAG, "Glasses microphone active after ${it * 100} ms: ${hfp.portName}")
                return
            }
            delay(100L)
        }
        PlatformLogger.w(TAG, "Glasses HFP microphone did not become the input within 2.5 s; ${describeSession()}")
    }

    // ── Capture driver (called by the supervisor on Main) ──

    private val captureDriver = object : LiveCaptureDriver {
        override fun start(voiceProcessing: Boolean): LiveCaptureStart = startEngine(voiceProcessing)

        override fun stop() = stopEngine()

        override val isRunning: Boolean get() = engine?.isRunning() == true

        // The outer field: a bare name here is this property itself (infinite recursion, crash 2026-11-29).
        override val lastBufferAtMs: Long get() = synchronized(lock) { this@IosLiveAudio.lastBufferAtMs }

        override fun useOtherGlassesInput(): Boolean {
            val other = otherHfpInput() ?: return false
            stopEngine()
            val error = nsError { AVAudioSession.sharedInstance().setPreferredInput(other, error = it) }
            if (error != null) {
                PlatformLogger.w(TAG, "Preferring the other HFP input ${other.portName} failed: $error")
                return false
            }
            return true
        }

        override fun usePhoneMicrophone(): Boolean {
            stopEngine()
            return switchToPhoneMicrophone()
        }

        override fun describe(): String = describeSession()
    }

    /** Builds and starts a fresh engine: input tap, 24 kHz player into the main mixer. */
    private fun startEngine(voiceProcessing: Boolean): LiveCaptureStart {
        stopEngine()
        val newEngine = AVAudioEngine()
        val input = newEngine.inputNode
        var processing = false
        if (voiceProcessing) {
            val error = nsError { input.setVoiceProcessingEnabled(true, error = it) }
            if (error != null) PlatformLogger.w(TAG, "Voice processing unavailable ($error); starting without it") else processing = true
        }
        val inputFormat = input.outputFormatForBus(0u)
        // Without an input route the format is 0 Hz / 0 channels and installTap raises an Objective-C exception.
        if (inputFormat.sampleRate <= 0.0 || inputFormat.channelCount == 0u) {
            return LiveCaptureStart.NoInputFormat("${inputFormat.sampleRate} Hz, ${inputFormat.channelCount} ch; ${describeSession()}")
        }
        val newPlayer = AVAudioPlayerNode()
        val format = AVAudioFormat(standardFormatWithSampleRate = LiveProtocol.OUTPUT_SAMPLE_RATE_HZ.toDouble(), channels = 1u)
        newEngine.attachNode(newPlayer)
        newEngine.connect(newPlayer, to = newEngine.mainMixerNode, format = format)
        resampler.reset()
        val serial = ++engineSerial
        engineStartedAtMs = platformElapsedRealtimeMillis()
        input.installTapOnBus(0u, bufferSize = TAP_FRAMES, format = inputFormat) { buffer, _ ->
            if (buffer != null) onInputBuffer(buffer, serial)
        }
        newEngine.prepare()
        val startError = nsError { newEngine.startAndReturnError(it) }
        if (startError != null) {
            input.removeTapOnBus(0u)
            return LiveCaptureStart.Failed("the audio engine did not start: $startError (app ${appStateName()})")
        }
        newPlayer.play()
        engine = newEngine
        player = newPlayer
        playerFormat = format
        voiceProcessingOn = processing
        PlatformLogger.i(
            TAG,
            "Live audio engine #$serial started: input ${inputFormat.sampleRate.toInt()} Hz x${inputFormat.channelCount} " +
                "${formatName(inputFormat.commonFormat)} interleaved=${inputFormat.interleaved} voiceProcessing=$processing " +
                "running=${newEngine.isRunning()} | ${describeSession()}",
        )
        return LiveCaptureStart.Started
    }

    private fun stopEngine() {
        val old = engine ?: return
        engine = null
        player?.stop()
        player = null
        playerFormat = null
        resetPlaybackCounters()
        runCatching { old.inputNode.removeTapOnBus(0u) }
        old.stop()
    }

    /** Fallback: the iPhone microphone; Gemini through the glasses over A2DP when connected (else the speaker). */
    private fun switchToPhoneMicrophone(): Boolean {
        val session = AVAudioSession.sharedInstance()
        nsError {
            session.setCategory(
                AVAudioSessionCategoryPlayAndRecord,
                mode = AVAudioSessionModeDefault,
                options = AVAudioSessionCategoryOptionAllowBluetoothA2DP or AVAudioSessionCategoryOptionDefaultToSpeaker,
                error = it,
            )
        }?.let { PlatformLogger.w(TAG, "Phone-microphone category failed: $it") }
        nsError { session.setActive(true, error = it) }?.let { PlatformLogger.w(TAG, "Reactivating for the phone microphone: $it") }
        val builtIn = session.availableInputs?.filterIsInstance<AVAudioSessionPortDescription>()
            ?.firstOrNull { it.portType == AVAudioSessionPortBuiltInMic }
        if (builtIn == null) {
            PlatformLogger.e(TAG, "No iPhone microphone input (${availableInputsDescription()})")
            return false
        }
        nsError { session.setPreferredInput(builtIn, error = it) }?.let {
            PlatformLogger.e(TAG, "Preferring the iPhone microphone failed: $it")
            return false
        }
        usingPhoneMic = true
        PlatformLogger.w(TAG, "Switched to the iPhone microphone: ${describeSession()}")
        return true
    }

    // ── Tap (audio I/O thread) ──

    private fun onInputBuffer(buffer: AVAudioPCMBuffer, serial: Int) {
        val now = platformElapsedRealtimeMillis()
        val frames = buffer.frameLength.toInt()
        val format = buffer.format
        val first = synchronized(lock) {
            totalBuffers++
            windowBuffers++
            (firstBufferLoggedFor != serial).also { if (it) firstBufferLoggedFor = serial }
        }
        if (first) {
            PlatformLogger.i(
                TAG,
                "First microphone buffer ${now - engineStartedAtMs} ms after engine #$serial: $frames frames ${format.sampleRate.toInt()} Hz " +
                    "x${format.channelCount} ${formatName(format.commonFormat)} interleaved=${format.interleaved} stride=${buffer.stride} " +
                    "from ${currentInputDescription()}",
            )
        }
        if (frames <= 0) return
        val samples = monoSamples(buffer, frames)
        if (samples == null) {
            if (!unsupportedLogged) {
                unsupportedLogged = true
                PlatformLogger.e(TAG, "Microphone buffers in an unsupported format: ${formatName(format.commonFormat)}")
            }
            return
        }
        var sumSquares = 0.0
        for (value in samples) sumSquares += value.toDouble() * value
        val rms = sqrt(sumSquares / frames)
        synchronized(lock) {
            // Converted buffers keep the supervisor's watchdog happy (also silent ones: levels show those).
            lastBufferAtMs = now
            windowUsable++
            windowFrames += frames
            windowSumSquares += sumSquares
            windowSamples += frames
            windowMaxRms = max(windowMaxRms, rms)
            windowRate = format.sampleRate.toInt()
        }
        val sink = onPcm ?: return
        val pcm = resampler.process(samples, frames, format.sampleRate)
        if (pcm.isNotEmpty()) sink(LivePcm.toLittleEndianBytes(pcm))
    }

    /** Channel 0 as floats in [-1, 1], for interleaved or deinterleaved Float32/Int16/Int32 buffers. */
    private fun monoSamples(buffer: AVAudioPCMBuffer, frames: Int): FloatArray? {
        val step = buffer.stride.toInt().coerceAtLeast(1)
        return when (buffer.format.commonFormat) {
            AVAudioPCMFormatFloat32 -> buffer.floatChannelData?.get(0)?.let { ch -> FloatArray(frames) { ch[it * step] } }
            AVAudioPCMFormatInt16 -> buffer.int16ChannelData?.get(0)?.let { ch -> FloatArray(frames) { ch[it * step] / 32_768f } }
            AVAudioPCMFormatInt32 -> buffer.int32ChannelData?.get(0)?.let { ch -> FloatArray(frames) { (ch[it * step] / 2_147_483_648.0).toFloat() } }
            else -> null
        }
    }

    override fun takeInputStats(): LiveInputStats = synchronized(lock) {
        val stats = LiveInputStats(
            buffers = windowBuffers,
            usableBuffers = windowUsable,
            frames = windowFrames,
            sampleRate = windowRate,
            maxDbfs = dbfs(windowMaxRms),
            meanDbfs = dbfs(if (windowSamples > 0) sqrt(windowSumSquares / windowSamples) else 0.0),
            totalBuffers = totalBuffers,
            capture = describeCapture(),
        )
        resetWindow()
        stats
    }

    override fun captureSummary(): String = "buffers=${synchronized(lock) { totalBuffers }} ${describeCapture()} input=${currentInputDescription()}"

    private fun describeCapture(): String {
        val capture = supervisor
        return "input=${capture?.input} healthy=${capture?.healthy} engineStarts=${capture?.starts} engine=#$engineSerial " +
            "running=${engine?.isRunning() ?: false} vp=${if (voiceProcessingOn) "on" else "off"} phoneMic=$usingPhoneMic"
    }

    private fun resetStats() = synchronized(lock) {
        totalBuffers = 0L
        lastBufferAtMs = 0L
        firstBufferLoggedFor = 0
        unsupportedLogged = false
        usingPhoneMic = false
        voiceProcessingOn = false
        resetWindow()
    }

    private fun resetWindow() {
        windowBuffers = 0
        windowUsable = 0
        windowFrames = 0L
        windowSumSquares = 0.0
        windowSamples = 0L
        windowMaxRms = 0.0
    }

    // ── Playback ──

    override fun play(pcm24k: ByteArray) {
        val node = player ?: return
        val format = playerFormat ?: return
        val floats = LivePcm.toFloats(pcm24k)
        if (floats.isEmpty()) return
        val buffer = AVAudioPCMBuffer(pCMFormat = format, frameCapacity = floats.size.toUInt())
        buffer.frameLength = floats.size.toUInt()
        val channel = buffer.floatChannelData?.get(0) ?: return
        for (i in floats.indices) channel[i] = floats[i]
        val myGeneration = synchronized(lock) {
            scheduledBuffers++
            playbackGeneration
        }
        node.scheduleBuffer(buffer) {
            synchronized(lock) {
                if (myGeneration == playbackGeneration) {
                    scheduledBuffers = (scheduledBuffers - 1).coerceAtLeast(0)
                    if (scheduledBuffers == 0) lastPlaybackEndMs = platformElapsedRealtimeMillis()
                }
            }
        }
        // play() on a node whose engine is stopped (mid-restart) raises an Objective-C exception.
        if (!node.isPlaying() && node.engine?.isRunning() == true) node.play()
    }

    override fun interruptPlayback() {
        resetPlaybackCounters()
        val node = player ?: return
        // stop() drops every scheduled buffer; play() readies the node for the next answer.
        node.stop()
        if (node.engine?.isRunning() == true) node.play()
    }

    private fun resetPlaybackCounters() = synchronized(lock) {
        playbackGeneration++
        scheduledBuffers = 0
        lastPlaybackEndMs = 0L
    }

    // ── End ──

    override fun end() {
        if (NSThread.isMainThread) endOnMain() else dispatch_async(dispatch_get_main_queue()) { endOnMain() }
    }

    private fun endOnMain() {
        generation++
        onPcm = null
        supervisor?.end()
        mainScope?.cancel()
        mainScope = null
        removeObservers()
        val hadEngine = engine != null
        stopEngine()
        events = null
        if (!sessionConfigured) {
            supervisor = null
            return
        }
        sessionConfigured = false
        PlatformLogger.i(TAG, "Live audio end (engine=$hadEngine) app=${appStateName()} ${captureSummary()} ${describeSession()}")
        supervisor = null
        val session = AVAudioSession.sharedInstance()
        // A phone-microphone or other-input fallback must not stick to the next voice question.
        nsError { session.setPreferredInput(null, error = it) }?.let { PlatformLogger.w(TAG, "Clearing the preferred input: $it") }
        val custom = restoreRoute
        if (custom != null) {
            runCatching(custom).onFailure { PlatformLogger.w(TAG, "Restoring the assistant audio route failed: ${it.message}") }
        } else if (com.fersaiyan.cyanbridge.shared.platform.IosRecordingGuard.isRecording) {
            PlatformLogger.i(TAG, "A meeting is recording: the audio session stays active")
        } else {
            nsError { session.setActive(false, withOptions = AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation, error = it) }
                ?.let { PlatformLogger.w(TAG, "Audio session deactivation: $it") }
            nsError { session.setCategory(AVAudioSessionCategoryAmbient, error = it) }
                ?.let { PlatformLogger.w(TAG, "Ambient category: $it") }
        }
        PlatformLogger.i(TAG, "Live audio released: ${describeSession()}")
    }

    // ── Notifications (main queue): they only wake the supervisor ──

    private fun installObservers() {
        removeObservers()
        val center = NSNotificationCenter.defaultCenter
        val main = NSOperationQueue.mainQueue
        observers += center.addObserverForName(AVAudioSessionInterruptionNotification, `object` = null, queue = main) { note ->
            onInterruption(note)
        }
        observers += center.addObserverForName(AVAudioSessionRouteChangeNotification, `object` = null, queue = main) { note ->
            val reason = routeChangeReason((note?.userInfo?.get(AVAudioSessionRouteChangeReasonKey) as? NSNumber)?.unsignedLongValue)
            val route = describeRoute()
            PlatformLogger.i(TAG, "Route change reason=$reason engine #$engineSerial running=${engine?.isRunning()} now $route")
            events?.onRouteChanged(route)
            supervisor?.poke("route change ($reason)")
        }
        observers += center.addObserverForName(AVAudioEngineConfigurationChangeNotification, `object` = null, queue = main) { note ->
            val current = engine
            val ours = current != null && note?.`object` === current
            PlatformLogger.i(TAG, "Audio engine configuration change (ours=$ours) running=${current?.isRunning()} ${describeSession()}")
            if (ours) supervisor?.poke("engine configuration change")
        }
        observers += center.addObserverForName(AVAudioSessionMediaServicesWereResetNotification, `object` = null, queue = main) { _ ->
            PlatformLogger.e(TAG, "iOS media services were reset during Live")
            mainScope?.launch { events?.onCaptureError(getString(Res.string.i18n_ios_live_audio_services_reset)) }
        }
    }

    private fun onInterruption(note: NSNotification?) {
        val type = (note?.userInfo?.get(AVAudioSessionInterruptionTypeKey) as? NSNumber)?.unsignedLongValue
        if (type == AVAudioSessionInterruptionTypeBegan) {
            PlatformLogger.i(TAG, "Audio interruption began (call, Siri or another app) app=${appStateName()}")
            supervisor?.pause("audio interruption")
            events?.onInterruption(began = true)
        } else {
            PlatformLogger.i(TAG, "Audio interruption ended; the capture supervisor restarts the engine")
            nsError { AVAudioSession.sharedInstance().setActive(true, error = it) }
                ?.let { PlatformLogger.w(TAG, "Reactivating the audio session: $it") }
            supervisor?.resume("audio interruption ended")
            events?.onInterruption(began = false)
        }
    }

    private fun removeObservers() {
        val center = NSNotificationCenter.defaultCenter
        observers.forEach { center.removeObserver(it) }
        observers.clear()
    }

    // ── Helpers ──

    override fun describeRoute(): String {
        val route = AVAudioSession.sharedInstance().currentRoute
        fun ports(list: List<*>) = list.filterIsInstance<AVAudioSessionPortDescription>().joinToString(",") { port ->
            val type = port.portType.orEmpty()
            "${port.portName} (${type.removePrefix("Bluetooth").ifBlank { type }})"
        }
        return "in=[${ports(route.inputs)}] out=[${ports(route.outputs)}]"
    }

    /** Category/mode, hardware rate, input channels, I/O buffer and route, for every log line about the session. */
    private fun describeSession(): String {
        val session = AVAudioSession.sharedInstance()
        return "session ${session.category?.removePrefix("AVAudioSessionCategory")}/${session.mode?.removePrefix("AVAudioSessionMode")} " +
            "${session.sampleRate.toInt()} Hz inCh=${session.inputNumberOfChannels} io=${(session.IOBufferDuration * 1000).toInt()} ms ${describeRoute()}"
    }

    private fun currentInput(): AVAudioSessionPortDescription? =
        AVAudioSession.sharedInstance().currentRoute.inputs.filterIsInstance<AVAudioSessionPortDescription>().firstOrNull()

    private fun currentInputDescription(): String = currentInput()?.let { "${it.portName} (${it.portType})" } ?: "none"

    private fun availableInputsDescription(): String =
        AVAudioSession.sharedInstance().availableInputs?.filterIsInstance<AVAudioSessionPortDescription>()
            ?.joinToString { "${it.portName}:${it.portType}" } ?: "none"

    /** A second HFP input (the glasses listed twice); the stale one can deliver nothing or zeros. */
    private fun otherHfpInput(): AVAudioSessionPortDescription? {
        val currentUid = currentInput()?.UID
        return AVAudioSession.sharedInstance().availableInputs?.filterIsInstance<AVAudioSessionPortDescription>()
            ?.firstOrNull { it.portType == AVAudioSessionPortBluetoothHFP && it.UID != currentUid }
    }

    private suspend fun requestRecordPermission(): Boolean {
        val session = AVAudioSession.sharedInstance()
        return when (session.recordPermission) {
            AVAudioSessionRecordPermissionGranted -> true
            AVAudioSessionRecordPermissionDenied -> false
            else -> suspendCancellableCoroutine { continuation ->
                session.requestRecordPermission { granted -> if (continuation.isActive) continuation.resume(granted) }
            }
        }
    }

    private companion object {
        const val TAG = "GeminiLiveAudio"
        const val TAP_FRAMES: UInt = 1024u
        /** Bluetooth output lags the player's buffer callbacks: still "playing" this long after (the echo gate and the drain waits use it). */
        const val PLAYBACK_TAIL_MS = 400L

        fun dbfs(rms: Double): Double = if (rms < 1e-10) -200.0 else 20 * log10(rms)

        fun formatName(format: AVAudioCommonFormat): String = when (format) {
            AVAudioPCMFormatFloat32 -> "f32"
            AVAudioPCMFormatFloat64 -> "f64"
            AVAudioPCMFormatInt16 -> "i16"
            AVAudioPCMFormatInt32 -> "i32"
            else -> "other($format)"
        }

        fun routeChangeReason(reason: ULong?): String = when (reason?.toInt()) {
            1 -> "new device"
            2 -> "old device unavailable"
            3 -> "category change"
            4 -> "override"
            6 -> "wake from sleep"
            7 -> "no suitable route"
            8 -> "route configuration change"
            else -> reason?.toString() ?: "?"
        }
    }
}

/** Runs an NSError-reporting call; null on success, else "domain code: description". */
@OptIn(ExperimentalForeignApi::class)
internal inline fun nsError(call: (CPointer<ObjCObjectVar<NSError?>>) -> Boolean): String? = memScoped {
    val error = alloc<ObjCObjectVar<NSError?>>()
    if (call(error.ptr)) null else error.value?.let { "${it.domain} ${it.code}: ${it.localizedDescription}" } ?: "unknown error"
}

/** "active" / "inactive" / "background"; UIApplication is only read on the main thread. */
internal fun appStateName(): String {
    if (!NSThread.isMainThread) return "?"
    return when (UIApplication.sharedApplication.applicationState) {
        UIApplicationState.UIApplicationStateActive -> "active"
        UIApplicationState.UIApplicationStateInactive -> "inactive"
        UIApplicationState.UIApplicationStateBackground -> "background"
        else -> "unknown"
    }
}
