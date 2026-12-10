package com.fersaiyan.cyanbridge.shared.live

import com.fersaiyan.cyanbridge.shared.platform.IosBackgroundExecution
import com.fersaiyan.cyanbridge.shared.platform.IosChatPlatform
import com.fersaiyan.cyanbridge.shared.platform.IosGlassesVoiceStream
import com.fersaiyan.cyanbridge.shared.platform.PlatformLogger
import com.fersaiyan.cyanbridge.shared.platform.platformElapsedRealtimeMillis
import kotlin.concurrent.Volatile
import kotlin.math.log10
import kotlin.math.sqrt
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.cinterop.set
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPlayerNode

/**
 * Gemini Live with the screen off. iOS does not let a background app start recording, so [IosLiveAudio] cannot open
 * the phone's (HFP) microphone there: the microphone is the glasses' own stream over Bluetooth data instead
 * ([IosGlassesVoiceStream.openContinuous]: 16 kHz mono PCM16, exactly what Live sends), and the iPhone only plays
 * Gemini's 24 kHz speech on the mixable playback route iOS allows in the background (A2DP to the glasses, as the
 * screen-off answers). Half duplex: [LiveSessionEngine]'s echo gate silences the microphone while [isPlaying].
 * The glasses refuse their camera while this stream is open: [withMicrophonePaused] closes it for a photo and opens it
 * again afterwards.
 */
@OptIn(ExperimentalForeignApi::class)
internal class IosLiveGlassesAudio : LiveAudioPort {
    private val lock = SynchronizedObject()

    @Volatile private var engine: AVAudioEngine? = null
    @Volatile private var player: AVAudioPlayerNode? = null
    @Volatile private var playerFormat: AVAudioFormat? = null
    @Volatile private var events: LiveAudioEvents? = null
    @Volatile private var lastAudioAtMs = 0L
    @Volatile private var micSink: ((ByteArray) -> Unit)? = null
    @Volatile private var micPaused = false
    @Volatile private var stallReopens = 0
    private var scope: CoroutineScope? = null
    private var watchdog: Job? = null

    // Playback (as IosLiveAudio).
    private var scheduledBuffers = 0
    private var playbackGeneration = 0
    private var lastPlaybackEndMs = 0L

    // Microphone statistics (main thread, under [lock]).
    private var totalPackets = 0L
    private var windowPackets = 0
    private var windowFrames = 0L
    private var windowSumSquares = 0.0
    private var windowMaxRms = 0.0

    override val isPlaying: Boolean
        get() = synchronized(lock) {
            scheduledBuffers > 0 || platformElapsedRealtimeMillis() - lastPlaybackEndMs < PLAYBACK_TAIL_MS
        }

    override suspend fun begin(onPcm16k: (ByteArray) -> Unit, events: LiveAudioEvents): String? = withContext(Dispatchers.Main) {
        this@IosLiveGlassesAudio.events = events
        PlatformLogger.i(TAG, "Live over the glasses microphone (screen off): ${IosBackgroundExecution.describe()}")
        // The mixable playback route: a non-mixable session cannot go active in the background.
        IosChatPlatform.useSpeechPlaybackRoute()
        if (!IosChatPlatform.isSessionActive) {
            return@withContext "the speech route did not start in the background (${IosChatPlatform.lastActivationError})"
        }
        val newEngine = AVAudioEngine()
        val newPlayer = AVAudioPlayerNode()
        val format = AVAudioFormat(standardFormatWithSampleRate = LiveProtocol.OUTPUT_SAMPLE_RATE_HZ.toDouble(), channels = 1u)
        newEngine.attachNode(newPlayer)
        newEngine.connect(newPlayer, to = newEngine.mainMixerNode, format = format)
        newEngine.prepare()
        val startError = nsError { newEngine.startAndReturnError(it) }
        if (startError != null) {
            return@withContext "the playback engine did not start: $startError (app ${appStateName()})"
        }
        newPlayer.play()
        engine = newEngine
        player = newPlayer
        playerFormat = format
        lastAudioAtMs = platformElapsedRealtimeMillis()
        val sink: (ByteArray) -> Unit = { pcm ->
            lastAudioAtMs = platformElapsedRealtimeMillis()
            stallReopens = 0
            count(pcm)
            onPcm16k(pcm)
        }
        micSink = sink
        val opened = IosGlassesVoiceStream.openContinuous(sink)
        if (!opened) {
            micSink = null
            stopEngine()
            return@withContext "the glasses did not open their microphone over Bluetooth"
        }
        val watch = MainScope().also { scope = it }
        watchdog = watch.launch {
            // The stream sends silence too: nothing for this long means it stopped (Bluetooth, glasses mode change).
            while (isActive) {
                delay(STALL_CHECK_MS)
                val quiet = platformElapsedRealtimeMillis() - lastAudioAtMs
                if (!micPaused && quiet > STALL_MS) {
                    // The stream can stall after a photo crossed Bluetooth: open it again before giving up.
                    val current = micSink ?: break
                    if (stallReopens < MAX_STALL_REOPENS) {
                        stallReopens++
                        PlatformLogger.w(TAG, "No audio from the glasses microphone for $quiet ms: opening it again ($stallReopens/$MAX_STALL_REOPENS)")
                        micPaused = true
                        IosGlassesVoiceStream.closeContinuous()
                        val reopened = micSink === current && IosGlassesVoiceStream.openContinuous(current)
                        lastAudioAtMs = platformElapsedRealtimeMillis()
                        micPaused = false
                        if (reopened) continue
                    }
                    PlatformLogger.w(TAG, "No audio from the glasses microphone for $quiet ms: ending Live")
                    this@IosLiveGlassesAudio.events?.onCaptureError("the glasses microphone stopped sending audio")
                    break
                }
            }
        }
        PlatformLogger.i(TAG, "Live audio ready: glasses microphone over Bluetooth, playback ${describeRoute()}")
        null
    }

    /**
     * Runs [capture] (a glasses photo) with the microphone stream closed until the shutter, then opens it again while
     * the photo crosses Bluetooth (about 10 s for a full photo: waiting for it cut the next question, 2026-12-10).
     * What is said in the ~3 s before the shutter is lost: Live takes these photos while Gemini answers
     * ([LiveVisionMode.WHILE_ANSWERING]), when the half-duplex microphone is muted anyway.
     */
    suspend fun <T> withMicrophonePaused(reason: String, capture: suspend () -> T): T {
        val sink = micSink ?: return capture()
        micPaused = true
        withContext(Dispatchers.Main) { IosGlassesVoiceStream.closeContinuous() }
        val pausedAt = platformElapsedRealtimeMillis()
        PlatformLogger.i(TAG, "Live $reason photo: glasses microphone paused until the shutter (the glasses refuse the camera while it streams)")
        var reopened = false
        try {
            return coroutineScope {
                // Listening before the photo is asked for, so its shutter is not missed.
                val shutter = async(start = CoroutineStart.UNDISPATCHED) { IosGlassesVoiceStream.awaitShutter() }
                val photo = async { capture() }
                val atShutter = select {
                    shutter.onAwait { true }
                    photo.onAwait { false }
                }
                shutter.cancel()
                withContext(NonCancellable + Dispatchers.Main) {
                    reopenMicrophone(sink, reason, pausedAt, if (atShutter) "at the shutter" else "after the capture")
                }
                reopened = true
                photo.await()
            }
        } finally {
            if (!reopened) withContext(NonCancellable + Dispatchers.Main) { reopenMicrophone(sink, reason, pausedAt, "after a failed capture") }
        }
    }

    private suspend fun reopenMicrophone(sink: (ByteArray) -> Unit, reason: String, pausedAt: Long, moment: String) {
        if (micSink !== sink) {
            micPaused = false
            return // The session ended during the photo.
        }
        val reopened = IosGlassesVoiceStream.openContinuous(sink)
        lastAudioAtMs = platformElapsedRealtimeMillis()
        micPaused = false
        if (micSink !== sink) {
            IosGlassesVoiceStream.closeContinuous()
            return
        }
        val pausedMs = platformElapsedRealtimeMillis() - pausedAt
        if (reopened) {
            PlatformLogger.i(TAG, "Live $reason photo: glasses microphone open again $moment, after $pausedMs ms")
        } else {
            PlatformLogger.w(TAG, "Live $reason photo: the glasses microphone did not open again ($pausedMs ms)")
            events?.onCaptureError("the glasses microphone did not open again after a photo")
        }
    }

    private fun count(pcm: ByteArray) {
        val samples = pcm.size / 2
        if (samples == 0) return
        var sum = 0.0
        for (i in 0 until samples) {
            val v = ((pcm[2 * i].toInt() and 0xFF) or (pcm[2 * i + 1].toInt() shl 8)).toShort().toDouble() / 32768.0
            sum += v * v
        }
        val rms = sqrt(sum / samples)
        synchronized(lock) {
            totalPackets++
            windowPackets++
            windowFrames += samples
            windowSumSquares += sum
            if (rms > windowMaxRms) windowMaxRms = rms
        }
    }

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
        if (!node.isPlaying() && node.engine?.isRunning() == true) node.play()
    }

    override fun interruptPlayback() {
        synchronized(lock) {
            playbackGeneration++
            scheduledBuffers = 0
            lastPlaybackEndMs = 0L
        }
        val node = player ?: return
        node.stop()
        if (node.engine?.isRunning() == true) node.play()
    }

    override fun end() {
        // Main thread: the stream's sink and the engine are touched there.
        MainScope().launch { endOnMain() }
    }

    private fun endOnMain() {
        micSink = null
        watchdog?.cancel()
        watchdog = null
        scope?.cancel()
        scope = null
        IosGlassesVoiceStream.closeContinuous()
        val hadEngine = engine != null
        stopEngine()
        events = null
        if (hadEngine) {
            PlatformLogger.i(TAG, "Live audio end (glasses microphone) app=${appStateName()} ${captureSummary()}")
            IosChatPlatform.releaseAudioSession()
        }
    }

    private fun stopEngine() {
        player?.stop()
        engine?.stop()
        player = null
        engine = null
        playerFormat = null
    }

    override fun describeRoute(): String = "glasses microphone over Bluetooth + ${IosChatPlatform.currentOutputName() ?: "speech route"}"

    override fun takeInputStats(): LiveInputStats = synchronized(lock) {
        val rms = if (windowFrames > 0) sqrt(windowSumSquares / windowFrames) else 0.0
        val stats = LiveInputStats(
            buffers = windowPackets,
            usableBuffers = windowPackets,
            frames = windowFrames,
            sampleRate = LiveProtocol.INPUT_SAMPLE_RATE_HZ,
            maxDbfs = dbfs(windowMaxRms),
            meanDbfs = dbfs(rms),
            totalBuffers = totalPackets,
            capture = "glasses microphone over Bluetooth",
        )
        windowPackets = 0
        windowFrames = 0L
        windowSumSquares = 0.0
        windowMaxRms = 0.0
        stats
    }

    override fun captureSummary(): String = "packets=${synchronized(lock) { totalPackets }} glasses microphone over Bluetooth"

    private fun dbfs(rms: Double): Double = if (rms < 1e-10) -200.0 else 20 * log10(rms)

    private companion object {
        const val TAG = "IosLiveGlassesAudio"
        const val PLAYBACK_TAIL_MS = 400L
        const val STALL_CHECK_MS = 1_000L
        const val STALL_MS = 6_000L
        const val MAX_STALL_REOPENS = 2
    }
}
